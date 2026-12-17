#pragma once
#include "Json.h"
#include <cstdint>
#include <string>
#include <vector>

namespace tv {
// Shared across listener reconfigurations. Access only under the host mutex.
// Only approved public keys and their labels are persisted.
struct DeviceTrust {
    struct Device { std::string key, id, name; bool mesh = false; };
    struct Challenge { std::string nonce, key, meshPeer; bool pair; uint64_t expires; };
    struct Login { std::string owner, device, meshPeer; uint64_t expires; };
    std::vector<Device> devices;
    std::vector<Challenge> challenges;
    std::vector<Login> logins;
    Device pending;
    bool pairingMesh = false;
    uint64_t pairingUntil = 0;

    void load();
    void status(MutJsonVal out) const;
    bool pairing() const;
    void cancel();
    void resetSessions();
    bool manage(const std::string& action, const std::string& id, bool persist, std::string& error);
    int request(JsonVal body, MutJsonVal response, std::string& cookie, std::string& error, const std::string& meshPeer = {});
    std::string issue(const std::string& device, const std::string& meshPeer = {});
    const Login* findLogin(const std::string& owner) const;
    void logout(const std::string& owner);
};
std::string loginOwner(const std::string& cookie);
}
