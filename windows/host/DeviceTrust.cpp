#include "DeviceTrust.h"
#include "DirectNetwork.h"
#include "SettingsStore.h"
#include <windows.h>
#include <bcrypt.h>
#include <algorithm>
#include <array>
#include <cstring>

namespace tv {
namespace {
bool hexValue(const std::string& s, size_t length) {
    return s.size() == length && s.find_first_not_of("0123456789abcdef") == std::string::npos;
}
bool decode(const std::string& in, uint8_t* bytes, size_t count) {
    if (!hexValue(in, count * 2)) return false;
    auto digit = [](char c) { return c <= '9' ? c - '0' : c - 'a' + 10; };
    for (size_t i = 0; i < count; ++i) bytes[i] = uint8_t(16 * digit(in[2*i]) + digit(in[2*i+1]));
    return true;
}
bool sha256(const std::string& data, uint8_t digest[32]) {
    return BCryptHash(BCRYPT_SHA256_ALG_HANDLE, nullptr, 0,
        reinterpret_cast<PUCHAR>(const_cast<char*>(data.data())), ULONG(data.size()), digest, 32) == 0;
}
std::string digestHex(const std::string& data) {
    uint8_t bytes[32];
    if (!sha256(data, bytes)) return {};
    const char* hex = "0123456789abcdef";
    std::string out;
    for (auto b : bytes) { out += hex[b >> 4]; out += hex[b & 15]; }
    return out;
}

bool validProof(const std::string& key, const std::string& signature, const std::string& message) {
    struct Blob { BCRYPT_ECCKEY_BLOB header; uint8_t xy[64]; };
    Blob blob{{BCRYPT_ECDSA_PUBLIC_P256_MAGIC, 32}, {}};
    uint8_t sig[64], digest[32];
    if (!decode(key, blob.xy, 64) || !decode(signature, sig, 64) || !sha256(message, digest)) return false;
    BCRYPT_KEY_HANDLE pub = nullptr;
    if (BCryptImportKeyPair(BCRYPT_ECDSA_P256_ALG_HANDLE, nullptr, BCRYPT_ECCPUBLIC_BLOB, &pub,
                            reinterpret_cast<PUCHAR>(&blob), sizeof(blob), 0) != 0) return false;
    const auto result = BCryptVerifySignature(pub, nullptr, digest, 32, sig, 64, 0);
    BCryptDestroyKey(pub);
    return result == 0;
}

std::string safeLabel(const std::string& input) {
    std::string label;
    for (unsigned char c : input) {
        if (label.size() >= 40) break;
        if (c >= 32 && c < 127) label += char(c);
    }
    return label.empty() ? "Device" : label;
}
} // namespace

std::string loginOwner(const std::string& cookie) {
    return hexValue(cookie, 32) ? digestHex(cookie) : std::string{};
}

void DeviceTrust::load() {
    auto doc = settings::read();
    doc["trustedDevices"].forEachArray([&](JsonVal v) {
        const auto key = v.str("key");
        if (!hexValue(key, 128) || devices.size() >= 32) return;
        const auto id = digestHex(key);
        if (!id.empty()) devices.push_back({key, id, safeLabel(v.str("name")), v.boolean("mesh", false)});
    });
}
bool DeviceTrust::pairing() const { return GetTickCount64() < pairingUntil; }

void DeviceTrust::status(MutJsonVal out) const {
    auto list = out.addArr("devices");
    for (const auto& d : devices) list.pushObj().set("name", d.name).set("id", d.id).set("mesh", d.mesh);
    const auto now = GetTickCount64();
    if (now < pairingUntil) {
        out.set("pairingMesh", pairingMesh);
        out.set("seconds", uint64_t((pairingUntil - now + 999) / 1000));
        if (!pending.key.empty()) out.addObj("pending").set("name", pending.name).set("id", pending.id);
    }
}
void DeviceTrust::cancel() {
    pairingUntil = 0;
    pairingMesh = false;
    pending = {};
    std::erase_if(challenges, [](const auto& c) { return c.pair; });
}
void DeviceTrust::resetSessions() {
    cancel();
    challenges.clear();
    logins.clear();
}
bool DeviceTrust::manage(const std::string& action, const std::string& id, bool persist, std::string& error) {
    if (action == "cancel") { cancel(); return true; }
    if (action == "begin" || action == "beginMesh") {
        if (devices.size() >= 32) { error = "Remove a trusted device first (limit 32)."; return false; }
        cancel();
        pairingMesh = action == "beginMesh";
        pairingUntil = GetTickCount64() + 120000;
        return true;
    }
    auto next = devices;
    if (action == "approve" || action == "approveMesh") {
        if (!pairing() || pending.key.empty() || pending.id != id || pending.mesh != (action == "approveMesh")) {
            error = "The request expired or changed. Start pairing again."; return false;
        }
        next.push_back(pending);
    } else if (action == "grantMesh" || action == "blockMesh") {
        auto item = std::find_if(next.begin(), next.end(), [&](const auto& d) { return d.id == id; });
        if (item == next.end()) { error = "Unknown trusted device."; return false; }
        item->mesh = action == "grantMesh";
    } else if (action == "revoke") {
        if (!std::erase_if(next, [&](const auto& d) { return d.id == id; })) {
            error = "This device is no longer trusted."; return false;
        }
    } else {
        error = "Unknown trust action."; return false;
    }
    if (persist && !settings::update([&](MutJsonVal root) {
        auto list = root.addArr("trustedDevices");
        for (const auto& d : next) list.pushObj().set("key", d.key).set("name", d.name).set("mesh", d.mesh);
    }, &error)) return false;
    devices = std::move(next);
    cancel();
    if (action == "revoke" || action == "blockMesh") {
        std::erase_if(logins, [&](const auto& item) {
            return item.device == id && (action == "revoke" || !item.meshPeer.empty());
        });
        challenges.clear();
    }
    return true;
}

std::string DeviceTrust::issue(const std::string& device, const std::string& meshPeer) {
    const auto now = GetTickCount64();
    std::erase_if(logins, [&](const auto& l) { return now >= l.expires; });
    if (logins.size() >= 512) return {};
    auto cookie = generateDirectToken();
    auto owner = loginOwner(cookie);
    if (owner.empty()) return {};
    logins.push_back({owner, device, meshPeer, now + 12ULL * 60 * 60 * 1000});
    return cookie;
}
const DeviceTrust::Login* DeviceTrust::findLogin(const std::string& owner) const {
    const auto now = GetTickCount64();
    for (const auto& item : logins)
        if (now < item.expires && constantTimeEqual(item.owner, owner)) return &item;
    return nullptr;
}
void DeviceTrust::logout(const std::string& owner) {
    std::erase_if(logins, [&](const auto& item) { return item.owner == owner; });
}

int DeviceTrust::request(JsonVal body, MutJsonVal response, std::string& cookie, std::string& error, const std::string& meshPeer) {
    const auto now = GetTickCount64();
    const auto key = body.str("key");
    const auto action = body.str("action");
    const bool pair = body.boolean("pair", false);
    auto fail = [&](int status, const char* reason) { error = reason; return status; };
    if (!hexValue(key, 128)) return fail(400, "Invalid device key.");
    const auto existing = std::find_if(devices.begin(), devices.end(), [&](const auto& d) { return d.key == key; });
    if (!meshPeer.empty() && !pair && (existing == devices.end() || !existing->mesh))
        return fail(403, "This device needs Mesh approval on the PC.");
    if (pair) {
        if (!pairing() || pairingMesh != !meshPeer.empty())
            return fail(403, meshPeer.empty() ? "On the PC, open Security and select Add device first." :
                "On the PC, open Cloudflare Mesh and select Pair device first.");
        if (existing != devices.end()) return fail(409, "Already trusted. Reconnect to sign in.");
        if (!pending.key.empty() && pending.key != key) return fail(409, "Another pairing request is pending.");
    } else if (existing == devices.end()) return fail(401, "This device has not been approved.");
    std::erase_if(challenges, [&](const auto& c) { return now >= c.expires; });
    if (action == "challenge") {
        if (challenges.size() >= 128) return fail(429, "Too many requests. Try again in a minute.");
        auto nonce = generateDirectToken();
        if (nonce.empty()) return fail(500, "Could not generate a challenge.");
        challenges.push_back({nonce, key, meshPeer, pair, now + 30000});
        response.set("nonce", nonce);
        return 200;
    }
    if (action != "prove") return fail(400, "Unknown device request.");
    const auto nonce = body.str("nonce");
    const auto challenge = std::find_if(challenges.begin(), challenges.end(), [&](const auto& c) {
        return c.nonce == nonce && c.key == key && c.pair == pair && c.meshPeer == meshPeer;
    });
    if (challenge == challenges.end()) return fail(401, "Challenge expired. Please retry.");
    challenges.erase(challenge);
    const auto message = std::string("LanRemote-v1|") + (pair ? (meshPeer.empty() ? "pair|" : "mesh-pair|") : meshPeer.empty() ? "login|" : "mesh|") + nonce + "|" + key;
    if (!validProof(key, body.str("signature"), message)) return fail(401, "Invalid device signature.");
    if (pair) {
        auto id = digestHex(key);
        if (id.empty()) return fail(500, "Could not identify this device.");
        pending = {key, id, safeLabel(body.str("name")), !meshPeer.empty()};
        response.set("pending", true);
    } else {
        cookie = issue(existing->id, meshPeer);
        if (cookie.empty()) return fail(503, "Could not create a login session.");
        response.set("ok", true);
    }
    return 200;
}
} // namespace tv
