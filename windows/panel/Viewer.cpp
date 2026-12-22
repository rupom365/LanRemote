// A window that shows and controls another device. A phone's window is the phone itself: no title bar, a transparent
// background and the shape of its screen. A computer gets an ordinary window. The device serves the page, and
// Microsoft Edge WebView2, which is part of Windows, shows it.
#include <windows.h>
#include <windowsx.h>
#include <dwmapi.h>
#include <shellapi.h>
#include <shlobj.h>
#include <shlwapi.h>
#include <wrl.h>
#include "Devices.h"
#include "I18n.h"
#include "WinFs.h"
#include "WebView2.h"
#include "WebView2EnvironmentOptions.h"
#include <algorithm>
#include <cmath>
#include <string>
#include <utility>

namespace tv {
namespace {
using namespace Microsoft::WRL;

// The page's margins around the picture in the desktop app, in its own pixels (assets/phone/app.css, data-app).
constexpr double kSide = 8 + 9, kAbove = 42 + 9, kBelow = 8 + 9;
constexpr double kGrip = 6;           // transparent border that resizes the window
constexpr double kSmallest = 220;     // short side of the picture
constexpr UINT kDrag = WM_APP + 1, kReshape = WM_APP + 2;
constexpr UINT kKeepOnTop = 0x0010; // in the window's own menu
constexpr UINT_PTR kPageTimer = 1, kLoadTimer = 2;

// Event handlers for WebView2. They hold no state and live as long as the program. The usual WRL::Callback would add
// several kilobytes to the installer.
template <class I, class F, class A, class B> struct Handler final : I {
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID id, void** out) override {
        const bool known = id == __uuidof(I) || id == __uuidof(IUnknown);
        *out = known ? this : nullptr;
        return known ? S_OK : E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return 2; }
    ULONG STDMETHODCALLTYPE Release() override { return 1; }
    HRESULT STDMETHODCALLTYPE Invoke(A a, B b) override { return F{}(a, b); }
};
template <class I, class F, class A, class B> I* handler(HRESULT (F::*)(A, B) const) { static Handler<I, F, A, B> h; return &h; }
template <class I, class F> I* on(F) { return handler<I>(&F::operator()); }

struct Options final : ICoreWebView2EnvironmentOptions {
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID id, void** out) override {
        const bool known = id == __uuidof(ICoreWebView2EnvironmentOptions) || id == __uuidof(IUnknown);
        *out = known ? this : nullptr;
        return known ? S_OK : E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return 2; }
    ULONG STDMETHODCALLTYPE Release() override { return 1; }
    // Devices are on this network, where no proxy could reach them. The phone's sound may start without a click.
    HRESULT STDMETHODCALLTYPE get_AdditionalBrowserArguments(LPWSTR* out) override { return SHStrDupW(L"--no-proxy-server --autoplay-policy=no-user-gesture-required", out); }
    HRESULT STDMETHODCALLTYPE get_TargetCompatibleBrowserVersion(LPWSTR* out) override { return SHStrDupW(CORE_WEBVIEW_TARGET_PRODUCT_VERSION, out); }
    HRESULT STDMETHODCALLTYPE get_Language(LPWSTR* out) override { *out = nullptr; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_AllowSingleSignOnUsingOSPrimaryAccount(BOOL* out) override { *out = FALSE; return S_OK; }
    HRESULT STDMETHODCALLTYPE put_AdditionalBrowserArguments(LPCWSTR) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE put_TargetCompatibleBrowserVersion(LPCWSTR) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE put_Language(LPCWSTR) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE put_AllowSingleSignOnUsingOSPrimaryAccount(BOOL) override { return E_NOTIMPL; }
};

struct Viewer {
    HWND window = nullptr;
    std::wstring address, origin, start;
    bool phone = false, framed = false, answered = false, full = false, connecting = false, closing = false;
    double aspect = .45, pending = 0; // pending: a shape that arrived while the window was minimized
    UINT64 load = 0; // the page load that counts. A replaced one still reports that it failed.
    WINDOWPLACEMENT before{sizeof before};
    ComPtr<ICoreWebView2Controller> controller;
    ComPtr<ICoreWebView2> web;
};
Viewer v;

double scale() { return GetDpiForWindow(v.window) / 96.0; }
std::wstring dataFolder() {
    PWSTR p = nullptr;
    if (FAILED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &p))) return {};
    auto dir = fs::join(p, L"LanRemote");
    CoTaskMemFree(p);
    CreateDirectoryW(dir.c_str(), nullptr);
    return dir;
}
// One small file for all windows. Windows itself guards it against several of them writing at once.
std::wstring placesFile() { return fs::join(dataFolder(), L"viewer.ini"); }
int remembered(const wchar_t* key, int fallback) { return int(GetPrivateProfileIntW(v.address.c_str(), key, fallback, placesFile().c_str())); }
void remember(const wchar_t* key, int value) { WritePrivateProfileStringW(v.address.c_str(), key, std::to_wstring(value).c_str(), placesFile().c_str()); }

// ---------------------------------------------------------------- size and shape
SIZE windowFor(double width) { // width of the picture
    const double s = scale();
    return {LONG(std::lround((width + 2 * (kSide + kGrip)) * s)), LONG(std::lround((width / v.aspect + kAbove + kBelow + 2 * kGrip) * s))};
}
double widthIn(double pixels) { return pixels / scale() - 2 * (kSide + kGrip); }
double heightIn(double pixels) { return pixels / scale() - kAbove - kBelow - 2 * kGrip; }
RECT workArea() {
    MONITORINFO info{sizeof info};
    GetMonitorInfoW(MonitorFromWindow(v.window, MONITOR_DEFAULTTONEAREST), &info);
    return info.rcWork;
}
double fit(double width, const RECT& area) {
    width = std::min({width, widthIn(area.right - area.left), heightIn(area.bottom - area.top) * v.aspect});
    return std::max(width, v.aspect < 1 ? kSmallest : kSmallest * v.aspect);
}
void place(double width, bool centre = false) {
    const RECT area = workArea();
    const SIZE size = windowFor(fit(width, area));
    RECT now{};
    GetWindowRect(v.window, &now);
    if (centre) now = area;
    // Keep the middle where it is, but the whole window on the screen.
    int x = (now.left + now.right - size.cx) >> 1, y = (now.top + now.bottom - size.cy) >> 1;
    x = std::clamp<int>(x, area.left, std::max(area.left, area.right - size.cx));
    y = std::clamp<int>(y, area.top, std::max(area.top, area.bottom - size.cy));
    SetWindowPos(v.window, nullptr, x, y, size.cx, size.cy, SWP_NOZORDER | SWP_NOACTIVATE);
}
void reshape(double aspect) {
    if (!(aspect > .2 && aspect < 5)) return;
    if (IsIconic(v.window)) { v.pending = aspect; return; }
    if (std::fabs(aspect - v.aspect) < .001) return;
    RECT r{};
    GetWindowRect(v.window, &r);
    // Turning the phone keeps its length.
    const double length = std::max(widthIn(r.right - r.left), heightIn(r.bottom - r.top));
    v.aspect = aspect;
    if (!v.framed) place(aspect < 1 ? length * aspect : length);
}
void keepShape(WPARAM edge, RECT& r) {
    const RECT area = workArea();
    const bool tall = edge == WMSZ_TOP || edge == WMSZ_BOTTOM;
    const SIZE size = windowFor(fit(tall ? heightIn(r.bottom - r.top) * v.aspect : widthIn(r.right - r.left), area));
    if (edge == WMSZ_LEFT || edge == WMSZ_TOPLEFT || edge == WMSZ_BOTTOMLEFT) r.left = r.right - size.cx; else r.right = r.left + size.cx;
    if (edge == WMSZ_TOP || edge == WMSZ_TOPLEFT || edge == WMSZ_TOPRIGHT) r.top = r.bottom - size.cy; else r.bottom = r.top + size.cy;
}
void fill() {
    if (!v.controller) return;
    RECT r{};
    GetClientRect(v.window, &r);
    if (v.phone && !v.framed) { const int grip = int(std::lround(kGrip * scale())); InflateRect(&r, -grip, -grip); }
    v.controller->put_Bounds(r);
}
void darkTitle() {
    BOOL on = TRUE;
    DwmSetWindowAttribute(v.window, 20 /* DWMWA_USE_IMMERSIVE_DARK_MODE */, &on, sizeof on);
}
// A window with a frame gets the slightly rounded corners of Windows 11. The bare phone draws its own shape.
void corners(bool round) {
    const DWORD shape = round ? 2 /* DWMWCP_ROUND */ : 1 /* DWMWCP_DONOTROUND */, border = round ? 0xFFFFFFFF /* default */ : 0xFFFFFFFE /* none */;
    DwmSetWindowAttribute(v.window, 33 /* DWMWA_WINDOW_CORNER_PREFERENCE */, &shape, sizeof shape);
    DwmSetWindowAttribute(v.window, 34 /* DWMWA_BORDER_COLOR */, &border, sizeof border);
}
bool onTop();
// Keep on top, in the menu of the title bar, of the taskbar button (with Shift) and of Alt+Space. A new frame brings a new
// menu, so this runs again then. A fresh copy is asked for, because the shared one cannot be changed.
void addKeepOnTop() {
    GetSystemMenu(v.window, TRUE);
    HMENU menu = GetSystemMenu(v.window, FALSE);
    const UINT pin = MF_BYCOMMAND | MF_STRING | (onTop() ? MF_CHECKED : MF_UNCHECKED);
    if (!InsertMenuW(menu, SC_CLOSE, MF_BYCOMMAND | MF_SEPARATOR, 0, nullptr)) { AppendMenuW(menu, MF_SEPARATOR, 0, nullptr); AppendMenuW(menu, pin, kKeepOnTop, L"Keep on top"); return; }
    InsertMenuW(menu, SC_CLOSE, pin, kKeepOnTop, L"Keep on top"); // before Close, as Windows' own apps do
    InsertMenuW(menu, SC_CLOSE, MF_BYCOMMAND | MF_SEPARATOR, 0, nullptr);
}
bool onTop() { return (GetWindowLongPtrW(v.window, GWL_EXSTYLE) & WS_EX_TOPMOST) != 0; }
// Above every other window, or not. The window's menu and the phone's own pin button show it.
void keepOnTop(bool on) {
    SetWindowPos(v.window, on ? HWND_TOPMOST : HWND_NOTOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
    remember(L"top", on);
    CheckMenuItem(GetSystemMenu(v.window, FALSE), kKeepOnTop, MF_BYCOMMAND | (on ? MF_CHECKED : MF_UNCHECKED));
    if (v.web && v.phone && !v.framed) v.web->PostWebMessageAsString(on ? L"top 1" : L"top 0");
}
// A page that knows nothing of this window, such as one from an older LanRemote, needs ordinary borders to be movable.
void addFrame() {
    if (v.framed) return;
    v.framed = true;
    SetWindowLongPtrW(v.window, GWL_STYLE, WS_OVERLAPPEDWINDOW | WS_VISIBLE | WS_CLIPCHILDREN);
    darkTitle();
    corners(true);
    SetWindowPos(v.window, nullptr, 0, 0, 0, 0, SWP_FRAMECHANGED | SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER);
    addKeepOnTop();
    fill();
}
void fullScreen(bool on) {
    if (on == v.full) return;
    v.full = on;
    const LONG_PTR style = GetWindowLongPtrW(v.window, GWL_STYLE);
    if (on) {
        GetWindowPlacement(v.window, &v.before);
        MONITORINFO info{sizeof info};
        GetMonitorInfoW(MonitorFromWindow(v.window, MONITOR_DEFAULTTONEAREST), &info);
        SetWindowLongPtrW(v.window, GWL_STYLE, style & ~WS_OVERLAPPEDWINDOW);
        SetWindowPos(v.window, HWND_TOP, info.rcMonitor.left, info.rcMonitor.top, info.rcMonitor.right - info.rcMonitor.left,
                     info.rcMonitor.bottom - info.rcMonitor.top, SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
    } else {
        SetWindowLongPtrW(v.window, GWL_STYLE, style | WS_OVERLAPPEDWINDOW);
        SetWindowPlacement(v.window, &v.before);
        SetWindowPos(v.window, nullptr, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_FRAMECHANGED);
    }
}
void savePlace() {
    if (v.full || IsIconic(v.window)) return;
    RECT r{};
    GetWindowRect(v.window, &r);
    // A phone's window changes size with its shape, so its middle counts, rounded so that it stays put.
    remember(L"x", v.phone ? (r.left + r.right + 1) >> 1 : r.left);
    remember(L"y", v.phone ? (r.top + r.bottom + 1) >> 1 : r.top);
    if (v.phone && !v.framed) remember(L"length", int(std::max(widthIn(r.right - r.left), heightIn(r.bottom - r.top))));
    else { remember(L"w", r.right - r.left); remember(L"h", r.bottom - r.top); }
    remember(L"saved", 1);
}

// ---------------------------------------------------------------- page
// Shown while there is no page from the device. Without it a phone's window would be invisible, with no way to move or close it.
void showNote(const wchar_t* title, const std::wstring& text, bool retry) {
    std::wstring page = LR"html(<!doctype html><meta charset=utf-8><style>
html,body{margin:0;height:100%;background:transparent;color:#e9f3f2;font:14px/1.45 "Segoe UI Variable Text","Segoe UI",sans-serif;user-select:none;cursor:default}
main{position:absolute;inset:)html";
    page += v.phone && !v.framed ? L"42px 8px 8px;border-radius:44px;box-shadow:inset 0 0 0 2px #56686d" : L"0";
    page += LR"html(;background:#122227;display:grid;place-content:center;justify-items:center;gap:10px;padding:28px;text-align:center}
h1{font-size:17px;margin:0}p{margin:0 0 12px;color:#a4b9bc;max-width:300px}
button{font:inherit;font-weight:600;height:44px;padding:0 26px;border:0;border-radius:22px;background:#71dfca;color:#06251f;cursor:pointer}
button:last-child{background:none;color:#e9f3f2}</style><main><h1>)html";
    page += title;
    page += L"</h1><p>";
    page += text;
    page += L"</p>";
    if (retry) page += LR"html(<button onclick="chrome.webview.postMessage('retry')">Try again</button>)html";
    page += LR"html(<button onclick="chrome.webview.postMessage('close')">Close</button></main>
<script>document.querySelector('main').onmousedown=e=>{if(!e.target.closest('button'))chrome.webview.postMessage('drag')}</script>)html";
    v.load = 0;
    v.web->NavigateToString(page.c_str());
}
void showProblem(const wchar_t* title, const wchar_t* text) {
    v.answered = true;
    v.connecting = false;
    showNote(title, text, true);
}
void noAnswer() {
    showProblem(L"No answer", v.phone ? L"Check that hosting is on in LanRemote on the phone and that both are on the same network."
                                      : L"Check that LanRemote is running on that computer and that both are on the same network.");
}
// The note comes first and stays until the device's own page takes its place.
void connect() {
    v.answered = false;
    v.connecting = true;
    showNote(L"Connecting\u2026", v.address, false);
}
bool ownPage(LPCWSTR uri) { return uri && std::wstring_view(uri).starts_with(v.origin + L"/"); }
// This one device. Its plain page may forward to HTTPS, but never the other way round.
bool ownDevice(LPCWSTR uri) {
    if (!uri) return false;
    const std::wstring_view u(uri);
    return (!v.origin.starts_with(L"https:") && u.starts_with(L"http://" + v.address + L"/")) || u.starts_with(L"https://" + v.address + L"/") || u == L"about:blank" || u.starts_with(L"data:text/html");
}
void openOutside(LPCWSTR uri) {
    const std::wstring_view u(uri ? uri : L"");
    if (u.starts_with(L"https://") || u.starts_with(L"http://")) ShellExecuteW(nullptr, L"open", uri, nullptr, nullptr, SW_SHOWNORMAL);
}
void onMessage(const std::wstring& text) {
    if (text == L"retry") { connect(); return; }
    if (text == L"close") { PostMessageW(v.window, WM_CLOSE, 0, 0); return; }
    if (!v.phone || v.framed) return;
    if (text == L"ready") v.answered = true;
    else if (text == L"drag") PostMessageW(v.window, kDrag, HTCAPTION, 0);
    else if (text.starts_with(L"size ")) {
        // An edge or corner of the phone's frame, which the page draws.
        constexpr struct { const wchar_t* name; WPARAM hit; } edges[] = {{L"l", HTLEFT}, {L"r", HTRIGHT}, {L"t", HTTOP}, {L"b", HTBOTTOM},
            {L"tl", HTTOPLEFT}, {L"tr", HTTOPRIGHT}, {L"bl", HTBOTTOMLEFT}, {L"br", HTBOTTOMRIGHT}};
        for (const auto& e : edges) if (text.substr(5) == e.name) PostMessageW(v.window, kDrag, e.hit, 0);
    }
    else if (text == L"minimize") ShowWindow(v.window, SW_MINIMIZE);
    else if (text.starts_with(L"ar ")) reshape(_wtof(text.c_str() + 3));
    else if (text.starts_with(L"top ")) {
        const bool on = text.ends_with(L'1');
        // Only a click may put the window above all others. WebView2 does not show us clicks, so look for recent input.
        LASTINPUTINFO input{sizeof input};
        const bool clicked = GetForegroundWindow() == v.window && GetLastInputInfo(&input) && GetTickCount() - input.dwTime <= 1000;
        keepOnTop(on && clicked ? true : on ? onTop() : false); // the page's button always learns the outcome
    }
}
std::wstring take(LPWSTR s) { std::wstring out(s ? s : L""); CoTaskMemFree(s); return out; }

void configure() {
    ComPtr<ICoreWebView2Settings> settings;
    if (SUCCEEDED(v.web->get_Settings(&settings))) {
        settings->put_AreDevToolsEnabled(FALSE);
        settings->put_AreDefaultContextMenusEnabled(FALSE);
        settings->put_IsStatusBarEnabled(FALSE);
        settings->put_IsZoomControlEnabled(FALSE);
        settings->put_IsBuiltInErrorPageEnabled(FALSE);
        ComPtr<ICoreWebView2Settings3> keys;
        // F5, Ctrl+P and the like belong to the other device.
        if (SUCCEEDED(settings.As(&keys))) keys->put_AreBrowserAcceleratorKeysEnabled(FALSE);
        ComPtr<ICoreWebView2Settings4> autofill;
        if (SUCCEEDED(settings.As(&autofill))) { autofill->put_IsPasswordAutosaveEnabled(FALSE); autofill->put_IsGeneralAutofillEnabled(FALSE); }
        ComPtr<ICoreWebView2Settings6> gestures;
        if (SUCCEEDED(settings.As(&gestures))) gestures->put_IsSwipeNavigationEnabled(FALSE);
    }
    v.web->add_WebMessageReceived(on<ICoreWebView2WebMessageReceivedEventHandler>([](ICoreWebView2*, ICoreWebView2WebMessageReceivedEventArgs* args) -> HRESULT {
        LPWSTR source = nullptr, text = nullptr;
        args->get_Source(&source);
        if (ownDevice(take(source).c_str()) && SUCCEEDED(args->TryGetWebMessageAsString(&text))) onMessage(take(text));
        return S_OK;
    }), nullptr);
    v.web->add_NavigationStarting(on<ICoreWebView2NavigationStartingEventHandler>([](ICoreWebView2*, ICoreWebView2NavigationStartingEventArgs* args) -> HRESULT {
        LPWSTR raw = nullptr;
        BOOL user = FALSE;
        args->get_Uri(&raw);
        args->get_IsUserInitiated(&user);
        const auto uri = take(raw);
        if (!ownDevice(uri.c_str())) { args->put_Cancel(TRUE); if (user) openOutside(uri.c_str()); return S_OK; }
        // showNote clears v.load first, so this is the mouse's Back button returning to an old note.
        if (v.load && (uri.starts_with(L"data:") || uri == L"about:blank")) { args->put_Cancel(TRUE); return S_OK; }
        args->get_NavigationId(&v.load);
        if (uri.starts_with(L"http")) SetTimer(v.window, kLoadTimer, 15000, nullptr);
        return S_OK;
    }), nullptr);
    v.web->add_NewWindowRequested(on<ICoreWebView2NewWindowRequestedEventHandler>([](ICoreWebView2*, ICoreWebView2NewWindowRequestedEventArgs* args) -> HRESULT {
        LPWSTR raw = nullptr;
        BOOL user = FALSE;
        args->get_Uri(&raw);
        args->get_IsUserInitiated(&user);
        args->put_Handled(TRUE);
        const auto uri = take(raw);
        if (user) openOutside(uri.c_str());
        return S_OK;
    }), nullptr);
    v.web->add_NavigationCompleted(on<ICoreWebView2NavigationCompletedEventHandler>([](ICoreWebView2*, ICoreWebView2NavigationCompletedEventArgs* args) -> HRESULT {
        BOOL ok = FALSE;
        UINT64 load = 0;
        COREWEBVIEW2_WEB_ERROR_STATUS why = COREWEBVIEW2_WEB_ERROR_STATUS_UNKNOWN;
        args->get_IsSuccess(&ok);
        args->get_WebErrorStatus(&why);
        args->get_NavigationId(&load);
        if (load != v.load || (!ok && why == COREWEBVIEW2_WEB_ERROR_STATUS_OPERATION_CANCELED)) return S_OK;
        KillTimer(v.window, kLoadTimer);
        if (v.connecting) { v.connecting = false; v.web->Navigate(v.start.c_str()); return S_OK; }
        if (ok) { if (v.phone && !v.answered) SetTimer(v.window, kPageTimer, 2500, nullptr); return S_OK; }
        if (why >= COREWEBVIEW2_WEB_ERROR_STATUS_CERTIFICATE_COMMON_NAME_IS_INCORRECT && why <= COREWEBVIEW2_WEB_ERROR_STATUS_CERTIFICATE_IS_INVALID)
            showProblem(L"This PC does not trust it yet", v.phone ? L"Open Devices in LanRemote and choose Trust beside this phone."
                                                                  : L"Install the certificate of that computer first. Its LanRemote shows it under Network.");
        else noAnswer();
        return S_OK;
    }), nullptr);
    v.web->add_DocumentTitleChanged(on<ICoreWebView2DocumentTitleChangedEventHandler>([](ICoreWebView2* web, IUnknown*) -> HRESULT {
        LPWSTR raw = nullptr;
        web->get_DocumentTitle(&raw);
        auto title = take(raw);
        // The page chooses its title, so Windows always shows whose it is.
        if (constexpr std::wstring_view own = L" \u2013 LanRemote"; title.ends_with(own)) title.resize(title.size() - own.size());
        if (title.starts_with(L"data:") || title == L"about:blank") title.clear();
        SetWindowTextW(v.window, ((title.empty() ? L"" : title.substr(0, 80) + L" \u2013 ") + L"LanRemote (" + v.address + L")").c_str());
        return S_OK;
    }), nullptr);
    v.web->add_ContainsFullScreenElementChanged(on<ICoreWebView2ContainsFullScreenElementChangedEventHandler>([](ICoreWebView2* web, IUnknown*) -> HRESULT {
        BOOL on = FALSE;
        web->get_ContainsFullScreenElement(&on);
        if (!v.phone || v.framed) fullScreen(on);
        return S_OK;
    }), nullptr);
    v.web->add_PermissionRequested(on<ICoreWebView2PermissionRequestedEventHandler>([](ICoreWebView2*, ICoreWebView2PermissionRequestedEventArgs* args) -> HRESULT {
        COREWEBVIEW2_PERMISSION_KIND kind = COREWEBVIEW2_PERMISSION_KIND_UNKNOWN_PERMISSION;
        LPWSTR raw = nullptr;
        args->get_PermissionKind(&kind);
        args->get_Uri(&raw);
        // Pasting into the other computer needs the clipboard. Nothing else is ever needed.
        const bool allow = kind == COREWEBVIEW2_PERMISSION_KIND_CLIPBOARD_READ && !v.phone && ownDevice(take(raw).c_str());
        args->put_State(allow ? COREWEBVIEW2_PERMISSION_STATE_ALLOW : COREWEBVIEW2_PERMISSION_STATE_DENY);
        return S_OK;
    }), nullptr);
    v.web->add_WindowCloseRequested(on<ICoreWebView2WindowCloseRequestedEventHandler>([](ICoreWebView2*, IUnknown*) -> HRESULT {
        PostMessageW(v.window, WM_CLOSE, 0, 0);
        return S_OK;
    }), nullptr);
    v.web->add_ProcessFailed(on<ICoreWebView2ProcessFailedEventHandler>([](ICoreWebView2*, ICoreWebView2ProcessFailedEventArgs* args) -> HRESULT {
        COREWEBVIEW2_PROCESS_FAILED_KIND kind = COREWEBVIEW2_PROCESS_FAILED_KIND_UNKNOWN_PROCESS_EXITED;
        args->get_ProcessFailedKind(&kind);
        if (kind == COREWEBVIEW2_PROCESS_FAILED_KIND_BROWSER_PROCESS_EXITED) PostMessageW(v.window, WM_CLOSE, 0, 0);
        else if (kind == COREWEBVIEW2_PROCESS_FAILED_KIND_RENDER_PROCESS_EXITED) showProblem(L"The view stopped", L"Try again to reconnect.");
        return S_OK; // WebView2 replaces the others itself
    }), nullptr);
    if (ComPtr<ICoreWebView2_4> downloads; v.phone && SUCCEEDED(v.web.As(&downloads)))
        downloads->add_DownloadStarting(on<ICoreWebView2DownloadStartingEventHandler>([](ICoreWebView2*, ICoreWebView2DownloadStartingEventArgs* args) -> HRESULT {
            // A screenshot goes to Downloads without a bubble over the phone, and the page says so. Nothing else is expected.
            args->put_Handled(TRUE);
            ComPtr<ICoreWebView2DownloadOperation> download;
            LPWSTR from = nullptr, to = nullptr;
            if (SUCCEEDED(args->get_DownloadOperation(&download))) download->get_Uri(&from);
            args->get_ResultFilePath(&to);
            const auto source = take(from), file = take(to);
            if (!source.starts_with(L"blob:") || file.size() < 4 || _wcsicmp(file.c_str() + file.size() - 4, L".png") != 0) args->put_Cancel(TRUE);
            return S_OK;
        }), nullptr);
    v.controller->add_AcceleratorKeyPressed(on<ICoreWebView2AcceleratorKeyPressedEventHandler>([](ICoreWebView2Controller*, ICoreWebView2AcceleratorKeyPressedEventArgs* args) -> HRESULT {
        UINT key = 0;
        COREWEBVIEW2_KEY_EVENT_KIND kind = COREWEBVIEW2_KEY_EVENT_KIND_KEY_DOWN;
        args->get_VirtualKey(&key);
        args->get_KeyEventKind(&kind);
        // Everything else goes to the other phone. For a computer, closing is up to the title bar.
        if (v.phone && key == VK_F4 && kind == COREWEBVIEW2_KEY_EVENT_KIND_SYSTEM_KEY_DOWN) { args->put_Handled(TRUE); PostMessageW(v.window, WM_CLOSE, 0, 0); }
        return S_OK;
    }), nullptr);
}

// Without WebView2, which some older versions of Windows 10 lack, the default browser does the same job.
void useBrowser() {
    openOutside((v.origin + L"/").c_str());
    DestroyWindow(v.window);
}
void startPage() {
    const auto folder = devices::viewerFolder(v.address);
    // The device was removed from the list, but its files were still in use then.
    if (remembered(L"forget", 0)) {
        bool gone = fs::removeAll(folder);
        for (int i = 0; !gone && i < 15; ++i) { Sleep(200); gone = fs::removeAll(folder); }
        if (gone) WritePrivateProfileStringW(v.address.c_str(), nullptr, nullptr, placesFile().c_str());
    }
    static Options options;
    const HRESULT hr = CreateCoreWebView2EnvironmentWithOptions(nullptr, folder.c_str(), &options,
        on<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler>([](HRESULT, ICoreWebView2Environment* environment) -> HRESULT {
            if (v.closing) return S_OK;
            if (!environment) { useBrowser(); return S_OK; }
            const HRESULT made = environment->CreateCoreWebView2Controller(v.window, on<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler>([](HRESULT result, ICoreWebView2Controller* controller) -> HRESULT {
                if (v.closing || result == E_ABORT) return S_OK; // closed while starting
                if (!controller) { useBrowser(); return S_OK; }
                v.controller = controller;
                v.controller->get_CoreWebView2(&v.web);
                if (ComPtr<ICoreWebView2Controller2> colour; SUCCEEDED(v.controller.As(&colour)))
                    colour->put_DefaultBackgroundColor(v.phone ? COREWEBVIEW2_COLOR{0, 0, 0, 0} : COREWEBVIEW2_COLOR{255, 9, 9, 11});
                configure();
                fill();
                connect();
                v.controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);
                return S_OK;
            }));
            if (FAILED(made)) useBrowser();
            return S_OK;
        }));
    if (FAILED(hr)) useBrowser();
}

LRESULT CALLBACK proc(HWND w, UINT msg, WPARAM a, LPARAM b) {
    const bool bare = v.phone && !v.framed;
    switch (msg) {
    case WM_NCCALCSIZE: if (bare && a) return 0; break;
    case WM_NCACTIVATE: if (bare) return TRUE; break; // no title bar to repaint
    case WM_ERASEBKGND: return 1;
    case WM_PAINT: {
        PAINTSTRUCT ps;
        HDC dc = BeginPaint(w, &ps);
        // Black is transparent here for a phone, and the page's own background for a computer.
        FillRect(dc, &ps.rcPaint, static_cast<HBRUSH>(GetStockObject(BLACK_BRUSH)));
        EndPaint(w, &ps);
        return 0;
    }
    case WM_NCHITTEST: {
        if (!bare) break;
        RECT r{};
        GetWindowRect(w, &r);
        const int grip = int(std::lround(kGrip * scale())), corner = grip * 3, x = GET_X_LPARAM(b), y = GET_Y_LPARAM(b);
        const bool left = x < r.left + corner, right = x >= r.right - corner, top = y < r.top + corner, bottom = y >= r.bottom - corner;
        if (top && left) return HTTOPLEFT;
        if (top && right) return HTTOPRIGHT;
        if (bottom && left) return HTBOTTOMLEFT;
        if (bottom && right) return HTBOTTOMRIGHT;
        return x < r.left + grip ? HTLEFT : x >= r.right - grip ? HTRIGHT : y < r.top + grip ? HTTOP : y >= r.bottom - grip ? HTBOTTOM : HTCLIENT;
    }
    case WM_SIZING: if (bare) { keepShape(a, *reinterpret_cast<RECT*>(b)); return TRUE; } break;
    case WM_GETMINMAXINFO: if (!v.phone) reinterpret_cast<MINMAXINFO*>(b)->ptMinTrackSize = {480, 320}; return 0;
    case WM_SIZE:
        // A minimized window does not need to draw.
        if (v.controller) v.controller->put_IsVisible(a != SIZE_MINIMIZED);
        fill();
        if (a != SIZE_MINIMIZED && v.pending > 0) PostMessageW(w, kReshape, 0, 0);
        return 0;
    case kReshape: if (const double shape = std::exchange(v.pending, 0.0); shape > 0) reshape(shape); return 0;
    case WM_MOVE: if (v.controller) v.controller->NotifyParentWindowPositionChanged(); return 0;
    case WM_SETFOCUS: if (v.controller) v.controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC); return 0;
    case WM_DPICHANGED: {
        auto* r = reinterpret_cast<RECT*>(b);
        SetWindowPos(w, nullptr, r->left, r->top, r->right - r->left, r->bottom - r->top, SWP_NOZORDER | SWP_NOACTIVATE);
        return 0;
    }
    case WM_TIMER:
        KillTimer(w, a);
        if (a == kPageTimer && !v.answered) addFrame();
        if (a == kLoadTimer && !v.answered && v.web) noAnswer();
        return 0;
    case kDrag:
        // Moving (HTCAPTION) or resizing from an edge, as if Windows had drawn it.
        if (a >= HTCAPTION && a <= HTBOTTOMRIGHT && (GetKeyState(VK_LBUTTON) < 0 || GetAsyncKeyState(VK_LBUTTON) < 0)) { ReleaseCapture(); SendMessageW(w, WM_NCLBUTTONDOWN, a, 0); }
        return 0;
    case WM_SYSCOMMAND: if ((a & 0xFFF0) == kKeepOnTop) { keepOnTop(!onTop()); return 0; } break;
    case WM_CLOSE: savePlace(); DestroyWindow(w); return 0;
    case WM_DESTROY:
        v.closing = true;
        if (v.controller) v.controller->Close();
        v.web.Reset();
        v.controller.Reset();
        PostQuitMessage(0);
        return 0;
    }
    return DefWindowProcW(w, msg, a, b);
}
} // namespace

int runViewer(HINSTANCE instance, std::wstring_view cmdLine) {
    constexpr std::wstring_view key = L"--view=";
    const auto at = cmdLine.find(key);
    if (at == std::wstring_view::npos) return 1;
    const auto rest = cmdLine.substr(at + key.size());
    v.address = i18n::toWide(devices::parseAddress(i18n::toUtf8(rest.substr(0, rest.find(L' ')))));
    if (v.address.empty()) return 1;
    v.phone = cmdLine.find(L"--phone") != std::wstring_view::npos;
    v.origin = (cmdLine.find(L"--https") != std::wstring_view::npos ? L"https://" : L"http://") + v.address;

    // One window for each device.
    const std::wstring name = L"LanRemote.View." + v.address;
    HANDLE single = CreateMutexW(nullptr, FALSE, (L"Local\\" + name).c_str());
    if (!single) return 1;
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        if (HWND w = FindWindowW(name.c_str(), nullptr)) {
            if (IsIconic(w)) ShowWindow(w, SW_RESTORE);
            SetForegroundWindow(w);
        }
        CloseHandle(single);
        return 0;
    }
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    WNDCLASSW wc{};
    wc.lpfnWndProc = proc;
    wc.hInstance = instance;
    wc.lpszClassName = name.c_str();
    wc.hIcon = LoadIconW(instance, MAKEINTRESOURCEW(101));
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    RegisterClassW(&wc);

    const bool saved = remembered(L"saved", 0) != 0, top = remembered(L"top", 0) != 0;
    v.start = v.origin + (v.phone ? (top ? L"/#app,top" : L"/#app") : L"/");
    POINT origin{remembered(L"x", 0), remembered(L"y", 0)};
    if (v.phone) { origin.x -= 200; origin.y -= 150; } // the middle of the first size below
    const DWORD style = v.phone ? WS_POPUP | WS_THICKFRAME | WS_MINIMIZEBOX | WS_SYSMENU : WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN;
    v.window = CreateWindowExW(top ? WS_EX_TOPMOST : 0, name.c_str(), v.address.c_str(), style, saved ? origin.x : CW_USEDEFAULT, saved ? origin.y : 0, 400, 300,
                               nullptr, nullptr, instance, nullptr);
    if (!v.window) return 1;
    if (v.phone) {
        // An empty blur region makes the window's own transparency count, pixel by pixel.
        HRGN nothing = CreateRectRgn(0, 0, -1, -1);
        DWM_BLURBEHIND blur{DWM_BB_ENABLE | DWM_BB_BLURREGION, TRUE, nothing, FALSE};
        DwmEnableBlurBehindWindow(v.window, &blur);
        DeleteObject(nothing);
        corners(false);
        SetWindowPos(v.window, nullptr, 0, 0, 0, 0, SWP_FRAMECHANGED | SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER);
        const RECT area = workArea();
        const double length = saved ? remembered(L"length", 0) : 0;
        place((length > 0 ? length : heightIn(area.bottom - area.top) * .88) * v.aspect, !saved);
    } else {
        darkTitle();
        corners(true);
        const RECT area = workArea();
        const int w = area.right - area.left, h = area.bottom - area.top;
        const int width = std::clamp(remembered(L"w", w * 4 / 5), 480, w), height = std::clamp(remembered(L"h", h * 4 / 5), 320, h);
        int x = area.left + (w - width) / 2, y = area.top + (h - height) / 2;
        if (saved) { x = std::clamp<int>(origin.x, area.left, area.right - width); y = std::clamp<int>(origin.y, area.top, area.bottom - height); }
        SetWindowPos(v.window, nullptr, x, y, width, height, SWP_NOZORDER | SWP_NOACTIVATE);
    }
    addKeepOnTop();
    ShowWindow(v.window, SW_SHOWNORMAL);
    SetForegroundWindow(v.window);
    startPage();
    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) { TranslateMessage(&msg); DispatchMessageW(&msg); }
    CoUninitialize();
    CloseHandle(single);
    return 0;
}
} // namespace tv
