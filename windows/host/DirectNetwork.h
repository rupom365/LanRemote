#pragma once
#include <cstdint>
#include "Json.h"
#include "DeviceTrust.h"
#include <memory>
#include "lr_https.h"
#include <string>
#include <string_view>
#include <vector>

namespace tv {

// Loopback-only control API used by the desktop panel, tray and CLI.
constexpr uint16_t kLocalControlPort = 17591;
// UDP port answering LAN discovery probes from the Android app.
constexpr uint16_t kDiscoveryPort = 47575;

constexpr size_t kMinPasswordLength = 4;
constexpr size_t kMaxPasswordLength = 128;

// LAN sharing configuration (persisted under "directNetwork" in settings.json).
struct DirectConfig {
    static constexpr uint16_t kDefaultPort = 7575;
    bool enabled = true;     // master switch for both routes
    bool lanEnabled = true;  // local network route (every address outside Mesh)
    uint16_t port = kDefaultPort;
    // Credential generation for invalidating in-flight password checks. Never a cookie.
    std::shared_ptr<DeviceTrust> trust = std::make_shared<DeviceTrust>();
    std::shared_ptr<lr_identity> identity;
    std::string sealed;
    std::string token;
    bool requirePassword = true;
    std::string passwordSalt; // hex
    std::string passwordHash; // hex PBKDF2-HMAC-SHA256
    bool meshEnabled = false, meshPassword = false;
    bool lanOpen() const { return enabled && lanEnabled; }
    bool meshOpen() const { return enabled && meshEnabled; }
    // A closed route must look like a closed port, so the listener only runs while one is open.
    bool reachable() const { return lanOpen() || meshOpen(); }
    bool routeOpen(std::string_view localAddress) const;
    bool lanHttps = false, meshHttps = false;
    bool anyHttps() const { return lanHttps || meshHttps; }
    bool httpsFor(std::string_view address) const;
    bool encryptionChanged(const DirectConfig& other) const {
        return lanHttps != other.lanHttps || meshHttps != other.meshHttps;
    }
    bool meshAudio = false, meshInput = false, meshClipboard = false, meshFiles = false;
    bool inputFor(bool mesh) const { return allowInput && (!mesh || meshInput); }
    bool clipboardFor(bool mesh) const { return allowClipboard && (!mesh || meshClipboard); }
    bool filesFor(bool mesh) const { return allowFiles && (!mesh || meshFiles); }
    bool lanOnly = true;      // refuse peers that are not on a private / link-local address
    bool discoverable = true; // answer LAN discovery probes
    bool allowInput = true;   // keyboard & mouse control (off = view only)
    bool allowClipboard = true;
    bool allowFiles = true;

    bool passwordSet() const { return !passwordSalt.empty() && !passwordHash.empty(); }
    // A viewer may sign in (or connect without signing in when no password is required).
    bool loginPossible() const { return !requirePassword || passwordSet(); }
};

struct DirectInterface {
    std::string name;
    std::string address;
    std::string label;
};

bool isValidDirectPort(int port);
std::string generateDirectToken(std::string* err = nullptr);
bool constantTimeEqual(std::string_view a, std::string_view b);

// Password helpers. setDirectPassword() stores a salted PBKDF2 hash and rotates the session secret.
bool setDirectPassword(DirectConfig& cfg, std::string_view password, std::string* err = nullptr);
void clearDirectPassword(DirectConfig& cfg);
bool verifyDirectPassword(const DirectConfig& cfg, std::string_view password);

// True for loopback, RFC 1918, CGNAT (100.64/10), link-local and IPv6 ULA / link-local peers.
bool isMeshIP(std::string_view ip);
bool isPrivatePeerAddress(std::string_view ip);

bool issueCertificate(DirectConfig& cfg, bool test);
DirectConfig loadDirectConfig();
bool saveDirectConfig(const DirectConfig& cfg, std::string* err = nullptr);

std::vector<DirectInterface> listDirectInterfaces();
std::string resolveDirectHostIP(const std::string& hostHeader, const std::string& clientIP);
std::string directBaseURL(const std::string& ip, uint16_t port, bool https = false);
void writeDirectStatus(MutJsonVal out, const DirectConfig& cfg, const std::string& error);
MutJsonDoc directStatusDoc(const DirectConfig& cfg, const std::string& error);

} // namespace tv
