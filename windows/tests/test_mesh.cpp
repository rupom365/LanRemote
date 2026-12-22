#include "DirectNetwork.h"
#include "HostInternal.h"
#include <windows.h>
#include <bcrypt.h>
#include <array>

static std::string hex(const unsigned char* data, size_t len) {
    std::string result;
    for (size_t i = 0; i < len; ++i) {
        char piece[3];
        snprintf(piece, sizeof piece, "%02x", data[i]);
        result += piece;
    }
    return result;
}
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
    CHECK(!cfg.meshPassword && !cfg.anyHttps());
    for (bool lan : {false, true}) for (bool mesh : {false, true}) {
        cfg.lanHttps = lan;
        cfg.meshHttps = mesh;
        CHECK(cfg.httpsFor("192.168.1.42") == lan);
        CHECK(cfg.httpsFor(peer) == mesh);
        CHECK(cfg.httpsFor("::ffff:100.96.1.8") == mesh);
        CHECK(cfg.anyHttps() == (lan || mesh));
    }
    cfg.lanHttps = cfg.meshHttps = false;
    CHECK(directBaseURL(peer,7575,true)=="https://100.96.1.8:7575");
    CHECK(setDirectPassword(cfg,"test password for Mesh"));
    cfg.meshEnabled = true;
    http::Request req;
    req.remote_addr=peer;
    req.local_addr="100.96.1.9";
    req.headers["cookie"]="tr_direct="+trust.issue({},peer);
    CHECK(!host_detail::isDirectAuthorized(req,cfg));
    cfg.meshPassword=true;
    CHECK(host_detail::isDirectAuthorized(req,cfg));
    CHECK(trust.devices.empty());
    // Local network access is its own route: off refuses LAN requests and keeps Mesh.
    http::Request lan;
    lan.remote_addr="192.168.1.3";
    lan.local_addr="192.168.1.2";
    lan.headers["cookie"]="tr_direct="+trust.issue({});
    CHECK(cfg.lanEnabled && host_detail::isDirectAuthorized(lan,cfg));
    cfg.lanEnabled=false;
    CHECK(!host_detail::isDirectAuthorized(lan,cfg) && host_detail::isDirectAuthorized(req,cfg));
    CHECK(!cfg.routeOpen("192.168.1.2") && !cfg.routeOpen("127.0.0.1") && cfg.routeOpen(peer) && cfg.reachable());
    cfg.requirePassword=false;
    CHECK(!host_detail::isDirectAuthorized(lan,cfg));
    cfg.requirePassword=true;
    cfg.meshEnabled=false;
    CHECK(!cfg.reachable() && !host_detail::isDirectAuthorized(req,cfg));
    cfg.meshEnabled=cfg.lanEnabled=true;
    cfg.enabled=false;
    CHECK(!cfg.reachable() && !host_detail::isDirectAuthorized(lan,cfg));
    cfg.enabled=true;
    req.remote_addr="100.96.1.10";
    CHECK(!host_detail::isDirectAuthorized(req,cfg));
    req.remote_addr=peer;
    req.local_addr="192.168.1.2";
    CHECK(!host_detail::isDirectAuthorized(req,cfg));
    req.remote_addr="192.168.1.3";
    CHECK(!host_detail::isDirectAuthorized(req,cfg));
    req.local_addr="100.96.1.9";
    req.remote_addr=peer;
    req.headers["cookie"]="tr_direct="+trust.issue({});
    CHECK(!host_detail::isDirectAuthorized(req,cfg));
    cfg.meshPassword=false;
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

    BCRYPT_KEY_HANDLE signer{};
    CHECK(!BCryptGenerateKeyPair(BCRYPT_ECDSA_P256_ALG_HANDLE, &signer, 256, 0));
    CHECK(!BCryptFinalizeKeyPair(signer, 0));
    unsigned char pub[sizeof(BCRYPT_ECCKEY_BLOB)+64];
    ULONG count = 0;
    CHECK(!BCryptExportKey(signer,nullptr,BCRYPT_ECCPUBLIC_BLOB,pub,sizeof pub,&count,0));
    const auto deviceKey = hex(pub+sizeof(BCRYPT_ECCKEY_BLOB),64);
    auto request = [&](bool pair, std::string nonce, std::string signature, const std::string& from) {
        auto doc = MutJsonDoc::object();
        doc.root().set("action",nonce.empty()?"challenge":"prove").set("key",deviceKey)
            .set("pair",pair).set("nonce",nonce).set("signature",signature);
        auto out = MutJsonDoc::object();
        return trust.request(JsonDoc::parse(doc.dump()).root(),out.root(),cookie,error,from);
    };
    auto sign = [&](std::string purpose, const std::string& nonce) {
        auto msg = "LanRemote-v1|" + purpose + "|" + nonce + "|" + deviceKey;
        unsigned char digest[32], sig[64];
        if (BCryptHash(BCRYPT_SHA256_ALG_HANDLE,nullptr,0,reinterpret_cast<PUCHAR>(msg.data()),ULONG(msg.size()),digest,32)
            || BCryptSignHash(signer,nullptr,digest,32,sig,64,&count,0)) return std::string{};
        return hex(sig,64);
    };
    CHECK(trust.manage("begin",{},false,error));
    CHECK(request(true,{},{},peer)==403);
    CHECK(trust.manage("beginMesh",{},false,error));
    CHECK(request(true,{},{},{})==403 && request(true,{},{},peer)==200);
    auto nonce = trust.challenges.back().nonce;
    auto sig = sign("mesh-pair",nonce);
    CHECK(request(true,nonce,sig,"100.96.1.9")==401);
    CHECK(request(true,nonce,sig,peer)==200 && cookie.empty());
    const auto id = trust.pending.id;
    CHECK(request(false,{},{},peer)==403 && !trust.manage("approve",id,false,error));
    CHECK(trust.manage("approveMesh",id,false,error));
    CHECK(request(false,{},{},peer)==200);
    nonce = trust.challenges.back().nonce;
    CHECK(request(false,nonce,sign("login",nonce),peer)==401);
    CHECK(request(false,{},{},peer)==200);
    nonce = trust.challenges.back().nonce;
    sig = sign("mesh",nonce);
    CHECK(request(false,nonce,sig,peer)==200 && !cookie.empty());
    CHECK(request(false,nonce,sig,peer)==401);
    CHECK(trust.manage("blockMesh",id,false,error) && !trust.findLogin(loginOwner(cookie)));
    BCryptDestroyKey(signer);
}
