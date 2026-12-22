#include <winsock2.h>
#include <windows.h>
#include <ws2tcpip.h>
#include <shellapi.h>
#include <shlobj.h>
#include <wincrypt.h>
#include <winhttp.h>
#include "Devices.h"
#include "DirectNetwork.h"
#include "HostPrefs.h"
#include "I18n.h"
#include "Json.h"
#include "WakeOnLAN.h"
#include "WinFs.h"
#include <algorithm>
#include <iterator>

namespace tv::devices {
namespace {

std::wstring dataFolder() {
    PWSTR p = nullptr;
    if (FAILED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &p))) return {};
    auto dir = fs::join(p, L"LanRemote");
    CoTaskMemFree(p);
    CreateDirectoryW(dir.c_str(), nullptr);
    return dir;
}
std::wstring listPath() { return fs::join(dataFolder(), L"devices.json"); }
// Names come from other devices, so they are only ever shown as text.
std::string cleanName(std::string name) {
    std::erase_if(name, [](char c) { return static_cast<unsigned char>(c) < 32; });
    auto wide = i18n::toWide(name);
    if (wide.size() > 40) wide.resize(40);
    return i18n::toUtf8(wide);
}

struct Handle { HINTERNET h = nullptr; ~Handle() { if (h) WinHttpCloseHandle(h); } operator HINTERNET() const { return h; } };
struct Reply { DWORD status = 0, error = 0; bool reached = false; std::string body; };
Reply get(const std::string& address, bool tls, const wchar_t* path) {
    Reply out;
    const auto colon = address.find(':');
    Handle session{WinHttpOpen(L"LanRemote", WINHTTP_ACCESS_TYPE_NO_PROXY, nullptr, nullptr, 0)};
    if (!session) return out;
    WinHttpSetTimeouts(session, 1500, 1500, 2000, 2500);
    DWORD once = 1; // Windows would try five times
    WinHttpSetOption(session, WINHTTP_OPTION_CONNECT_RETRIES, &once, sizeof once);
    Handle connection{WinHttpConnect(session, i18n::toWide(address.substr(0, colon)).c_str(), INTERNET_PORT(std::atoi(address.c_str() + colon + 1)), 0)};
    Handle request{connection ? WinHttpOpenRequest(connection, L"GET", path, nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES,
                                                   tls ? WINHTTP_FLAG_SECURE : 0) : nullptr};
    if (!request) return out;
    DWORD off = WINHTTP_DISABLE_REDIRECTS | WINHTTP_DISABLE_COOKIES | WINHTTP_DISABLE_AUTHENTICATION;
    WinHttpSetOption(request, WINHTTP_OPTION_DISABLE_FEATURE, &off, sizeof off);
    out.reached = WinHttpSendRequest(request, WINHTTP_NO_ADDITIONAL_HEADERS, 0, nullptr, 0, 0, 0);
    if (!out.reached || !WinHttpReceiveResponse(request, nullptr)) {
        out.error = GetLastError();
        return out;
    }
    DWORD size = sizeof out.status, got = 0;
    WinHttpQueryHeaders(request, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER, nullptr, &out.status, &size, nullptr);
    char buf[4096];
    while (WinHttpReadData(request, buf, sizeof buf, &got) && got && out.body.size() < 64 * 1024) out.body.append(buf, got);
    return out;
}
bool readHello(const Reply& reply, Hello& out) {
    if (reply.status != 200) return false;
    auto doc = JsonDoc::parse(reply.body);
    if (!doc.isObject() || doc.root().str("service") != "lanremote") return false;
    out.name = cleanName(doc.root().str("name"));
    out.phone = doc.root().str("platform") == "android";
    out.https = doc.root().boolean("https", false);
    return true;
}

// A critical extension, decoded. Nothing when it is missing, optional or malformed.
template <class T> std::vector<BYTE> critical(PCCERT_CONTEXT cert, const char* id, const char* type, const T*& out) {
    out = nullptr;
    auto* e = CertFindExtension(id, cert->pCertInfo->cExtension, cert->pCertInfo->rgExtension);
    DWORD size = 0;
    if (!e || !e->fCritical || !CryptDecodeObject(X509_ASN_ENCODING, type, e->Value.pbData, e->Value.cbData, 0, nullptr, &size) || size < sizeof(T)) return {};
    std::vector<BYTE> room(size);
    if (!CryptDecodeObject(X509_ASN_ENCODING, type, e->Value.pbData, e->Value.cbData, 0, room.data(), &size)) return {};
    out = reinterpret_cast<const T*>(room.data());
    return room; // moving a vector keeps its storage
}
// An address and its mask, inside one of the ranges parseAddress accepts.
bool privateRange(const CRYPT_DATA_BLOB& ip) {
    if (ip.cbData != 8) return false;
    const auto word = [&](int i) { return uint32_t(ip.pbData[i]) << 24 | uint32_t(ip.pbData[i + 1]) << 16 | uint32_t(ip.pbData[i + 2]) << 8 | ip.pbData[i + 3]; };
    const uint32_t net = word(0), mask = word(4);
    constexpr struct { uint32_t net, mask; } ranges[] = {
        {0x0A000000, 0xFF000000}, {0xAC100000, 0xFFF00000}, {0xC0A80000, 0xFFFF0000}, {0xA9FE0000, 0xFFFF0000}, {0x64600000, 0xFFF00000}};
    return std::any_of(std::begin(ranges), std::end(ranges), [&](const auto& r) { return (mask & r.mask) == r.mask && (net & r.mask) == r.net; });
}
} // namespace

std::vector<Device> load() {
    std::vector<Device> list;
    HANDLE f = CreateFileW(listPath().c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
    if (f == INVALID_HANDLE_VALUE) return list;
    std::string body(256 * 1024, '\0');
    DWORD got = 0;
    if (!ReadFile(f, body.data(), DWORD(body.size()), &got, nullptr)) got = 0;
    CloseHandle(f);
    body.resize(got);
    auto doc = JsonDoc::parse(body);
    if (!doc.isObject()) return list;
    doc["devices"].forEachArray([&](JsonVal v) {
        Device d{parseAddress(v.str("address")), cleanName(v.str("name")), v.boolean("phone", false), v.boolean("renamed", false), v.boolean("https", false)};
        if (!d.address.empty() && std::none_of(list.begin(), list.end(), [&](const auto& o) { return o.address == d.address; })) list.push_back(std::move(d));
    });
    return list;
}
bool save(const std::vector<Device>& list) {
    auto doc = MutJsonDoc::object();
    auto all = doc.root().addArr("devices");
    for (const auto& d : list) all.pushObj().set("address", d.address).set("name", d.name).set("phone", d.phone).set("renamed", d.renamed).set("https", d.https);
    const auto body = doc.dump();
    const auto path = listPath(), next = path + L".new";
    HANDLE f = CreateFileW(next.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr);
    if (f == INVALID_HANDLE_VALUE) return false;
    DWORD put = 0;
    const bool ok = WriteFile(f, body.data(), DWORD(body.size()), &put, nullptr) && put == body.size();
    CloseHandle(f);
    return ok && MoveFileExW(next.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH);
}

std::string parseAddress(std::string text) {
    std::erase_if(text, [](char c) { return c == ' ' || c == '\t'; });
    for (const char* scheme : {"http://", "https://"}) if (text.starts_with(scheme)) { text.erase(0, std::strlen(scheme)); break; }
    text.resize(std::min(text.find_first_of("/?#"), text.size()));
    const auto colon = text.find(':');
    const auto host = text.substr(0, colon), number = colon == std::string::npos ? std::to_string(DirectConfig::kDefaultPort) : text.substr(colon + 1);
    int parts = 1;
    for (size_t i = 0, digits = 0; i < host.size(); ++i) {
        if (host[i] == '.') { if (!digits) return {}; digits = 0; ++parts; continue; }
        if (host[i] < '0' || host[i] > '9' || ++digits > 3 || (digits > 1 && host[i + 1 - digits] == '0')) return {};
    }
    uint32_t ip = 0;
    if (parts != 4 || !wol::parseIPv4(host, ip) || host.starts_with("127.") || host.starts_with("0.")) return {};
    if (!isMeshIP(host) && (!isPrivatePeerAddress(host) || host.starts_with("100."))) return {};
    if (number.empty() || number.size() > 5 || number.find_first_not_of("0123456789") != std::string::npos) return {};
    const int port = std::atoi(number.c_str());
    return isValidDirectPort(port) ? host + ":" + std::to_string(port) : std::string{};
}

std::vector<Device> discover() {
    std::vector<Device> found;
    WSADATA data;
    if (WSAStartup(MAKEWORD(2, 2), &data) != 0) return found;
    if (SOCKET s = ::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP); s != INVALID_SOCKET) {
        const BOOL on = TRUE;
        ::setsockopt(s, SOL_SOCKET, SO_BROADCAST, reinterpret_cast<const char*>(&on), sizeof on);
        std::vector<std::string> targets{"255.255.255.255"}, own;
        for (const auto& lan : wol::activeLanInterfaces()) { targets.push_back(lan.broadcast); own.push_back(lan.ip); }
        const auto start = GetTickCount64();
        for (int sent = 0; GetTickCount64() - start < 1500;) {
            if (sent < 3 && GetTickCount64() - start >= ULONGLONG(sent) * 300) {
                ++sent;
                for (const auto& target : targets) {
                    sockaddr_in to{};
                    to.sin_family = AF_INET;
                    to.sin_port = htons(kDiscoveryPort);
                    if (inet_pton(AF_INET, target.c_str(), &to.sin_addr) != 1) continue;
                    constexpr char probe[] = "LANREMOTE_DISCOVER 1";
                    ::sendto(s, probe, int(sizeof probe - 1), 0, reinterpret_cast<const sockaddr*>(&to), sizeof to);
                }
            }
            fd_set readable;
            FD_ZERO(&readable);
            FD_SET(s, &readable);
            timeval wait{0, 100000};
            if (::select(0, &readable, nullptr, nullptr, &wait) <= 0) continue;
            char buf[2048], ip[INET_ADDRSTRLEN]{};
            sockaddr_in from{};
            int size = sizeof from;
            const int got = ::recvfrom(s, buf, sizeof buf, 0, reinterpret_cast<sockaddr*>(&from), &size);
            if (got <= 0) continue;
            auto doc = JsonDoc::parse(std::string_view(buf, size_t(got)));
            if (!doc.isObject() || doc.root().str("service") != "lanremote") continue;
            inet_ntop(AF_INET, &from.sin_addr, ip, sizeof ip);
            if (std::find(own.begin(), own.end(), ip) != own.end()) continue;
            Device d{parseAddress(std::string(ip) + ":" + std::to_string(doc.root().i32("port", 0))), cleanName(doc.root().str("name")),
                     doc.root().str("platform") == "android"};
            if (d.address.empty() || found.size() >= 32) continue;
            if (std::none_of(found.begin(), found.end(), [&](const auto& o) { return o.address == d.address; })) found.push_back(std::move(d));
        }
        ::closesocket(s);
    }
    WSACleanup();
    return found;
}

Hello probe(const std::string& address, bool usedHttps) {
    Hello out;
    const auto first = get(address, false, L"/api/hello");
    if (!first.reached) return out; // nobody there, so HTTPS on the same port would only take as long again
    const bool plain = readHello(first, out);
    if (plain && !out.https && !usedHttps) { out.state = Hello::Online; return out; }
    // A phone that requires HTTPS says so on its plain address. A PC does not answer there at all.
    const auto secure = get(address, true, L"/api/hello");
    if (readHello(secure, out)) { out.state = Hello::Online; out.https = true; }
    else if (secure.error == ERROR_WINHTTP_SECURE_FAILURE) { out.state = Hello::Untrusted; out.https = true; }
    else if (plain && !out.https) out.state = Hello::Downgraded;
    return out;
}

bool onlyPrivateAuthority(std::string_view der) {
    PCCERT_CONTEXT cert = CertCreateCertificateContext(X509_ASN_ENCODING, reinterpret_cast<const BYTE*>(der.data()), DWORD(der.size()));
    if (!cert) return false;
    const CERT_BASIC_CONSTRAINTS2_INFO* basic = nullptr;
    const CERT_NAME_CONSTRAINTS_INFO* names = nullptr;
    const auto keepBasic = critical(cert, szOID_BASIC_CONSTRAINTS2, X509_BASIC_CONSTRAINTS2, basic);
    const auto keepNames = critical(cert, szOID_NAME_CONSTRAINTS, X509_NAME_CONSTRAINTS, names);
    bool ok = cert->cbCertEncoded == der.size() && basic && basic->fCA && basic->fPathLenConstraint && basic->dwPathLenConstraint == 0 && names;
    // Readers may disagree on which of two equal extensions counts.
    for (DWORD i = 0; i < cert->pCertInfo->cExtension; ++i)
        for (DWORD j = 0; j < i; ++j) ok = ok && std::strcmp(cert->pCertInfo->rgExtension[i].pszObjId, cert->pCertInfo->rgExtension[j].pszObjId) != 0;
    // A kind of name that is not listed would not be limited at all, so both kinds must be there.
    bool address = false, domain = false;
    for (DWORD i = 0; ok && i < names->cPermittedSubtree; ++i) {
        const auto& name = names->rgPermittedSubtree[i].Base;
        if (name.dwAltNameChoice == CERT_ALT_NAME_IP_ADDRESS) ok = address = privateRange(name.IPAddress);
        else ok = domain = name.dwAltNameChoice == CERT_ALT_NAME_DNS_NAME && name.pwszDNSName && std::wstring_view(name.pwszDNSName) == L"lanremote.invalid";
    }
    CertFreeCertificateContext(cert);
    return ok && address && domain;
}

Authority fetchAuthority(const std::string& address) {
    Authority out;
    const auto reply = get(address, false, L"/lanremote-ca.crt");
    if (reply.status != 200 || reply.body.empty()) return out;
    // Never offer a certificate that could vouch for websites, whoever answered.
    if (!onlyPrivateAuthority(reply.body)) return out;
    auto* bytes = reinterpret_cast<const BYTE*>(reply.body.data());
    BYTE hash[32];
    DWORD size = sizeof hash;
    if (CryptHashCertificate2(BCRYPT_SHA256_ALGORITHM, 0, nullptr, bytes, DWORD(reply.body.size()), hash, &size)) {
        out.der.assign(bytes, bytes + reply.body.size());
        for (DWORD i = 0; i < size; ++i) {
            constexpr wchar_t digits[] = L"0123456789ABCDEF";
            if (i) out.fingerprint += L':';
            out.fingerprint += digits[hash[i] >> 4];
            out.fingerprint += digits[hash[i] & 15];
        }
    }
    return out;
}
bool trust(const Authority& authority) {
    HCERTSTORE store = CertOpenStore(CERT_STORE_PROV_SYSTEM_W, 0, 0, CERT_SYSTEM_STORE_CURRENT_USER, L"Root");
    if (!store) return false;
    bool ok = false;
    if (PCCERT_CONTEXT cert = CertCreateCertificateContext(X509_ASN_ENCODING, authority.der.data(), DWORD(authority.der.size()))) {
        // Address limits say nothing about signed programs or mail, so rule those out as well.
        BYTE servers[] = {0x30, 0x0A, 0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01}; // just "server authentication"
        CRYPT_DATA_BLOB use{sizeof servers, servers};
        ok = CertSetCertificateContextProperty(cert, CERT_ENHKEY_USAGE_PROP_ID, 0, &use) &&
             CertAddCertificateContextToStore(store, cert, CERT_STORE_ADD_USE_EXISTING, nullptr);
        CertFreeCertificateContext(cert);
    }
    CertCloseStore(store, 0);
    return ok;
}

void open(const std::string& address, bool phone, bool https) {
    // Only this validated form ever reaches the command line.
    const auto safe = parseAddress(address);
    if (safe.empty()) return;
    auto args = L"--view=" + i18n::toWide(safe) + (phone ? L" --phone" : L"") + (https ? L" --https" : L"");
    AllowSetForegroundWindow(ASFW_ANY);
    ShellExecuteW(nullptr, L"open", fs::join(executableDirectory(), L"LanRemote.exe").c_str(), args.c_str(), nullptr, SW_SHOWNORMAL);
}

std::wstring viewerFolder(const std::wstring& address) {
    const auto all = fs::join(dataFolder(), L"Viewer");
    CreateDirectoryW(all.c_str(), nullptr);
    auto name = address;
    std::replace(name.begin(), name.end(), L':', L'_');
    return fs::join(all, name);
}
void forget(const std::string& address) {
    const auto safe = i18n::toWide(parseAddress(address));
    if (safe.empty()) return;
    const auto places = fs::join(dataFolder(), L"viewer.ini");
    // If this is interrupted, the device's next window finishes it.
    WritePrivateProfileStringW(safe.c_str(), L"forget", L"1", places.c_str());
    if (HWND w = FindWindowW((L"LanRemote.View." + safe).c_str(), nullptr)) PostMessageW(w, WM_CLOSE, 0, 0);
    // WebView2 lets go of its files a moment after the window has closed.
    for (int i = 0; i < 20; ++i) {
        Sleep(i ? 500 : 200);
        if (FindWindowW((L"LanRemote.View." + safe).c_str(), nullptr)) continue;
        if (fs::removeAll(viewerFolder(safe))) { WritePrivateProfileStringW(safe.c_str(), nullptr, nullptr, places.c_str()); return; }
    }
}
} // namespace tv::devices
