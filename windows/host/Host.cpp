#include <winsock2.h>
#include <ws2tcpip.h>
#include "Host.h"
#include "HostInternal.h"
#include "AppInfo.h"
#include "DisplayModes.h"
#include "Firewall.h"
#include "Service.h"
#include "VirtualDisplay.h"
#include "WakeOnLAN.h"
#include "WinFs.h"
#include <algorithm>
#include <cctype>
#include <charconv>
#include <limits>
#include <objbase.h>
#include <roapi.h>
#include <thread>
#include <vector>

namespace tv {
namespace host_detail {
void reply(Res& res, const MutJsonDoc& body, int status) {
    res.status = status;
    res.set_content(body.dump(), "application/json");
}
void replyError(Res& res, std::string_view msg, int status) {
    auto doc = MutJsonDoc::object();
    doc.root().set("error", msg);
    reply(res, doc, status);
}
void replyCodeError(Res& res, std::string_view msg, std::string_view code, int status) {
    auto doc = MutJsonDoc::object();
    doc.root().set("error", msg).set("code", code);
    reply(res, doc, status);
}
JsonDoc parseBody(const std::string& text) {
    return JsonDoc::parse(text);
}
static std::string trim(std::string s) {
    auto start = s.find_first_not_of(" \t\r\n");
    if (start == std::string::npos) return {};
    return s.substr(start, s.find_last_not_of(" \t\r\n") - start + 1);
}
static std::string toLowerCopy(std::string s) {
    for (auto& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}
std::string peerIP(const Req& req) {
    auto chain = req.get_header_value("X-Forwarded-For");
    auto pos = chain.find_last_of(',');
    if (pos != std::string::npos) chain.erase(0, pos + 1);
    return trim(chain);
}
std::string directPeerIP(const Req& req) {
    return req.remote_addr.empty() ? "unknown" : req.remote_addr;
}
std::string directOwner(const Req& req) {
    if (!req.has_header("Cookie")) return directPeerIP(req);
    std::string header = req.get_header_value("Cookie");
    size_t pos = 0;
    while (pos <= header.size()) {
        size_t semi = header.find(';', pos);
        std::string part = trim(header.substr(pos, semi == std::string::npos ? std::string::npos : semi - pos));
        auto eq = part.find('=');
        if (eq != std::string::npos && part.substr(0, eq) == "tr_direct") {
            auto digest = loginOwner(part.substr(eq + 1));
            if (!digest.empty()) return digest;
            break;
        }
        if (semi == std::string::npos) break;
        pos = semi + 1;
    }
    return directPeerIP(req);
}
bool isDirectAuthorized(const Req& req, const DirectConfig& cfg) {
    const bool mesh = isMeshIP(req.remote_addr) || isMeshIP(req.local_addr);
    if (!(mesh ? cfg.meshOpen() : cfg.lanOpen())) return false;
    if (mesh && (!cfg.requirePassword || !isMeshIP(req.remote_addr) || !isMeshIP(req.local_addr))) return false;
    if (!cfg.requirePassword) return true;
    const auto* login = cfg.trust->findLogin(directOwner(req));
    return cfg.passwordSet() && login && (mesh ? login->meshPeer == req.remote_addr && (cfg.meshPassword || !login->device.empty()) : login->meshPeer.empty());
}
} // namespace host_detail
using namespace host_detail;
namespace {
void replyAuthError(Res& res, std::string_view msg, int status) {
    auto doc = MutJsonDoc::object();
    doc.root().set("error", msg).set("authRequired", true);
    reply(res, doc, status);
}
bool originMatches(const std::string& actual, const std::string& expected) {
    return !actual.empty() && toLowerCopy(actual) == toLowerCopy(expected);
}
std::string makeDirectCookie(const std::string& token) {
    return "tr_direct=" + token + "; HttpOnly; SameSite=Strict; Path=/";
}
// Only answer requests addressed to this PC by IP address or by its own host name. A web page
// that re-points its own domain at this PC (DNS rebinding) fails this check.
bool hostHeaderAllowed(const std::string& hostHeader) {
    if (hostHeader.empty()) return false;
    if (hostHeader.front() == '[') return hostHeader.find(']') != std::string::npos;
    std::string h = toLowerCopy(hostHeader);
    if (auto colon = h.rfind(':'); colon != std::string::npos) h.resize(colon);
    if (h.empty()) return false;
    if (h == "localhost") return true;
    in_addr v4{};
    if (inet_pton(AF_INET, h.c_str(), &v4) == 1) return true;
    const std::string name = toLowerCopy(deviceName());
    for (const char* suffix : {"", ".local", ".lan", ".home", ".localdomain"})
        if (h == name + suffix) return true;
    return false;
}

bool checkBodyLimit(const Req& r, Res& res) {
    if (r.method == "GET" || r.method == "HEAD" || r.path == "/api/files/upload") return true;
    if (r.has_header("Transfer-Encoding") && !trim(r.get_header_value("Transfer-Encoding")).empty()) {
        replyError(res, "Chunked transfer encoding is not supported on this endpoint", 411);
        return false;
    }
    const size_t limit = r.path == "/api/clipboard" ? (4 * 1024 * 1024) : (512 * 1024);
    if (r.contentLength > limit) {
        replyError(res, "Request body too large", 413);
        return false;
    }
    return true;
}
}
bool serve(bool test, std::atomic_bool& quitting, void* fixtureWindow, const char* testOutput,
           const HostTestOptions* options, std::string* errOut) {
    if (!test) options = nullptr;
    const bool physicalModes = !test || testOutput;
    int port = options ? options->port : (test ? int(kLocalControlPort) + 1 : int(kLocalControlPort));
    std::string localHost = "127.0.0.1:" + std::to_string(port);
    auto web = options && !options->webDirOverride.empty() ? options->webDirOverride : fs::join(executableDirectory(), L"Web");
    if (!fs::exists(fs::join(web, L"index.html"))) {
        if (errOut) *errOut = "Missing Web assets";
        return false;
    }
    http::Server server;
    if (!server.wsaOk()) {
        if (errOut) *errOut = "Winsock initialization failed";
        return false;
    }
    std::mutex mutex;
    std::mutex directServerMutex;
    HostNet net;
    if (test) net.ip = "127.0.0.1";
    DirectConfig directCfg;
    if (test) {
        directCfg.enabled = false;
        directCfg.requirePassword = false;
        directCfg.lanOnly = false;
    } else {
        directCfg = loadDirectConfig();
        directCfg.trust->load();
        if (directCfg.token.empty()) {
            directCfg.token = generateDirectToken();
            if (!directCfg.token.empty()) saveDirectConfig(directCfg);
        }
    }
    // Route state for the accept and discovery threads, which must not wait on `mutex`.
    std::atomic_bool lanRoute{directCfg.lanOpen()}, meshRoute{directCfg.meshOpen()},
        answerDiscovery{directCfg.lanOpen() && directCfg.discoverable};
    std::string directError;
    std::string lastSessionError;
    uint64_t lastSessionErrorAtMs = 0;
    uint16_t boundDirectPort = 0;
    std::atomic_bool directBindPending{false};
    std::unique_ptr<http::Server> directServer;
    std::thread directThread;
    tv::FlatMap<std::string, std::vector<std::chrono::steady_clock::time_point>> authFailures;
    Rtc rtc;
    Transfer transfer(options ? options->transferDirectory : std::wstring{});
    SessionMap sessions;
    const std::function<std::vector<Display>()> available = [&] {
        auto outputs = displays();
        if (test && testOutput)
            std::erase_if(outputs,[&](const auto& d){return d.primary || d.id!=testOutput;});
        if (test && fixtureWindow) {
            auto window = static_cast<HWND>(fixtureWindow);
            auto monitor = MonitorFromWindow(window,MONITOR_DEFAULTTONEAREST);
            std::erase_if(outputs,[&](auto& d) {
                HMONITOR m = d.monitor;
                if (!m && d.output) { DXGI_OUTPUT_DESC info{}; d.output->GetDesc(&info); m = info.Monitor; }
                return m != monitor;
            });
            if (!outputs.empty()) {
                auto& d=outputs.front();
                d.id="fixture"; d.primary=true; d.window=window;
                GetClientRect(window,&d.bounds);
            }
        }
        return outputs;
    };
    auto restoreModes = [&] {
        bool complete=true;
        for (auto& d : available()) if (!modes::restore(d)) complete=false;
        return complete;
    };
    using Clock = std::chrono::steady_clock;
    std::optional<Clock::time_point> idleSince;
    bool restorePending=physicalModes;
    const std::function<bool(const Req&)> local = [&](const Req& r){ return r.get_header_value("Host") == localHost && !r.has_header("X-Forwarded-For"); };
    // Loopback control API: the desktop panel, tray and CLI only.
    server.set_pre_routing_handler([&](const Req& r, Res& res) {
        const auto host = r.get_header_value("Host");
        if (!local(r) || r.has_header("Tailscale-Funnel-Request") ||
            (r.method != "GET" && r.method != "HEAD" && r.get_header_value("Origin") != "http://" + host)) {
            replyError(res, "Local same-origin connection required", 403);
            return http::Server::HandlerResponse::Handled;
        }
        if (!checkBodyLimit(r, res)) {
            return http::Server::HandlerResponse::Handled;
        }
        return http::Server::HandlerResponse::Unhandled;
    });
    auto registerCommonRoutes = [&](http::Server& srv, bool isDirect) {
        host_detail::registerCommonRoutes(srv, isDirect, test, physicalModes, web, local, available,
                                          mutex, net, rtc, transfer, sessions, directCfg,
                                          directError, lastSessionError, lastSessionErrorAtMs,
                                          restorePending, idleSince);
    };

    auto stopDirectServer = [&] {
        std::lock_guard dlock(directServerMutex);
        if (directServer) {
            directServer->stop();
        }
        if (directThread.joinable()) directThread.join();
        directServer.reset();
        boundDirectPort = 0;
    };

    auto applyDirectConfigLocked = [&](const DirectConfig& next, bool persist, std::string* applyErr = nullptr) -> bool {
        // Publish policy and invalidate logins atomically under the host mutex.
        if (next.anyHttps() && !next.identity) {
            std::lock_guard lock(mutex);
            directError = "HTTPS key unavailable. Replace your certificate in Network.";
            if (applyErr) *applyErr = directError;
            return false;
        }
        auto publishConfig = [&] {
            if (next.identity != directCfg.identity || next.encryptionChanged(directCfg) || !next.enabled || next.token != directCfg.token || next.requirePassword != directCfg.requirePassword)
                next.trust->resetSessions();
            if (next.trust->pairingMesh ? !next.meshEnabled : !next.lanOpen()) next.trust->cancel();
            std::erase_if(next.trust->logins, [&](const auto& l) {
                return l.meshPeer.empty() ? !next.lanOpen() : (!next.meshEnabled || (!next.meshPassword && l.device.empty()));
            });
            directCfg = next;
            lanRoute = next.lanOpen();
            meshRoute = next.meshOpen();
            answerDiscovery = next.lanOpen() && next.discoverable;
            directError.clear();
        };
        if (!next.reachable()) {
            if (persist && !saveDirectConfig(next, applyErr)) return false;
            if (directServer) directServer->stop();
            if (directThread.joinable()) directThread.join();
            directServer.reset();
            boundDirectPort = 0;
            directBindPending.store(false, std::memory_order_release);
            std::lock_guard lock(mutex);
            publishConfig();
            return true;
        }
        if (directServer && boundDirectPort == next.port) {
            if (persist && !saveDirectConfig(next, applyErr)) return false;
            directBindPending.store(false, std::memory_order_release);
            {
                std::lock_guard lock(mutex);
                publishConfig();
            }
            directServer->dropRefused();
            return true;
        }

        auto srv = std::make_unique<http::Server>();
        if (!srv->wsaOk()) {
            std::string err = "Winsock initialization failed";
            if (applyErr) *applyErr = err;
            std::lock_guard lock(mutex);
            directError = err;
            return false;
        }
        // A closed route refuses the TCP handshake, so its addresses look like a closed port.
        srv->admit = [&](std::string_view localAddress) {
            return (isMeshIP(localAddress) ? meshRoute : lanRoute).load();
        };
        // Select the protocol from the socket destination before reading any client data.
        srv->tls = [&](std::string_view localAddress) {
            std::lock_guard lock(mutex);
            return directCfg.httpsFor(localAddress) ? directCfg.identity : nullptr;
        };
        srv->set_pre_routing_handler([&](const Req& r, Res& res) {
            using HR = http::Server::HandlerResponse;
            DirectConfig cfgCopy;
            {
                std::lock_guard lock(mutex);
                cfgCopy = directCfg;
            }
            const std::string peer = directPeerIP(r);
            const bool mesh = isMeshIP(peer) || isMeshIP(r.local_addr);
            // Second line behind the accept check: a closed route closes without answering.
            if (!(mesh ? cfgCopy.meshOpen() : cfgCopy.lanOpen())) {
                res.status = 0;
                return HR::Handled;
            }
            if (!cfgCopy.enabled || cfgCopy.httpsFor(r.local_addr) != r.secure || (r.secure && r.tlsIdentity != cfgCopy.identity.get())) {
                replyError(res, "Remote access is turned off on this PC.", 403);
                return HR::Handled;
            }
            const auto host = r.get_header_value("Host");
            if (!hostHeaderAllowed(host) || r.has_header("Tailscale-Funnel-Request")) {
                replyError(res, "Open LanRemote using this PC's IP address.", 403);
                return HR::Handled;
            }
            if (mesh) {
                if (!cfgCopy.meshEnabled || !cfgCopy.requirePassword || !cfgCopy.passwordSet() ||
                    !isMeshIP(peer) || !isMeshIP(r.local_addr) || (r.path == "/api/auth" && !cfgCopy.meshPassword)) {
                    replyError(res, "Check Mesh access and password sign-in on the PC.", 403);
                    return HR::Handled;
                }
                if (r.path == "/api/auth" || r.path == "/api/trust" || r.path == "/api/hello" || r.path == "/api/offer") {
                    const auto adapters = listDirectInterfaces();
                    if (std::none_of(adapters.begin(), adapters.end(), [&](const auto& a) {
                        return a.address == r.local_addr && a.label.starts_with("Cloudflare Mesh");
                    })) {
                        replyError(res, "Use this PC's Cloudflare Mesh address.", 403);
                        return HR::Handled;
                    }
                }
            }
            if (cfgCopy.lanOnly && !options && !isPrivatePeerAddress(peer)) {
                replyError(res, "Only devices on the local network can connect.", 403);
                return HR::Handled;
            }
            res.set_header("X-Content-Type-Options", "nosniff");
            res.set_header("Referrer-Policy", "no-referrer");
            if (!r.path.starts_with("/api/")) return HR::Unhandled; // sign-in page and static assets
            const bool readOnly = r.method == "GET" || r.method == "HEAD";
            if (!readOnly) {
                if (!originMatches(r.get_header_value("Origin"), (r.secure ? "https://" : "http://") + host)) {
                    replyError(res, "Open this action from LanRemote.", 403);
                    return HR::Handled;
                }
                if (!checkBodyLimit(r, res)) return HR::Handled;
            }
            if (r.path == "/api/trust/manage") { replyError(res, "Local access required.", 403); return HR::Handled; }
            if (r.path == "/api/trust" || r.path == "/api/hello" || r.path == "/api/auth" || r.path == "/api/logout") return HR::Unhandled;
            if (r.path == "/api/direct" || r.path == "/api/settings" || r.path == "/api/kick") {
                replyError(res, "Local access required.", 403);
                return HR::Handled;
            }
            if (cfgCopy.requirePassword && !cfgCopy.passwordSet()) {
                replyCodeError(res, "No password has been set yet. Open LanRemote on the PC and set one.",
                               "password-not-set", 403);
                return HR::Handled;
            }
            {
                std::lock_guard lock(mutex);
                if (!isDirectAuthorized(r, directCfg)) {
                    replyAuthError(res, "Authentication required.", 401);
                    return HR::Handled;
                }
            }
            if (!cfgCopy.clipboardFor(isMeshIP(peer)) && r.path == "/api/clipboard") {
                replyCodeError(res, "Clipboard sharing is turned off on this PC.", "clipboard-disabled", 403);
                return HR::Handled;
            }
            if (!cfgCopy.filesFor(isMeshIP(peer)) && (r.path.starts_with("/api/files/") || r.path == "/api/drop-target")) {
                replyCodeError(res, "File transfer is turned off on this PC.", "files-disabled", 403);
                return HR::Handled;
            }
            if (!cfgCopy.inputFor(isMeshIP(peer)) && !readOnly && (r.path.starts_with("/api/displays") || r.path == "/api/drop-target")) {
                replyCodeError(res, "This PC is in view-only mode.", "view-only", 403);
                return HR::Handled;
            }
            return HR::Unhandled;
        });

        srv->Get("/api/hello", [&](const Req& r, Res& res) {
            DirectConfig cfgCopy;
            bool authed = false;
            {
                std::lock_guard lock(mutex);
                cfgCopy = directCfg;
                authed = cfgCopy.loginPossible() && isDirectAuthorized(r, cfgCopy);
            }
            auto doc = MutJsonDoc::object();
            doc.root().set("service", "lanremote")
                      .set("meshPassword", isMeshIP(r.remote_addr) && cfgCopy.meshPassword)
                      .set("name", deviceName())
                      .set("version", appinfo::currentVersion())
                      .set("platform", "windows")
                      .set("deviceType", deviceType())
                      .set("https", r.secure)
                      .set("passwordRequired", cfgCopy.requirePassword)
                      .set("passwordSet", cfgCopy.passwordSet())
                      .set("mesh", isMeshIP(r.remote_addr))
                      .set("deviceTrust", true)
                      .set("authenticated", authed);
            if (authed) {
                auto arr = doc.root().addArr("lan");
                for (const auto& iface : wol::activeLanInterfaces()) {
                    arr.pushObj().set("mac", iface.mac).set("ip", iface.ip)
                                 .set("broadcast", iface.broadcast).set("subnet", iface.subnet);
                }
            }
            res.set_header("Cache-Control", "no-store");
            reply(res, doc);
        });

        srv->Post("/api/trust", [&](const Req& r, Res& res) {
            res.set_header("Cache-Control", "no-store");
            if (r.body.size() > 2048) return replyError(res, "Invalid request.", 400);
            auto body = JsonDoc::parse(r.body);
            auto doc = MutJsonDoc::object();
            std::string cookie, error;
            std::lock_guard lock(mutex);
            if (directCfg.httpsFor(r.local_addr) != r.secure || (r.secure && r.tlsIdentity != directCfg.identity.get()))
                return replyError(res, "Reconnect to the updated address.", 403);
            if (!directCfg.enabled || !directCfg.requirePassword || !directCfg.passwordSet())
                return replyError(res, "Set and enable a password on the PC first.", 403);
            const bool mesh = isMeshIP(r.remote_addr);
            if (mesh && !directCfg.meshEnabled) return replyError(res, "Mesh disabled.", 403);
            int result = directCfg.trust->request(body.root(), doc.root(), cookie, error, mesh ? r.remote_addr : "");
            if (result != 200) return replyError(res, error, result);
            if (!cookie.empty()) res.set_header("Set-Cookie", makeDirectCookie(cookie) + (r.secure ? "; Secure" : ""));
            reply(res, doc);
        });

        srv->Post("/api/auth", [&](const Req& r, Res& res) {
            const auto now = Clock::now();
            const std::string peer = directPeerIP(r);
            auto bodyDoc = JsonDoc::parse(r.body);
            auto body = bodyDoc.root();
            const bool validBody = body.isObject() && body["password"].isString();
            const std::string candidate = validBody ? body.str("password") : std::string{};
            DirectConfig cfgCopy;
            bool limited = false;
            {
                std::lock_guard lock(mutex);
                cfgCopy = directCfg;
                const auto window = std::chrono::seconds(60);
                auto prune = [&](auto& list) { std::erase_if(list, [&](const auto& t) { return now - t >= window; }); };
                auto& mine = authFailures[peer];
                prune(mine);
                limited = mine.size() >= 5;
                if (mine.empty()) authFailures.erase(peer);
                auto& all = authFailures["*"];
                prune(all);
                limited = limited || all.size() >= 40;
            }
            res.set_header("Cache-Control", "no-store");
            if (limited) return replyAuthError(res, "Too many failed attempts. Try again in a minute.", 429);
            if (cfgCopy.requirePassword) {
                if (!cfgCopy.passwordSet()) {
                    return replyCodeError(res, "No password has been set yet. Open LanRemote on the PC and set one.",
                                          "password-not-set", 403);
                }
                if (!validBody || candidate.empty()) return replyAuthError(res, "Enter the password to connect.", 400);
                if (!verifyDirectPassword(cfgCopy, candidate)) {
                    std::lock_guard lock(mutex);
                    authFailures[peer].push_back(now);
                    authFailures["*"].push_back(now);
                    return replyAuthError(res, "Incorrect password.", 401);
                }
                std::lock_guard lock(mutex);
                authFailures.erase(peer);
                // The password or session secret may have changed while we were hashing.
                if (directCfg.httpsFor(r.local_addr) != r.secure || (r.secure && r.tlsIdentity != directCfg.identity.get()) ||
                    (isMeshIP(peer) ? !directCfg.meshEnabled || !directCfg.meshPassword : !directCfg.lanEnabled) ||
                    directCfg.token != cfgCopy.token || !directCfg.requirePassword || !directCfg.enabled)
                    return replyAuthError(res, "Settings changed. Please retry.", 401);
                const auto cookie = directCfg.trust->issue({}, isMeshIP(peer) ? peer : std::string{});
                if (cookie.empty()) return replyError(res, "Could not create login.", 503);
                res.set_header("Set-Cookie", makeDirectCookie(cookie) + (r.secure ? "; Secure" : ""));
            }
            auto okDoc = MutJsonDoc::object();
            okDoc.root().set("ok", true);
            reply(res, okDoc, 200);
        });

        srv->Post("/api/logout", [&](const Req& r, Res& res) {
            const std::string peer = directOwner(r);
            std::vector<std::shared_ptr<Session>> ended;
            {
                std::lock_guard lock(mutex);
                if (isDirectAuthorized(r, directCfg)) {
                    directCfg.trust->logout(peer);
                    for (auto it = sessions.begin(); it != sessions.end(); ) {
                        if (it->second.direct && it->second.owner == peer) {
                            ended.push_back(std::move(it->second.session));
                            it = sessions.erase(it);
                        } else {
                            ++it;
                        }
                    }
                }
            }
            res.set_header("Set-Cookie", std::string("tr_direct=; HttpOnly; SameSite=Lax; Path=/; Max-Age=0") + (r.secure ? "; Secure" : ""));
            res.set_header("Cache-Control", "no-store");
            auto okDoc = MutJsonDoc::object();
            okDoc.root().set("ok", true);
            reply(res, okDoc, 200);
        });

        registerCommonRoutes(*srv, true);

        if (!test && !options) ensureFirewallRules();
        if (!srv->bind_to_port(options ? "127.0.0.1" : "0.0.0.0", next.port)) {
            std::string err = "Port " + std::to_string(next.port) + " is already in use by another program. Pick a different port.";
            if (applyErr) *applyErr = err;
            std::lock_guard lock(mutex);
            directError = err;
            return false;
        }
        // Persist configuration before stopping the previous listener.
        if (persist && !saveDirectConfig(next, applyErr)) {
            srv->stop();
            return false;
        }
        if (directServer) directServer->stop();
        if (directThread.joinable()) directThread.join();
        directServer.reset();
        boundDirectPort = 0;
        http::Server* raw = srv.get();
        std::thread nextThread([raw] { raw->listen_after_bind(); });
        {
            std::lock_guard lock(mutex);
            publishConfig();
        }
        directServer = std::move(srv);
        boundDirectPort = next.port;
        directBindPending.store(false, std::memory_order_release);
        directThread = std::move(nextThread);
        directServer->dropRefused(); // connections accepted before the new routes were published
        return true;
    };

    registerCommonRoutes(server, false);
    server.Post("/api/settings", [&](const Req& r,Res& res){
        if (!local(r) || test) return replyError(res, "Local settings required", 403);
        auto bodyDoc = parseBody(r.body);
        if (!bodyDoc) return replyError(res, "Invalid JSON body", 400);
        auto body = bodyDoc.root();
        std::string saveErr;
        if (!saveSettings(body, &saveErr)) {
            return replyError(res, saveErr.empty() ? "Could not save settings" : saveErr, 400);
        }
        auto outDoc = MutJsonDoc::object();
        outDoc.root().set("ok", true);
        reply(res, outDoc);
    });
    server.Post("/api/trust/manage", [&](const Req& r, Res& res) {
        if (!local(r) || (test && !options)) return replyError(res, "Local access required.", 403);
        auto doc = parseBody(r.body);
        const auto action = doc.root().str("action");
        const auto id = doc.root().str("id");
        std::vector<std::shared_ptr<Session>> removed;
        {
            std::lock_guard configLock(directServerMutex);
            std::lock_guard lock(mutex);
            const bool meshPair = action == "beginMesh" || action == "approveMesh";
            if (meshPair && !directCfg.meshEnabled) return replyError(res, "Enable Mesh first.", 409);
            if (meshPair || action == "begin" || action == "approve" || action == "grantMesh") {
                if (!directCfg.enabled || !directCfg.requirePassword || !directCfg.passwordSet())
                    return replyError(res, "Enable remote access and set a required password first.", 409);
                if (!sessions.empty()) return replyError(res, "Disconnect all viewers before pairing.", 409);
            }
            // Local pairing finishes over the local network, so it cannot start or finish while that route is closed.
            if ((action == "begin" || action == "approve") && !directCfg.lanOpen())
                return replyError(res, "Turn on local network access first.", 409);
            std::string error;
            if (!directCfg.trust->manage(action, id, !test, error)) return replyError(res, error, 400);
            if (action == "revoke" || action == "blockMesh") {
                for (auto it = sessions.begin(); it != sessions.end();) {
                    if (it->second.direct && it->second.deviceId == id && (action == "revoke" || isMeshIP(it->second.peer))) {
                        removed.push_back(std::move(it->second.session));
                        it = sessions.erase(it);
                    } else ++it;
                }
            }
            auto result = MutJsonDoc::object();
            result.root().set("ok", true);
            reply(res, result);
        }
        for (auto& s : removed) s->sendMessage(R"({"type":"host-disconnected"})");
        if (!removed.empty()) Sleep(40);
    });
    server.Get("/lanremote-ca.crt", [&](const Req&, Res& res) {
        std::lock_guard lock(mutex);
        auto id = directCfg.identity;
        if (!id) return replyError(res, "No certificate", 404);
        res.set_header("Content-Disposition", "attachment; filename=lanremote-ca.crt");
        res.set_header("Cache-Control", "no-store");
        res.set_content(std::string(reinterpret_cast<const char*>(id->ca), id->ca_len), "application/octet-stream");
    });
    server.Post("/api/direct", [&](const Req& r, Res& res){
        if (!local(r) || (test && !options)) return replyError(res, "Local access required.", 403);
        auto bodyDoc = parseBody(r.body);
        if (!bodyDoc) return replyError(res, "Invalid JSON body", 400);
        auto body = bodyDoc.root();
        if (!body.isObject()) return replyError(res, "Expected a JSON object", 400);
        std::vector<std::shared_ptr<Session>> revoked, notifyPermissions;
        {
            std::lock_guard dlock(directServerMutex);
            DirectConfig prev;
            {
                std::lock_guard lock(mutex);
                prev = directCfg;
            }
            DirectConfig next = prev;
            auto flag = [&](const char* key, bool& target) {
                if (body[key].isBool()) target = body.boolean(key);
            };
            flag("enabled", next.enabled);
            flag("lanEnabled", next.lanEnabled);
            flag("requirePassword", next.requirePassword);
            flag("discoverable", next.discoverable);
            flag("allowInput", next.allowInput);
            flag("allowClipboard", next.allowClipboard);
            flag("allowFiles", next.allowFiles);
            flag("meshEnabled", next.meshEnabled);
            flag("meshPassword", next.meshPassword);
            // Legacy panels sent one explicit switch for both networks.
            flag("https", next.lanHttps);
            flag("https", next.meshHttps);
            flag("lanHttps", next.lanHttps);
            flag("meshHttps", next.meshHttps);
            flag("meshAudio", next.meshAudio);
            flag("meshInput", next.meshInput);
            flag("meshClipboard", next.meshClipboard);
            flag("meshFiles", next.meshFiles);
            if (auto pv = body["port"]; !pv.isNull()) {
                const char* portMsg = "Port must be a number between 1024 and 65535.";
                if (!pv.isInt()) return replyError(res, portMsg, 400);
                int p = pv.i32();
                if (p == int(kLocalControlPort) || p == int(kDiscoveryPort))
                    return replyError(res, "That port is reserved by LanRemote. Pick a different one.", 400);
                if (!isValidDirectPort(p)) return replyError(res, portMsg, 400);
                next.port = static_cast<uint16_t>(p);
            }
            if (body["password"].isString()) {
                std::string pwErr;
                if (!setDirectPassword(next, body.str("password"), &pwErr))
                    return replyError(res, pwErr.empty() ? "Could not set the password." : pwErr, 400);
            } else if (body.boolean("clearPassword", false)) {
                clearDirectPassword(next);
            }
            if (body.boolean("signOutAll", false) || next.token.empty()) {
                std::string tokErr;
                next.token = generateDirectToken(&tokErr);
                if (next.token.empty()) return replyError(res, tokErr.empty() ? "Failed to generate session secret" : tokErr, 500);
            }
            if (!next.requirePassword || !next.passwordSet()) next.meshEnabled = false;
            const bool meshChanged = prev.meshInput != next.meshInput || prev.meshFiles != next.meshFiles ||
                                     prev.meshClipboard != next.meshClipboard;
            if (!next.meshEnabled) next.meshPassword = false;
            const bool renew = next.anyHttps() && (body.boolean("renewCertificate", false) || !next.identity);
            if (renew || next.encryptionChanged(prev) || (!prev.meshPassword && next.meshPassword) || (!prev.meshAudio && next.meshAudio) || (!prev.meshEnabled && next.meshEnabled) || (!prev.meshInput && next.meshInput) ||
                (!prev.meshClipboard && next.meshClipboard) || (!prev.meshFiles && next.meshFiles)) {
                std::lock_guard lock(mutex);
                if (!sessions.empty()) return replyError(res, "Disconnect viewers before changing encryption or expanding Mesh access.", 409);
            }
            if (renew && !issueCertificate(next, test))
                return replyError(res, "Could not issue certificate. Connect to your network and try again.", 500);
            const bool revokeDirect = renew || next.encryptionChanged(prev) || (!next.enabled && prev.enabled) || (next.token != prev.token) ||
                                      (next.requirePassword && !prev.requirePassword);
            std::string applyErr;
            if (!applyDirectConfigLocked(next, !test, &applyErr)) {
                return replyError(res, applyErr.empty() ? "Could not apply the new settings" : applyErr, 500);
            }
            std::lock_guard lock(mutex);
            const bool endMesh = revokeDirect || (prev.meshPassword && !next.meshPassword) || !next.meshEnabled || (prev.meshAudio && !next.meshAudio);
            const bool endLan = revokeDirect || !next.lanOpen();
            if (endMesh || endLan) {
                for (auto it = sessions.begin(); it != sessions.end(); ) {
                    if (it->second.direct && (isMeshIP(it->second.peer) ? endMesh : endLan)) {
                        revoked.push_back(std::move(it->second.session));
                        it = sessions.erase(it);
                    } else {
                        ++it;
                    }
                }
            }
            for (const auto& [k, active] : sessions) {
                if (!active.direct) continue;
                active.session->setInputEnabled(directCfg.inputFor(isMeshIP(active.peer)));
                if (meshChanged || prev.allowInput != next.allowInput || prev.allowFiles != next.allowFiles ||
                    prev.allowClipboard != next.allowClipboard)
                    notifyPermissions.push_back(active.session);
            }
            reply(res, directStatusDoc(directCfg, directError));
        }
        for (const auto& s : notifyPermissions) s->sendMessage(R"({"type":"permissions-changed"})");
        for (const auto& s : revoked) s->sendMessage(R"({"type":"host-disconnected"})");
        if (!revoked.empty()) Sleep(40);
        // Dropping `revoked` outside both locks closes the WebRTC sessions cleanly.
    });
    server.Post("/api/kick", [&](const Req& r, Res& res){
        if (!local(r)) return replyError(res, "Local access required.", 403);
        auto bodyDoc = parseBody(r.body);
        auto body = bodyDoc.root();
        if (!body.isObject()) return replyError(res, "Expected a JSON object", 400);
        const std::string id = body.str("id");
        const bool all = body.boolean("all", false);
        std::vector<std::shared_ptr<Session>> kicked;
        {
            std::lock_guard lock(mutex);
            for (auto it = sessions.begin(); it != sessions.end(); ) {
                if (all || it->first == id) {
                    kicked.push_back(std::move(it->second.session));
                    it = sessions.erase(it);
                } else {
                    ++it;
                }
            }
        }
        for (const auto& s : kicked) s->sendMessage(R"({"type":"host-disconnected"})");
        if (!kicked.empty()) Sleep(40);
        auto outDoc = MutJsonDoc::object();
        outDoc.root().set("ok", true).set("disconnected", static_cast<uint64_t>(kicked.size()));
        reply(res, outDoc);
    });
    if (port == 0) port = server.bind_to_any_port("127.0.0.1");
    else if (!server.bind_to_port("127.0.0.1", port)) port = -1;
    if (port <= 0) {
        if (errOut) *errOut = "LanRemote port is already in use";
        return false;
    }
    localHost = "127.0.0.1:" + std::to_string(port);
    if (!test && directCfg.reachable()) {
        std::lock_guard dlock(directServerMutex);
        if (!applyDirectConfigLocked(directCfg, false)) {
            directBindPending.store(true, std::memory_order_release);
        }
    }
    rtc.startHevcProbe();
    // Answers LAN discovery probes ("LANREMOTE_DISCOVER") so the mobile app can find this PC.
    std::jthread discovery([&](std::stop_token stop) {
        if (test) return;
        SOCKET sock = INVALID_SOCKET;
        unsigned backoff = 0;
        while (!stop.stop_requested() && !quitting) {
            // Keep the port closed while this PC may not be found on the local network.
            if (!answerDiscovery) {
                if (sock != INVALID_SOCKET) ::closesocket(sock);
                sock = INVALID_SOCKET;
                Sleep(200);
                continue;
            }
            if (sock == INVALID_SOCKET) {
                if (backoff > 0) { --backoff; Sleep(200); continue; }
                sock = ::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
                if (sock != INVALID_SOCKET) {
                    sockaddr_in addr{};
                    addr.sin_family = AF_INET;
                    addr.sin_port = htons(kDiscoveryPort);
                    addr.sin_addr.s_addr = htonl(INADDR_ANY);
                    if (::bind(sock, reinterpret_cast<const sockaddr*>(&addr), sizeof(addr)) != 0) {
                        ::closesocket(sock);
                        sock = INVALID_SOCKET;
                    }
                }
                if (sock == INVALID_SOCKET) { backoff = 25; continue; }
            }
            fd_set readable;
            FD_ZERO(&readable);
            FD_SET(sock, &readable);
            timeval tv{0, 250000};
            if (::select(0, &readable, nullptr, nullptr, &tv) <= 0) continue;
            char buf[256];
            sockaddr_in from{};
            int fromLen = sizeof(from);
            int got = ::recvfrom(sock, buf, sizeof(buf), 0, reinterpret_cast<sockaddr*>(&from), &fromLen);
            if (got <= 0) continue;
            if (!std::string_view(buf, static_cast<size_t>(got)).starts_with("LANREMOTE_DISCOVER")) continue;
            char ipBuf[INET_ADDRSTRLEN]{};
            inet_ntop(AF_INET, &from.sin_addr, ipBuf, sizeof(ipBuf));
            DirectConfig cfgCopy;
            {
                std::lock_guard lock(mutex);
                cfgCopy = directCfg;
            }
            if (!cfgCopy.lanOpen() || !cfgCopy.discoverable || isMeshIP(ipBuf)) continue;
            if (cfgCopy.lanOnly && !isPrivatePeerAddress(ipBuf)) continue;
            auto doc = MutJsonDoc::object();
            doc.root().set("service", "lanremote")
                      .set("name", deviceName())
                      .set("port", cfgCopy.port)
                      .set("version", appinfo::currentVersion())
                      .set("platform", "windows")
                      .set("deviceType", deviceType())
                      .set("https", cfgCopy.lanHttps)
                      .set("passwordRequired", cfgCopy.requirePassword);
            const std::string payload = doc.dump();
            ::sendto(sock, payload.data(), static_cast<int>(payload.size()), 0,
                     reinterpret_cast<const sockaddr*>(&from), fromLen);
        }
        if (sock != INVALID_SOCKET) ::closesocket(sock);
    });
    std::jthread maintenance([&](std::stop_token stop){
        unsigned ticks = 0;
        bool powerActive = false;
        while (!stop.stop_requested() && !quitting) {
            Sleep(200);
            bool hasSessions = false;
            if (++ticks % 5 == 0) {
                std::vector<std::shared_ptr<Session>> expired;
                {
                    std::lock_guard lock(mutex);
                    for (const auto& [k, active] : sessions) {
                        auto d = active.session->diagnostics();
                        if (!d.error.empty()) {
                            lastSessionError = d.error;
                            lastSessionErrorAtMs = GetTickCount64();
                        } else if (d.connectedAtMs > lastSessionErrorAtMs) {
                            lastSessionError.clear();
                        }
                    }
                    std::vector<DirectInterface> adapters;
                    if (std::any_of(sessions.begin(), sessions.end(), [](const auto& item) { return isMeshIP(item.second.peer); }))
                        adapters = listDirectInterfaces();
                    for (auto it = sessions.begin(); it != sessions.end(); ) {
                        const auto& active = it->second;
                        const bool lostMesh = isMeshIP(active.peer) &&
                            (!directCfg.trust->findLogin(active.owner) || std::none_of(adapters.begin(), adapters.end(), [&](const auto& a) {
                                return a.address == active.hostIP && a.label.starts_with("Cloudflare Mesh");
                            }));
                        if (lostMesh || active.session->expired()) {
                            expired.push_back(std::move(it->second.session));
                            it = sessions.erase(it);
                        } else {
                            ++it;
                        }
                    }
                    hasSessions = !sessions.empty();
                    if (restorePending && sessions.empty()) {
                        auto now=Clock::now();
                        if (!idleSince) idleSince=now;
                        if (now-*idleSince >= std::chrono::seconds(3)) {
                            restorePending=!restoreModes();
                            idleSince=now;
                        }
                    }
                }
                // Dropping `expired` outside `mutex` tears down expired WebRTC sessions cleanly.
            } else {
                std::lock_guard lock(mutex);
                hasSessions = !sessions.empty();
            }
            if (hasSessions != powerActive) {
                powerActive = hasSessions;
                if (powerActive) {
                    transfer.syncSequence();
                }
                SetThreadExecutionState(powerActive
                    ? (ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED)
                    : ES_CONTINUOUS);
            }
            if (!test && directBindPending.load(std::memory_order_acquire) && ticks % 10 == 0) {
                std::lock_guard dlock(directServerMutex);
                DirectConfig retryCfg;
                {
                    std::lock_guard lock(mutex);
                    retryCfg = directCfg;
                }
                if (!retryCfg.reachable()) {
                    directBindPending.store(false, std::memory_order_release);
                } else if (!directServer || boundDirectPort != retryCfg.port) {
                    applyDirectConfigLocked(retryCfg, false);
                } else {
                    directBindPending.store(false, std::memory_order_release);
                }
            }
            if (!test && ticks == 75 && !rtc.hevcSupported()) {
                HRESULT hrCom = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
                rtc.ensureHevcSupported();
                if (SUCCEEDED(hrCom)) CoUninitialize();
            }
            if (hasSessions && ticks % 2 == 0) {
                if (auto event = transfer.pollClipboard()) {
                    std::vector<std::shared_ptr<Session>> targets;
                    {
                        std::lock_guard lock(mutex);
                        targets.reserve(sessions.size());
                        for (const auto& [k, active] : sessions) {
                            if (active.direct && !directCfg.clipboardFor(isMeshIP(active.peer))) continue;
                            targets.push_back(active.session);
                        }
                    }
                    for (const auto& s : targets) s->sendMessage(*event);
                }
            }
            if (ticks % 100 == 0) {
                const auto now = Clock::now();
                std::lock_guard lock(mutex);
                for (auto it = authFailures.begin(); it != authFailures.end();) {
                    std::erase_if(it->second, [&](const auto& t) { return now - t >= std::chrono::seconds(60); });
                    if (it->second.empty()) it = authFailures.erase(it);
                    else ++it;
                }
            }
        }
        if (powerActive) SetThreadExecutionState(ES_CONTINUOUS);
        server.stop();
    });
    if (options && options->listening) options->listening(port);
    server.listen_after_bind();
    stopDirectServer();
    maintenance.request_stop();
    maintenance.join();
    discovery.request_stop();
    discovery.join();
    sessions.clear();
    if (physicalModes) restoreModes();
    return true;
}
}
