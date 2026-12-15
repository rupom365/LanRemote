#include "DirectNetwork.h"
#include <cstdio>
using namespace tv;
#define CHECK(condition) do { if (!(condition)) { printf("failed at %d", __LINE__); return 1; } } while (0)
int main() {
    CHECK(isMeshIP("100.96.0.0") && isMeshIP("100.111.255.255"));
    CHECK(!isMeshIP("100.95.255.255") && !isMeshIP("100.112.0.0") && !isMeshIP("10.0.0.1"));
    DirectConfig cfg;
    CHECK(!cfg.meshEnabled && !cfg.inputFor(true) && !cfg.clipboardFor(true) && !cfg.filesFor(true));
    CHECK(cfg.inputFor(false) && cfg.clipboardFor(false) && cfg.filesFor(false));
    cfg.meshInput = cfg.meshFiles = cfg.meshClipboard = true;
    CHECK(cfg.inputFor(true) && cfg.clipboardFor(true) && cfg.filesFor(true));
    cfg.allowInput = cfg.allowFiles = cfg.allowClipboard = false;
    CHECK(!cfg.inputFor(true) && !cfg.clipboardFor(true) && !cfg.filesFor(true));
    auto& trust = *cfg.trust;
    const std::string key(128, 'a'), peer = "100.96.1.8";
    trust.devices.push_back({key,"phone","Test phone"});
    std::string error, cookie;
    auto query = [&](bool pair, const std::string& from) {
        auto doc = MutJsonDoc::object();
        doc.root().set("action","challenge").set("key",key).set("pair",pair);
        auto out = MutJsonDoc::object();
        return trust.request(JsonDoc::parse(doc.dump()).root(),out.root(),cookie,error,from);
    };
    CHECK(query(false,peer)==403 && query(false,{})==200);
    CHECK(trust.manage("grantMesh","phone",false,error));
    CHECK(query(true,peer)==403 && query(false,peer)==200);
    auto local = loginOwner(trust.issue("phone"));
    auto remote = loginOwner(trust.issue("phone",peer));
    CHECK(trust.findLogin(remote) && trust.findLogin(remote)->meshPeer == peer);
    CHECK(trust.manage("blockMesh","phone",false,error));
    CHECK(!trust.findLogin(remote) && trust.findLogin(local) && query(false,peer)==403);
    CHECK(trust.manage("revoke","phone",false,error) && !trust.findLogin(local));
}
