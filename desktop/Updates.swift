import AppKit
import CryptoKit

@MainActor final class Updates {
    private let repo = "https://github.com/rupom365/LanRemote"
    private let api = "https://api.github.com/repos/rupom365/LanRemote/releases/latest"
    private let installed = String(cString: lr_version())
    private let prefs = UserDefaults.standard
    private let day: TimeInterval = 86400
    private var busy = false
    private struct Asset: Decodable {
        let name, state: String
        let digest: String?
    }
    private struct Release: Decodable {
        let draft, prerelease: Bool
        let tag_name: String
        let assets: [Asset]
    }
    private func dialog(_ title:String, _ message:String, _ buttons:[String] = ["OK"]) -> Int {
        let alert = NSAlert()
        alert.messageText = title
        alert.informativeText = message
        buttons.forEach { alert.addButton(withTitle:$0) }
        return alert.runModal().rawValue - NSApplication.ModalResponse.alertFirstButtonReturn.rawValue
    }
    func about(_ panel:Panel) {
        #if arch(arm64)
        let cpu = "Apple Silicon"
        #else
        let cpu = "Intel x64"
        #endif
        let choice = dialog("LanRemote \(installed) · \(cpu)",
            repo+"\n\nBased on TailRemote by Lewis Orton and contributors · AGPL-3.0\n\nChecks GitHub daily while idle.",
            ["Check for updates","Open GitHub","Close"])
        if choice == 0 { check(panel, manual:true) }
        if choice == 1 { NSWorkspace.shared.open(URL(string:repo)!) }
    }
    private func fetch(_ address:String) async throws -> Data {
        var request = URLRequest(url:URL(string:address)!,cachePolicy:.reloadIgnoringLocalCacheData,timeoutInterval:25)
        request.setValue("LanRemote-Updater", forHTTPHeaderField:"User-Agent")
        let (data,response) = try await URLSession.shared.data(for:request)
        guard let http = response as? HTTPURLResponse, http.statusCode==200,
            http.url?.scheme=="https", data.count<=32*1024*1024 else {throw URLError(.badServerResponse)}
        return data
    }
    func check(_ panel:Panel, manual:Bool=false) {
        let elapsed = Date().timeIntervalSince1970 - prefs.double(forKey:"updateCheck")
        guard !busy else {if manual {panel.notice.stringValue="Update already in progress."}; return}
        if !manual && ((elapsed>=0 && elapsed<day) || panel.capture != nil || panel.busy ||
            !panel.window.isVisible || NSApp.modalWindow != nil) {return}
        busy=true
        if manual {panel.notice.stringValue="Checking GitHub…"}
        Task {
            var report=manual
            defer {busy=false}
            do {
                let data=try await fetch(api)
                let release=try JSONDecoder().decode(Release.self,from:data)
                let tag=release.tag_name
                guard !release.draft, !release.prerelease,
                    tag.range(of:"^v[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}$",options:.regularExpression) != nil,
                    release.assets.contains(where:{$0.name=="SHA256SUMS.txt" && $0.state=="uploaded"})
                    else {throw URLError(.cannotParseResponse)}
                let version=String(tag.dropFirst())
                #if arch(arm64)
                let suffix="arm64"
                #else
                let suffix="x64"
                #endif
                let name="LanRemote-\(version)-mac-\(suffix).dmg"
                guard let digest=release.assets.first(where:{$0.name==name && $0.state=="uploaded"})?.digest,
                      digest.hasPrefix("sha256:"),digest.count==71 else {throw URLError(.cannotParseResponse)}
                if !manual && (panel.capture != nil || panel.busy || !panel.window.isVisible || NSApp.modalWindow != nil) {return}
                let now=Date().timeIntervalSince1970
                prefs.set(now,forKey:"updateCheck")
                if manual {panel.notice.stringValue=""}
                guard version.compare(installed,options:.numeric) == .orderedDescending else {
                    if manual {panel.notice.stringValue="LanRemote is up to date."}
                    return
                }
                let remaining=prefs.double(forKey:"ignore-"+version)-now
                if !manual && remaining>0 && remaining<=7*day {return}
                let choice=dialog("LanRemote \(version) is available",
                    "Download the Mac disk image from GitHub? Ignore pauses this version for 7 days.",["Download","Ignore"])
                if choice==1 {prefs.set(Date().timeIntervalSince1970+7*day,forKey:"ignore-"+version)}
                guard choice==0 else {return}
                report=true
                panel.notice.stringValue="Downloading and verifying…"
                let image=try await fetch(repo+"/releases/download/"+tag+"/"+name)
                let hash=SHA256.hash(data:image).map{String(format:"%02x",$0)}.joined()
                guard "sha256:"+hash==digest else {throw URLError(.cannotDecodeContentData)}
                let dir=try FileManager.default.url(for:.downloadsDirectory,in:.userDomainMask,appropriateFor:nil,create:true)
                    .appendingPathComponent("LanRemote-"+String(UUID().uuidString.prefix(8)))
                try FileManager.default.createDirectory(at:dir,withIntermediateDirectories:false)
                let file=dir.appendingPathComponent(name)
                try image.write(to:file,options:.withoutOverwriting)
                panel.notice.stringValue="Verified update saved to Downloads."
                if dialog("Update verified","Quit LanRemote before replacing it in Applications. The Mac app is ad hoc signed and has no Apple notarization.",["Show in Finder","Later"])==0 {
                    NSWorkspace.shared.activateFileViewerSelecting([file])
                }
            } catch {
                if report {panel.notice.stringValue="GitHub check or update verification failed. Try again later."}
            }
        }
    }
}
