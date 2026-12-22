// LanRemote settings window. Immediate-mode Direct2D UI: every paint lays out the page, draws it and
// registers the clickable regions. All host communication goes through the loopback control API.
#include <windows.h>
#include <windowsx.h>
#include <commctrl.h>
#include <d2d1.h>
#include <dwmapi.h>
#include <dwrite.h>
#include <shellapi.h>
#include <winhttp.h>
#include <wrl/client.h>
#include "AppInfo.h"
#include "Devices.h"
#include "DirectNetwork.h"
#include "HostPrefs.h"
#include "I18n.h"
#include "Json.h"
#include "MiniQr.h"
#include "VirtualDisplay.h"
#include "WinFs.h"
#include "Updates.h"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <functional>
#include <memory>
#include <string>
#include <thread>
#include <vector>

namespace tv {
namespace {
using Microsoft::WRL::ComPtr;
using Action = std::function<void()>;

constexpr wchar_t kClass[] = L"LanRemote.NativePanel";
constexpr UINT kRunMsg = WM_APP + 1;
constexpr UINT_PTR kPollTimer = 1, kAnimTimer = 2, kToastTimer = 3;
constexpr float kSidebarW = 204.0f;

// ---------------------------------------------------------------- model
struct Address { std::wstring label, address, url; };
struct Device { std::string id; std::wstring owner; int width = 0, height = 0, fps = 0; int64_t seconds = 0; std::string state; };
struct Screen { std::wstring name; int width = 0, height = 0, hz = 0; bool primary = false, isVirtual = false; };
struct Trusted { std::string id; std::wstring name; bool mesh = false; };
struct Direct {
    bool meshPassword = false, lanHttps = false, meshHttps = false, meshEnabled = false, meshAudio = false, meshInput = false, meshClipboard = false, meshFiles = false;
    bool pairingMesh = false;
    int pairSeconds = 0;
    Trusted pending;
    std::vector<Trusted> trusted;
    bool enabled = false, lanEnabled = true, requirePassword = true, passwordSet = false, lanOnly = true, discoverable = true;
    bool allowInput = true, allowClipboard = true, allowFiles = true;
    int port = DirectConfig::kDefaultPort;
    std::wstring error, fingerprint, meshUrl;
    std::vector<Address> addresses;
};
struct Model {
    bool loaded = false, reachable = false;
    bool autostart = false, remoteUnlock = false, vddInstalled = false, firewallOpen = true;
    std::wstring name, version;
    Direct direct;
    std::vector<Device> devices;
    std::vector<Screen> screens;
};

enum class Page { Dashboard, Devices, Security, Mesh, Network, Display, General, About };
enum class Modal { None, Password, Port, AddDevice, Device, Confirm };

struct Hit { D2D1_RECT_F r; std::wstring key; Action act; };
struct Anim { std::wstring key; float value; float target; };

HWND wnd = nullptr, edit1 = nullptr, edit2 = nullptr;
HFONT editFont = nullptr;
HBRUSH editBrush = nullptr;
Model m;
Page page = Page::Dashboard;
Modal modal = Modal::None;
std::wstring confirmTitle, confirmText, confirmButton, modalError, toastText, vddStage;
Action confirmAction, ignoreUpdate;
bool confirmDanger = false, modalBusy = false, showPassword = false, toastError = false;
bool pollInFlight = false, elevatedBusy = false, vddBusy = false, starting = false;
int pollFailures = 0;
unsigned writeEpoch = 0; // bumps on every change so a stale poll cannot undo an optimistic toggle
std::string selectedAddress;
std::vector<Hit> hits;
std::vector<Anim> anims;
std::wstring hotKey, pressedKey, focusKey;
bool showFocus = false, trackingMouse = false, draggingScroll = false;
float scrollY = 0, contentH = 0, viewW = 0, viewH = 0, dragStartY = 0, dragStartScroll = 0;
float mouseX = -1, mouseY = -1;

// ---------------------------------------------------------------- rendering primitives
ComPtr<ID2D1Factory> d2d;
ComPtr<IDWriteFactory> dw;
ComPtr<ID2D1HwndRenderTarget> rt;
ComPtr<ID2D1SolidColorBrush> brush;
struct FormatEntry { int kind; float size; int weight; ComPtr<IDWriteTextFormat> fmt; };
std::vector<FormatEntry> formats;

struct Theme {
    bool dark = false;
    UINT32 bg, side, card, line, ink, muted, accent, accentFill, accentHover, tint, hover, good, goodTint, warn, warnTint,
        bad, badFill, badTint, off, field;
} th;

void loadTheme() {
    DWORD light = 1, size = sizeof light;
    RegGetValueW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                 L"AppsUseLightTheme", RRF_RT_REG_DWORD, nullptr, &light, &size);
    if (light) {
        th = {false, 0xFFFFFF, 0xF1F5F5, 0xFFFFFF, 0xDCE5E5, 0x15292F, 0x51686C, 0x006C60, 0x007568, 0x006658, 0xD3F0E9,
              0xE5EEEE, 0x087B60, 0xE3F6EB, 0x915808, 0xFFF3DC, 0xAD3140, 0xB53043, 0xFBEAEC, 0x87979C, 0xFFFFFF};
    } else {
        th = {true, 0x141B1F, 0x0E1519, 0x1C262B, 0x303D42, 0xF0F6F5, 0xA2B5B9, 0x71DFCA, 0x00796B, 0x078578, 0x173B39,
              0x243236, 0x65DAB3, 0x173830, 0xFBC176, 0x392C1A, 0xFF9E9E, 0xAF3141, 0x3F2329, 0x536469, 0x0E1519};
    }
    if (editBrush) DeleteObject(editBrush);
    editBrush = CreateSolidBrush(RGB((th.field >> 16) & 255, (th.field >> 8) & 255, th.field & 255));
    if (wnd) {
        BOOL dark = th.dark;
        DwmSetWindowAttribute(wnd, 20, &dark, sizeof dark);
        COLORREF cap = RGB((th.side >> 16) & 255, (th.side >> 8) & 255, th.side & 255);
        DwmSetWindowAttribute(wnd, 35, &cap, sizeof cap);
    }
}

bool fontExists(const wchar_t* name) {
    ComPtr<IDWriteFontCollection> coll;
    UINT32 idx = 0;
    BOOL ok = FALSE;
    return dw && SUCCEEDED(dw->GetSystemFontCollection(&coll)) && SUCCEEDED(coll->FindFamilyName(name, &idx, &ok)) && ok;
}

enum { Ui = 0, Mono = 1, Icon = 2 };
IDWriteTextFormat* format(int kind, float size, int weight) {
    for (auto& f : formats) if (f.kind == kind && f.size == size && f.weight == weight) return f.fmt.Get();
    static const wchar_t* ui = fontExists(L"Segoe UI Variable Text") ? L"Segoe UI Variable Text" : L"Segoe UI";
    static const wchar_t* mono = fontExists(L"Cascadia Mono") ? L"Cascadia Mono" : L"Consolas";
    static const wchar_t* icon = fontExists(L"Segoe Fluent Icons") ? L"Segoe Fluent Icons" : L"Segoe MDL2 Assets";
    FormatEntry e{kind, size, weight, {}};
    dw->CreateTextFormat(kind == Ui ? ui : kind == Mono ? mono : icon, nullptr, DWRITE_FONT_WEIGHT(weight),
                         DWRITE_FONT_STYLE_NORMAL, DWRITE_FONT_STRETCH_NORMAL, size, L"en-US", &e.fmt);
    formats.push_back(e);
    return formats.back().fmt.Get();
}

ID2D1SolidColorBrush* ink(UINT32 rgb, float a = 1.0f) {
    brush->SetColor(D2D1::ColorF(rgb, a));
    return brush.Get();
}
D2D1_RECT_F box(float x, float y, float w, float h) { return {x, y, x + w, y + h}; }
void fill(D2D1_RECT_F r, float rad, UINT32 c, float a = 1.0f) { rt->FillRoundedRectangle({r, rad, rad}, ink(c, a)); }
void stroke(D2D1_RECT_F r, float rad, UINT32 c, float w = 1.0f) {
    D2D1_RECT_F in{r.left + .5f, r.top + .5f, r.right - .5f, r.bottom - .5f};
    rt->DrawRoundedRectangle({in, rad, rad}, ink(c), w);
}
bool inside(const D2D1_RECT_F& r, float x, float y) { return x >= r.left && x < r.right && y >= r.top && y < r.bottom; }

struct TextOpt {
    float size = 14; int weight = 400; int kind = Ui; DWRITE_TEXT_ALIGNMENT align = DWRITE_TEXT_ALIGNMENT_LEADING;
    bool wrap = false;
};
ComPtr<IDWriteTextLayout> textLayout(const std::wstring& s, float w, float h, const TextOpt& o) {
    ComPtr<IDWriteTextLayout> l;
    if (FAILED(dw->CreateTextLayout(s.c_str(), UINT32(s.size()), format(o.kind, o.size, o.weight), std::max(w, 1.0f), h, &l))) return {};
    l->SetTextAlignment(o.align);
    l->SetWordWrapping(o.wrap ? DWRITE_WORD_WRAPPING_WRAP : DWRITE_WORD_WRAPPING_NO_WRAP);
    if (o.wrap) l->SetLineSpacing(DWRITE_LINE_SPACING_METHOD_UNIFORM, o.size * 1.42f, o.size * 1.1f);
    else {
        DWRITE_TRIMMING trim{DWRITE_TRIMMING_GRANULARITY_CHARACTER, 0, 0};
        ComPtr<IDWriteInlineObject> dots;
        dw->CreateEllipsisTrimmingSign(format(o.kind, o.size, o.weight), &dots);
        l->SetTrimming(&trim, dots.Get());
    }
    return l;
}
// Single line, vertically centred in h.
void text(const std::wstring& s, float x, float y, float w, float h, UINT32 color, const TextOpt& o = {}) {
    if (s.empty() || w <= 0) return;
    auto l = textLayout(s, w, h, o);
    if (!l) return;
    l->SetParagraphAlignment(DWRITE_PARAGRAPH_ALIGNMENT_CENTER);
    rt->DrawTextLayout({x, y}, l.Get(), ink(color), D2D1_DRAW_TEXT_OPTIONS_CLIP);
}
float para(const std::wstring& s, float x, float y, float w, UINT32 color, TextOpt o = {}, bool draw = true) {
    if (s.empty()) return 0;
    o.wrap = true;
    auto l = textLayout(s, w, 4000, o);
    if (!l) return 0;
    if (draw) rt->DrawTextLayout({x, y}, l.Get(), ink(color));
    DWRITE_TEXT_METRICS tm{};
    l->GetMetrics(&tm);
    return std::ceil(tm.height);
}
float textWidth(const std::wstring& s, const TextOpt& o = {}) {
    auto l = textLayout(s, 4000, 40, o);
    DWRITE_TEXT_METRICS tm{};
    if (l) l->GetMetrics(&tm);
    return std::ceil(tm.widthIncludingTrailingWhitespace);
}
void glyph(wchar_t g, float x, float y, float w, float h, UINT32 color, float size = 16) {
    TextOpt o; o.kind = Icon; o.size = size; o.align = DWRITE_TEXT_ALIGNMENT_CENTER;
    text(std::wstring(1, g), x, y, w, h, color, o);
}

// ---------------------------------------------------------------- interaction helpers
void redraw() { if (wnd) InvalidateRect(wnd, nullptr, FALSE); }
bool hot(const std::wstring& key) { return hotKey == key && (pressedKey.empty() || pressedKey == key); }
void hit(D2D1_RECT_F r, const std::wstring& key, Action act, float focusRadius = 8) {
    hits.push_back({r, key, std::move(act)});
    if (showFocus && focusKey == key) {
        D2D1_RECT_F f{r.left - 3, r.top - 3, r.right + 3, r.bottom + 3};
        stroke(f, focusRadius + 3, th.accent, 2.0f);
    }
}
float animate(const std::wstring& key, bool on) {
    const float target = on ? 1.0f : 0.0f;
    for (auto& a : anims) if (a.key == key) {
        if (a.target != target) { a.target = target; SetTimer(wnd, kAnimTimer, 15, nullptr); }
        return a.value;
    }
    anims.push_back({key, target, target});
    return target;
}
void toast(const std::wstring& s, bool error = false) {
    toastText = s; toastError = error;
    SetTimer(wnd, kToastTimer, error ? 5000 : 2600, nullptr);
    redraw();
}

enum class Btn { Normal, Primary, Danger, Ghost };
constexpr float kBtnH = 36;
float buttonWidth(const std::wstring& label, wchar_t icon = 0) {
    TextOpt o; o.weight = 600; o.size = 13.5f;
    return textWidth(label, o) + 30 + (icon ? 24 : 0);
}
float button(float x, float y, const std::wstring& label, const std::wstring& key, Btn kind, Action act, bool enabled = true,
             wchar_t icon = 0, float w = 0) {
    if (w <= 0) w = buttonWidth(label, icon);
    auto r = box(x, y, w, kBtnH);
    const bool h = enabled && hot(key), down = h && pressedKey == key;
    UINT32 fg = th.ink;
    if (kind == Btn::Primary) { fill(r, 8, h ? th.accentHover : th.accentFill, enabled ? 1.0f : .45f); fg = 0xFFFFFF; }
    else if (kind == Btn::Danger) {
        fill(r, 8, h ? th.badFill : th.badTint); fg = h ? 0xFFFFFF : th.bad;
    } else if (kind == Btn::Ghost) { if (h) fill(r, 8, th.hover); fg = th.accent; }
    else { fill(r, 8, h ? th.hover : th.card); stroke(r, 8, th.line); }
    if (!enabled && kind != Btn::Primary) fg = th.muted;
    if (down) fill(r, 8, 0x000000, .08f);
    TextOpt o; o.weight = 600; o.size = 13.5f; o.align = DWRITE_TEXT_ALIGNMENT_CENTER;
    if (icon) {
        const float tw = textWidth(label, o), start = x + (w - tw - 24) / 2;
        glyph(icon, start, y, 16, kBtnH, fg, 14);
        text(label, start + 24, y, tw + 2, kBtnH, fg, o);
    } else text(label, x, y, w, kBtnH, fg, o);
    if (enabled) hit(r, key, std::move(act));
    return w;
}
void toggle(float x, float y, bool on, const std::wstring& key, Action act, bool enabled = true) {
    const float t = animate(key, on), w = 44, h = 24;
    auto r = box(x, y, w, h);
    fill(r, h / 2, th.off);
    if (t > 0) fill(r, h / 2, hot(key) ? th.accentHover : th.accentFill, t * (enabled ? 1.0f : .5f));
    rt->FillEllipse({{x + 12 + t * 20, y + 12}, 8.5f, 8.5f}, ink(0xFFFFFF));
    if (enabled) hit(r, key, std::move(act), 12);
}

// ---------------------------------------------------------------- host API
struct Reply { DWORD status = 0; std::string body; };
struct NetHandle { HINTERNET h = nullptr; ~NetHandle() { if (h) WinHttpCloseHandle(h); } operator HINTERNET() const { return h; } };

Reply call(const wchar_t* method, const std::wstring& path, const std::string& body = {}, int timeoutMs = 8000) {
    Reply out;
    NetHandle s{WinHttpOpen(L"LanRemote", WINHTTP_ACCESS_TYPE_NO_PROXY, nullptr, nullptr, 0)};
    if (!s) return out;
    WinHttpSetTimeouts(s, 1500, 1500, 3000, timeoutMs);
    NetHandle c{WinHttpConnect(s, L"127.0.0.1", kLocalControlPort, 0)};
    NetHandle r{c ? WinHttpOpenRequest(c, method, path.c_str(), nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, 0) : nullptr};
    if (!r) return out;
    std::wstring headers = L"Origin: http://127.0.0.1:" + std::to_wstring(kLocalControlPort) + L"\r\nContent-Type: application/json\r\n";
    if (!WinHttpSendRequest(r, headers.c_str(), DWORD(-1), body.empty() ? nullptr : const_cast<char*>(body.data()),
                            DWORD(body.size()), DWORD(body.size()), 0) || !WinHttpReceiveResponse(r, nullptr)) return out;
    DWORD size = sizeof out.status, got = 0;
    WinHttpQueryHeaders(r, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER, nullptr, &out.status, &size, nullptr);
    char buf[8192];
    while (WinHttpReadData(r, buf, sizeof buf, &got) && got && out.body.size() < 2 * 1024 * 1024) out.body.append(buf, got);
    return out;
}
// Runs fn on the UI thread.
void post(Action fn) {
    auto* p = new Action(std::move(fn));
    if (!PostMessageW(wnd, kRunMsg, 0, reinterpret_cast<LPARAM>(p))) delete p;
}
void background(Action fn) { std::thread(std::move(fn)).detach(); }
std::wstring errorOf(const Reply& r, const wchar_t* fallback) {
    if (r.status == 0) return L"LanRemote isn't responding. Try again.";
    auto doc = JsonDoc::parse(r.body);
    auto e = doc.isObject() ? doc.root().str("error") : std::string();
    return e.empty() ? fallback : i18n::toWide(e);
}

Direct readDirect(JsonVal d) {
    Direct o;
    o.meshPassword = d.boolean("meshPassword", false);
    o.lanHttps = d.boolean("lanHttps", d.boolean("https", false));
    o.meshHttps = d.boolean("meshHttps", d.boolean("https", false));
    o.meshEnabled = d.boolean("meshEnabled", false);
    o.meshAudio = d.boolean("meshAudio", false);
    o.meshInput = d.boolean("meshInput", false);
    o.meshClipboard = d.boolean("meshClipboard", false);
    o.meshFiles = d.boolean("meshFiles", false);
    auto trust = d["trust"];
    o.pairingMesh = trust.boolean("pairingMesh", false);
    o.pairSeconds = trust.i32("seconds", 0);
    auto device = [](JsonVal v) { return Trusted{v.str("id"), i18n::toWide(v.str("name")), v.boolean("mesh", false)}; };
    o.pending = device(trust["pending"]);
    trust["devices"].forEachArray([&](JsonVal v) { o.trusted.push_back(device(v)); });
    o.enabled = d.boolean("enabled", false);
    o.lanEnabled = d.boolean("lanEnabled", true);
    o.port = d.i32("port", int(DirectConfig::kDefaultPort));
    o.requirePassword = d.boolean("requirePassword", true);
    o.passwordSet = d.boolean("passwordSet", false);
    o.lanOnly = d.boolean("lanOnly", true);
    o.discoverable = d.boolean("discoverable", true);
    o.allowInput = d.boolean("allowInput", true);
    o.allowClipboard = d.boolean("allowClipboard", true);
    o.allowFiles = d.boolean("allowFiles", true);
    o.error = i18n::toWide(d.str("error"));
    o.fingerprint = i18n::toWide(d.str("fingerprint"));
    o.meshUrl = i18n::toWide(d.str("meshUrl"));
    d["addresses"].forEachArray([&](JsonVal a) {
        std::wstring label = i18n::toWide(a.str("label"));
        if (auto dot = label.find(L" \u00B7 "); dot != std::wstring::npos) label.resize(dot);
        auto nic = i18n::toWide(a.str("interface"));
        if (!nic.empty() && nic != label) label += L" \u00B7 " + nic;
        o.addresses.push_back({label, i18n::toWide(a.str("address")), i18n::toWide(a.str("url"))});
    });
    return o;
}

void refresh() {
    if (pollInFlight) return;
    pollInFlight = true;
    const unsigned epoch = writeEpoch;
    background([epoch] {
        auto rep = call(L"GET", L"/api/status", {}, 4000);
        auto next = std::make_shared<Model>();
        auto doc = JsonDoc::parse(rep.body);
        const bool ok = rep.status == 200 && doc.isObject();
        if (ok) {
            auto r = doc.root();
            next->name = i18n::toWide(r.str("name"));
            next->version = i18n::toWide(r.str("version"));
            next->autostart = r.boolean("launchAtLogin", false);
            next->remoteUnlock = r.boolean("remoteUnlock", false);
            next->vddInstalled = r.boolean("virtualDisplayDriverInstalled", false);
            next->firewallOpen = r.boolean("firewallOpen", true);
            next->direct = readDirect(r["direct"]);
            r["sessions"].forEachArray([&](JsonVal s) {
                next->devices.push_back({s.str("id"), (s.str("networkPath") == "mesh" ? L"Mesh  " : L"") + i18n::toWide(s.str("owner")), s.i32("width", 0), s.i32("height", 0),
                                         s.i32("fps", 0), s.i64("connectedSeconds", 0), s.str("connectionState")});
            });
            r["displays"].forEachArray([&](JsonVal d) {
                next->screens.push_back({i18n::toWide(d.str("name")), d.i32("pixelWidth", 0), d.i32("pixelHeight", 0),
                                         d.i32("refreshRate", 0), d.boolean("primary", false), d.boolean("isVirtual", false)});
            });
        }
        next->loaded = next->reachable = ok;
        post([next, ok, epoch] {
            pollInFlight = false;
            if (ok) {
                pollFailures = 0;
                starting = false;
                if (epoch == writeEpoch) m = *next;
            } else if (++pollFailures >= 2 || !m.loaded) {
                m.loaded = true;
                m.reachable = false;
            }
            redraw();
        });
    });
}

void postDirect(MutJsonDoc& doc, const std::wstring& okToast = {}, std::function<void(bool, std::wstring)> done = {}) {
    ++writeEpoch;
    std::string body = doc.dump();
    redraw();
    background([body, okToast, done] {
        auto rep = call(L"POST", L"/api/direct", body, 15000);
        auto parsed = JsonDoc::parse(rep.body);
        const bool ok = rep.status == 200 && parsed.isObject();
        auto next = std::make_shared<Direct>();
        if (ok) *next = readDirect(parsed.root());
        auto err = ok ? std::wstring() : errorOf(rep, L"Could not change the setting.");
        post([=] {
            ++writeEpoch;
            if (ok) m.direct = *next;
            if (done) done(ok, err);
            else if (!ok) toast(err, true);
            if (ok && !okToast.empty()) toast(okToast);
            refresh();
            redraw();
        });
    });
}
void setFlag(const char* key, bool& field, bool value) {
    field = value;
    auto d = MutJsonDoc::object();
    d.root().set(key, value);
    postDirect(d);
}
// One shared action type for every switch keeps the panel small.
Action flip(const char* key, bool& field) { return [key, &field] { setFlag(key, field, !field); }; }
void postLocal(const wchar_t* method, std::wstring path, std::string body, std::wstring okToast) {
    ++writeEpoch;
    background([=] {
        auto rep = call(method, path, body, 20000);
        post([=] {
            ++writeEpoch;
            if (rep.status != 200) toast(errorOf(rep, L"That didn't work. Try again."), true);
            else if (!okToast.empty()) toast(okToast);
            refresh();
        });
    });
}

std::wstring exePath() { return fs::join(executableDirectory(), L"LanRemote.exe"); }
void launch(const wchar_t* args) { ShellExecuteW(nullptr, L"open", exePath().c_str(), args, nullptr, SW_SHOWNORMAL); }
// Runs LanRemote.exe elevated and reports its exit code (ERROR_CANCELLED when the prompt is declined).
void elevated(std::wstring args, std::function<void(DWORD)> done) {
    if (elevatedBusy) return;
    elevatedBusy = true;
    redraw();
    HWND owner = wnd;
    background([=] {
        auto exe = exePath();
        SHELLEXECUTEINFOW sei{sizeof sei};
        sei.fMask = SEE_MASK_NOCLOSEPROCESS;
        sei.hwnd = owner; sei.lpVerb = L"runas"; sei.lpFile = exe.c_str(); sei.lpParameters = args.c_str(); sei.nShow = SW_HIDE;
        DWORD code = 0;
        if (!ShellExecuteExW(&sei)) code = GetLastError();
        else if (sei.hProcess) {
            if (WaitForSingleObject(sei.hProcess, 30000) != WAIT_OBJECT_0) code = WAIT_TIMEOUT;
            else GetExitCodeProcess(sei.hProcess, &code);
            CloseHandle(sei.hProcess);
        }
        post([=] { elevatedBusy = false; done(code); refresh(); redraw(); });
    });
}
void allowFirewall() {
    elevated(L"--firewall", [](DWORD code) {
        if (code == 0) { m.firewallOpen = true; toast(L"Windows Firewall now allows LanRemote"); }
        else if (code != ERROR_CANCELLED) toast(L"Could not update Windows Firewall.", true);
    });
}
void copyText(const std::wstring& s, const wchar_t* message = L"Address copied");
// Shared action types for buttons keep the panel small.
Action copier(std::wstring text, const wchar_t* message = L"Address copied") { return [=] { copyText(text, message); }; }
void copyText(const std::wstring& s, const wchar_t* message) {
    if (!OpenClipboard(wnd)) return;
    EmptyClipboard();
    if (HGLOBAL mem = GlobalAlloc(GMEM_MOVEABLE, (s.size() + 1) * sizeof(wchar_t))) {
        if (void* p = GlobalLock(mem)) {
            std::memcpy(p, s.c_str(), (s.size() + 1) * sizeof(wchar_t));
            GlobalUnlock(mem);
            if (!SetClipboardData(CF_UNICODETEXT, mem)) GlobalFree(mem);
        }
    }
    CloseClipboard();
    toast(message);
}

// ---------------------------------------------------------------- modals
std::wstring editText(HWND h) {
    std::wstring s(GetWindowTextLengthW(h) + 1, L'\0');
    s.resize(GetWindowTextW(h, s.data(), int(s.size())));
    return s;
}
void closeModal() {
    modal = Modal::None;
    modalError.clear(); modalBusy = false; showPassword = false; confirmAction = {}; ignoreUpdate = {};
    for (HWND* h : {&edit1, &edit2}) if (*h) {
        SetWindowTextW(*h, L"");
        DestroyWindow(*h);
        *h = nullptr;
    }
    SetFocus(wnd);
    redraw();
}
HWND makeEdit(DWORD style, int limit) {
    // Wide until it is placed. In a narrow field a long text would stay scrolled to its end.
    HWND h = CreateWindowExW(0, L"EDIT", L"", WS_CHILD | ES_AUTOHSCROLL | style, 0, 0, 1000, 22, wnd, nullptr, GetModuleHandleW(nullptr), nullptr);
    SendMessageW(h, WM_SETFONT, reinterpret_cast<WPARAM>(editFont), TRUE);
    SendMessageW(h, EM_SETLIMITTEXT, limit, 0);
    return h;
}
void openPassword() {
    closeModal();
    modal = Modal::Password;
    edit1 = makeEdit(ES_PASSWORD, int(kMaxPasswordLength));
    edit2 = makeEdit(ES_PASSWORD, int(kMaxPasswordLength));
    SetFocus(edit1);
    redraw();
}
// ---------------------------------------------------------------- the devices this PC controls
void confirm(std::wstring title, std::wstring body, std::wstring label, bool danger, Action act);
struct Remote { devices::Device device; devices::Hello seen; bool checked = false, checking = false, opening = false, trusting = false; };
std::vector<Remote> remotes;
std::vector<devices::Device> nearby;
bool devicesLoaded = false, searching = false, searched = false;
ULONGLONG lastSearch = 0, lastCheck = 0;
std::string managed; // address of the device whose dialog is open

Remote* remote(const std::string& address) {
    for (auto& r : remotes) if (r.device.address == address) return &r;
    return nullptr;
}
void saveDevices() {
    std::vector<devices::Device> list;
    for (const auto& r : remotes) list.push_back(r.device);
    if (!devices::save(list)) toast(L"Could not save your devices.", true);
}
void noteSeen(Remote* r, devices::Hello seen) {
    // A check that began before the device proved itself over HTTPS may still arrive.
    if (seen.state == devices::Hello::Online && !seen.https && r->device.https) seen.state = devices::Hello::Downgraded;
    r->checked = true; r->seen = seen;
    // An untrusted device cannot prove what it is. Whether it says it is a phone only decides if Trust is offered.
    if (seen.state == devices::Hello::Untrusted && seen.phone && !r->device.phone) { r->device.phone = true; saveDevices(); }
    if (seen.state == devices::Hello::Online && (r->device.phone != seen.phone || r->device.https != seen.https || (!r->device.renamed && !seen.name.empty() && r->device.name != seen.name))) {
        r->device.phone = seen.phone;
        r->device.https = seen.https;
        if (!r->device.renamed && !seen.name.empty()) r->device.name = seen.name;
        saveDevices();
    }
    redraw();
}
void checkDevice(const std::string& address) {
    auto* r = remote(address);
    if (!r || r->checking) return;
    r->checking = true;
    background([address, https = r->device.https] {
        auto seen = devices::probe(address, https);
        post([address, seen] {
            auto* r = remote(address);
            if (!r) return;
            r->checking = false;
            noteSeen(r, seen);
        });
    });
}
void searchDevices() {
    if (searching) return;
    searching = true; lastSearch = GetTickCount64();
    background([] {
        auto found = devices::discover();
        post([found = std::move(found)] { nearby = found; searching = false; searched = true; redraw(); });
    });
    redraw();
}
// While the page is open, keep it current.
void watchDevices(bool now = false) {
    if (page != Page::Devices || IsIconic(wnd)) return;
    if (!devicesLoaded) {
        devicesLoaded = true;
        for (auto& d : devices::load()) remotes.push_back({std::move(d)});
    }
    const auto t = GetTickCount64();
    if (now || t - lastCheck > 6000) { lastCheck = t; for (size_t i = 0; i < remotes.size(); ++i) checkDevice(remotes[i].device.address); }
    if (now || t - lastSearch > 20000) searchDevices();
}
void openRemote(const std::string& address) {
    auto* r = remote(address);
    if (!r || r->opening) return;
    if (r->checked && r->seen.state == devices::Hello::Online) { devices::open(address, r->device.phone, r->seen.https); return; }
    // The window needs to know the protocol, so ask the device first.
    r->opening = true;
    background([address, https = r->device.https] {
        auto seen = devices::probe(address, https);
        post([address, seen] {
            auto* r = remote(address);
            if (!r) return;
            r->opening = false;
            noteSeen(r, seen);
            if (r->seen.state == devices::Hello::Downgraded) {
                if (modal != Modal::None || page != Page::Devices) return;
                confirm(L"Continue without HTTPS?", i18n::toWide(r->device.name) + L" used HTTPS before and now answers without it. If nobody turned HTTPS off there, "
                        L"another device may be pretending to be it and could read what you enter.", L"Continue", true, [address] {
                            if (auto* r = remote(address)) { r->device.https = false; saveDevices(); r->checked = false; openRemote(address); }
                        });
            } else if (seen.state != devices::Hello::Untrusted || !r->device.phone) devices::open(address, r->device.phone, r->device.https || seen.https);
            // An untrusted phone's row now offers Trust.
        });
    });
    redraw();
}
void addRemote(devices::Device d, bool open) {
    if (!remote(d.address)) { remotes.push_back({d}); saveDevices(); }
    if (open) openRemote(d.address); else checkDevice(d.address);
    redraw();
}
void trustRemote(const std::string& address) {
    auto* waiting = remote(address);
    if (!waiting || waiting->trusting) return;
    waiting->trusting = true;
    redraw();
    background([address] {
        auto authority = devices::fetchAuthority(address);
        post([address, authority] {
            auto* r = remote(address);
            if (!r) return;
            r->trusting = false;
            redraw();
            if (authority.der.empty()) { toast(L"The phone did not send a usable certificate.", true); return; }
            if (modal != Modal::None || page != Page::Devices) return; // busy with something else by now
            confirm(L"Trust " + i18n::toWide(r->device.name) + L"?",
                    L"On the phone, open LanRemote, Control this phone, Encryption. Its fingerprint must be exactly:\n\n" + authority.fingerprint +
                    L"\n\nIf it differs, somebody else is answering. Windows will ask once more. The certificate only works for private network addresses.",
                    L"They match", false, [address, authority] {
                        if (!devices::trust(authority)) { toast(L"The certificate was not added.", true); return; }
                        addRemote({address}, true);
                    });
        });
    });
}
void openAddDevice() {
    closeModal();
    modal = Modal::AddDevice;
    edit1 = makeEdit(0, 64);
    SetFocus(edit1);
    redraw();
}
void manageRemote(const std::string& address) {
    auto* r = remote(address);
    if (!r) return;
    closeModal();
    modal = Modal::Device;
    managed = address;
    edit1 = makeEdit(0, 40);
    SetWindowTextW(edit1, i18n::toWide(r->device.name).c_str());
    SendMessageW(edit1, EM_SETMODIFY, FALSE, 0);
    SendMessageW(edit1, EM_SETSEL, 0, -1);
    edit2 = makeEdit(0, 64);
    SetWindowTextW(edit2, i18n::toWide(address).c_str());
    SetFocus(edit1);
    redraw();
}
void removeRemote(const std::string& address) {
    std::erase_if(remotes, [&](const auto& r) { return r.device.address == address; });
    saveDevices();
    background([address] { devices::forget(address); }); // its sign-in goes with it
    toast(L"Device removed");
}
void openPort() {
    closeModal();
    modal = Modal::Port;
    edit1 = makeEdit(ES_NUMBER, 5);
    SetWindowTextW(edit1, std::to_wstring(m.direct.port).c_str());
    SendMessageW(edit1, EM_SETSEL, 0, -1);
    SetFocus(edit1);
    redraw();
}
void confirm(std::wstring title, std::wstring body, std::wstring label, bool danger, Action act) {
    closeModal();
    modal = Modal::Confirm;
    confirmTitle = std::move(title); confirmText = std::move(body); confirmButton = std::move(label);
    confirmDanger = danger; confirmAction = std::move(act);
    redraw();
}
void applyPasswordChar() {
    for (HWND h : {edit1, edit2}) if (h) {
        SendMessageW(h, EM_SETPASSWORDCHAR, showPassword ? 0 : 0x25CF, 0);
        InvalidateRect(h, nullptr, TRUE);
    }
}
void submitModal() {
    if (modalBusy) return;
    auto done = [](const wchar_t* okText) {
        return [okText](bool ok, std::wstring err) {
            modalBusy = false;
            if (ok) { closeModal(); toast(okText); }
            else { modalError = err; redraw(); }
        };
    };
    if (modal == Modal::Confirm) {
        auto act = confirmAction;
        closeModal();
        if (act) act();
    } else if (modal == Modal::Password) {
        auto a = editText(edit1), b = editText(edit2);
        auto utf = i18n::toUtf8(a);
        if (utf.size() < kMinPasswordLength) modalError = L"Use at least " + std::to_wstring(kMinPasswordLength) + L" characters.";
        else if (utf.size() > kMaxPasswordLength) modalError = L"That password is too long.";
        else if (a != b) modalError = L"The two passwords don't match.";
        else {
            modalError.clear(); modalBusy = true;
            auto d = MutJsonDoc::object();
            d.root().set("password", utf).set("requirePassword", true);
            postDirect(d, {}, done(L"Password saved"));
        }
        redraw();
    } else if (modal == Modal::AddDevice) {
        const auto address = devices::parseAddress(i18n::toUtf8(editText(edit1)));
        if (address.empty()) { modalError = L"Enter an address on your network or in your Mesh, for example 192.168.1.23."; redraw(); return; }
        closeModal();
        if (remote(address)) { toast(L"This device is already in the list"); return; }
        addRemote({address, address}, false);
    } else if (modal == Modal::Device) {
        auto name = i18n::toUtf8(editText(edit1));
        const auto address = devices::parseAddress(i18n::toUtf8(editText(edit2)));
        if (address.empty()) modalError = L"Enter an address on your network or in your Mesh, for example 192.168.1.23.";
        else if (address != managed && remote(address)) modalError = L"Another device in the list has this address.";
        if (!modalError.empty()) { redraw(); return; }
        if (auto* r = remote(managed)) {
            if (SendMessageW(edit1, EM_GETMODIFY, 0, 0)) {
                // An empty name goes back to what the device calls itself.
                r->device.renamed = name.find_first_not_of(' ') != std::string::npos;
                r->device.name = r->device.renamed ? name : !r->seen.name.empty() ? r->seen.name : r->device.address;
            }
            if (address != managed) {
                if (r->device.name == managed) r->device.name = address;
                r->device.address = address;
                r->seen = {}; r->checked = r->checking = r->opening = r->trusting = false;
                background([old = managed] { devices::forget(old); });
            }
            saveDevices();
        }
        closeModal();
        checkDevice(address);
    } else if (modal == Modal::Port) {
        const int port = _wtoi(editText(edit1).c_str());
        if (port == m.direct.port && m.direct.error.empty()) { closeModal(); return; }
        if (port < 1024 || port > 65535) { modalError = L"Enter a number between 1024 and 65535."; redraw(); return; }
        modalError.clear(); modalBusy = true;
        auto d = MutJsonDoc::object();
        d.root().set("port", port);
        postDirect(d, {}, done(L"Port changed"));
    }
}
void cancelModal() { if (!modalBusy) { auto ignore = ignoreUpdate; closeModal(); if (ignore) ignore(); } }

void placeEdit(HWND h, D2D1_RECT_F r) {
    const float s = GetDpiForWindow(wnd) / 96.0f;
    RECT now{};
    GetWindowRect(h, &now);
    MapWindowPoints(nullptr, wnd, reinterpret_cast<POINT*>(&now), 2);
    const int x = int(r.left * s), y = int(r.top * s), w = int((r.right - r.left) * s), ht = int((r.bottom - r.top) * s);
    if (now.left != x || now.top != y || now.right - now.left != w || now.bottom - now.top != ht)
        SetWindowPos(h, nullptr, x, y, w, ht, SWP_NOZORDER | SWP_NOACTIVATE);
    if (!IsWindowVisible(h)) ShowWindow(h, SW_SHOWNA);
}
void field(const wchar_t* label, HWND h, float x, float y, float w, float rightPad = 0) {
    TextOpt o; o.size = 13; o.weight = 600;
    text(label, x, y, w, 20, th.ink, o);
    auto r = box(x, y + 24, w, 40);
    const bool focused = GetFocus() == h;
    fill(r, 8, th.field);
    stroke(r, 8, focused ? th.accent : th.line, focused ? 2.0f : 1.0f);
    placeEdit(h, box(x + 12, y + 33, w - 24 - rightPad, 22));
}
void drawModal() {
    hits.clear();
    rt->FillRectangle(box(0, 0, viewW, viewH), ink(0x000000, th.dark ? .6f : .38f));
    const float w = std::min(440.0f, viewW - 40), pad = 24, inner = w - pad * 2;
    TextOpt head; head.size = 18; head.weight = 600;
    TextOpt sub; sub.size = 13.5f;
    std::wstring title = confirmTitle, body = confirmText, ok = confirmButton;
    if (modal == Modal::Password) {
        title = m.direct.passwordSet ? L"Change password" : L"Set a password";
        body = L"You'll type this on your phone, tablet or other computer to connect.";
        if (m.direct.passwordSet) body += L" Devices that are signed in now will be signed out.";
        ok = modalBusy ? L"Saving\u2026" : L"Save password";
    } else if (modal == Modal::AddDevice) {
        title = L"Add a device";
        body = L"Enter the address that LanRemote shows on the phone or computer.";
        ok = L"Add";
    } else if (modal == Modal::Device) {
        title = L"Edit device";
        body = L"Leave the name empty to use the device's own.";
        ok = L"Save";
    } else if (modal == Modal::Port) {
        title = L"Change port";
        body = L"The address you open on other devices ends with this number. Connected devices will need the new address.";
        ok = modalBusy ? L"Applying\u2026" : L"Apply";
    }
    const float bodyH = para(body, 0, 0, inner, th.muted, sub, false);
    const float errH = modalError.empty() ? 0 : para(modalError, 0, 0, inner, th.bad, sub, false) + 10;
    float h = pad + 26 + 8 + bodyH + 20 + errH + kBtnH + pad;
    if (modal == Modal::Password) h += 2 * 78 + 30;
    if (modal == Modal::Device) h += 2 * 78;
    if (modal == Modal::Port || modal == Modal::AddDevice) h += 78;
    const float x = std::floor((viewW - w) / 2), y = std::floor(std::max(16.0f, (viewH - h) / 2));
    fill(box(x - 1, y + 4, w + 2, h + 4), 16, 0x000000, .18f);
    fill(box(x, y, w, h), 14, th.card);
    stroke(box(x, y, w, h), 14, th.line);
    float cy = y + pad;
    text(title, x + pad, cy, inner, 26, th.ink, head);
    cy += 34;
    cy += para(body, x + pad, cy, inner, th.muted, sub) + 20;
    if (modal == Modal::Password) {
        field(L"New password", edit1, x + pad, cy, inner); cy += 78;
        field(L"Type it again", edit2, x + pad, cy, inner); cy += 78;
        auto c = box(x + pad, cy - 2, 18, 18);
        fill(c, 5, showPassword ? th.accentFill : th.field);
        if (!showPassword) stroke(c, 5, th.off, 1.4f); else glyph(0xE73E, c.left, c.top, 18, 18, 0xFFFFFF, 11);
        text(L"Show password", x + pad + 28, cy - 3, 200, 20, th.ink, sub);
        hit(box(x + pad, cy - 6, 140, 26), L"m.show", [] { showPassword = !showPassword; applyPasswordChar(); redraw(); });
        cy += 30;
    } else if (modal == Modal::AddDevice) {
        field(L"IP address, with a port if it is not 7575", edit1, x + pad, cy, inner); cy += 78;
    } else if (modal == Modal::Device) {
        field(L"Name", edit1, x + pad, cy, inner); cy += 78;
        field(L"IP address, with a port if it is not 7575", edit2, x + pad, cy, inner); cy += 78;
        button(x + pad, cy + errH, L"Remove", L"m.remove", Btn::Danger, [] { const auto address = managed; closeModal(); removeRemote(address); });
    } else if (modal == Modal::Port) { field(L"Port (1024 \u2013 65535)", edit1, x + pad, cy, inner); cy += 78; }
    if (errH > 0) { para(modalError, x + pad, cy - 4, inner, th.bad, sub); cy += errH; }
    const float okW = buttonWidth(ok), cancelW = buttonWidth(ignoreUpdate ? L"Ignore" : L"Cancel");
    button(x + w - pad - okW, cy, ok, L"m.ok", modal == Modal::Confirm && confirmDanger ? Btn::Danger : Btn::Primary, submitModal, !modalBusy);
    button(x + w - pad - okW - 10 - cancelW, cy, ignoreUpdate ? L"Ignore" : L"Cancel", L"m.cancel", Btn::Normal, cancelModal, !modalBusy);
}

// ---------------------------------------------------------------- page building blocks
struct Row {
    enum Kind { None, Toggle, Button } kind = None;
    std::wstring key; wchar_t icon = 0; std::wstring title, sub;
    bool on = false; std::wstring label; Btn style = Btn::Normal; Action act; bool enabled = true;
    UINT32 subColor = 0; bool mono = false;
};
float cx, cy, cw; // content cursor

void heading(const wchar_t* title, const wchar_t* sub) {
    TextOpt o; o.size = 29; o.weight = 600;
    text(title, cx, cy, cw, 34, th.ink, o);
    cy += 38;
    cy += para(sub, cx, cy, cw, th.muted) + 22;
}
void section(const wchar_t* s) {
    TextOpt o; o.size = 17; o.weight = 600;
    text(s, cx, cy, cw, 24, th.ink, o);
    cy += 34;
    rt->FillRectangle(box(cx, cy, cw, 1), ink(th.line));
}
void cardBox(float h) {
    fill(box(cx, cy, cw, h), 12, th.card);
    stroke(box(cx, cy, cw, h), 12, th.line);
}
void rows(const std::vector<Row>& list) {
    TextOpt ts; ts.size = 14.5f; ts.weight = 600;
    TextOpt ss; ss.size = 13;
    std::vector<float> hs;
    float total = 0;
    auto controlW = [](const Row& r) { return r.kind == Row::Toggle ? 44.0f : r.kind == Row::Button ? buttonWidth(r.label) : 0.0f; };
    auto textW = [&](const Row& r) { const float c = controlW(r); return cw - (r.icon ? 36 : 0) - (c > 0 ? c + 20 : 0); };
    for (auto& r : list) {
        float h = 32 + 20 + (r.sub.empty() ? 0 : 3 + para(r.sub, 0, 0, textW(r), 0, ss, false));
        hs.push_back(std::max(h, 64.0f));
        total += hs.back();
    }
    if (page == Page::About) rt->FillRectangle(box(cx, cy, cw, 1), ink(th.line));
    float y = cy;
    for (size_t i = 0; i < list.size(); ++i) {
        const auto& r = list[i];
        const float h = hs[i], tx = cx + (r.icon ? 36 : 0), c = controlW(r);
        if (i) rt->FillRectangle(box(cx, y, cw, 1), ink(th.line));
        if (r.icon) glyph(r.icon, cx, y, 22, h, th.muted, 17);
        const float subH = r.sub.empty() ? 0 : 3 + para(r.sub, 0, 0, textW(r), 0, ss, false);
        float ty = y + (h - 20 - subH) / 2;
        TextOpt t = ts; if (r.mono) t.kind = Mono;
        text(r.title, tx, ty, textW(r), 20, th.ink, t);
        if (subH > 0) para(r.sub, tx, ty + 23, textW(r), r.subColor ? r.subColor : th.muted, ss);
        if (r.kind == Row::Toggle) toggle(cx + cw - c, y + (h - 24) / 2, r.on, r.key, r.act, r.enabled);
        if (r.kind == Row::Button) button(cx + cw - c, y + (h - kBtnH) / 2, r.label, r.key, r.style, r.act, r.enabled);
        y += h;
    }
    cy += total + 24;
}
Row toggleRow(std::wstring key, wchar_t icon, std::wstring title, std::wstring sub, bool on, Action act, bool enabled = true) {
    Row r; r.kind = Row::Toggle; r.key = std::move(key); r.icon = icon; r.title = std::move(title); r.sub = std::move(sub);
    r.on = on; r.act = std::move(act); r.enabled = enabled; return r;
}
Row buttonRow(std::wstring key, wchar_t icon, std::wstring title, std::wstring sub, std::wstring label, Btn style, Action act, bool enabled = true) {
    Row r; r.kind = Row::Button; r.key = std::move(key); r.icon = icon; r.title = std::move(title); r.sub = std::move(sub);
    r.label = std::move(label); r.style = style; r.act = std::move(act); r.enabled = enabled; return r;
}
void banner(wchar_t icon, const std::wstring& title, const std::wstring& body, UINT32 color, UINT32 tint,
            const std::wstring& label = {}, const std::wstring& key = {}, Action act = {}, bool enabled = true) {
    TextOpt ts; ts.size = 14.5f; ts.weight = 600;
    TextOpt ss; ss.size = 13;
    const float bw = label.empty() ? 0 : buttonWidth(label) + 20, tw = cw - 58 - 20 - bw;
    const float bodyH = para(body, 0, 0, tw, 0, ss, false), h = 16 + 22 + bodyH + 16;
    fill(box(cx, cy, cw, h), 12, tint);
    glyph(icon, cx + 18, cy, 26, h, color, 20);
    text(title, cx + 58, cy + 15, tw, 20, th.ink, ts);
    para(body, cx + 58, cy + 38, tw, th.ink, ss);
    if (!label.empty()) button(cx + cw - 20 - (bw - 20), cy + (h - kBtnH) / 2, label, key, Btn::Primary, std::move(act), enabled);
    cy += h + 16;
}
std::wstring duration(int64_t s) {
    if (s < 60) return L"just now";
    if (s < 3600) return std::to_wstring(s / 60) + L" min";
    return std::to_wstring(s / 3600) + L" h " + std::to_wstring(s / 60 % 60) + L" min";
}

// ---------------------------------------------------------------- pages
void drawQr(const std::string& url, float x, float y, float size) {
    static std::string cached;
    static uint8_t code[MINIQR_BUF_LEN];
    if (cached != url) {
        cached = url;
        if (!miniqr_encode(reinterpret_cast<const uint8_t*>(url.data()), url.size(), code)) code[0] = 0;
    }
    fill(box(x, y, size, size), 10, 0xFFFFFF);
    if (!th.dark) stroke(box(x, y, size, size), 10, th.line);
    const int n = miniqr_getSize(code);
    if (n <= 0) return;
    const float s = GetDpiForWindow(wnd) / 96.0f, cell = std::max(1.0f, std::floor((size - 20) * s / n)) / s;
    const float ox = std::round((x + (size - cell * n) / 2) * s) / s, oy = std::round((y + (size - cell * n) / 2) * s) / s;
    rt->SetAntialiasMode(D2D1_ANTIALIAS_MODE_ALIASED);
    ink(0x111111);
    for (int j = 0; j < n; ++j) for (int i = 0; i < n; ++i)
        if (miniqr_getModule(code, i, j)) rt->FillRectangle(box(ox + i * cell, oy + j * cell, cell, cell), brush.Get());
    rt->SetAntialiasMode(D2D1_ANTIALIAS_MODE_PER_PRIMITIVE);
}
const Address* currentAddress() {
    auto& list = m.direct.addresses;
    for (auto& a : list) if (i18n::toUtf8(a.address) == selectedAddress) return &a;
    return list.empty() ? nullptr : &list.front();
}

void pageDashboard() {
    auto& d = m.direct;
    const bool needPw = d.requirePassword && !d.passwordSet, noNet = d.addresses.empty(), bad = !d.error.empty();
    const bool closed = !d.lanEnabled && !d.meshEnabled;
    const bool ready = d.enabled && !needPw && !noNet && !bad && !closed;
    TextOpt large; large.size = 30; large.weight = 600;
    TextOpt label; label.size = 14; label.weight = 600;
    TextOpt detail; detail.size = 13;
    text(m.name.empty() ? i18n::toWide(deviceName()) : m.name, cx, cy, cw - 210, 42, th.ink, large);
    text(L"Remote access", cx + cw - 174, cy, 120, 42, th.ink, label);
    toggle(cx + cw - 44, cy + 9, d.enabled, L"d.master", flip("enabled", d.enabled));
    cy += 46;
    const auto status = !d.enabled || closed ? L"Access is off" : bad ? L"Connection error" : noNet ? L"Offline" :
                        needPw ? L"Setup required" : m.devices.empty() ? L"Ready to connect" : L"Sharing this screen";
    rt->FillEllipse({{cx + 5, cy + 10}, 4, 4}, ink(ready ? th.good : bad ? th.bad : d.enabled ? th.warn : th.off));
    text(status, cx + 18, cy, cw - 24, 20, th.muted);
    cy += 46;
    if (!d.enabled)
        banner(0xE7E8, L"Remote access is off", L"Turn on remote access above to connect from another device.", th.muted, th.hover,
               L"", L"", {});
    else if (bad)
        banner(0xE7BA, L"Remote access couldn't start", d.error, th.bad, th.badTint, L"Change port", L"d.port", openPort);
    else if (closed)
        banner(0xE7E8, L"Nobody can connect: turn on local network or Mesh access.", L"", th.warn, th.warnTint);
    else if (!d.lanEnabled)
        banner(0xE701, L"Local network access is off.", L"", th.muted, th.hover);
    else if (noNet)
        banner(0xE701, L"No network connection", L"Connect this PC to Wi-Fi or Ethernet.", th.warn, th.warnTint, L"", L"", {});
    if (d.enabled && needPw)
        banner(0xE72E, L"Set your connection password", L"Use this password to sign in from your other devices.",
               th.accent, th.tint, L"Set password", L"d.pw", openPassword);

    if (d.enabled && !m.firewallOpen)
        banner(0xE7BA, L"Windows Firewall may be blocking other devices", L"Allow LanRemote once so phones and computers on your network can reach this PC.",
               th.warn, th.warnTint, elevatedBusy ? L"Waiting\u2026" : L"Allow access", L"d.fw", allowFirewall, !elevatedBusy);
    if (d.enabled && !d.requirePassword)
        banner(0xE785, L"Connecting without a password", L"Anyone on your network can see and control this PC.", th.warn, th.warnTint,
               L"Turn on password", L"d.reqpw", [&d] { if (d.passwordSet) setFlag("requirePassword", d.requirePassword, true); else openPassword(); });

    if (d.enabled && !noNet && !bad && !closed) {
        auto* a = currentAddress();
        const std::wstring url = a->url;
        const bool many = d.addresses.size() > 1;
        const size_t shown = std::min<size_t>(d.addresses.size(), 4);
        const float qr = cw < 590 ? 140.0f : 164.0f;
        const float pad = cw < 590 ? 20.0f : 28.0f;
        const float h = qr + 2 * pad;
        const float left = cx + pad, qrX = cx + cw - pad - qr;
        const float lw = qrX - left - 24;
        const float center = cy + h / 2;
        fill(box(cx, cy, cw, h), 14, th.dark ? 0x16333A : 0x12343C);
        glyph(0xE701, left, center - 77, 18, 22, 0x81DFCC, 15);
        text(a->label, left + 26, center - 77, lw - 26, 22, 0xB1DAD6, label);
        TextOpt mono; mono.kind = Mono; mono.weight = 600; mono.size = 25;
        while (mono.size > 13 && textWidth(url, mono) > lw) mono.size -= 1;
        text(url, left, center - 48, lw, 34, 0xFFFFFF, mono);
        text(L"Scan the QR code or open this address.", left, center - 9, lw, 22, 0xC4DAD9, detail);
        const float by = center + 34;
        const float bw = buttonWidth(L"Copy address", 0xE8C8);
        const auto copy = box(left, by, bw, kBtnH);
        fill(copy, 7, hot(L"d.copy") ? 0xACF2E5 : 0x7DE3CE);
        glyph(0xE8C8, left + 13, by, 18, kBtnH, 0x0F332F, 15);
        text(L"Copy address", left + 38, by, bw - 40, kBtnH, 0x0F332F, label);
        hit(copy, L"d.copy", copier(url));
        const auto open = box(left + bw + 10, by, 112, kBtnH);
        if (hot(L"d.open")) fill(open, 7, 0x30515A);
        stroke(open, 7, 0x52777B);
        glyph(0xE8A7, open.left + 12, by, 16, kBtnH, 0xE2F4F2, 14);
        text(L"Open here", open.left + 36, by, 76, kBtnH, 0xF2FBFA, label);
        hit(open, L"d.open", [url] { ShellExecuteW(nullptr, L"open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL); });
        drawQr(i18n::toUtf8(url), qrX, cy + pad, qr);
        cy += h + 24;
        if (many) {
            section(L"Choose a network address");
            for (size_t i = 0; i < shown; ++i) {
                const auto& ad = d.addresses[i];
                const std::wstring key = L"d.addr" + std::to_wstring(i);
                const bool sel = &ad == a;
                const auto r = box(cx, cy, cw, 38);
                if (hot(key)) fill(r, 5, th.hover);
                rt->DrawEllipse({{cx + 12, cy + 19}, 7, 7}, ink(sel ? th.accent : th.off), 1.6f);
                if (sel) rt->FillEllipse({{cx + 12, cy + 19}, 4, 4}, ink(th.accent));
                mono.size = 14;
                text(ad.address, cx + 34, cy, 160, 38, th.ink, mono);
                text(ad.label, cx + 204, cy, cw - 204, 38, th.muted);
                hit(r, key, [id = i18n::toUtf8(ad.address)] { selectedAddress = id; redraw(); });
                cy += 38;
            }
            cy += 20;
        }
        section(L"Session controls");
        rows({
            toggleRow(L"d.input", 0xE962, L"Mouse and keyboard", d.allowInput ? L"Connected devices can control this PC." : L"Remote input is off.",
                      d.allowInput, flip("allowInput", d.allowInput)),
            buttonRow(L"d.security", 0xE72E, L"Security", d.requirePassword ? (needPw ? L"Waiting for a password." : L"Password required for new devices.") : L"Anyone on the network can connect.",
                      L"Manage", Btn::Normal, [] { page = Page::Security; scrollY = 0; redraw(); })
        });
    }

    section(L"Control other devices");
    rows({buttonRow(L"d.remotes", 0xE8EA, L"Phones and computers", L"Use your phone or another PC in a window on this one.",
        L"Devices", Btn::Normal, [] { page = Page::Devices; scrollY = 0; watchDevices(true); redraw(); })});

    section(L"Connected devices");
    if (m.devices.empty()) {
        glyph(0xE8EA, cx, cy, 22, 60, th.muted, 17);
        text(L"No devices connected", cx + 36, cy, cw - 36, 60, th.muted);
        cy += 64;
    } else {
        std::vector<Row> list;
        for (auto& dev : m.devices) {
            std::wstring info = dev.state == "connected" || dev.seconds > 0 ? L"Connected " + duration(dev.seconds) : L"Connecting\u2026";
            if (dev.width > 0) info += L"  \u00B7  " + std::to_wstring(dev.width) + L"\u00D7" + std::to_wstring(dev.height);
            if (dev.fps > 0) info += L"  \u00B7  " + std::to_wstring(dev.fps) + L" fps";
            auto id = dev.id;
            list.push_back(buttonRow(L"kick." + i18n::toWide(id), 0xE8EA, dev.owner, info, L"Disconnect", Btn::Danger, [id] {
                auto b = MutJsonDoc::object(); b.root().set("id", id);
                postLocal(L"POST", L"/api/kick", b.dump(), L"Device disconnected");
            }));
        }
        rows(list);
        if (m.devices.size() > 1) {
            cy -= 12;
            button(cx, cy, L"Disconnect all", L"d.kickall", Btn::Danger, [] { postLocal(L"POST", L"/api/kick", R"({"all":true})", L"All devices disconnected"); });
            cy += kBtnH + 24;
        }
    }
}

void manageTrust(std::string action, std::string id = {}) {
    auto b = MutJsonDoc::object();
    b.root().set("action", action).set("id", id);
    postLocal(L"POST", L"/api/trust/manage", b.dump(),
              action == "approve" ? L"Device trusted" : action == "revoke" ? L"Trust revoked" : L"");
}
Action trustAction(std::string action, std::string id = {}) { return [=] { manageTrust(action, id); }; }

std::wstring deviceCode(const std::string& id) {
    auto code = i18n::toWide(id.substr(0, 12));
    for (auto& c : code) if (c >= L'a' && c <= L'f') c -= 32;
    if (code.size() == 12) { code.insert(8, L" "); code.insert(4, L" "); }
    return code;
}

void deviceRow(const devices::Device& d, const std::wstring& status, UINT32 dot, bool saved, const wchar_t* label, Btn style, Action act) {
    TextOpt name; name.size = 14.5f; name.weight = 600;
    TextOpt detail; detail.size = 13;
    constexpr float h = 72;
    const auto key = i18n::toWide(d.address);
    const float bw = buttonWidth(label), more = saved ? 44.0f : 0.0f, w = cw - 56 - bw - more - 16;
    fill(box(cx, cy + 14, 44, 44), 11, th.tint);
    glyph(d.phone ? 0xE8EA : 0xE977, cx, cy + 14, 44, 44, th.accent, 20);
    text(i18n::toWide(d.name), cx + 58, cy + 15, w, 20, th.ink, name);
    rt->FillEllipse({{cx + 62, cy + 48}, 4, 4}, ink(dot));
    text(status, cx + 74, cy + 38, w - 16, 20, th.muted, detail);
    button(cx + cw - bw - more, cy + 18, label, L"dev.open." + key, style, std::move(act));
    if (saved) {
        const auto r = box(cx + cw - 36, cy + 18, 36, kBtnH);
        if (hot(L"dev.more." + key)) fill(r, 8, th.hover);
        glyph(0xE712, r.left, r.top, 36, kBtnH, th.muted, 16);
        hit(r, L"dev.more." + key, [address = d.address] { manageRemote(address); });
    }
    rt->FillRectangle(box(cx, cy + h - 1, cw, 1), ink(th.line));
    cy += h;
}
void pageDevices() {
    const float top = cy, bw = buttonWidth(L"Add device", 0xE710);
    heading(L"Devices", L"Use your phones and other computers from this PC.");
    button(cx + cw - bw, top + 2, L"Add device", L"dev.add", Btn::Normal, openAddDevice, true, 0xE710);
    TextOpt hint; hint.size = 13.5f;
    section(L"My devices");
    if (remotes.empty()) { text(L"None yet. Add one that is nearby, or enter its address.", cx, cy, cw, 60, th.muted, hint); cy += 60; }
    for (size_t i = 0; i < remotes.size(); ++i) {
        const auto& r = remotes[i];
        const auto address = r.device.address;
        const auto plain = i18n::toWide(address.ends_with(":7575") ? address.substr(0, address.size() - 5) : address);
        const bool online = r.seen.state == devices::Hello::Online, untrusted = r.seen.state == devices::Hello::Untrusted,
                   downgraded = r.seen.state == devices::Hello::Downgraded;
        auto status = plain + L"  \u00B7  " + (r.trusting ? L"Getting its certificate\u2026" : r.opening ? L"Connecting\u2026" : !r.checked ? L"Checking\u2026"
            : online ? L"Online" : untrusted ? L"Needs your trust" : downgraded ? L"No longer uses HTTPS" : L"Offline");
        if (r.checked && (online || untrusted) && r.seen.https) status += L"  \u00B7  HTTPS";
        if (isMeshIP(address.substr(0, address.find(':')))) status += L"  \u00B7  Mesh";
        // Only phones hand out their certificate. A computer's comes from its owner.
        if (untrusted && r.device.phone) deviceRow(r.device, status, th.warn, true, L"Trust", Btn::Primary, [address] { trustRemote(address); });
        else deviceRow(r.device, status, online ? th.good : untrusted || downgraded ? th.warn : th.off, true, L"Open", online ? Btn::Primary : Btn::Normal, [address] { openRemote(address); });
    }
    cy += 26;
    section(L"Nearby");
    size_t shown = 0;
    for (size_t i = 0; i < nearby.size(); ++i) {
        const auto d = nearby[i];
        if (remote(d.address)) continue;
        ++shown;
        deviceRow(d, i18n::toWide(d.address) + L"  \u00B7  " + (d.phone ? L"Phone" : L"Computer"), th.good, false, L"Add", Btn::Normal, [d] { addRemote(d, true); });
    }
    if (!shown) {
        text(searching && !searched ? L"Looking for phones and computers\u2026" : L"Nothing else found. LanRemote must be on there, in the same network.", cx, cy, cw - 130, 60, th.muted, hint);
        const float w = buttonWidth(L"Search again");
        button(cx + cw - w, cy + 12, L"Search again", L"dev.search", Btn::Ghost, [] { watchDevices(true); }, !searching);
        cy += 60;
    }
    cy += 24;
}

void pageSecurity() {
    auto& d = m.direct;
    heading(L"Security", L"Choose who can connect and what they're allowed to do.");
    section(L"Sign-in");
    rows({
        buttonRow(L"s.pw", 0xE72E, L"Connection password", d.passwordSet ? L"A password is set. You'll be asked for it on new devices." : L"No password yet. Nobody can connect until you set one.",
                  d.passwordSet ? L"Change" : L"Set password", d.passwordSet ? Btn::Normal : Btn::Primary, openPassword),
        toggleRow(L"s.req", 0xE8D7, L"Require a password", d.requirePassword ? L"Recommended. Devices must sign in before they see your screen." : L"Off: anyone on your network can control this PC.",
                  d.requirePassword, [&d] {
                      if (!d.requirePassword) { if (d.passwordSet) setFlag("requirePassword", d.requirePassword, true); else openPassword(); return; }
                      confirm(L"Turn off the password?", L"Anyone connected to your network, including guests on your Wi-Fi, will be able to see and control this PC.",
                              L"Turn off password", true, [&d] { setFlag("requirePassword", d.requirePassword, false); });
                  }),
        buttonRow(L"s.out", 0xF3B1, L"Sign out all devices", L"Ends current sessions. Trusted devices can sign in again.", L"Sign out all", Btn::Danger, [] {
            confirm(L"Sign out all devices?", L"All sessions will end. Trusted devices keep their approval.", L"Sign out all", true, [] {
                auto b = MutJsonDoc::object(); b.root().set("signOutAll", true);
                postDirect(b, L"All devices signed out");
            });
        }),
    });
    section(L"Trusted devices");
    std::vector<Row> devices;
    if (d.pairSeconds && d.pairingMesh) {
        devices.push_back(buttonRow(L"trust.remote", 0xE753, L"Pairing over Mesh", L"Review the request on the Cloudflare Mesh page.",
            L"Review", Btn::Normal, [] { page = Page::Mesh; scrollY = 0; redraw(); }));
    } else if (!d.pairSeconds) {
        const bool ready = d.enabled && d.lanEnabled && d.passwordSet && d.requirePassword;
        devices.push_back(buttonRow(L"trust.begin", 0xE8EA, L"Add trusted device",
            !d.lanEnabled ? L"Turn on local network access first. Use the Mesh page to pair over Mesh." :
            !ready ? L"Enable remote access and require a password first." :
            !m.devices.empty() ? L"Disconnect all viewers before pairing." : L"Allow a phone or browser to connect without a password.",
            L"Add device", Btn::Primary, trustAction("begin"), ready && m.devices.empty()));
    } else {
        devices.push_back(buttonRow(L"trust.stop", 0xE823, L"Pairing open for " + std::to_wstring(d.pairSeconds) + L"s",
            L"Choose Pair with PC on the sign-in screen. Viewing is paused.", L"Cancel", Btn::Normal, trustAction("cancel")));
        if (!d.pending.id.empty()) {
            auto code = deviceCode(d.pending.id);
            devices.push_back(buttonRow(L"trust.approve", 0xE73E, L"Match code  " + code, d.pending.name, L"Review", Btn::Primary,
                [id=d.pending.id, code] {
                    confirm(L"Trust this device?", L"Only approve if " + code + L" appears on your device. It will be able to connect without the password.",
                            L"Approve", false, trustAction("approve", id));
                }));
        }
    }
    for (const auto& item : d.trusted) {
        auto code = deviceCode(item.id);
        devices.push_back(buttonRow(L"trust." + code, 0xE8EA, item.name, code, L"Revoke", Btn::Danger,
            [id=item.id, code] {
                confirm(L"Revoke trust?", L"Disconnect sessions signed in with " + code + L" and require the password next time.",
                        L"Revoke", true, trustAction("revoke", id));
            }));
    }
    rows(devices);
    section(L"Device permissions");
    rows({
        toggleRow(L"s.input", 0xE962, L"Control mouse and keyboard", d.allowInput ? L"Devices can click and type on this PC." : L"View only: devices can watch but not control.", d.allowInput,
                  flip("allowInput", d.allowInput)),
        toggleRow(L"s.clip", 0xE77F, L"Share the clipboard", L"Copy on one device and paste on the other.", d.allowClipboard, flip("allowClipboard", d.allowClipboard)),
        toggleRow(L"s.files", 0xE8B7, L"Transfer files", L"Send files to this PC and download from it.", d.allowFiles, flip("allowFiles", d.allowFiles)),
    });
}

void pageMesh() {
    auto& d = m.direct;
    const bool ready = d.requirePassword && d.passwordSet && d.enabled;
    const bool idle = m.devices.empty();
    heading(L"Cloudflare Mesh", L"Control remote access for phones and browsers.");
    section(L"Connection");
    rows({
        toggleRow(L"mesh.on", 0xE753, L"Allow Mesh connections",
            !ready ? L"Enable access and require a password in Security first." :
            d.meshEnabled ? L"Turn off to end all Mesh sessions immediately." : L"Allow connections through Cloudflare One.",
            d.meshEnabled, flip("meshEnabled", d.meshEnabled), d.meshEnabled || (ready && idle)),
        toggleRow(L"mesh.password", 0xE72E, L"Allow password sign-in",
            d.meshPassword ? L"Turning this off ends current Mesh sessions." : L"Let unpaired Mesh viewers use the PC password.",
            d.meshPassword, [&d] {
                if (d.meshPassword) setFlag("meshPassword", d.meshPassword, false);
                else confirm(L"Allow Mesh password sign-in?",
                    L"Anyone on Mesh who can reach this PC and knows your password can connect, even with a revoked key. Use a strong unique password and HTTPS.",
                    L"Allow", false, [&d] { setFlag("meshPassword", d.meshPassword, true); });
            }, d.meshPassword || (d.meshEnabled && idle)),
        d.meshUrl.empty() ?
            buttonRow(L"mesh.help", 0xE968, L"Connect Cloudflare One", L"Enroll the PC and phone in the same team. Use the default Mesh range.",
                L"Setup guide", Btn::Normal, [] {
                    ShellExecuteW(nullptr, L"open", L"https://developers.cloudflare.com/cloudflare-one/setup/replace-vpn/device-to-device/", nullptr, nullptr, SW_SHOWNORMAL);
                }) :
            buttonRow(L"mesh.copy", 0xE968, d.meshUrl, L"Open in a browser or add this address in the Android app.",
                L"Copy", Btn::Normal, copier(d.meshUrl))
    });
    section(L"Pair over Mesh");
    if (d.pairSeconds && d.pairingMesh) {
        std::vector<Row> requests;
        requests.push_back(buttonRow(L"mesh.cancel", 0xE823, L"Pairing open for " + std::to_wstring(d.pairSeconds) + L"s",
            L"Select Pair with PC in the browser or app. Viewing is paused.", L"Cancel", Btn::Normal, trustAction("cancel")));
        if (!d.pending.id.empty()) {
            auto code = deviceCode(d.pending.id);
            requests.push_back(buttonRow(L"mesh.review", 0xE73E, L"Match code  " + code, d.pending.name, L"Review", Btn::Primary,
                [id=d.pending.id, code] {
                    confirm(L"Trust this device over Mesh?", L"Approve only if " + code + L" matches. This grants password-free local and Mesh access.",
                            L"Approve", false, trustAction("approveMesh", id));
                }));
        }
        rows(requests);
    } else {
        rows({buttonRow(L"mesh.begin", 0xE8EA, L"Add a phone or browser",
            !idle ? L"Disconnect viewers first." : d.pairSeconds ? L"Finish local pairing in Security first." :
            L"Open a two-minute window and compare codes here.", L"Pair device", Btn::Primary,
            trustAction("beginMesh"), ready && idle && d.meshEnabled && !d.pairSeconds)});
    }
    section(L"Remote permissions");
    auto permission = [](bool allowed, const wchar_t* detail) -> std::wstring {
        return allowed ? detail : L"Blocked for all connections in Security.";
    };
    rows({
        toggleRow(L"mesh.input", 0xE962, L"Mouse and keyboard", permission(d.allowInput,L"Leave off for view-only access."), d.meshInput,
            flip("meshInput", d.meshInput), d.meshInput || (idle && d.allowInput)),
        toggleRow(L"mesh.audio", 0xE767, L"PC sound", L"Turning off sound ends current Mesh sessions.", d.meshAudio,
            flip("meshAudio", d.meshAudio), d.meshAudio || idle),
        toggleRow(L"mesh.clip", 0xE77F, L"Clipboard", permission(d.allowClipboard,L"Allow clipboard sharing over Mesh."), d.meshClipboard,
            flip("meshClipboard", d.meshClipboard), d.meshClipboard || (idle && d.allowClipboard)),
        toggleRow(L"mesh.files", 0xE8B7, L"File transfers", permission(d.allowFiles,L"Allow uploads and downloads over Mesh."), d.meshFiles,
            flip("meshFiles", d.meshFiles), d.meshFiles || (idle && d.allowFiles))
    });
    section(L"Device access");
    if (!idle) { Row r; r.title = L"Disconnect viewers before granting more access."; rows({r}); }
    std::vector<Row> devices;
    for (const auto& item : d.trusted) {
        auto code = deviceCode(item.id);
        devices.push_back(toggleRow(L"mesh." + code, 0xE8EA, item.name, code + (item.mesh ? L"   Allowed" : L"   Local only"), item.mesh,
            [id=item.id, code, on=item.mesh] {
                if (on) manageTrust("blockMesh", id);
                else confirm(L"Allow remote access?", L"The device with code " + code + L" can connect over Mesh with the permissions above.",
                             L"Allow", false, trustAction("grantMesh", id));
            }, item.mesh || (ready && idle)));
    }
    if (devices.empty()) devices.push_back(buttonRow(L"mesh.pair", 0xE72E, L"No approved devices yet",
        L"Pair above or add a local device in Security.", L"Security", Btn::Normal, [] { page = Page::Security; scrollY = 0; redraw(); }));
    rows(devices);
}

void pageNetwork() {
    auto& d = m.direct;
    heading(L"Network", L"How other devices find and reach this PC.");
    if (!d.error.empty()) banner(0xE7BA, L"Remote access couldn't start", d.error, th.bad, th.badTint, L"Change port", L"n.fix", openPort);
    section(L"Connection");
    rows({
        toggleRow(L"n.lan", 0xE968, L"Local network access",
                  d.lanEnabled ? L"Devices on this network can connect." : L"Off. Only Cloudflare Mesh can be used, if it is on.",
                  d.lanEnabled, flip("lanEnabled", d.lanEnabled)),
        buttonRow(L"n.port", 0xE839, L"Port " + std::to_wstring(d.port), L"Changing the port also changes the connection address.", L"Change", Btn::Normal, openPort),
        toggleRow(L"n.disc", 0xE701, L"Network discovery", L"Show this PC under Nearby devices in LanRemote.", d.discoverable,
                  flip("discoverable", d.discoverable)),
        m.firewallOpen ? [] { Row r; r.icon = 0xEA18; r.title = L"Windows Firewall"; r.sub = L"LanRemote is allowed."; return r; }()
                       : buttonRow(L"n.fw", 0xEA18, L"Windows Firewall", L"Other devices may be blocked until you allow LanRemote.", elevatedBusy ? L"Waiting\u2026" : L"Allow access",
                                   Btn::Primary, allowFirewall, !elevatedBusy),
    });
    section(L"Encryption");
    rows({
        toggleRow(L"n.lanHttps", 0xE72E, L"Require HTTPS on LAN",
            d.lanHttps ? L"Use the HTTPS address on Wi-Fi and Ethernet." : L"Local connections use unencrypted HTTP.",
            d.lanHttps, flip("lanHttps", d.lanHttps), m.devices.empty()),
        toggleRow(L"n.meshHttps", 0xE72E, L"Require HTTPS on Mesh",
            d.meshHttps ? L"Use the HTTPS address through Cloudflare One." : L"Mesh connections use HTTP inside the tunnel.",
            d.meshHttps, flip("meshHttps", d.meshHttps), m.devices.empty())
    });
    if (d.lanHttps || d.meshHttps) {
        rows({
            buttonRow(L"n.cert", 0xE896, L"Public CA certificate", L"Transfer this file privately. Verify SHA-256 before installation.",
                L"Export", Btn::Normal, [] {
                    auto url = L"http://127.0.0.1:" + std::to_wstring(kLocalControlPort) + L"/lanremote-ca.crt";
                    ShellExecuteW(nullptr, L"open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
                }, !d.fingerprint.empty()),
            buttonRow(L"n.fingerprint", 0xE8C8, L"SHA-256 fingerprint", d.fingerprint.substr(0, 16) + L" ...",
                L"Copy full", Btn::Normal, copier(d.fingerprint, L"Fingerprint copied"), !d.fingerprint.empty()),
            buttonRow(L"n.renew", 0xE72C, L"Replace certificate", L"Renew after 180 days or when a PC address changes.",
                L"Replace", Btn::Normal, [] {
                    confirm(L"Replace certificate?", L"Remove the previous CA from viewers and install the new one to reconnect.",
                        L"Replace", true, [] {
                            auto doc = MutJsonDoc::object();
                            doc.root().set("renewCertificate", true);
                            postDirect(doc);
                        });
                }, m.devices.empty())
        });
    }
    section(L"Network addresses");
    if (d.addresses.empty()) { cardBox(64); text(L"Not connected to a network.", cx + 20, cy, cw - 40, 64, th.muted); cy += 88; return; }
    std::vector<Row> list;
    for (size_t i = 0; i < d.addresses.size(); ++i) {
        auto& a = d.addresses[i];
        auto r = buttonRow(L"n.a" + std::to_wstring(i), 0, a.url, a.label, L"Copy", Btn::Normal, copier(a.url));
        r.mono = true;
        list.push_back(r);
    }
    rows(list);
}

void installDriver() {
    vddBusy = true;
    vddStage = L"Downloading the driver\u2026";
    redraw();
    HWND owner = wnd;
    background([owner] {
        auto res = vdd::downloadAndInstallDriver(owner, 1920, 1080, true, [](const std::string& stage) {
            std::wstring s = stage == "downloading" ? L"Downloading the driver\u2026" : stage == "verifying" ? L"Checking the download\u2026" : L"Installing\u2026";
            post([s] { vddStage = s; redraw(); });
        });
        post([res] {
            vddBusy = false;
            if (res.ok) toast(L"Virtual display added");
            else if (!res.cancelled) toast(res.error.empty() ? L"Could not install the virtual display." : i18n::toWide(res.error), true);
            refresh();
            redraw();
        });
    });
}
void pageDisplay() {
    heading(L"Display", L"Screens you can view from other devices.");
    section(L"Monitors");
    std::vector<Row> list;
    bool hasVirtual = false;
    for (auto& s : m.screens) {
        Row r;
        r.icon = 0xE7F4;
        r.title = s.name;
        r.sub = std::to_wstring(s.width) + L" \u00D7 " + std::to_wstring(s.height);
        if (s.hz > 0) r.sub += L"  \u00B7  " + std::to_wstring(s.hz) + L" Hz";
        if (s.primary) r.sub += L"  \u00B7  Main display";
        hasVirtual |= s.isVirtual;
        list.push_back(r);
    }
    if (list.empty()) { Row r; r.icon = 0xE7F4; r.title = L"No screens detected"; r.sub = L"Add a virtual display to use this PC without a monitor."; list.push_back(r); }
    rows(list);
    section(L"Virtual display");
    const std::wstring sub = vddBusy ? vddStage : hasVirtual ? L"An extra screen that exists only for remote viewing." :
        L"An extra screen for remote viewing. Useful when no monitor is plugged in.";
    rows({hasVirtual ? buttonRow(L"v.rm", 0xE7F4, L"Virtual display is on", sub, L"Remove", Btn::Danger, [] { postLocal(L"DELETE", L"/api/displays/virtual", {}, L"Virtual display removed"); })
                     : buttonRow(L"v.add", 0xE710, L"Add a virtual display", sub, vddBusy ? L"Working\u2026" : L"Add", Btn::Normal, [] {
                           if (m.vddInstalled) { postLocal(L"POST", L"/api/displays", R"({"width":1920,"height":1080})", L"Virtual display added"); return; }
                           confirm(L"Download the display driver?",
                                   L"This needs the open-source Virtual Display Driver, downloaded once from GitHub. It's the only time LanRemote uses the internet. Windows will ask for permission.",
                                   L"Download and install", false, installDriver);
                       }, !vddBusy)});
}

void pageGeneral() {
    heading(L"General", L"Startup and how LanRemote runs on this PC.");
    section(L"Startup");
    rows({
        toggleRow(L"g.auto", 0xE7E8, L"Start with Windows", L"LanRemote starts in the background when you sign in.", m.autostart, [] {
            m.autostart = !m.autostart;
            auto b = MutJsonDoc::object(); b.root().set("launchAtLogin", m.autostart);
            postLocal(L"POST", L"/api/settings", b.dump(), {});
            redraw();
        }),
        toggleRow(L"g.unlock", 0xE785, L"Use the lock screen and admin prompts", elevatedBusy ? L"Waiting for Windows\u2026" :
                  L"Runs as a Windows service so you can connect before signing in. Windows will ask for permission.", m.remoteUnlock, [] {
            const bool on = !m.remoteUnlock;
            elevated(on ? L"--install-service" : L"--uninstall-service", [on](DWORD code) {
                if (code == 0) { m.remoteUnlock = on; launch(L"--tray"); }
                else if (code != ERROR_CANCELLED) toast(L"Windows could not change the service.", true);
            });
        }, !elevatedBusy),
    });
    section(L"Application");
    rows({buttonRow(L"g.quit", 0xE711, L"Quit LanRemote", L"Stops remote access until you open LanRemote again.", L"Quit", Btn::Danger, [] {
        confirm(L"Quit LanRemote?", m.devices.empty() ? L"Other devices won't be able to connect until you open it again." : L"Connected devices will be disconnected.",
                L"Quit", true, [] {
                    if (HWND host = FindWindowW(L"LanRemoteHost", nullptr)) PostMessageW(host, WM_CLOSE, 0, 0);
                    DestroyWindow(wnd);
                });
    })});
}

bool updating = false;
void fetchUpdate(updates::Release release) {
    updating = true;
    toast(L"Downloading and checking the update…");
    background([release] {
        auto file = updates::download(release);
        post([file, release] {
            updating = false;
            if (file.empty()) { toast(L"Could not download or verify the update.", true); return; }
            if (!release.setup || !m.devices.empty() || modal != Modal::None) {
                ShellExecuteW(wnd, L"open", fs::parentPath(file).c_str(), nullptr, nullptr, SW_SHOWNORMAL);
                toast(L"Update saved in Downloads. Disconnect viewers before updating.");
                return;
            }
            confirm(L"Open Windows setup?", L"The SHA-256 checksum matches GitHub. Setup is unsigned. Close remote sessions before installing.", L"Open setup", false, [file, release] {
                if (!m.devices.empty()) { toast(L"Disconnect viewers first.", true); return; }
                background([file, release] {
                    bool verified = appinfo::computeFileSha256(file)==release.hash;
                    post([file, verified] {
                        if (!verified || !m.devices.empty() ||
                            reinterpret_cast<INT_PTR>(ShellExecuteW(wnd,L"open",file.c_str(),nullptr,nullptr,SW_SHOWNORMAL))<=32)
                            toast(L"Setup could not start. Check Downloads and active viewers.",true);
                    });
                });
            });
        });
    });
}

void checkUpdate(bool manual) {
    if (updating || (!manual && (modal != Modal::None || !m.devices.empty() || !updates::due()))) return;
    updating = true;
    if (manual) toast(L"Checking GitHub for updates…");
    background([manual] {
        auto r=updates::latest();
        post([manual,r] {
            updating=false;
            if (!r.valid) { if (manual) toast(L"Could not check GitHub. Try again later.",true); return; }
            if (modal != Modal::None || (!manual && !m.devices.empty())) return;
            auto now=std::time(nullptr);
            updates::save(L"Checked",now);
            if (!r.newer) { if (manual) toast(L"LanRemote is up to date."); return; }
            auto ignored=updates::read(r.version.c_str());
            if (!manual && ignored>now && ignored<=now+7*updates::day) return;
            confirm(L"LanRemote "+r.version+L" is available",
                std::wstring(r.setup?L"Download Windows setup":L"Download the portable ZIP")+
                L" from GitHub? Ignore pauses reminders for this version for 7 days.",L"Download",false,[r]{fetchUpdate(r);});
            ignoreUpdate=[r]{updates::save(r.version.c_str(),std::time(nullptr)+7*updates::day);};
        });
    });
}

void pageAbout() {
    heading(L"About", L"App details and connection information.");
    const auto version = i18n::toWide(appinfo::currentVersion());
    const std::wstring architecture = sizeof(void*) == 8 ? L"x64 (64-bit)" : L"x86 (32-bit)";
    std::wstring details = L"Version " + version + L"  \u00B7  Windows " + architecture;
    if (!m.version.empty() && m.version != version) details += L"  \u00B7  Host " + m.version;
    Row p; p.icon = 0xEA18; p.title = L"Connections";
    p.sub = L"Local access works without a VPN. Mesh uses Cloudflare One. Enable HTTPS in Network to encrypt sign-in.";
    rows({buttonRow(L"a.version", 0xE946, L"LanRemote", details, L"Copy details", Btn::Normal,
                    copier(L"LanRemote  " + details, L"App details copied")),
          buttonRow(L"a.update", 0xE72C, L"Software updates", L"Checks GitHub daily. Manual checks include ignored versions.",
                    updating ? L"Checking…" : L"Check for updates", Btn::Primary, [] { checkUpdate(true); }, !updating),
          buttonRow(L"a.repo", 0xE774, L"Project repository", L"github.com/rupom365/LanRemote", L"Open GitHub", Btn::Normal,
                    [] { ShellExecuteW(wnd,L"open",updates::repo,nullptr,nullptr,SW_SHOWNORMAL); }),
          p, buttonRow(L"a.src", 0xE8A5, L"Open-source licence", L"AGPL-3.0. Based on TailRemote by Lewis Orton and contributors.", L"Original project", Btn::Normal,
                          [] { ShellExecuteW(nullptr, L"open", L"https://github.com/LewisOrton/tailremote", nullptr, nullptr, SW_SHOWNORMAL); })});
}

void pageOffline() {
    const float mid = std::max(60.0f, viewH / 2 - 120);
    TextOpt big; big.size = 22; big.weight = 600; big.align = DWRITE_TEXT_ALIGNMENT_CENTER;
    TextOpt sub; sub.align = DWRITE_TEXT_ALIGNMENT_CENTER;
    fill(box(cx + cw / 2 - 34, mid, 68, 68), 34, th.hover);
    glyph(0xE7E8, cx + cw / 2 - 34, mid, 68, 68, th.muted, 28);
    text(starting ? L"Starting LanRemote\u2026" : L"LanRemote isn't running", cx, mid + 86, cw, 32, th.ink, big);
    text(L"Start it to let your other devices connect to this PC.", cx, mid + 120, cw, 22, th.muted, sub);
    const float w = buttonWidth(L"Start LanRemote");
    button(cx + (cw - w) / 2, mid + 162, L"Start LanRemote", L"o.start", Btn::Primary, [] { starting = true; launch(L"--tray"); redraw(); }, !starting);
}

// ---------------------------------------------------------------- frame
struct NavItem { Page p; wchar_t icon; const wchar_t* label; };
constexpr NavItem kNav[] = {{Page::Dashboard, 0xE80F, L"Dashboard"}, {Page::Devices, 0xE772, L"Devices"}, {Page::Security, 0xE72E, L"Security"}, {Page::Mesh, 0xE753, L"Cloudflare Mesh"}, {Page::Network, 0xE968, L"Network"},
                            {Page::Display, 0xE7F4, L"Display"}, {Page::General, 0xE713, L"General"}, {Page::About, 0xE946, L"About"}};
void drawSidebar() {
    rt->FillRectangle(box(0, 0, kSidebarW, viewH), ink(th.side));
    rt->FillRectangle(box(kSidebarW - 1, 0, 1, viewH), ink(th.line));
    stroke(box(21, 29, 25, 17), 3, th.accent, 2);
    fill(box(30, 49, 9, 2), 1, th.accent);
    fill(box(36, 35, 14, 21), 3, th.side);
    stroke(box(38, 37, 11, 17), 2, th.accent, 2);
    TextOpt o; o.size = 18; o.weight = 600;
    text(L"LanRemote", 61, 23, kSidebarW - 67, 36, th.ink, o);
    float y = 88;
    for (auto& n : kNav) {
        const std::wstring key = std::wstring(L"nav.") + n.label;
        const bool sel = page == n.p && (m.reachable || page == Page::Devices);
        auto r = box(10, y, kSidebarW - 20, 40);
        if (sel) fill(r, 7, th.tint); else if (hot(key)) fill(r, 7, th.hover);

        glyph(n.icon, 22, y, 22, 40, sel ? th.accent : th.muted, 16);
        TextOpt t; t.weight = sel ? 600 : 400;
        text(n.label, 56, y, kSidebarW - 80, 40, sel ? th.accent : th.ink, t);
        hit(r, key, [p = n.p] { page = p; scrollY = 0; watchDevices(true); redraw(); });
        y += 46;
    }
    const bool on = m.reachable && m.direct.enabled && (m.direct.lanEnabled || m.direct.meshEnabled) && !m.direct.addresses.empty() && m.direct.error.empty() && !(m.direct.requirePassword && !m.direct.passwordSet);
    const float by = viewH - 60;
    if (by > y) {
        rt->FillRectangle(box(18, by - 6, kSidebarW - 36, 1), ink(th.line));
        TextOpt nm; nm.size = 13.5f; nm.weight = 600;
        TextOpt st; st.size = 12.5f;
        text(m.name.empty() ? i18n::toWide(deviceName()) : m.name, 20, by + 6, kSidebarW - 40, 20, th.ink, nm);
        rt->FillEllipse({{25, by + 37}, 4, 4}, ink(on ? th.good : th.off));
        std::wstring s = !m.loaded ? L"Connecting\u2026" : !m.reachable ? L"Not running" : !m.direct.enabled ? L"Remote access off" : !on ? L"Needs attention" :
            m.devices.empty() ? L"Ready" : std::to_wstring(m.devices.size()) + (m.devices.size() == 1 ? L" device connected" : L" devices connected");
        text(s, 37, by + 27, kSidebarW - 50, 20, th.muted, st);
    }
}
float maxScroll() { return std::max(0.0f, contentH - viewH); }
void drawFrame() {
    hits.clear();
    rt->Clear(D2D1::ColorF(th.bg));
    const float area = viewW - kSidebarW;
    cw = std::min(760.0f, area - 64);
    cx = std::floor(kSidebarW + (area - cw) / 2);
    cy = 28 - scrollY;
    if (page == Page::Devices) pageDevices(); // works without this PC being a host itself
    else if (!m.loaded) { /* first poll still running */ }
    else if (!m.reachable && page != Page::About) pageOffline();
    else switch (page) {
        case Page::Dashboard: pageDashboard(); break;
        case Page::Devices: break;
        case Page::Security: pageSecurity(); break;
        case Page::Mesh: pageMesh(); break;
        case Page::Network: pageNetwork(); break;
        case Page::Display: pageDisplay(); break;
        case Page::General: pageGeneral(); break;
        case Page::About: pageAbout(); break;
    }
    contentH = (m.reachable || page == Page::About || page == Page::Devices) ? cy + scrollY + 8 : 0;
    if (maxScroll() > 0) {
        const float track = viewH - 8, th_ = std::max(36.0f, track * viewH / contentH), ty = 4 + (track - th_) * scrollY / maxScroll();
        fill(box(viewW - 10, ty, 6, th_), 3, th.off, draggingScroll || mouseX > viewW - 16 ? .95f : .6f);
    }
    drawSidebar();
    if (modal != Modal::None) drawModal();
    if (!toastText.empty()) {
        TextOpt o; o.size = 13.5f; o.weight = 600;
        const float tw = std::min(textWidth(toastText, o), viewW - kSidebarW - 100), w = tw + 58, x = kSidebarW + (viewW - kSidebarW - w) / 2, y = viewH - 62;
        fill(box(x, y, w, 42), 10, th.dark ? 0x353A47 : 0x262B38);
        glyph(toastError ? 0xE7BA : 0xE73E, x + 14, y, 20, 42, toastError ? 0xFFB3BE : 0x7FE3AC, 15);
        text(toastText, x + 42, y, tw + 2, 42, 0xFFFFFF, o);
    }
}
std::wstring keyAt(float x, float y) {
    for (size_t i = hits.size(); i-- > 0;) if (inside(hits[i].r, x, y)) return hits[i].key;
    return {};
}
void paint() {
    RECT rc{};
    GetClientRect(wnd, &rc);
    const UINT dpi = GetDpiForWindow(wnd);
    if (rc.right <= 0 || rc.bottom <= 0) return;
    if (!rt) {
        auto props = D2D1::RenderTargetProperties(D2D1_RENDER_TARGET_TYPE_DEFAULT, D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_IGNORE), float(dpi), float(dpi));
        if (FAILED(d2d->CreateHwndRenderTarget(props, D2D1::HwndRenderTargetProperties(wnd, D2D1::SizeU(rc.right, rc.bottom)), &rt))) return;
        rt->CreateSolidColorBrush(D2D1::ColorF(0), &brush);
    }
    viewW = rc.right * 96.0f / dpi;
    viewH = rc.bottom * 96.0f / dpi;
    rt->BeginDraw();
    drawFrame();
    if (scrollY > maxScroll()) { scrollY = maxScroll(); drawFrame(); }
    if (rt->EndDraw() == D2DERR_RECREATE_TARGET) { brush.Reset(); rt.Reset(); redraw(); }
    // Layout may have moved under a still cursor.
    if (auto k = keyAt(mouseX, mouseY); k != hotKey && pressedKey.empty()) { hotKey = k; redraw(); }
}
void scrollTo(float y) { scrollY = std::clamp(y, 0.0f, maxScroll()); redraw(); }
void activate(const std::wstring& key) {
    for (auto& h : hits) if (h.key == key) { auto act = h.act; act(); return; }
}
void moveFocus(int dir) {
    if (hits.empty()) return;
    int idx = -1;
    for (size_t i = 0; i < hits.size(); ++i) if (hits[i].key == focusKey) idx = int(i);
    const int n = int(hits.size());
    idx = idx < 0 ? (dir > 0 ? 0 : n - 1) : (idx + dir + n) % n;
    focusKey = hits[idx].key;
    showFocus = true;
    auto r = hits[idx].r;
    if (modal == Modal::None && r.left > kSidebarW) {
        if (r.bottom > viewH - 20) scrollTo(scrollY + r.bottom - viewH + 40);
        else if (r.top < 20) scrollTo(scrollY + r.top - 40);
    }
    redraw();
}
void rebuildEditFont() {
    if (editFont) DeleteObject(editFont);
    editFont = CreateFontW(-MulDiv(15, GetDpiForWindow(wnd), 96), 0, 0, 0, FW_NORMAL, 0, 0, 0, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, 0, L"Segoe UI");
    for (HWND h : {edit1, edit2}) if (h) SendMessageW(h, WM_SETFONT, reinterpret_cast<WPARAM>(editFont), TRUE);
}
SIZE minSize(UINT dpi) { return {MulDiv(800, dpi, 96), MulDiv(560, dpi, 96)}; }

LRESULT CALLBACK proc(HWND w, UINT msg, WPARAM a, LPARAM b) {
    switch (msg) {
    case WM_CREATE:
        wnd = w;
        loadTheme();
        rebuildEditFont();
        SetTimer(w, kPollTimer, 1500, nullptr);
        SetTimer(w, 4, 4500, nullptr);
        refresh();
        watchDevices(true);
        return 0;
    case kRunMsg: {
        std::unique_ptr<Action> fn(reinterpret_cast<Action*>(b));
        (*fn)();
        return 0;
    }
    case WM_PAINT: { PAINTSTRUCT ps; BeginPaint(w, &ps); paint(); EndPaint(w, &ps); return 0; }
    case WM_ERASEBKGND: return 1;
    case WM_SIZE:
        if (rt) rt->Resize(D2D1::SizeU(LOWORD(b), HIWORD(b)));
        redraw();
        return 0;
    case WM_GETMINMAXINFO: {
        auto s = minSize(GetDpiForWindow(w));
        reinterpret_cast<MINMAXINFO*>(b)->ptMinTrackSize = {s.cx, s.cy};
        return 0;
    }
    case WM_DPICHANGED: {
        auto* r = reinterpret_cast<RECT*>(b);
        if (rt) rt->SetDpi(float(LOWORD(a)), float(LOWORD(a)));
        SetWindowPos(w, nullptr, r->left, r->top, r->right - r->left, r->bottom - r->top, SWP_NOZORDER | SWP_NOACTIVATE);
        rebuildEditFont();
        redraw();
        return 0;
    }
    case WM_SETTINGCHANGE: loadTheme(); redraw(); return 0;
    case WM_TIMER:
        if (a == kPollTimer && !IsIconic(w)) { refresh(); watchDevices(); }
        if (a == 4) { SetTimer(w, 4, 3600000, nullptr); if (!IsIconic(w)) checkUpdate(false); }
        if (a == kToastTimer) { KillTimer(w, kToastTimer); toastText.clear(); redraw(); }
        if (a == kAnimTimer) {
            bool moving = false;
            for (auto& an : anims) {
                const float d = an.target - an.value;
                if (std::fabs(d) < .02f) an.value = an.target; else { an.value += d * .3f; moving = true; }
            }
            if (!moving) KillTimer(w, kAnimTimer);
            redraw();
        }
        return 0;
    case WM_MOUSEMOVE: {
        const float s = 96.0f / GetDpiForWindow(w);
        mouseX = GET_X_LPARAM(b) * s; mouseY = GET_Y_LPARAM(b) * s;
        if (!trackingMouse) { TRACKMOUSEEVENT t{sizeof t, TME_LEAVE, w, 0}; trackingMouse = TrackMouseEvent(&t); }
        if (draggingScroll) {
            const float track = viewH - 8, thumb = std::max(36.0f, track * viewH / std::max(contentH, 1.0f));
            if (track > thumb) scrollTo(dragStartScroll + (mouseY - dragStartY) * maxScroll() / (track - thumb));
            return 0;
        }
        if (auto k = keyAt(mouseX, mouseY); k != hotKey) { hotKey = k; redraw(); }
        return 0;
    }
    case WM_MOUSELEAVE: trackingMouse = false; mouseX = mouseY = -1; hotKey.clear(); redraw(); return 0;
    case WM_SETCURSOR:
        if (LOWORD(b) == HTCLIENT && HWND(a) == w) { SetCursor(LoadCursorW(nullptr, hotKey.empty() ? IDC_ARROW : IDC_HAND)); return TRUE; }
        break;
    case WM_LBUTTONDOWN: case WM_LBUTTONDBLCLK:
        showFocus = false;
        SetCapture(w);
        if (modal == Modal::None && maxScroll() > 0 && mouseX > viewW - 16) { draggingScroll = true; dragStartY = mouseY; dragStartScroll = scrollY; }
        else pressedKey = focusKey = keyAt(mouseX, mouseY);
        redraw();
        return 0;
    case WM_LBUTTONUP: {
        auto key = pressedKey;
        pressedKey.clear();
        draggingScroll = false;
        ReleaseCapture();
        redraw();
        if (!key.empty() && keyAt(mouseX, mouseY) == key) activate(key);
        return 0;
    }
    case WM_CAPTURECHANGED: pressedKey.clear(); draggingScroll = false; return 0;
    case WM_MOUSEWHEEL:
        if (modal == Modal::None) scrollTo(scrollY - GET_WHEEL_DELTA_WPARAM(a) * 0.6f);
        return 0;
    case WM_KEYDOWN:
        switch (a) {
        case VK_TAB: {
            const bool back = GetKeyState(VK_SHIFT) < 0;
            // Past the last button of a dialog its fields come round again.
            if (edit1 && !hits.empty() && focusKey == (back ? hits.front() : hits.back()).key) {
                focusKey.clear(); showFocus = false;
                SetFocus(back && edit2 ? edit2 : edit1);
                redraw();
            } else moveFocus(back ? -1 : 1);
            return 0;
        }
        case VK_RETURN: case VK_SPACE:
            if (showFocus && !focusKey.empty()) activate(focusKey);
            else if (modal != Modal::None && a == VK_RETURN) submitModal();
            return 0;
        case VK_ESCAPE: if (modal != Modal::None) cancelModal(); return 0;
        case VK_PRIOR: scrollTo(scrollY - viewH * .8f); return 0;
        case VK_NEXT: scrollTo(scrollY + viewH * .8f); return 0;
        case VK_UP: scrollTo(scrollY - 60); return 0;
        case VK_DOWN: scrollTo(scrollY + 60); return 0;
        case VK_HOME: scrollTo(0); return 0;
        case VK_END: scrollTo(maxScroll()); return 0;
        case VK_F5: refresh(); watchDevices(true); return 0;
        }
        break;
    case WM_COMMAND:
        if (HIWORD(a) == EN_CHANGE && !modalError.empty()) modalError.clear();
        redraw();
        return 0;
    case WM_CTLCOLOREDIT: {
        HDC dc = reinterpret_cast<HDC>(a);
        SetTextColor(dc, RGB((th.ink >> 16) & 255, (th.ink >> 8) & 255, th.ink & 255));
        SetBkColor(dc, RGB((th.field >> 16) & 255, (th.field >> 8) & 255, th.field & 255));
        return reinterpret_cast<LRESULT>(editBrush);
    }
    case WM_CLOSE:
        if (vddBusy) { toast(L"Please wait for the display driver to finish installing."); return 0; }
        DestroyWindow(w);
        return 0;
    case WM_DESTROY: PostQuitMessage(0); return 0;
    }
    return DefWindowProcW(w, msg, a, b);
}
} // namespace

int runPanel(HINSTANCE instance, std::wstring_view cmdLine, int show) {
    HANDLE single = CreateMutexW(nullptr, FALSE, L"Local\\LanRemote.NativePanel");
    if (!single) return 1;
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        if (HWND w = FindWindowW(kClass, nullptr)) {
            if (IsIconic(w)) ShowWindow(w, SW_RESTORE);
            SetForegroundWindow(w);
        }
        CloseHandle(single);
        return 0;
    }
    // "--page=security" opens a specific page.
    for (auto& n : kNav) {
        std::wstring name = n.label;
        if (n.p == Page::Mesh) name = L"mesh";
        name[0] = towlower(name[0]);
        if (cmdLine.find(L"--page=" + name) != std::wstring_view::npos) page = n.p;
    }
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    if (FAILED(D2D1CreateFactory(D2D1_FACTORY_TYPE_SINGLE_THREADED, d2d.GetAddressOf())) ||
        FAILED(DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED, __uuidof(IDWriteFactory), reinterpret_cast<IUnknown**>(dw.GetAddressOf())))) return 1;
    WNDCLASSW wc{};
    wc.style = CS_DBLCLKS;
    wc.lpfnWndProc = proc;
    wc.hInstance = instance;
    wc.lpszClassName = kClass;
    wc.hIcon = LoadIconW(instance, MAKEINTRESOURCEW(101));
    RegisterClassW(&wc);
    const UINT dpi = GetDpiForSystem();
    RECT work{};
    SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
    const int w = std::min<int>(MulDiv(1000, dpi, 96), work.right - work.left), h = std::min<int>(MulDiv(720, dpi, 96), work.bottom - work.top);
    HWND win = CreateWindowExW(0, kClass, L"LanRemote", WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN, work.left + (work.right - work.left - w) / 2,
                               work.top + (work.bottom - work.top - h) / 2, w, h, nullptr, nullptr, instance, nullptr);
    if (!win) return 1;
    ShowWindow(win, show == SW_HIDE ? SW_SHOWNORMAL : show);
    UpdateWindow(win);
    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (msg.message == WM_KEYDOWN && (msg.hwnd == edit1 || msg.hwnd == edit2) && msg.hwnd) {
            if (msg.wParam == VK_RETURN) { submitModal(); continue; }
            if (msg.wParam == VK_ESCAPE) { cancelModal(); continue; }
            if (msg.wParam == VK_TAB) {
                const bool back = GetKeyState(VK_SHIFT) < 0;
                if (edit2 && msg.hwnd == (back ? edit2 : edit1)) { SetFocus(back ? edit1 : edit2); redraw(); }
                else { SetFocus(wnd); focusKey.clear(); moveFocus(back ? -1 : 1); }
                continue;
            }
        }
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    rt.Reset();
    CoUninitialize();
    CloseHandle(single);
    return 0;
}
} // namespace tv
