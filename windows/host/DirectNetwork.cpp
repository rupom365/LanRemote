#include "DirectNetwork.h"
#include "I18n.h"
#include "SettingsStore.h"
#include "SmallContainers.h"
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <windows.h>
#include <bcrypt.h>
#include <wincrypt.h>
#include <algorithm>
#include <array>
#include <cstdio>
#include <vector>

namespace tv {
namespace {

inline std::string wideToUtf8(std::wstring_view w) { return i18n::toUtf8(w); }

std::string toLower(std::string s) {
    for (auto& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}

bool parseIPv4(const std::string& ip, std::array<int, 4>& out) {
    int a = 0, b = 0, c = 0, d = 0;
    char extra = 0;
    if (std::sscanf(ip.c_str(), "%d.%d.%d.%d%c", &a, &b, &c, &d, &extra) != 4) return false;
    if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) return false;
    out = {a, b, c, d};
    return true;
}

std::string stripPort(const std::string& authority) {
    if (authority.empty()) return {};
    if (authority.front() == '[') {
        auto end = authority.find(']');
        return end != std::string::npos ? authority.substr(1, end - 1) : authority;
    }
    auto colon = authority.rfind(':');
    return colon != std::string::npos ? authority.substr(0, colon) : authority;
}

std::string classifyInterface(const std::string& ip, const std::string& friendlyName, ULONG ifType) {
    std::array<int, 4> parts{};
    const auto lowerName = toLower(friendlyName);
    if (isMeshIP(ip) && (lowerName.find("cloudflare") != std::string::npos || lowerName.find("warp") != std::string::npos))
        return "Cloudflare Mesh";
    const bool looksVpn = ifType == IF_TYPE_TUNNEL ||
                          lowerName.find("tailscale") != std::string::npos ||
                          lowerName.find("wireguard") != std::string::npos ||
                          lowerName.find("zerotier") != std::string::npos ||
                          lowerName.find("vpn") != std::string::npos ||
                          lowerName.starts_with("utun") ||
                          lowerName.starts_with("wg") ||
                          lowerName.starts_with("zt");
    if (parseIPv4(ip, parts)) {
        for (auto name : {"vethernet", "virtualbox", "vmware", "hyper-v"})
            if (lowerName.find(name) != std::string::npos) return "Virtual";
        if (parts[0] == 100 && parts[1] >= 64 && parts[1] <= 127) return "VPN";
        if (looksVpn) return "VPN";
        if (parts[0] == 192 && parts[1] == 168) return "LAN";
        if (parts[0] == 10 || (parts[0] == 172 && parts[1] >= 16 && parts[1] <= 31)) {
            if (ifType == IF_TYPE_ETHERNET_CSMACD || ifType == IF_TYPE_IEEE80211) return "LAN";
            return "Private";
        }
    }
    return friendlyName.empty() ? "Network" : friendlyName;
}

int sortRank(const DirectInterface& item, ULONG ifType) {
    if (item.label.starts_with("Virtual")) return 5;
    const bool physicalLan = ifType == IF_TYPE_ETHERNET_CSMACD || ifType == IF_TYPE_IEEE80211;
    if (item.label.starts_with("LAN") && physicalLan) return 0;
    if (item.label.starts_with("LAN")) return 1;
    if (item.label.starts_with("Cloudflare Mesh")) return 1;
    if (item.label.starts_with("VPN")) return 2;
    if (item.label.starts_with("Private")) return 3;
    return 4;
}

} // namespace

bool isValidDirectPort(int port) {
    return port >= 1024 && port <= 65535 && port != int(kLocalControlPort) && port != int(kDiscoveryPort);
}

namespace {
constexpr ULONGLONG kPbkdf2Iterations = 120000;
constexpr char kHex[] = "0123456789abcdef";

std::string toHex(const uint8_t* data, size_t len) {
    std::string out;
    out.reserve(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out.push_back(kHex[data[i] >> 4]);
        out.push_back(kHex[data[i] & 0x0f]);
    }
    return out;
}

bool fromHex(std::string_view hex, std::vector<uint8_t>& out) {
    if (hex.empty() || (hex.size() % 2) != 0) return false;
    auto nib = [](char c) -> int {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    };
    out.clear();
    out.reserve(hex.size() / 2);
    for (size_t i = 0; i < hex.size(); i += 2) {
        int hi = nib(hex[i]), lo = nib(hex[i + 1]);
        if (hi < 0 || lo < 0) return false;
        out.push_back(static_cast<uint8_t>((hi << 4) | lo));
    }
    return true;
}

bool pbkdf2(std::string_view password, const std::vector<uint8_t>& salt, uint8_t out[32]) {
    BCRYPT_ALG_HANDLE alg = nullptr;
    if (BCryptOpenAlgorithmProvider(&alg, BCRYPT_SHA256_ALGORITHM, nullptr, BCRYPT_ALG_HANDLE_HMAC_FLAG) != 0) return false;
    const NTSTATUS st = BCryptDeriveKeyPBKDF2(
        alg, reinterpret_cast<PUCHAR>(const_cast<char*>(password.data())), static_cast<ULONG>(password.size()),
        const_cast<PUCHAR>(salt.data()), static_cast<ULONG>(salt.size()), kPbkdf2Iterations, out, 32, 0);
    BCryptCloseAlgorithmProvider(alg, 0);
    return st == 0;
}
} // namespace

std::string generateDirectToken(std::string* err) {
    uint8_t bytes[16]{};
    if (BCryptGenRandom(nullptr, bytes, sizeof(bytes), BCRYPT_USE_SYSTEM_PREFERRED_RNG) != 0) {
        if (err) *err = "Failed to generate random token";
        return {};
    }
    return toHex(bytes, sizeof(bytes));
}

bool constantTimeEqual(std::string_view a, std::string_view b) {
    if (a.empty() || a.size() != b.size()) return false;
    unsigned char diff = 0;
    for (size_t i = 0; i < a.size(); ++i)
        diff |= static_cast<unsigned char>(a[i]) ^ static_cast<unsigned char>(b[i]);
    return diff == 0;
}

bool setDirectPassword(DirectConfig& cfg, std::string_view password, std::string* err) {
    if (password.size() < kMinPasswordLength) {
        if (err) *err = "Password must be at least " + std::to_string(kMinPasswordLength) + " characters.";
        return false;
    }
    if (password.size() > kMaxPasswordLength) {
        if (err) *err = "Password is too long.";
        return false;
    }
    std::vector<uint8_t> salt(16);
    uint8_t hash[32]{};
    if (BCryptGenRandom(nullptr, salt.data(), static_cast<ULONG>(salt.size()), BCRYPT_USE_SYSTEM_PREFERRED_RNG) != 0 ||
        !pbkdf2(password, salt, hash)) {
        if (err) *err = "Could not hash the password.";
        return false;
    }
    auto token = generateDirectToken(err);
    if (token.empty()) return false;
    cfg.passwordSalt = toHex(salt.data(), salt.size());
    cfg.passwordHash = toHex(hash, sizeof(hash));
    cfg.token = std::move(token); // signs out every browser that used the old password
    return true;
}

void clearDirectPassword(DirectConfig& cfg) {
    cfg.passwordSalt.clear();
    cfg.passwordHash.clear();
    if (auto token = generateDirectToken(); !token.empty()) cfg.token = std::move(token);
}

bool verifyDirectPassword(const DirectConfig& cfg, std::string_view password) {
    if (!cfg.passwordSet() || password.empty() || password.size() > kMaxPasswordLength) return false;
    std::vector<uint8_t> salt;
    if (!fromHex(cfg.passwordSalt, salt)) return false;
    uint8_t hash[32]{};
    if (!pbkdf2(password, salt, hash)) return false;
    return constantTimeEqual(toHex(hash, sizeof(hash)), cfg.passwordHash);
}

bool isMeshIP(std::string_view ip) {
    if (ip.starts_with("::ffff:")) ip.remove_prefix(7);
    std::array<int, 4> parts{};
    return parseIPv4(std::string(ip), parts) && parts[0] == 100 && parts[1] >= 96 && parts[1] <= 111;
}

bool DirectConfig::httpsFor(std::string_view address) const {
    return isMeshIP(address) ? meshHttps : lanHttps;
}

bool DirectConfig::routeOpen(std::string_view address) const {
    return isMeshIP(address) ? meshOpen() : lanOpen();
}

bool isPrivatePeerAddress(std::string_view ipIn) {
    std::string ip = toLower(std::string(ipIn));
    if (auto pct = ip.find('%'); pct != std::string::npos) ip.resize(pct);
    if (ip.starts_with("::ffff:")) ip.erase(0, 7);
    std::array<int, 4> p{};
    if (parseIPv4(ip, p)) {
        return p[0] == 127 || p[0] == 10 || (p[0] == 172 && p[1] >= 16 && p[1] <= 31) ||
               (p[0] == 192 && p[1] == 168) || (p[0] == 169 && p[1] == 254) ||
               (p[0] == 100 && p[1] >= 64 && p[1] <= 127);
    }
    if (ip == "::1") return true;
    if (ip.size() >= 4 && ip.find(':') != std::string::npos) {
        if (ip.starts_with("fe8") || ip.starts_with("fe9") || ip.starts_with("fea") || ip.starts_with("feb")) return true;
        if (ip.starts_with("fc") || ip.starts_with("fd")) return true;
    }
    return false;
}

static auto emptyIdentity() {
    return std::shared_ptr<lr_identity>(new lr_identity{}, [](lr_identity* id) {
        SecureZeroMemory(id, sizeof(*id));
        delete id;
    });
}
bool issueCertificate(DirectConfig& cfg, bool test) {
    auto id = emptyIdentity();
    std::vector<unsigned char> ips;
    auto append = [&](const std::string& ip) {
        IN_ADDR a{};
        if (InetPtonA(AF_INET, ip.c_str(), &a) == 1) {
            auto p = reinterpret_cast<const unsigned char*>(&a);
            ips.insert(ips.end(), p, p + 4);
        }
    };
    if (test) append("127.0.0.1");
    else for (const auto& a : listDirectInterfaces()) {
        if (isPrivatePeerAddress(a.address)) append(a.address);
    }
    if (!lr_issue(id.get(), ips.data(), int(ips.size()/4))) return false;
    if (!test) {
        DATA_BLOB input{sizeof(lr_identity), reinterpret_cast<BYTE*>(id.get())}, blob{};
        if (!CryptProtectData(&input, L"LanRemote HTTPS", nullptr, nullptr, nullptr,
                              CRYPTPROTECT_UI_FORBIDDEN, &blob)) return false;
        cfg.sealed = toHex(blob.pbData, blob.cbData);
        LocalFree(blob.pbData);
    }
    cfg.identity = std::move(id);
    return true;
}

DirectConfig loadDirectConfig() {
    DirectConfig cfg;
    auto doc = settings::read();
    auto sub = doc["directNetwork"];
    if (!sub.isObject()) return cfg;
    cfg.enabled = sub.boolean("enabled", true);
    cfg.lanEnabled = sub.boolean("lanEnabled", true);
    int port = sub.i32("port", int(DirectConfig::kDefaultPort));
    cfg.port = isValidDirectPort(port) ? static_cast<uint16_t>(port) : DirectConfig::kDefaultPort;
    cfg.token = sub.str("token");
    cfg.requirePassword = sub.boolean("requirePassword", true);
    cfg.passwordSalt = sub.str("passwordSalt");
    cfg.passwordHash = sub.str("passwordHash");
    const bool legacyHttps = sub.boolean("https", false);
    cfg.lanHttps = sub.boolean("lanHttps", legacyHttps);
    cfg.meshHttps = sub.boolean("meshHttps", legacyHttps);
    cfg.sealed = sub.str("sealedCertificate");
    std::vector<uint8_t> bytes;
    if (fromHex(cfg.sealed, bytes)) {
        DATA_BLOB input{DWORD(bytes.size()), bytes.data()}, blob{};
        if (CryptUnprotectData(&input, nullptr, nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &blob)) {
            if (blob.cbData == sizeof(lr_identity)) {
                auto id = emptyIdentity();
                memcpy(id.get(), blob.pbData, sizeof(*id));
                if (id->ca_len > 0 && id->ca_len <= 1024) cfg.identity = std::move(id);
            }
            SecureZeroMemory(blob.pbData, blob.cbData);
            LocalFree(blob.pbData);
        }
    }
    cfg.meshPassword = sub.boolean("meshPassword", false);
    cfg.meshEnabled = sub.boolean("meshEnabled", false);
    cfg.meshAudio = sub.boolean("meshAudio", false);
    cfg.meshInput = sub.boolean("meshInput", false);
    cfg.meshClipboard = sub.boolean("meshClipboard", false);
    cfg.meshFiles = sub.boolean("meshFiles", false);
    cfg.discoverable = sub.boolean("discoverable", true);
    cfg.allowInput = sub.boolean("allowInput", true);
    cfg.allowClipboard = sub.boolean("allowClipboard", true);
    cfg.allowFiles = sub.boolean("allowFiles", true);
    return cfg;
}

bool saveDirectConfig(const DirectConfig& cfg, std::string* err) {
    return settings::update([&](MutJsonVal root) {
        auto sub = root.addObj("directNetwork");
        sub.set("enabled", cfg.enabled)
           .set("lanEnabled", cfg.lanEnabled)
           .set("port", cfg.port)
           .set("token", cfg.token)
           .set("requirePassword", cfg.requirePassword)
           .set("passwordSalt", cfg.passwordSalt)
           .set("passwordHash", cfg.passwordHash)
           .set("sealedCertificate", cfg.sealed)
           .set("lanOnly", cfg.lanOnly)
           .set("https", cfg.anyHttps())
           .set("lanHttps", cfg.lanHttps).set("meshHttps", cfg.meshHttps)
           .set("meshPassword", cfg.meshPassword)
           .set("meshEnabled", cfg.meshEnabled)
           .set("meshAudio", cfg.meshAudio)
           .set("meshInput", cfg.meshInput)
           .set("meshClipboard", cfg.meshClipboard)
           .set("meshFiles", cfg.meshFiles)
           .set("discoverable", cfg.discoverable)
           .set("allowInput", cfg.allowInput)
           .set("allowClipboard", cfg.allowClipboard)
           .set("allowFiles", cfg.allowFiles);
    }, err);
}

std::vector<DirectInterface> listDirectInterfaces() {
    ULONG flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    ULONG size = 16384;
    std::vector<uint8_t> buf(size);
    ULONG ret = GetAdaptersAddresses(AF_INET, flags, nullptr,
                                     reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()), &size);
    if (ret == ERROR_BUFFER_OVERFLOW) {
        buf.resize(size);
        ret = GetAdaptersAddresses(AF_INET, flags, nullptr,
                                   reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()), &size);
    }
    if (ret != NO_ERROR) return {};

    struct Ranked {
        DirectInterface iface;
        int rank;
    };
    std::vector<Ranked> items;
    std::vector<std::string> seen;

    for (auto* adapter = reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data());
         adapter != nullptr;
         adapter = adapter->Next) {
        if (adapter->OperStatus != IfOperStatusUp) continue;
        if (adapter->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;

        std::string friendly = adapter->FriendlyName ? wideToUtf8(adapter->FriendlyName) : "";
        for (auto* ua = adapter->FirstUnicastAddress; ua != nullptr; ua = ua->Next) {
            if (!ua->Address.lpSockaddr || ua->Address.lpSockaddr->sa_family != AF_INET) continue;
            auto* sin = reinterpret_cast<const sockaddr_in*>(ua->Address.lpSockaddr);
            char ipBuf[INET_ADDRSTRLEN]{};
            if (!InetNtopA(AF_INET, &sin->sin_addr, ipBuf, sizeof(ipBuf))) continue;
            std::string ip(ipBuf);
            std::array<int, 4> octets{};
            if (ip.starts_with("127.") || ip.starts_with("169.254.") ||
                (parseIPv4(ip, octets) && octets[0] == 198 && (octets[1] == 18 || octets[1] == 19)) ||
                !insertUnique(seen, ip)) continue;

            std::string kind = classifyInterface(ip, friendly, adapter->IfType);
            DirectInterface entry{friendly.empty() ? ip : friendly, ip, kind + " \xC2\xB7 " + ip};
            int rank = sortRank(entry, adapter->IfType);
            items.push_back({std::move(entry), rank});
        }
    }

    insertionSort(items.begin(), items.end(), [](const Ranked& a, const Ranked& b) {
        if (a.rank != b.rank) return a.rank < b.rank;
        if (a.iface.name != b.iface.name) return a.iface.name < b.iface.name;
        return a.iface.address < b.iface.address;
    });

    std::vector<DirectInterface> out;
    out.reserve(items.size());
    for (auto& item : items) out.push_back(std::move(item.iface));
    return out;
}

std::string resolveDirectHostIP(const std::string& hostHeader, const std::string& clientIP) {
    auto active = listDirectInterfaces();
    if (active.empty()) return {};

    if (!hostHeader.empty()) {
        std::string host = stripPort(hostHeader);
        for (const auto& iface : active) {
            if (iface.address == host) return iface.address;
        }
    }
    std::array<int, 4> clientParts{};
    if (!clientIP.empty() && parseIPv4(clientIP, clientParts)) {
        std::string prefix24 = std::to_string(clientParts[0]) + "." +
                               std::to_string(clientParts[1]) + "." +
                               std::to_string(clientParts[2]) + ".";
        for (const auto& iface : active) {
            if (iface.address.starts_with(prefix24)) return iface.address;
        }
        std::string prefix16 = std::to_string(clientParts[0]) + "." +
                               std::to_string(clientParts[1]) + ".";
        for (const auto& iface : active) {
            if (iface.address.starts_with(prefix16)) return iface.address;
        }
    }
    return active.front().address;
}

std::string directBaseURL(const std::string& ip, uint16_t port, bool https) {
    return (https ? "https://" : "http://") + ip + ":" + std::to_string(port);
}

void writeDirectStatus(MutJsonVal payload, const DirectConfig& cfg, const std::string& error) {
    auto ifaces = listDirectInterfaces();
    if (cfg.identity) payload.set("fingerprint", toHex(cfg.identity->fingerprint, 32));
    payload.set("enabled", cfg.enabled)
           .set("lanEnabled", cfg.lanEnabled)
           .set("port", cfg.port)
           .set("requirePassword", cfg.requirePassword)
           .set("passwordSet", cfg.passwordSet())
           .set("lanOnly", cfg.lanOnly)
           .set("https", cfg.anyHttps())
           .set("lanHttps", cfg.lanHttps).set("meshHttps", cfg.meshHttps)
           .set("meshPassword", cfg.meshPassword)
           .set("meshEnabled", cfg.meshEnabled)
           .set("meshAudio", cfg.meshAudio)
           .set("meshInput", cfg.meshInput)
           .set("meshClipboard", cfg.meshClipboard)
           .set("meshFiles", cfg.meshFiles)
           .set("discoverable", cfg.discoverable)
           .set("allowInput", cfg.allowInput)
           .set("allowClipboard", cfg.allowClipboard)
           .set("allowFiles", cfg.allowFiles);
    cfg.trust->status(payload.addObj("trust"));
    auto addresses = payload.addArr("addresses");
    auto urls = payload.addArr("urls");
    std::string meshUrl;
    for (const auto& iface : ifaces) {
        auto url = directBaseURL(iface.address, cfg.port, cfg.httpsFor(iface.address));
        // The Mesh page needs the adapter even while Mesh is off, to tell setup apart from a closed route.
        if (meshUrl.empty() && iface.label.starts_with("Cloudflare Mesh")) meshUrl = url;
        // Never offer an address whose route is closed. The master switch is left out on purpose.
        if (isMeshIP(iface.address) ? !cfg.meshEnabled : !cfg.lanEnabled) continue;
        addresses.pushObj()
            .set("interface", iface.name)
            .set("address", iface.address)
            .set("label", iface.label)
            .set("url", url);
        urls.push(url);
    }
    if (!meshUrl.empty()) payload.set("meshUrl", meshUrl);
    if (!error.empty()) payload.set("error", error);
}

MutJsonDoc directStatusDoc(const DirectConfig& cfg, const std::string& error) {
    auto doc = MutJsonDoc::object();
    writeDirectStatus(doc.root(), cfg, error);
    return doc;
}

} // namespace tv
