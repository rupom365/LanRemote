#pragma once
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

// The other phones and computers this PC controls: a saved list, a search of the local network, and viewer windows.
namespace tv::devices {

struct Device {
    std::string address; // "192.168.1.23:7575"
    std::string name;    // as the device calls itself, or as the owner renamed it
    bool phone = false, renamed = false;
    bool https = false;  // has proved itself over HTTPS before, so plain HTTP is no longer good enough
};

std::vector<Device> load();
bool save(const std::vector<Device>& list);

// Accepts "192.168.1.23", "192.168.1.23:7575" and the full address as a device shows it. Empty when it is not
// an address on a local network or in Cloudflare Mesh.
std::string parseAddress(std::string text);

// Asks every local network which hosts are there. Takes about 1.5 seconds. This PC is left out.
std::vector<Device> discover();

struct Hello {
    // Untrusted: the device uses HTTPS and this PC does not trust its certificate yet.
    // Downgraded: it used HTTPS before, and something at its address now offers only plain HTTP.
    enum State { Offline, Online, Untrusted, Downgraded } state = Offline;
    std::string name;
    bool phone = false, https = false;
};
Hello probe(const std::string& address, bool usedHttps);

// A phone's own certificate authority, before this PC trusts it.
struct Authority { std::vector<uint8_t> der; std::wstring fingerprint; };
// Whether a certificate is an authority that can vouch for private network and Mesh addresses, and for nothing else.
bool onlyPrivateAuthority(std::string_view der);
// Empty when the phone does not offer one, or when it could vouch for more than that.
Authority fetchAuthority(const std::string& address);
// Adds it for the current user, for HTTPS servers only. Windows shows its own question.
bool trust(const Authority& authority);

// Opens the device's window, or brings it to the front.
void open(const std::string& address, bool phone, bool https);

// Where a device's window keeps its sign-in and settings. Every device has its own folder.
std::wstring viewerFolder(const std::wstring& address);
// Closes the device's window and deletes that folder. Takes a few seconds, so call it in the background.
void forget(const std::string& address);

} // namespace tv::devices

namespace tv {
// The window itself, in its own process: LanRemote.exe --view=192.168.1.23:7575 [--phone] [--https]
int runViewer(HINSTANCE instance, std::wstring_view cmdLine);
}
