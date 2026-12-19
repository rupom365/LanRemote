#include "HostInternal.h"
#include "AppInfo.h"
#include "DisplayModes.h"
#include "Firewall.h"
#include "Service.h"
#include "VirtualDisplay.h"
#include "WakeOnLAN.h"
#include "WinFs.h"
#include <objbase.h>
#include <wincodec.h>
#include <wrl/client.h>
#include <algorithm>

namespace tv::host_detail {
namespace {
std::string renderAppleTouchIconPng() {
    HMODULE mod = GetModuleHandleW(nullptr);
    HRSRC grpRes = FindResourceW(mod, MAKEINTRESOURCEW(101), RT_GROUP_ICON);
    if (!grpRes) return {};
    HGLOBAL grpMem = LoadResource(mod, grpRes);
    if (!grpMem) return {};
    auto* grpBytes = static_cast<PBYTE>(LockResource(grpMem));
    DWORD grpSize = SizeofResource(mod, grpRes);
    if (!grpBytes || grpSize < 6) return {};
    const uint16_t idCount = static_cast<uint16_t>(grpBytes[4]) | (static_cast<uint16_t>(grpBytes[5]) << 8);
    if (idCount == 0 || grpSize < 6u + static_cast<size_t>(idCount) * 14u) return {};
    int iconId = LookupIconIdFromDirectoryEx(grpBytes, TRUE, 256, 256, LR_DEFAULTCOLOR);
    if (iconId <= 0) return {};
    HRSRC iconRes = FindResourceW(mod, MAKEINTRESOURCEW(iconId), RT_ICON);
    if (!iconRes) return {};
    HGLOBAL iconMem = LoadResource(mod, iconRes);
    if (!iconMem) return {};
    auto* iconBytes = static_cast<BYTE*>(LockResource(iconMem));
    DWORD iconSize = SizeofResource(mod, iconRes);
    if (!iconBytes || iconSize < 8) return {};

    HRESULT hrInit = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    struct ComGuard {
        bool uninit;
        ~ComGuard() { if (uninit) CoUninitialize(); }
    } comGuard{SUCCEEDED(hrInit)};
    if (FAILED(hrInit) && hrInit != RPC_E_CHANGED_MODE) return {};

    using Microsoft::WRL::ComPtr;
    ComPtr<IWICImagingFactory> factory;
    if (FAILED(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&factory)))) return {};

    ComPtr<IWICStream> inStream;
    if (FAILED(factory->CreateStream(&inStream)) ||
        FAILED(inStream->InitializeFromMemory(iconBytes, iconSize))) return {};

    ComPtr<IWICBitmapDecoder> decoder;
    ComPtr<IWICBitmapFrameDecode> frame;
    if (FAILED(factory->CreateDecoderFromStream(inStream.Get(), nullptr, WICDecodeMetadataCacheOnDemand, &decoder)) ||
        FAILED(decoder->GetFrame(0, &frame))) return {};

    ComPtr<IWICFormatConverter> converter;
    if (FAILED(factory->CreateFormatConverter(&converter)) ||
        FAILED(converter->Initialize(frame.Get(), GUID_WICPixelFormat32bppBGRA, WICBitmapDitherTypeNone,
                                     nullptr, 0.0, WICBitmapPaletteTypeCustom))) return {};

    ComPtr<IWICBitmapScaler> scaler;
    if (FAILED(factory->CreateBitmapScaler(&scaler)) ||
        FAILED(scaler->Initialize(converter.Get(), 180, 180, WICBitmapInterpolationModeHighQualityCubic))) return {};

    ComPtr<IStream> outStream;
    if (FAILED(CreateStreamOnHGlobal(nullptr, TRUE, &outStream))) return {};

    ComPtr<IWICBitmapEncoder> encoder;
    ComPtr<IWICBitmapFrameEncode> frameEncode;
    WICPixelFormatGUID fmt = GUID_WICPixelFormat32bppBGRA;
    if (FAILED(factory->CreateEncoder(GUID_ContainerFormatPng, nullptr, &encoder)) ||
        FAILED(encoder->Initialize(outStream.Get(), WICBitmapEncoderNoCache)) ||
        FAILED(encoder->CreateNewFrame(&frameEncode, nullptr)) ||
        FAILED(frameEncode->Initialize(nullptr)) ||
        FAILED(frameEncode->SetSize(180, 180)) ||
        FAILED(frameEncode->SetPixelFormat(&fmt)) ||
        FAILED(frameEncode->WriteSource(scaler.Get(), nullptr)) ||
        FAILED(frameEncode->Commit()) ||
        FAILED(encoder->Commit())) return {};

    STATSTG st{};
    if (FAILED(outStream->Stat(&st, STATFLAG_NONAME)) || st.cbSize.QuadPart == 0) return {};
    HGLOBAL hMem = nullptr;
    if (FAILED(GetHGlobalFromStream(outStream.Get(), &hMem)) || !hMem) return {};
    const SIZE_T memSize = GlobalSize(hMem);
    if (st.cbSize.QuadPart > memSize) return {};
    const auto* raw = static_cast<const char*>(GlobalLock(hMem));
    if (!raw) return {};
    std::string png(raw, static_cast<size_t>(st.cbSize.QuadPart));
    GlobalUnlock(hMem);
    return png;
}
std::string cachedAppleTouchIconPng() {
    static std::mutex mu;
    static std::string cached;
    std::lock_guard lock(mu);
    if (cached.empty()) {
        cached = renderAppleTouchIconPng();
    }
    return cached;
}
// Reading the firewall rule list is slow (COM enumeration), so refresh it at most every few seconds.
bool cachedFirewallOpen() {
    static std::mutex mu;
    static uint64_t checkedAt = 0;
    static bool open = false;
    std::lock_guard lock(mu);
    const uint64_t now = GetTickCount64();
    if (checkedAt == 0 || now - checkedAt > 4000) {
        open = firewallRulesPresent();
        checkedAt = now ? now : 1;
    }
    return open;
}
std::string readSmallFile(const std::wstring& path, size_t maxBytes = 512 * 1024) {
    HANDLE f = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                           nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (f == INVALID_HANDLE_VALUE) return {};
    LARGE_INTEGER sz{};
    std::string out;
    if (GetFileSizeEx(f, &sz) && sz.QuadPart > 0 && static_cast<uint64_t>(sz.QuadPart) <= maxBytes) {
        out.resize(static_cast<size_t>(sz.QuadPart));
        DWORD got = 0;
        if (!ReadFile(f, out.data(), static_cast<DWORD>(out.size()), &got, nullptr) || got != out.size()) {
            out.clear();
        }
    }
    CloseHandle(f);
    return out;
}
std::string escapeInlineJson(std::string_view json) {
    std::string out;
    out.reserve(json.size() + 16);
    for (size_t i = 0; i < json.size(); ++i) {
        const unsigned char c = static_cast<unsigned char>(json[i]);
        if (c == '<') out.append("\\u003c");
        else if (c == '>') out.append("\\u003e");
        else if (c == '&') out.append("\\u0026");
        else if (c == 0xE2 && i + 2 < json.size() &&
                 static_cast<unsigned char>(json[i + 1]) == 0x80 &&
                 (static_cast<unsigned char>(json[i + 2]) == 0xA8 ||
                  static_cast<unsigned char>(json[i + 2]) == 0xA9)) {
            out.append(static_cast<unsigned char>(json[i + 2]) == 0xA8 ? "\\u2028" : "\\u2029");
            i += 2;
        } else {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}
}
void replyEmpty(Res& res, int status) {
    res.status = status;
    res.set_content("{}", "application/json");
}
void registerCommonRoutes(http::Server& srv, bool isDirect, const bool& test,
                          const bool& physicalModes, const std::wstring& web,
                          const std::function<bool(const Req&)>& local,
                          const std::function<std::vector<Display>()>& available,
                          std::mutex& mutex, HostNet& net, Rtc& rtc, Transfer& transfer,
                          SessionMap& sessions, DirectConfig& directCfg,
                          std::string& directError, std::string& lastSessionError,
                          uint64_t& lastSessionErrorAtMs, bool& restorePending,
                          std::optional<std::chrono::steady_clock::time_point>& idleSince) {
    auto ownerOf = [isDirect](const Req& r) { return isDirect ? directOwner(r) : peerIP(r); };
    auto writeLanList = [](MutJsonVal arr, const std::vector<LanInterface>& lans) {
        for (const auto& iface : lans) {
            auto row = arr.pushObj();
            row.set("mac", iface.mac)
               .set("ip", iface.ip)
               .set("broadcast", iface.broadcast)
               .set("subnet", iface.subnet);
        }
    };
    srv.Get("/api/device", [&, ownerOf, isDirect, writeLanList](const Req& r, Res& res){
        const std::string caller = ownerOf(r);
        bool viewing = false;
        if (!caller.empty()) {
            std::lock_guard lock(mutex);
            for (const auto& [sid, active] : sessions) {
                if (active.owner == caller) { viewing = true; break; }
            }
        }
        auto doc = MutJsonDoc::object();
        doc.root().set("service", "lanremote")
                  .set("name", deviceName())
                  .set("deviceType", deviceType())
                  .set("viewing", viewing);
        if (!isDirect) {
            writeLanList(doc.root().addArr("lan"), wol::activeLanInterfaces());
        }
        reply(res, doc);
    });
    auto buildStatusDoc = [&, isDirect](const Req& r) {
        auto doc = MutJsonDoc::object();
        auto payload = doc.root();
        const bool hostLocal = !isDirect && local(r);
        auto outputs = available();
        std::string shareUrl;
        if (isDirect) {
            shareUrl = (r.secure ? "https://" : "http://") + r.get_header_value("Host");
        } else if (auto ifaces = listDirectInterfaces(); !ifaces.empty()) {
            std::lock_guard lock(mutex);
            if (directCfg.enabled) shareUrl = directBaseURL(ifaces.front().address, directCfg.port, directCfg.httpsFor(ifaces.front().address));
        }
        std::lock_guard lock(mutex);
        payload.set("name", deviceName())
               .set("platform", "windows")
               .set("deviceType", deviceType())
               .set("version", appinfo::currentVersion())
               .set("url", shareUrl)
               .set("screenRecording", !outputs.empty())
               .set("accessibility", true);
        auto codecs = payload.addArr("codecs");
        if (rtc.hevcSupported()) codecs.push("H265");
        codecs.push("H264");
        payload.set("sameDevice", hostLocal && !test)
               .set("localSettings", hostLocal);
        auto screens = payload.addArr("displays");
        for (auto& d : outputs) {
            auto row = screens.pushObj();
            if (physicalModes) { modes::writeRow(row, d); continue; }
            int w = d.bounds.right - d.bounds.left, h = d.bounds.bottom - d.bounds.top;
            row.set("id", d.id).set("name", d.id)
               .set("width", MulDiv(w, 96, d.dpi)).set("height", MulDiv(h, 96, d.dpi))
               .set("pixelWidth", w).set("pixelHeight", h)
               .set("refreshRate", d.refreshRate).set("primary", d.primary).set("isVirtual", false)
               .set("gpu", d.gpu).set("hdr", d.hdr);
        }
        payload.set("connections", static_cast<uint64_t>(sessions.size()))
               .set("networkError", directError)
               .set("launchAtLogin", launchAtLogin())
               .set("remoteUnlock", serviceInstalled())
               .set("displayModes", physicalModes)
               .set("virtualDisplays", physicalModes)
               .set("virtualDisplayDriverInstalled", vdd::isDriverInstalled());
        auto sessArr = payload.addArr("sessions");
        for (const auto& [sid, active] : sessions) {
            auto d = active.session->diagnostics();
            if (!d.error.empty()) {
                lastSessionError = d.error;
                lastSessionErrorAtMs = GetTickCount64();
            } else if (d.connectedAtMs > lastSessionErrorAtMs) {
                lastSessionError.clear();
            }
            if (isDirect && active.owner != directOwner(r)) continue; // viewers only see their own sessions
            auto item = sessArr.pushObj();
            item.set("id", sid)
                .set("direct", active.direct)
                .set("displayID", active.displayID)
                .set("networkPath", isMeshIP(active.peer) ? "mesh" : "direct")
                .set("connectionState", d.connectionState)
                .set("iceState", d.iceState)
                .set("width", d.width)
                .set("height", d.height)
                .set("fps", d.fps)
                .set("framesEncoded", d.framesEncoded);
            if (!d.encoder.empty()) item.set("encoder", d.encoder);
            if (!d.capture.empty()) item.set("capture", d.capture);
            if (!d.colorConvert.empty()) item.set("colorConvert", d.colorConvert);
            if (hostLocal) {
                item.set("owner", active.peer.empty() ? active.owner : active.peer);
                if (d.connectedAtMs > 0) {
                    const uint64_t nowMs = GetTickCount64();
                    item.set("connectedSeconds", nowMs > d.connectedAtMs ? (nowMs - d.connectedAtMs) / 1000 : uint64_t{0});
                }
            }
        }
        if (!lastSessionError.empty()) {
            payload.set("lastSessionError", lastSessionError);
        }
        if (serviceInstalled()) {
            auto childExit = lastServiceChildExit();
            if (childExit.hasExitCode) payload.set("lastServiceChildExitCode", static_cast<uint64_t>(childExit.exitCode));
            if (!childExit.at.empty()) payload.set("lastServiceChildExitAt", childExit.at);
        }
        // LanRemote never checks for updates; the viewer reads this block to show the version.
        payload.addObj("update").set("current", appinfo::currentVersion()).set("state", "idle");
        if (hostLocal) {
            writeDirectStatus(payload.addObj("direct"), directCfg, directError);
            payload.set("firewallOpen", cachedFirewallOpen());
            payload.set("controlPort", static_cast<int>(kLocalControlPort))
                   .set("discoveryPort", static_cast<int>(kDiscoveryPort));
        } else {
            payload.addObj("direct").set("enabled", directCfg.enabled).set("port", directCfg.port);
        }
        payload.addObj("permissions")
               .set("input", !isDirect || directCfg.inputFor(isMeshIP(r.remote_addr)))
               .set("clipboard", !isDirect || directCfg.clipboardFor(isMeshIP(r.remote_addr)))
               .set("files", !isDirect || directCfg.filesFor(isMeshIP(r.remote_addr)));
        if (isDirect && isMeshIP(r.remote_addr)) payload.set("meshAudio", directCfg.meshAudio);
        else writeLanList(payload.addArr("lan"), wol::activeLanInterfaces());
        return doc;
    };
    srv.Get("/api/status", [buildStatusDoc](const Req& r, Res& res){
        auto doc = buildStatusDoc(r);
        reply(res, doc);
    });
    // Wake another machine on this LAN by MAC address (magic packet, UDP port 9).
    srv.Post("/api/wake", [&](const Req& r, Res& res) {
        auto bodyDoc = parseBody(r.body);
        if (!bodyDoc || !bodyDoc.root().isObject()) {
            return replyError(res, "Invalid JSON body.", 400);
        }
        auto body = bodyDoc.root();
        std::string rawMac = body.str("mac");
        if (rawMac.empty()) rawMac = body.str("peer");
        auto mac = wol::normalizeMac(rawMac);
        if (!mac) {
            return replyError(res, "Invalid MAC address. Expected XX:XX:XX:XX:XX:XX.", 400);
        }
        const std::string broadcast = body.str("broadcast");
        std::string err;
        int status = 500;
        if (!wol::sendMagicPacket(*mac, broadcast, &err, &status)) {
            return replyError(res, err.empty() ? "Could not send Wake-on-LAN packet." : err, status);
        }
        auto out = MutJsonDoc::object();
        out.root().set("ok", true).set("mac", *mac).set("via", deviceName()).set("relayed", false);
        reply(res, out);
    });
    auto displayModeRoute = [&, ownerOf](const Req& r, Res& res) {
        if (!physicalModes) return replyError(res, "Physical display modes unavailable", 404);
        std::unique_lock lock(mutex);
        auto list=available();
        const std::string reqId = r.segment;
        auto findDisplay=[&]{
            if (reqId == "virtual")
                return std::find_if(list.begin(),list.end(),[](const auto& d){return vdd::isVirtualOutput(d.name);});
            return std::find_if(list.begin(),list.end(),[&](const auto& d){return d.id==reqId;});
        };
        auto d=findDisplay();
        if(d==list.end()) return replyError(res, "Display unavailable", 404);
        if(r.method=="GET" || r.method=="HEAD") {
            auto doc = MutJsonDoc::array();
            std::string choiceErr;
            if (!modes::writeChoices(doc.root(), *d, &choiceErr)) {
                return replyError(res, choiceErr.empty() ? "Display is no longer available" : choiceErr, 400);
            }
            return reply(res, doc);
        }
        auto bodyDoc = parseBody(r.body);
        if (!bodyDoc) return replyError(res, "Invalid JSON body", 400);
        auto body = bodyDoc.root();
        if(!body.isObject()) return replyError(res, "Expected a mode request", 400);
        const bool isVirt = vdd::isVirtualOutput(d->name);
        bool ok = false;
        if(body.boolean("restore",false)) {
            ok = isVirt ? true : modes::restore(*d);
        } else {
            auto dimension=[&](const char* field, int& outVal) -> bool {
                auto v=body[field];
                if(!v.isInt() || v.i64()<1 || v.i64()>32768) return false;
                outVal = v.i32();
                return true;
            };
            int reqW = 0, reqH = 0;
            if (!dimension("width", reqW) || !dimension("height", reqH))
                return replyError(res, "Invalid display dimensions", 400);
            bool hiDPI = body.boolean("hiDPI",false);
            if (isVirt) {
                std::string vErr;
                ok = vdd::setVirtualDisplay(reqW, reqH, hiDPI, vErr);
                if (!ok) return replyError(res, vErr.empty() ? "Could not update virtual display mode." : vErr, 422);
            } else {
                int scale = hiDPI ? 2 : 1;
                std::string modeErr;
                ok = modes::change(*d, reqW * scale, reqH * scale, &modeErr);
                if (!ok && !modeErr.empty()) return replyError(res, modeErr, 400);
            }
        }
        if(!ok) return replyError(res, "This monitor does not support that resolution at a compatible refresh rate.", 422);
        restorePending=true;
        idleSince.reset();
        auto before=list;
        list=available();
        const auto initiator=body.str("sessionID");
        const auto reqOwner=ownerOf(r);
        std::vector<std::shared_ptr<Session>> toNotify;
        auto responseDoc = MutJsonDoc::object();
        {
            for(const auto& [key,active]:sessions) {
                if(key==initiator && active.owner==reqOwner) continue;
                auto matches=[&](auto& d){return d.id==active.displayID;};
                auto old=std::find_if(before.begin(),before.end(),matches);
                auto next=std::find_if(list.begin(),list.end(),matches);
                if(old!=before.end() && next!=list.end() && !EqualRect(&old->bounds,&next->bounds))
                    toNotify.push_back(active.session);
            }
            d=findDisplay();
            if(d==list.end()) return replyError(res, "Display disconnected", 404);
            modes::writeRow(responseDoc.root(), *d);
        }
        lock.unlock();
        for (const auto& s : toNotify) s->displayChanged();
        reply(res, responseDoc);
    };
    srv.Post("/api/displays", [&, isDirect](const Req& r, Res& res) {
        if (!physicalModes) return replyError(res, "Virtual displays unavailable", 404);
        auto bodyDoc = parseBody(r.body);
        if (!bodyDoc) return replyError(res, "Invalid JSON body", 400);
        auto body = bodyDoc.root();
        if (!body.isObject()) return replyError(res, "Expected a virtual display request", 400);
        auto dim = [&](const char* field, int fallback, int& outVal) -> bool {
            auto v = body[field];
            if (v.isNull()) { outVal = fallback; return true; }
            if (!v.isInt() || v.i64() < 640 || v.i64() > 32768) return false;
            outVal = v.i32();
            return true;
        };
        int reqW = 1920, reqH = 1080;
        if (!dim("width", 1920, reqW) || !dim("height", 1080, reqH))
            return replyError(res, "Invalid display dimensions", 400);
        bool hiDPI = body.boolean("hiDPI", false);
        if (!vdd::isDriverInstalled()) {
            if (!isDirect && vdd::isProcessElevated()) {
                int pxW = std::clamp(reqW * (hiDPI ? 2 : 1), 640, 5120) & ~1;
                int pxH = std::clamp(reqH * (hiDPI ? 2 : 1), 480, 2880) & ~1;
                auto inst = vdd::downloadAndInstallDriverSilent(pxW, pxH, true);
                if (!inst.ok) {
                    return replyError(res, inst.error.empty() ? "Could not install Virtual Display Driver." : inst.error, 500);
                }
                auto list = available();
                auto d = std::find_if(list.begin(), list.end(), [](const auto& item){ return vdd::isVirtualOutput(item.name); });
                if (d != list.end() &&
                    (d->bounds.right - d->bounds.left) == pxW &&
                    (d->bounds.bottom - d->bounds.top) == pxH) {
                    auto outDoc = MutJsonDoc::object();
                    modes::writeRow(outDoc.root(), *d);
                    return reply(res, outDoc);
                }
            } else {
                auto outDoc = MutJsonDoc::object();
                outDoc.root().set("error", "Virtual Display Driver is not installed. Click Add Virtual Display in the LanRemote panel on Windows to install it in one click.")
                             .set("code", "vdd-not-installed");
                return reply(res, outDoc, 412);
            }
        }
        std::string err;
        if (!vdd::setVirtualDisplay(reqW, reqH, hiDPI, err)) {
            return replyError(res, err.empty() ? "Could not create virtual display." : err, 500);
        }
        auto list = available();
        auto d = std::find_if(list.begin(), list.end(), [](const auto& item){ return vdd::isVirtualOutput(item.name); });
        if (d == list.end()) return replyError(res, "The virtual display is unavailable.", 500);
        auto outDoc = MutJsonDoc::object();
        modes::writeRow(outDoc.root(), *d);
        reply(res, outDoc);
    });
    srv.Delete("/api/displays/{id}", [&](const Req& r, Res& res) {
        if (!physicalModes) return replyError(res, "Virtual displays unavailable", 404);
        const std::string reqId = r.segment;
        auto list = available();
        auto d = (reqId == "virtual")
            ? std::find_if(list.begin(), list.end(), [](const auto& item){ return vdd::isVirtualOutput(item.name); })
            : std::find_if(list.begin(), list.end(), [&](const auto& item){ return item.id == reqId && vdd::isVirtualOutput(item.name); });
        if (d == list.end()) return replyError(res, "Virtual display not found.", 404);
        const std::string removedId = d->id;
        std::string err;
        if (!vdd::removeVirtualDisplay(err))
            return replyError(res, err.empty() ? "Could not remove virtual display." : err, 500);
        std::vector<std::shared_ptr<Session>> ended;
        {
            std::lock_guard lock(mutex);
            for (auto it = sessions.begin(); it != sessions.end(); ) {
                if (it->second.session->currentDisplayId() == removedId) {
                    ended.push_back(std::move(it->second.session));
                    it = sessions.erase(it);
                } else {
                    ++it;
                }
            }
        }
        for (const auto& s : ended) s->displayChanged();
        replyEmpty(res);
        // Dropping `ended` outside `mutex` tears down WebRTC sessions targeting the removed display.
    });
    srv.Get("/api/displays/{id}/modes",displayModeRoute);
    srv.Post("/api/displays/{id}/mode",displayModeRoute);
    registerSessionRoutes(srv, isDirect, test, local, available, mutex, net, rtc, transfer,
                          sessions, directCfg, lastSessionError, lastSessionErrorAtMs, idleSince);
    srv.Get("/icon-180.png", [web](const Req&, Res& res){
        if (res.file(fs::join(web, L"icon-180.png"), "image/png")) return;
        auto png = cachedAppleTouchIconPng();
        if (png.empty()) { res.status = 404; return; }
        res.set_content(std::move(png), "image/png");
        res.set_header("Cache-Control", "public, max-age=86400");
    });
    auto serveIndexHtml = [&, web, isDirect, buildStatusDoc](const Req& r, Res& res) {
        bool allowInline = !isDirect;
        if (isDirect) {
            std::lock_guard lock(mutex);
            allowInline = directCfg.loginPossible() && isDirectAuthorized(r, directCfg);
        }
        if (allowInline && r.method == "GET") {
            std::string html = readSmallFile(fs::join(web, L"index.html"));
            auto pos = html.find("<script");
            if (!html.empty() && pos != std::string::npos) {
                auto statusDoc = buildStatusDoc(r);
                std::string safeJson = escapeInlineJson(statusDoc.dump());
                html.insert(pos, "<script>window.__trInitialStatus=" + safeJson + ";</script>");
                res.set_header("Cache-Control", "no-store");
                res.set_content(std::move(html), "text/html; charset=utf-8");
                return;
            }
        }
        if (!res.file(fs::join(web, L"index.html"), "text/html; charset=utf-8")) res.status = 404;
    };
    srv.Get("/", serveIndexHtml);
    srv.Get("/index.html", serveIndexHtml);
    srv.Get("/display/{id}", serveIndexHtml);
    srv.mount(web);
}
} // namespace tv::host_detail
