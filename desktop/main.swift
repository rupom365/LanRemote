import AppKit
import ScreenCaptureKit

private func text(_ label:String, _ size:CGFloat=13, bold:Bool=false) -> NSTextField {
    let field = NSTextField(wrappingLabelWithString: label)
    field.font = .systemFont(ofSize:size,weight:bold ? .semibold : .regular)
    field.textColor = bold ? .labelColor : .secondaryLabelColor
    return field
}
private func column() -> NSStackView {
    let stack = NSStackView()
    stack.orientation = .vertical
    stack.alignment = .leading
    stack.spacing = 14
    return stack
}
private func decode(_ pointer:UnsafePointer<CChar>) -> Any? {
    try? JSONSerialization.jsonObject(with:Data(String(cString:pointer).utf8))
}
@MainActor final class Panel:NSObject, NSApplicationDelegate, NSWindowDelegate {
    let window = NSWindow(contentRect:NSRect(x:0,y:0,width:560,height:740),
                          styleMask:[.titled,.closable,.miniaturizable],backing:.buffered,defer:false)
    let host = column(), routes = column(), form = column(), live = column(), client = column()
    let lanAddress = NSPopUpButton(), meshAddress = NSPopUpButton(), screens = NSPopUpButton(), devices = NSPopUpButton()
    let lanOn = NSButton(checkboxWithTitle:"Local network",target:nil,action:nil)
    let meshOn = NSButton(checkboxWithTitle:"Cloudflare Mesh",target:nil,action:nil)
    let lanTransport = NSPopUpButton(), meshTransport = NSPopUpButton(), ca = text("")
    var exportCA:NSButton!
    let password = NSSecureTextField(), remote = NSTextField()
    let input = NSButton(checkboxWithTitle:"Allow mouse and keyboard",target:nil,action:nil)
    let sound = NSButton(checkboxWithTitle:"Share computer audio",target:nil,action:nil)
    // Off by default: Mesh then takes paired devices only, even when the local network has a password.
    let meshPassword = NSButton(checkboxWithTitle:"Allow password sign-in on Mesh",target:nil,action:nil)
    let notice = text(""), hint = text(""), url = text("",19,bold:true), status = text("")
    let updates = Updates()
    let tray = NSStatusBar.system.statusItem(withLength:NSStatusItem.squareLength)
    let tabs = NSSegmentedControl(labels:["Share this Mac","Connect to a computer"],
                                  trackingMode:.selectOne,target:nil,action:nil)
    var pair, approve, cancel, revoke, start:NSButton!
    var capture:Capture?
    var helper:Process?
    var sink:FileHandle?
    var previous = ""
    var pending = ""
    var busy = false
    var sharing = false
    var strong = false
    var generation = 0
    let files = Bundle.main.resourceURL!
    let keys = FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
        .appendingPathComponent("LanRemote/trusted-v2")
    func button(_ title:String, _ selector:Selector) -> NSButton {
        let b = NSButton(title:title,target:self,action:selector)
        b.bezelStyle = .rounded
        return b
    }
    func applicationDidFinishLaunching(_ notification:Notification) {
        try? FileManager.default.createDirectory(at:keys.deletingLastPathComponent(),withIntermediateDirectories:true)
        window.title = "LanRemote"
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.center()
        let box = column()
        window.contentView!.addSubview(box)
        box.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([box.leadingAnchor.constraint(equalTo:window.contentView!.leadingAnchor,constant:30),
            box.trailingAnchor.constraint(equalTo:window.contentView!.trailingAnchor,constant:-30),
            box.topAnchor.constraint(equalTo:window.contentView!.topAnchor,constant:28)])
        func add(_ stack:NSStackView, _ view:NSView) {
            stack.addArrangedSubview(view)
            view.widthAnchor.constraint(equalToConstant:500).isActive = true
        }
        tabs.selectedSegment = 0
        tabs.target = self
        tabs.action = #selector(tab)
        add(box,tabs)
        add(box,host)
        add(box,client)
        host.addArrangedSubview(text("Share your screen",23,bold:true))
        add(host,hint)
        // The route rows stay visible while sharing so a route can be switched off or on live.
        routes.spacing = 8
        add(host,routes)
        lanOn.state = (UserDefaults.standard.object(forKey:"LANRoute") as? Bool ?? true) ? .on : .off
        meshOn.state = UserDefaults.standard.bool(forKey:"MeshRoute") ? .on : .off
        for (check,menu) in [(lanOn,lanAddress),(meshOn,meshAddress)] {
            check.target = self
            check.action = #selector(route(_:))
            check.widthAnchor.constraint(equalToConstant:150).isActive = true
            menu.setContentHuggingPriority(.defaultLow,for:.horizontal)
            let row = NSStackView(views:[check,menu])
            row.orientation = .horizontal
            add(routes,row)
        }
        add(host,form)
        add(form,screens)
        form.addArrangedSubview(button("Refresh networks and displays",#selector(refresh)))
        add(form,password)
        meshPassword.state = UserDefaults.standard.bool(forKey:"MeshPassword") ? .on : .off
        meshPassword.target = self
        meshPassword.action = #selector(sync)
        form.addArrangedSubview(meshPassword)
        let protocols = NSStackView(views:[lanTransport, meshTransport])
        protocols.orientation = .horizontal
        protocols.distribution = .fillEqually
        for (name,menu) in [("LAN",lanTransport),("Mesh",meshTransport)] {
            menu.addItems(withTitles:[name+" · HTTP",name+" · HTTPS",name+" · HTTPS (replace CA)"])
            menu.selectItem(at:UserDefaults.standard.bool(forKey:name+"HTTPS") ? 1 : 0)
        }
        add(form,protocols)
        form.addArrangedSubview(input)
        form.addArrangedSubview(sound)
        start = button("Start sharing",#selector(begin))
        start.contentTintColor = .controlAccentColor
        form.addArrangedSubview(start)
        add(host,live)
        url.isSelectable = true
        add(live,url)
        ca.isSelectable=true
        add(live,ca)
        exportCA=button("Show public CA certificate",#selector(showCA))
        live.addArrangedSubview(exportCA)
        add(live,status)
        live.addArrangedSubview(button("Stop sharing",#selector(stop)))
        pair = button("Pair device",#selector(pairDevice))
        approve = button("Approve matching code",#selector(approveDevice))
        cancel = button("Cancel pairing",#selector(cancelPair))
        for item in [pair!,approve!,cancel!] {live.addArrangedSubview(item)}
        host.addArrangedSubview(text("Trusted devices",14,bold:true))
        add(host,devices)
        revoke = button("Revoke device",#selector(forget))
        host.addArrangedSubview(revoke)
        client.addArrangedSubview(text("Connect to a computer",23,bold:true))
        add(client,text("Open a LAN or Mesh connection in your default browser."))
        remote.placeholderString = "192.168.1.24:7575"
        add(client,remote)
        client.addArrangedSubview(button("Open viewer",#selector(viewer)))
        add(box,notice)
        #if arch(arm64)
        let arch = "Apple Silicon"
        #else
        let arch = "Intel x64"
        #endif
        box.addArrangedSubview(button("About LanRemote   ·   "+String(cString:lr_version())+"   ·   macOS "+arch,#selector(about)))
        tray.button?.image = NSImage(systemSymbolName:"display.2",accessibilityDescription:"LanRemote")
        let menu = NSMenu()
        for (label,action) in [("About LanRemote",#selector(about)),("Open LanRemote",#selector(show)),("Stop sharing",#selector(stop)),("Quit",#selector(quit))] {
            let item = menu.addItem(withTitle:label,action:action,keyEquivalent:"")
            item.target = self
        }
        tray.menu = menu
        let main = NSMenu()
        let appItem = NSMenuItem(); main.addItem(appItem); appItem.submenu = menu.copy() as? NSMenu
        let edit = NSMenu(title:"Edit")
        for (title,selector,key) in [("Cut","cut:","x"),("Copy","copy:","c"),("Paste","paste:","v"),("Select All","selectAll:","a")] {
            edit.addItem(withTitle:title,action:NSSelectorFromString(selector),keyEquivalent:key)
        }
        let editItem = NSMenuItem(); main.addItem(editItem); editItem.submenu = edit
        NSApp.mainMenu = main
        NSWorkspace.shared.notificationCenter.addObserver(self,selector:#selector(stop),
            name:NSWorkspace.willSleepNotification,object:nil)
        DistributedNotificationCenter.default().addObserver(self,selector:#selector(stop),
            name:Notification.Name("com.apple.screenIsLocked"),object:nil)
        Timer.scheduledTimer(timeInterval:0.5,target:self,selector:#selector(poll),userInfo:nil,repeats:true)
        Timer.scheduledTimer(timeInterval:0.01,target:self,selector:#selector(events),userInfo:nil,repeats:true)
        tab();refresh();poll();show()
        Timer.scheduledTimer(timeInterval:5,target:self,selector:#selector(checkUpdates),userInfo:nil,repeats:false)
        Timer.scheduledTimer(timeInterval:3600,target:self,selector:#selector(checkUpdates),userInfo:nil,repeats:true)
        if CommandLine.arguments.contains("--smoke-test") { NSApp.terminate(nil) }
    }
    @objc func about(){show();updates.about(self)}
    @objc func checkUpdates(){updates.check(self)}
    @objc func show(){ window.makeKeyAndOrderFront(nil); NSApp.activate(ignoringOtherApps:true) }
    @objc func quit(){ NSApp.terminate(nil) }
    func windowWillClose(_ notification: Notification){stop()}
    func applicationWillTerminate(_ notification: Notification){stop()}
    @objc func tab(){client.isHidden = tabs.selectedSegment==0;host.isHidden = !client.isHidden}
    @objc func refresh(){
        lanAddress.removeAllItems();meshAddress.removeAllItems()
        for a in decode(lr_addresses()) as? [[String:Any]] ?? [] {
            guard let ip = a["ip"] as? String, let name = a["name"] as? String else {continue}
            let menu = lr_network(ip)==2 ? meshAddress : lanAddress
            menu.addItem(withTitle:ip+"   ·   "+name)
            menu.lastItem?.representedObject = ip
        }
        for menu in [lanAddress,meshAddress] where menu.numberOfItems == 0 {menu.addItem(withTitle:"Not connected")}
        screens.removeAllItems()
        for (i,screen) in NSScreen.screens.enumerated(){
            screens.addItem(withTitle:"\(i+1)   ·   "+screen.localizedName)
            screens.lastItem?.representedObject = screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")]
        }
        sync()
    }
    @objc func showCA(){ NSWorkspace.shared.open(URL(fileURLWithPath:keys.path+"-public")) }
    // A route counts only when it is checked and has an address. "Not connected" has no address.
    func chosen(_ box:NSButton,_ menu:NSPopUpButton) -> String {
        box.state == .on ? (menu.selectedItem?.representedObject as? String ?? "") : ""
    }
    // Routes stay locked while Start waits for screen recording access, so what starts is what is shown.
    @objc func sync(){
        for (box,menu) in [(lanOn,lanAddress),(meshOn,meshAddress)] {
            let ready = menu.itemArray.first?.representedObject != nil
            box.isEnabled = ready && !busy
            menu.isEnabled = ready && !busy && !(sharing && box.state == .on)
        }
        let lan = !chosen(lanOn,lanAddress).isEmpty, mesh = !chosen(meshOn,meshAddress).isEmpty
        let meshSecret = meshPassword.state == .on
        password.placeholderString = lan || (mesh && meshSecret) ? "Password · at least 12 characters" :
            mesh ? "No password needed · paired devices only" : "Password"
        hint.stringValue = lan && mesh && meshSecret ? "Use a trusted network. The password works on both networks." :
            lan && mesh ? "Use a trusted network. Mesh viewers need a paired device." :
            lan ? "Use a trusted network. Viewers need the password or a paired device." :
            mesh && meshSecret ? "Viewers need the password or a paired device." :
            mesh ? "Only paired devices can connect over Mesh." : "Turn on a network to share."
    }
    // While sharing, a checkbox opens or closes its route at once.
    @objc func route(_ box:NSButton){
        let mesh = box === meshOn
        let transport = mesh ? meshTransport : lanTransport
        let ip = chosen(box,mesh ? meshAddress : lanAddress)
        if sharing {
            if (box.state == .on && ip.isEmpty) || lr_route(mesh ? 2 : 1,ip,Int32(transport.indexOfSelectedItem)) == 0 {
                box.state = box.state == .on ? .off : .on
                notice.stringValue = !mesh && !strong ? "Stop sharing and set a password of at least 12 characters to add the local network." :
                    "Could not listen on that address. Check port 7575."
            } else {
                notice.stringValue = ""
                if !ip.isEmpty && transport.indexOfSelectedItem == 2 {transport.selectItem(at:1)}
                UserDefaults.standard.set(box.state == .on,forKey:mesh ? "MeshRoute" : "LANRoute")
            }
        } else {
            UserDefaults.standard.set(box.state == .on,forKey:mesh ? "MeshRoute" : "LANRoute")
        }
        sync();poll()
    }
    @objc func viewer(){
        var value = remote.stringValue.trimmingCharacters(in:.whitespacesAndNewlines)
        let scheme = value.hasPrefix("https://") ? "https" : "http"
        if scheme == "https" {value.removeFirst(8)}
        if value.hasPrefix("http://"){value.removeFirst(7)}
        if value.hasSuffix("/"){value.removeLast()}
        let parts = value.components(separatedBy:":")
        guard parts.count<=2, let ip=parts.first,lr_network(ip)>0,
              let port=UInt16(parts.count==2 ? parts[1] : "7575"),port>0,
              let link=URL(string:"\(scheme)://\(ip):\(port)") else {
            notice.stringValue="Enter a private IPv4 address and optional port.";return
        }
        NSWorkspace.shared.open(link)
    }
    @objc func begin(){
        let lan=chosen(lanOn,lanAddress), mesh=chosen(meshOn,meshAddress)
        guard !busy,capture==nil,!lan.isEmpty || !mesh.isEmpty,
            let id=screens.selectedItem?.representedObject as? UInt32 else {
            notice.stringValue="Refresh, choose a display and turn on a network.";return
        }
        let secret=password.stringValue, control=input.state == .on, audio=sound.state == .on
        // The choice also covers a Mesh route switched on later while sharing.
        let meshSecret=meshPassword.state == .on
        let lanTLS=Int32(lanTransport.indexOfSelectedItem), meshTLS=Int32(meshTransport.indexOfSelectedItem)
        UserDefaults.standard.set(lanTransport.indexOfSelectedItem > 0,forKey:"LANHTTPS")
        UserDefaults.standard.set(meshTransport.indexOfSelectedItem > 0,forKey:"MeshHTTPS")
        UserDefaults.standard.set(meshSecret,forKey:"MeshPassword")
        guard (lan.isEmpty && secret.isEmpty && !meshSecret) || secret.count>=12 else {notice.stringValue="Use at least 12 characters.";return}
        if control && !AXIsProcessTrustedWithOptions(["AXTrustedCheckOptionPrompt":true] as CFDictionary) {
            notice.stringValue="Allow Accessibility for LanRemote or use view only.";return
        }
        busy=true;start.isEnabled=false;notice.stringValue="Waiting for screen recording access…"
        sync()
        let attempt=generation
        Task {
            defer {busy=false;start.isEnabled=true;sync()}
            let cap=Capture()
            do {
                let content=try await SCShareableContent.excludingDesktopWindows(false,onScreenWindowsOnly:true)
                guard let display=content.displays.first(where:{$0.displayID==id}) else {throw CocoaError(.fileNoSuchFile)}
                try await cap.start(display,sound:audio)
                guard attempt==generation else {cap.stop();return}
                capture=cap
                cap.onEnd={ [weak self] in self?.stop() }
                if control {
                    let process=Process(), pipe=Pipe()
                    process.executableURL=Bundle.main.executableURL!.deletingLastPathComponent().appendingPathComponent("mac-input")
                    process.arguments=[String(id)]
                    process.standardInput=pipe
                    try process.run()
                    helper=process;sink=pipe.fileHandleForWriting
                }
                guard lr_start(files.appendingPathComponent("web").path,lan,mesh,secret,keys.path,
                    Int32(display.width),Int32(display.height),control ? 1:0,audio ? 1:0,lanTLS,meshTLS,meshSecret ? 1:0)==1 else {
                    stop();notice.stringValue="Unable to listen on port 7575.";return
                }
                if !lan.isEmpty && lanTLS==2 {lanTransport.selectItem(at:1)}
                if !mesh.isEmpty && meshTLS==2 {meshTransport.selectItem(at:1)}
                strong=secret.count>=12
                password.stringValue="";notice.stringValue="";poll()
            } catch {
                cap.stop();stop();notice.stringValue="Check Screen Recording access. "+error.localizedDescription
            }
        }
    }
    @objc func stop(){
        generation+=1
        capture?.stop();capture=nil
        try? sink?.close();sink=nil;helper=nil
        lr_stop();notice.stringValue="";poll()
    }
    func command(_ op:String,_ code:String=""){
        if lr_command(keys.path,op,code)==0 {notice.stringValue="Request expired or settings could not be saved."}
        poll()
    }
    @objc func pairDevice(){command("pair")}
    @objc func approveDevice(){command("approve",pending)}
    @objc func cancelPair(){command("cancel")}
    @objc func forget(){
        if let key=devices.titleOfSelectedItem {stop();command("forget",key)}
    }
    @objc func events(){
        if let helper,!helper.isRunning {stop();notice.stringValue="Input permission unavailable.";return}
        for _ in 0..<64 {
            guard let data=lr_next_input() else {break}
            try? sink?.write(contentsOf:Data((String(cString:data)+"\n").utf8))
        }
    }
    @objc func poll(){
        let raw=lr_state(keys.path)!
        let json=String(cString:raw)
        guard json != previous, let state=decode(raw) as? [String:Any] else {return}
        previous=json
        if state["lost"] as? Bool == true {stop();notice.stringValue="Network address changed.";return}
        // One route lost its address: close it and keep sharing on the other.
        let lost=(state["routes"] as? [[String:Any]] ?? []).filter { $0["lost"] as? Bool == true }
        for r in lost {
            let mesh = r["route"] as? String == "mesh"
            let box = mesh ? meshOn : lanOn
            _ = lr_route(mesh ? 2 : 1,"",0)
            box.state = .off
            notice.stringValue="Network address changed. Stopped sharing on "+(mesh ? "Cloudflare Mesh." : "Local network.")
        }
        if !lost.isEmpty {poll();return}
        let active=state["running"] as? Bool == true, pairing=state["pairing"] as? Bool == true
        live.isHidden = !active;form.isHidden=active
        sharing=active;sync()
        let served=state["routes"] as? [[String:Any]] ?? []
        // Each route has its own certificate, so show one fingerprint per HTTPS route.
        let hashes=served.compactMap { r -> String? in
            guard let hash=r["fingerprint"] as? String else {return nil}
            let name=r["route"] as? String == "mesh" ? "Cloudflare Mesh" : "Local network"
            return name+" CA SHA-256\n"+String(hash.prefix(32))+"\n"+String(hash.suffix(32))
        }
        ca.isHidden=hashes.isEmpty
        exportCA.isHidden=hashes.isEmpty
        ca.stringValue=hashes.joined(separator:"\n")
        url.stringValue=served.compactMap { $0["url"] as? String }.joined(separator:"\n")
        pending=state["code"] as? String ?? ""
        status.stringValue=pairing ? "Choose Pair with PC within two minutes." :
            served.isEmpty ? "Turn on a network to accept viewers." : "Waiting for a viewer"
        if let peer=state["peer"] as? String {status.stringValue="Compare with \(peer)   ·   \(pending)"}
        if let viewer=state["viewer"] as? String {status.stringValue="Connected from "+viewer}
        pair.isHidden=pairing || state["viewer"] != nil
        cancel.isHidden = !pairing;approve.isHidden=pending.isEmpty
        let names=state["devices"] as? [String] ?? []
        devices.removeAllItems();devices.addItems(withTitles:names.isEmpty ? ["No paired devices"] : names)
        revoke.isEnabled = !names.isEmpty
        revoke.title=active ? "Stop sharing and revoke" : "Revoke device"
    }
}
@main struct LanRemote {
    @MainActor static func main() {
        let application = NSApplication.shared
        let panel = Panel()
        application.setActivationPolicy(.regular)
        application.delegate = panel
        withExtendedLifetime(panel) { application.run() }
    }
}
