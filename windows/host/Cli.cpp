#include "Cli.h"
#include "Service.h"
#include "DirectNetwork.h"
#include "AppInfo.h"
#include "HostPrefs.h"
#include "WakeOnLAN.h"
#include "WinFs.h"
#include <windows.h>
#include <shellapi.h>
#include <winhttp.h>
#include "Json.h"
#include <algorithm>
#include <charconv>
#include <cmath>
#include <cstdio>
#include <optional>
#include <thread>

namespace tv {
namespace {

struct Internet {
    HINTERNET h = nullptr;
    ~Internet() { if (h) WinHttpCloseHandle(h); }
    operator HINTERNET() const { return h; }
};

std::string utf8(const std::wstring& w) {
    if (w.empty()) return {};
    int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), int(w.size()), nullptr, 0, nullptr, nullptr);
    std::string out(n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), int(w.size()), out.data(), n, nullptr, nullptr);
    return out;
}

void attachParentConsoleIfNeeded() {
    HANDLE out = GetStdHandle(STD_OUTPUT_HANDLE);
    HANDLE err = GetStdHandle(STD_ERROR_HANDLE);
    auto isRedirected = [](HANDLE h) {
        if (!h || h == INVALID_HANDLE_VALUE) return false;
        DWORD t = GetFileType(h);
        return t == FILE_TYPE_PIPE || t == FILE_TYPE_DISK;
    };
    const bool outRedir = isRedirected(out);
    const bool errRedir = isRedirected(err);
    if (outRedir && errRedir) return;
    if (AttachConsole(ATTACH_PARENT_PROCESS)) {
        FILE* f = nullptr;
        if (!outRedir) freopen_s(&f, "CONOUT$", "w", stdout);
        if (!errRedir) freopen_s(&f, "CONOUT$", "w", stderr);
    }
}

int fail(const std::string& msg) {
    std::fprintf(stderr, "Error: %s\n", msg.c_str());
    std::fflush(stderr);
    return 1;
}

struct HttpResult {
    DWORD status = 0;
    DWORD winHttpError = 0;
    std::string body;
};

bool isHostNotRunningError(DWORD err) {
    return err == ERROR_WINHTTP_CANNOT_CONNECT;
}

HttpResult localApi(const wchar_t* method, const wchar_t* path, const std::string& body = {}, int receiveTimeoutMs = 3000) {
    HttpResult res;
    Internet http{WinHttpOpen(L"LanRemote", WINHTTP_ACCESS_TYPE_NO_PROXY, nullptr, nullptr, 0)};
    if (!http) { res.winHttpError = GetLastError(); return res; }
    WinHttpSetTimeouts(http, 1500, 1500, 2000, receiveTimeoutMs);
    Internet conn{WinHttpConnect(http, L"127.0.0.1", kLocalControlPort, 0)};
    if (!conn) { res.winHttpError = GetLastError(); return res; }
    Internet req{WinHttpOpenRequest(conn, method, path, nullptr, WINHTTP_NO_REFERER,
                                    WINHTTP_DEFAULT_ACCEPT_TYPES, 0)};
    if (!req) { res.winHttpError = GetLastError(); return res; }
    DWORD redirects = WINHTTP_OPTION_REDIRECT_POLICY_NEVER;
    WinHttpSetOption(req, WINHTTP_OPTION_REDIRECT_POLICY, &redirects, sizeof(redirects));
    std::wstring headers = L"Origin: http://127.0.0.1:" + std::to_wstring(kLocalControlPort) + L"\r\n";
    if (!body.empty()) headers += L"Content-Type: application/json\r\n";
    if (!WinHttpSendRequest(req, headers.c_str(), DWORD(-1),
                            body.empty() ? nullptr : const_cast<char*>(body.data()),
                            DWORD(body.size()), DWORD(body.size()), 0) ||
        !WinHttpReceiveResponse(req, nullptr)) {
        res.winHttpError = GetLastError();
        return res;
    }
    DWORD sz = sizeof(res.status);
    WinHttpQueryHeaders(req, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER, nullptr, &res.status, &sz, nullptr);
    char buf[4096];
    DWORD n = 0;
    while (WinHttpReadData(req, buf, sizeof(buf), &n) && n) {
        res.body.append(buf, n);
        if (res.body.size() > 1024 * 1024) break;
    }
    return res;
}

std::optional<JsonDoc> fetchStatus() {
    auto res = localApi(L"GET", L"/api/status");
    if (res.status != 200) return std::nullopt;
    auto parsed = JsonDoc::parse(res.body);
    if (!parsed.isObject()) return std::nullopt;
    return parsed;
}

bool launchAppDetached(const wchar_t* arg) {
    auto dir = executableDirectory();
    auto exe = fs::join(dir, L"LanRemote.exe");
    if (!fs::exists(exe)) return false;
    std::wstring cmd = L"\"" + exe + L"\"";
    if (arg && *arg) {
        cmd += L" ";
        cmd += arg;
    }
    STARTUPINFOW si{sizeof(si)};
    PROCESS_INFORMATION pi{};
    DWORD flags = DETACHED_PROCESS | CREATE_NO_WINDOW | CREATE_NEW_PROCESS_GROUP;
    if (!CreateProcessW(exe.c_str(), cmd.data(), nullptr, nullptr, FALSE,
                        flags | CREATE_BREAKAWAY_FROM_JOB, nullptr, dir.c_str(), &si, &pi) &&
        !CreateProcessW(exe.c_str(), cmd.data(), nullptr, nullptr, FALSE,
                        flags, nullptr, dir.c_str(), &si, &pi)) {
        return false;
    }
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return true;
}

bool launchTrayDetached() {
    return launchAppDetached(L"--tray");
}

void ensureTrayRunning() {
    if (FindWindowW(L"LanRemoteHost", nullptr)) return;
    if (HANDLE m = OpenMutexW(SYNCHRONIZE, FALSE, L"Local\\LanRemote.Tray")) {
        CloseHandle(m);
        return;
    }
    launchTrayDetached();
}

bool startWindowsServiceIfStopped(std::string& errOut) {
    SC_HANDLE scm = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
    if (!scm) return false;
    SC_HANDLE svc = OpenServiceW(scm, L"LanRemote", SERVICE_QUERY_STATUS | SERVICE_START);
    bool canStart = (svc != nullptr);
    if (!svc) svc = OpenServiceW(scm, L"LanRemote", SERVICE_QUERY_STATUS);
    if (!svc) {
        CloseServiceHandle(scm);
        return false;
    }
    SERVICE_STATUS_PROCESS ssp{};
    DWORD needed = 0;
    bool queried = QueryServiceStatusEx(svc, SC_STATUS_PROCESS_INFO, reinterpret_cast<LPBYTE>(&ssp),
                                        sizeof(ssp), &needed) != FALSE;
    if (!queried || ssp.dwCurrentState == SERVICE_RUNNING || ssp.dwCurrentState == SERVICE_START_PENDING) {
        CloseServiceHandle(svc);
        CloseServiceHandle(scm);
        return false;
    }

    bool started = false;
    if (canStart) {
        started = StartServiceW(svc, 0, nullptr) != FALSE || GetLastError() == ERROR_SERVICE_ALREADY_RUNNING;
    }
    if (!started) {
        SHELLEXECUTEINFOW sei{sizeof(sei)};
        sei.fMask = SEE_MASK_NOCLOSEPROCESS;
        sei.lpVerb = L"runas";
        sei.lpFile = L"sc.exe";
        sei.lpParameters = L"start LanRemote";
        sei.nShow = SW_HIDE;
        if (ShellExecuteExW(&sei)) {
            if (sei.hProcess) {
                WaitForSingleObject(sei.hProcess, 15000);
                CloseHandle(sei.hProcess);
            }
            started = true;
        } else {
            DWORD e = GetLastError();
            errOut = (e == ERROR_CANCELLED)
                ? "Administrator approval was cancelled while starting the LanRemote service."
                : "Could not start the LanRemote service (administrator privileges required).";
        }
    }
    if (started) {
        for (int i = 0; i < 40; ++i) {
            if (QueryServiceStatusEx(svc, SC_STATUS_PROCESS_INFO, reinterpret_cast<LPBYTE>(&ssp),
                                     sizeof(ssp), &needed) &&
                ssp.dwCurrentState == SERVICE_RUNNING) {
                break;
            }
            Sleep(250);
        }
    }
    CloseServiceHandle(svc);
    CloseServiceHandle(scm);
    return started;
}

int runStatus();

int runStart() {
    if (auto status = fetchStatus(); status && !status->root().str("url").empty()) {
        ensureTrayRunning();
        return runStatus();
    }

    auto exe = fs::join(executableDirectory(), L"LanRemote.exe");
    if (!fs::exists(exe)) {
        return fail("Could not locate LanRemote.exe");
    }
    if (serviceInstalled()) {
        std::string svcErr;
        startWindowsServiceIfStopped(svcErr);
        if (!svcErr.empty()) return fail(svcErr);
    }
    if (!launchTrayDetached()) {
        return fail("Could not launch LanRemote.exe");
    }

    std::optional<JsonDoc> lastStatus;
    for (int i = 0; i < 60; ++i) {
        if (auto status = fetchStatus()) {
            const bool done = !status->root().str("url").empty() || !status->root().str("networkError").empty();
            lastStatus = std::move(status);
            if (done) return runStatus();
        }
        Sleep(250);
    }
    if (lastStatus) return runStatus();
    return fail("Timed out waiting for LanRemote to start.");
}

bool stopWindowsServiceIfRunning(bool& attempted, std::string& errOut) {
    SC_HANDLE scm = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
    if (!scm) return false;
    SC_HANDLE svc = OpenServiceW(scm, L"LanRemote", SERVICE_QUERY_STATUS | SERVICE_STOP);
    bool canStop = (svc != nullptr);
    if (!svc) svc = OpenServiceW(scm, L"LanRemote", SERVICE_QUERY_STATUS);
    if (!svc) {
        CloseServiceHandle(scm);
        return false;
    }
    SERVICE_STATUS_PROCESS ssp{};
    DWORD needed = 0;
    bool running = QueryServiceStatusEx(svc, SC_STATUS_PROCESS_INFO, reinterpret_cast<LPBYTE>(&ssp),
                                        sizeof(ssp), &needed) &&
                   ssp.dwCurrentState != SERVICE_STOPPED;
    if (!running) {
        CloseServiceHandle(svc);
        CloseServiceHandle(scm);
        return false;
    }
    attempted = true;
    bool stopRequested = false;
    if (canStop) {
        SERVICE_STATUS st{};
        stopRequested = ControlService(svc, SERVICE_CONTROL_STOP, &st) != FALSE;
    }
    if (!stopRequested) {
        wchar_t sysDir[MAX_PATH]{};
        GetSystemDirectoryW(sysDir, ARRAYSIZE(sysDir));
        auto scExe = fs::join(sysDir, L"sc.exe");
        SHELLEXECUTEINFOW sei{sizeof(sei)};
        sei.fMask = SEE_MASK_NOCLOSEPROCESS;
        sei.lpVerb = L"runas";
        sei.lpFile = scExe.c_str();
        sei.lpParameters = L"stop LanRemote";
        sei.nShow = SW_HIDE;
        if (ShellExecuteExW(&sei)) {
            if (sei.hProcess) {
                WaitForSingleObject(sei.hProcess, 8000);
                CloseHandle(sei.hProcess);
            }
            stopRequested = true;
        } else {
            errOut = "LanRemote is running as a Windows service. Run from an elevated terminal or approve UAC to stop it.";
        }
    }
    bool stopped = false;
    if (stopRequested) {
        for (int i = 0; i < 40; ++i) {
            if (QueryServiceStatusEx(svc, SC_STATUS_PROCESS_INFO, reinterpret_cast<LPBYTE>(&ssp),
                                     sizeof(ssp), &needed) &&
                ssp.dwCurrentState == SERVICE_STOPPED) {
                stopped = true;
                break;
            }
            Sleep(200);
        }
        if (!stopped && errOut.empty())
            errOut = "Timed out waiting for LanRemote Windows service to stop.";
    }
    CloseServiceHandle(svc);
    CloseServiceHandle(scm);
    return stopped;
}

int runStop() {
    int stopped = 0;
    bool serviceAttempted = false;
    std::string serviceErr;
    if (stopWindowsServiceIfRunning(serviceAttempted, serviceErr)) {
        stopped = 1;
    } else if (serviceAttempted && !serviceErr.empty()) {
        return fail(serviceErr);
    }
    if (HWND wnd = FindWindowW(L"LanRemoteHost", nullptr)) {
        DWORD pid = 0;
        GetWindowThreadProcessId(wnd, &pid);
        HANDLE proc = pid ? OpenProcess(SYNCHRONIZE, FALSE, pid) : nullptr;
        PostMessageW(wnd, WM_CLOSE, 0, 0);
        if (proc) {
            WaitForSingleObject(proc, 4000);
            CloseHandle(proc);
        } else {
            for (int i = 0; i < 40 && IsWindow(wnd); ++i) Sleep(100);
        }
        stopped = 1;
    }
    std::fputs(stopped > 0 ? "Stopped LanRemote.\n" : "LanRemote is not running.\n", stdout);
    std::fflush(stdout);
    return 0;
}

std::optional<int> parseIntStrict(std::string_view s) {
    if (s.empty()) return std::nullopt;
    int v = 0;
    auto [end, ec] = std::from_chars(s.data(), s.data() + s.size(), v);
    if (ec != std::errc{} || end != s.data() + s.size()) return std::nullopt;
    return v;
}

std::optional<int> intFlag(const std::string& name, const std::vector<std::string>& args) {
    for (size_t i = 0; i + 1 < args.size(); ++i) {
        if (args[i] == name) {
            return parseIntStrict(args[i + 1]);
        }
    }
    return std::nullopt;
}

std::string errorFrom(const HttpResult& res, const char* fallback) {
    if (isHostNotRunningError(res.winHttpError) || (res.status == 0 && res.winHttpError != 0))
        return "LanRemote is not running. Run `lanremote start` first.";
    auto parsed = JsonDoc::parse(res.body);
    if (parsed.isObject()) {
        auto e = parsed.root().str("error");
        if (!e.empty()) return e;
    }
    return fallback;
}

void printLanSummary(JsonVal direct) {
    const bool enabled = direct.boolean("enabled", false);
    std::fprintf(stdout, "Remote access: %s\n", enabled ? "on" : "off");
    std::fprintf(stdout, "Local network access: %s\n", direct.boolean("lanEnabled", true) ? "on" : "off");
    std::fprintf(stdout, "Port:          %d\n", direct.i32("port", int(DirectConfig::kDefaultPort)));
    const bool requirePw = direct.boolean("requirePassword", true);
    const bool pwSet = direct.boolean("passwordSet", false);
    std::fprintf(stdout, "Password:      %s\n",
                 !requirePw ? "not required (anyone on your network can connect)"
                            : (pwSet ? "required" : "NOT SET - run `lanremote password <new-password>`"));
    std::fprintf(stdout, "LAN only:      %s\n", direct.boolean("lanOnly", true) ? "yes" : "no");
    std::fprintf(stdout, "Discoverable:  %s\n", direct.boolean("discoverable", true) ? "yes" : "no");
    std::fprintf(stdout, "Permissions:   control %s, clipboard %s, files %s\n",
                 direct.boolean("allowInput", true) ? "on" : "off",
                 direct.boolean("allowClipboard", true) ? "on" : "off",
                 direct.boolean("allowFiles", true) ? "on" : "off");
    auto err = direct.str("error");
    if (!err.empty()) std::fprintf(stdout, "Problem:       %s\n", err.c_str());
    if (enabled) {
        bool any = false;
        direct["addresses"].forEachArray([&](JsonVal row) {
            if (!any) std::fputs("Open on another device:\n", stdout);
            any = true;
            std::fprintf(stdout, "  %s   (%s)\n", row.str("url").c_str(), row.str("label").c_str());
        });
        if (!any) std::fputs("Open on another device: no active network connection found\n", stdout);
    }
}

void printHelp() {
    std::fputs(
        "LanRemote - remote desktop for your local network\n"
        "\n"
        "Usage:\n"
        "  lanremote                          Open the LanRemote window\n"
        "  lanremote start                    Launch LanRemote in the background and wait until ready\n"
        "  lanremote stop                     Stop LanRemote\n"
        "  lanremote status                   Show addresses, security settings and connected devices\n"
        "  lanremote url                      Print the address to open on another device\n"
        "  lanremote lan on|off               Turn remote access on or off\n"
        "  lanremote lan local on|off         Allow devices on this network to connect\n"
        "  lanremote lan port <N>             Change the port (1024-65535)\n"
        "  lanremote lan view-only on|off     Allow watching only (no mouse / keyboard)\n"
        "  lanremote password <new-password>  Set the connection password\n"
        "  lanremote password --off           Stop asking for a password (not recommended)\n"
        "  lanremote password --on            Ask for the password again\n"
        "  lanremote signout                  Sign out and disconnect every device\n"
        "  lanremote autostart on|off         Start LanRemote when you sign in to Windows\n"
        "  lanremote display add [--width W] [--height H] [--hidpi]\n"
        "                                      Create or resize the virtual display\n"
        "  lanremote display remove           Remove the virtual display\n"
        "  lanremote wake <mac>               Send a Wake-on-LAN packet on this network\n"
        "  lanremote --help                   Show this help message\n",
        stdout);
    std::fflush(stdout);
}

int runUrl() {
    auto status = fetchStatus();
    if (!status) return fail("LanRemote is not running. Run `lanremote start` first.");
    auto direct = status->root()["direct"];
    if (!direct.boolean("enabled", false)) return fail("Remote access is turned off. Run `lanremote lan on`.");
    if (!direct.boolean("lanEnabled", true) && !direct.boolean("meshEnabled", false))
        return fail("Local network and Mesh access are both off. Run `lanremote lan local on`.");
    std::string first;
    direct["addresses"].forEachArray([&](JsonVal row) { if (first.empty()) first = row.str("url"); });
    if (first.empty()) return fail("No active network connection found on this PC.");
    std::fprintf(stdout, "%s\n", first.c_str());
    std::fflush(stdout);
    return 0;
}

int runStatus() {
    auto status = fetchStatus();
    if (!status) {
        std::fputs("Status:        not running\n\nRun `lanremote start` to launch LanRemote.\n", stderr);
        std::fflush(stderr);
        return 1;
    }
    auto root = status->root();
    std::fprintf(stdout, "Status:        running (LanRemote %s)\n", appinfo::currentVersion().c_str());
    std::fprintf(stdout, "Computer:      %s\n", root.str("name").c_str());
    std::fprintf(stdout, "Autostart:     %s\n", root.boolean("launchAtLogin", false) ? "on" : "off");
    std::fprintf(stdout, "Lock screen:   %s\n", root.boolean("remoteUnlock", false) ? "remote unlock service installed" : "not available (enable Remote unlock in the app)");
    printLanSummary(root["direct"]);
    int count = 0;
    root["sessions"].forEachArray([&](JsonVal s) {
        if (count++ == 0) std::fputs("Connected devices:\n", stdout);
        std::fprintf(stdout, "  %s   %dx%d @ %d fps   %s\n", s.str("owner").c_str(), s.i32("width", 0),
                     s.i32("height", 0), s.i32("fps", 0), s.str("connectionState").c_str());
    });
    if (count == 0) std::fputs("Connected devices: none\n", stdout);
    int displays = 0;
    root["displays"].forEachArray([&](JsonVal d) {
        if (displays++ == 0) std::fputs("Displays:\n", stdout);
        std::fprintf(stdout, "  %s   %dx%d%s%s\n", d.str("name").c_str(), d.i32("pixelWidth", 0), d.i32("pixelHeight", 0),
                     d.boolean("primary", false) ? "   primary" : "", d.boolean("isVirtual", false) ? "   virtual" : "");
    });
    std::fflush(stdout);
    return 0;
}

int postDirect(const std::string& body, const char* okMessage) {
    auto res = localApi(L"POST", L"/api/direct", body, 8000);
    if (res.status != 200) return fail(errorFrom(res, "Could not change the setting."));
    if (okMessage) std::fprintf(stdout, "%s\n", okMessage);
    auto parsed = JsonDoc::parse(res.body);
    if (parsed.isObject()) printLanSummary(parsed.root());
    std::fflush(stdout);
    return 0;
}

std::optional<bool> onOff(const std::vector<std::string>& args, size_t index) {
    if (args.size() <= index) return std::nullopt;
    if (args[index] == "on") return true;
    if (args[index] == "off") return false;
    return std::nullopt;
}

int runLan(const std::vector<std::string>& args) {
    if (args.size() < 3) { printHelp(); return 2; }
    const auto& sub = args[2];
    auto doc = MutJsonDoc::object();
    if (sub == "on" || sub == "off") {
        doc.root().set("enabled", sub == "on");
        if (auto p = intFlag("--port", args)) doc.root().set("port", *p);
        return postDirect(doc.dump(), sub == "on" ? "Remote access is on." : "Remote access is off.");
    }
    if (sub == "port") {
        auto p = args.size() > 3 ? parseIntStrict(args[3]) : std::nullopt;
        if (!p) return fail("Usage: lanremote lan port <number between 1024 and 65535>");
        doc.root().set("port", *p);
        return postDirect(doc.dump(), "Port changed.");
    }
    if (sub == "local") {
        auto v = onOff(args, 3);
        if (!v) return fail("Usage: lanremote lan local on|off");
        doc.root().set("lanEnabled", *v);
        return postDirect(doc.dump(), *v ? "Local network access is on." : "Local network access is off.");
    }
    if (sub == "view-only") {
        auto v = onOff(args, 3);
        if (!v) return fail("Usage: lanremote lan view-only on|off");
        doc.root().set("allowInput", !*v);
        return postDirect(doc.dump(), *v ? "View-only mode is on." : "Remote control is allowed.");
    }
    printHelp();
    return 2;
}

int runPassword(const std::vector<std::string>& args) {
    if (args.size() < 3) return fail("Usage: lanremote password <new-password> | --off | --on");
    auto doc = MutJsonDoc::object();
    if (args[2] == "--off") {
        doc.root().set("requirePassword", false);
        return postDirect(doc.dump(), "Password is no longer required. Anyone on your network can connect.");
    }
    if (args[2] == "--on") {
        doc.root().set("requirePassword", true);
        return postDirect(doc.dump(), "Password is required.");
    }
    doc.root().set("password", args[2]).set("requirePassword", true);
    return postDirect(doc.dump(), "Password updated. Every device has been signed out.");
}

int runSignOut() {
    return postDirect(R"({"signOutAll":true})", "Every device has been signed out.");
}

int runAutostart(const std::vector<std::string>& args) {
    auto v = onOff(args, 2);
    if (!v) return fail("Usage: lanremote autostart on|off");
    auto doc = MutJsonDoc::object();
    doc.root().set("launchAtLogin", *v);
    auto res = localApi(L"POST", L"/api/settings", doc.dump());
    if (res.status != 200) return fail(errorFrom(res, "Could not change the startup setting."));
    std::fprintf(stdout, "LanRemote will %s when you sign in to Windows.\n", *v ? "start" : "not start");
    std::fflush(stdout);
    return 0;
}

int runWake(const std::vector<std::string>& args) {
    if (args.size() < 3) return fail("Usage: lanremote wake <MAC address>");
    auto mac = wol::normalizeMac(args[2]);
    if (!mac) return fail("Invalid MAC address. Expected XX:XX:XX:XX:XX:XX.");
    std::string err;
    if (!wol::sendMagicPacket(*mac, {}, &err)) return fail(err.empty() ? "Could not send Wake-on-LAN packet." : err);
    std::fprintf(stdout, "Wake-on-LAN packet sent to %s.\n", mac->c_str());
    std::fflush(stdout);
    return 0;
}

int runDisplay(const std::vector<std::string>& args) {
    if (args.size() < 3) {
        return fail("Usage: lanremote display <add|remove> [--width W] [--height H] [--hidpi]");
    }
    const auto& action = args[2];
    if (action == "remove") {
        auto res = localApi(L"DELETE", L"/api/displays/virtual", {}, 15000);
        if (res.status == 0) {
            return fail("LanRemote is not running. Run `lanremote start` first.");
        }
        auto parsed = JsonDoc::parse(res.body);
        if (res.status != 200) {
            std::string err = parsed.isObject() ? parsed.root().str("error") : "";
            return fail(err.empty() ? "Could not remove virtual display." : err);
        }
        std::fputs("Display:  removed\n", stdout);
        std::fflush(stdout);
        return 0;
    }
    if (action != "add") {
        return fail("Unknown display action `" + action + "`. Expected `add` or `remove`.");
    }

    int width = 1920, height = 1080;
    bool hiDPI = false;
    for (size_t i = 3; i < args.size(); ++i) {
        if (args[i] == "--hidpi") { hiDPI = true; continue; }
        if ((args[i] == "--width" || args[i] == "--height") && i + 1 < args.size()) {
            const bool isW = (args[i] == "--width");
            int val = parseIntStrict(args[++i]).value_or(0);
            if (val < 640 || val > 32768) {
                return fail("Invalid display dimension. Expected an integer between 640 and 32768.");
            }
            if (isW) width = val; else height = val;
        } else {
            return fail("Unknown option `" + args[i] + "`.");
        }
    }

    auto payloadDoc = MutJsonDoc::object();
    payloadDoc.root().set("width", width).set("height", height).set("hiDPI", hiDPI);
    auto res = localApi(L"POST", L"/api/displays", payloadDoc.dump(), 15000);
    if (res.status == 0) {
        return fail("LanRemote is not running. Run `lanremote start` first.");
    }
    auto parsed = JsonDoc::parse(res.body);
    if (res.status != 200 || !parsed.isObject()) {
        std::string err = parsed.isObject() ? parsed.root().str("error") : "";
        return fail(err.empty() ? "Could not create virtual display." : err);
    }
    std::fprintf(stdout, "Display:  %dx%d (%dx%d px)\n",
                 parsed.root().i32("width", width), parsed.root().i32("height", height),
                 parsed.root().i32("pixelWidth", width), parsed.root().i32("pixelHeight", height));
    std::fflush(stdout);
    return 0;
}
} // namespace

std::vector<std::string> commandLineArgs() {
    int argc = 0;
    LPWSTR* argv = CommandLineToArgvW(GetCommandLineW(), &argc);
    std::vector<std::string> out;
    if (argv) {
        out.reserve(argc);
        for (int i = 0; i < argc; ++i) out.push_back(utf8(argv[i]));
        LocalFree(argv);
    }
    return out;
}

bool isCliCommand(const std::vector<std::string>& args) {
    if (args.size() < 2) return false;
    const auto& cmd = args[1];
    return cmd == "start" || cmd == "stop" || cmd == "url" || cmd == "status" ||
           cmd == "lan" || cmd == "direct" || cmd == "password" || cmd == "signout" ||
           cmd == "autostart" || cmd == "display" || cmd == "wake" ||
           cmd == "help" || cmd == "--help" || cmd == "-h";
}

int runCli(const std::vector<std::string>& args, bool attachConsole) {
    if (attachConsole) attachParentConsoleIfNeeded();
    SetConsoleOutputCP(CP_UTF8);
    if (args.size() < 2) {
        printHelp();
        return 0;
    }
    const auto& cmd = args[1];
    if (cmd == "help" || cmd == "--help" || cmd == "-h") {
        printHelp();
        return 0;
    }
    if (cmd == "start") return runStart();
    if (cmd == "stop") return runStop();
    if (cmd == "url") return runUrl();
    if (cmd == "status") return runStatus();
    if (cmd == "lan" || cmd == "direct") return runLan(args);
    if (cmd == "password") return runPassword(args);
    if (cmd == "signout") return runSignOut();
    if (cmd == "autostart") return runAutostart(args);
    if (cmd == "display") return runDisplay(args);
    if (cmd == "wake") return runWake(args);
    printHelp();
    return 2;
}
} // namespace tv
