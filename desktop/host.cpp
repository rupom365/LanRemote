#include "host.h"
#include "auth.h"
#include "tailhttp.h"
#include "lr_https.h"
#include <sys/stat.h>
#include "tailrtc.h"
#include "TailOpus.h"
#include "Json.h"
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <unistd.h>
#include <fcntl.h>
#include <fstream>
#include <map>
#include <set>
#include <mutex>
#include <atomic>
#include <chrono>
#include <deque>

using std::string;
using tv::MutJsonDoc;
using Clock=std::chrono::steady_clock;
using Time=Clock::time_point;
using namespace std::chrono_literals;

const char *lr_version(){return LR_VERSION;}
int lr_network(const char *ip){
    in_addr addr{};
    if(inet_pton(AF_INET,ip,&addr)!=1)return 0;
    uint32_t n=ntohl(addr.s_addr);
    if((n>>20)==0x646)return 2;
    return (n>>24)==10 || (n>>20)==0xac1 || (n>>16)==0xc0a8;
}
static std::map<string,string> adapters(){
    std::map<string,string> result;
    ifaddrs *list=nullptr;
    if(getifaddrs(&list))return result;
    for(auto p=list;p;p=p->ifa_next){
        if(!p->ifa_addr || p->ifa_addr->sa_family!=AF_INET || !(p->ifa_flags&IFF_UP))continue;
        char ip[INET_ADDRSTRLEN];
        if(!inet_ntop(AF_INET,&((sockaddr_in*)p->ifa_addr)->sin_addr,ip,sizeof ip))continue;
        string name=p->ifa_name;
        int zone=lr_network(ip);
        if(zone==1 || (zone==2 && (name.rfind("utun",0)==0 || name.find("WARP")!=string::npos ||
            name.find("warp")!=string::npos || name.find("Cloudflare")!=string::npos))) result[ip]=name;
    }
    freeifaddrs(list);
    return result;
}
const char *lr_addresses(){
    static thread_local string out;
    auto d=MutJsonDoc::array();
    for(auto &[ip,name]:adapters())d.root().pushObj().set("ip",ip).set("name",name).set("mesh",lr_network(ip.c_str())==2);
    out=d.dump();return out.c_str();
}

namespace {
enum {LAN=1,MESH=2};
struct Record {
    Time until;
    string ip,key,purpose;
    int route=0,attempts=0;
};
// One listener per route. Its own address, certificate and handler keep the routes apart.
struct Route {
    string ip,adapter;
    lr_identity identity{};
    bool https=false;
    tailhttp_server_t *server=nullptr;
    string authority()const{return ip+":7575";}
    string origin()const{return (https?"https://":"http://")+authority();}
};
struct Host {
    string passwordHash,web,store,sessionID,owner,pending,pendingIP;
    Route lan,mesh;
    bool meshPassword=false,strongPassword=false,input=false,sound=false,running=false;
    int width=0,height=0,rtcRoute=0,pendingRoute=0;
    Time deadline{},firstFrameBy{};
    std::map<string,Record> cookies,nonces,rates;
    tailrtc_t *rtc=nullptr;
    TailOpusEncoder *opus=nullptr;
    float pcm[1920];
    size_t count=0;
    uint32_t ts=0;
    std::atomic<bool> disconnected{false},connected{false};
    // control serialises start, stop and route changes, which close listeners without holding mutex.
    std::mutex mutex,queueMutex,control;
    std::deque<string> events;

    Route &at(int route){return route==MESH?mesh:lan;}
    void clearPair(){deadline={};pending.clear();pendingIP.clear();pendingRoute=0;nonces.clear();}
    void drop(){
        if(!rtc)return;
        tailrtc_destroy(rtc);rtc=nullptr;
        if(opus)tailopus_destroy(opus);
        opus=nullptr;count=0;ts=0;rtcRoute=0;
        sessionID.clear();owner.clear();connected=false;disconnected=false;
        std::lock_guard lock(queueMutex);
        events.clear();events.push_back("{\"reset\":true}");
    }
    void clean(){
        auto now=Clock::now();
        for(auto map:{&cookies,&rates,&nonces})
            for(auto it=map->begin();it!=map->end();)
                if(it->second.until<=now)it=map->erase(it);else ++it;
        if(deadline!=Time{} && deadline<=now)clearPair();
        if(rtc && (disconnected || (!connected && now>firstFrameBy) || !cookies.count(owner)))drop();
    }
} h;

// A device paired on one route cannot sign in on the other.
string grant(int route,const string &key){return (route==MESH?"Mesh ":"LAN ")+key;}

std::set<string> grants(const string &file){
    std::ifstream in(file);
    std::set<string> result;
    string line;
    while(std::getline(in,line)){
        auto pos=line.find(' ');
        if((line.rfind("Mesh ",0)==0 || line.rfind("LAN ",0)==0) && auth::valid(line.substr(pos+1)))result.insert(line);
    }
    return result;
}
bool save(const string &file,const std::set<string>&keys){
    string tmp=file+"."+auth::randomID();
    int fd=open(tmp.c_str(),O_WRONLY|O_CREAT|O_EXCL,0600);
    if(fd<0)return false;
    bool ok=true;
    for(auto &k:keys)if(dprintf(fd,"%s\n",k.c_str())<0)ok=false;
    if(close(fd)!=0)ok=false;
    if(ok && rename(tmp.c_str(),file.c_str())==0)return true;
    unlink(tmp.c_str());return false;
}
void message(void*,const uint8_t *b,size_t n){
    if(!h.input || !n || n>4096)return;
    auto doc=MutJsonDoc::object();
    auto e=doc.root();
    int t=b[0];
    if(t=='{'){
        auto obj=tv::JsonDoc::parse({(const char*)b,n});
        if(obj["type"].str()!="text" || !obj["text"].isString())return;
        e.set("text",obj["text"].str());
    }else if(t==5||t==6){
        if(n<4 || n!=4u+b[3])return;
        string key((const char*)b+4,n-4);
        if(key.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")!=string::npos)return;
        e.set("key",key).set("down",t==5);
    }else{
        if(t<1||t>4||n!=(t==1?10u:t==4?15u:11u))return;
        auto coord=[&](int i){return (b[i]+256*b[i+1])/65535.;};
        if(t!=4 || (b[2]&2)){int i=t==1?2:3;e.set("x",coord(i)).set("y",coord(i+2));}
        if(t==2||t==3)e.set("button",int(b[2])).set("down",t==2);
        if(t==4){
            float x,y;memcpy(&x,b+7,4);memcpy(&y,b+11,4);
            if(!std::isfinite(x)||!std::isfinite(y))return;
            e.set("dx",double(x)).set("dy",double(y));
        }
    }
    std::lock_guard lock(h.queueMutex);
    if(h.events.size()>=256){h.events.clear();h.events.push_back("{\"reset\":true}");}
    h.events.push_back(doc.dump());
}
// The route comes from the listener the request arrived on, never from the request itself.
void handle(tailhttp_conn_t *conn,const tailhttp_req_t *req,int route){
    string path=req->path,peer=req->peer_ip,method=req->method;
    bool get=method=="GET",post=method=="POST",mesh=route==MESH;
    auto header=[&](const char *k){auto v=tailhttp_header(req,k);return string(v?v:"");};
    std::unique_lock lock(h.mutex);
    auto &r=h.at(route);
    auto error=[&](int code=403,const char *msg="Access denied"){
        lock.unlock();tailhttp_send_error(conn,code,msg,nullptr,code==401);
    };
    auto origin=header("Origin");
    if(!h.running || !r.server || lr_network(peer.c_str())!=route || header("Host")!=r.authority() ||
        ((!get||!origin.empty()) && origin!=r.origin()))return error();
    if(get && path.rfind("/api/",0)!=0){
        string root=h.web;
        lock.unlock();
        tailhttp_serve_static(conn,root.c_str(),path.rfind("/display/",0)==0?"/":path.c_str());
        return;
    }
    if(req->body_len>131072)return error(413);
    auto body=tv::JsonDoc::parse({req->body?req->body:"",req->body_len});
    auto doc=MutJsonDoc::object();
    auto out=doc.root();
    auto send=[&](string extra=""){
        lock.unlock();
        auto json=doc.dump();
        tailhttp_send_json(conn,200,json.c_str(),json.size(),extra.c_str());
    };
    h.clean();
    char raw[64]={};
    bool found=tailhttp_cookie(req,"tr_direct",raw,sizeof raw);
    string cookie=raw;
    bool authorized=found && h.cookies.count(cookie) && h.cookies.at(cookie).ip==peer &&
        h.cookies.at(cookie).route==route;
    if(get && (path=="/api/hello"||path=="/api/status")){
        if(path=="/api/status"&&!authorized)return error(401,"Sign in to connect");
        char name[256]={};gethostname(name,sizeof(name)-1);
#ifdef __APPLE__
        out.set("platform","macos");
#else
        out.set("platform","linux");
#endif
        out.set("service","lanremote").set("version",LR_VERSION).set("name",name).set("deviceType","desktop")
            .set("https",r.https).set("meshPassword",mesh && h.meshPassword).set("passwordRequired",true).set("passwordSet",true).set("authenticated",authorized).set("deviceTrust",true);
        out.addArr("lan");
        if(path=="/api/status"){
            out.set("screenRecording",true).set("virtualDisplays",false).set("meshAudio",h.sound);
            out.addArr("codecs").push("H264");
            out.addObj("permissions").set("input",h.input).set("files",false).set("clipboard",false);
            out.addArr("displays").pushObj().set("name","Shared screen").set("id","screen").set("primary",true)
                .set("width",h.width).set("height",h.height).set("pixelWidth",h.width).set("pixelHeight",h.height);
        }
        return send();
    }
    out.set("ok",true);
    auto now=Clock::now();
    if(post && (path=="/api/auth"||path=="/api/trust")){
        if(!h.rates.count(peer)&&h.rates.size()>=256)return error(429);
        auto &rate=h.rates[peer];
        if(!rate.attempts)rate.until=now+60s;
        if(++rate.attempts>20)return error(429);
        if(path=="/api/auth"){
            if((mesh && !h.meshPassword) || !tailhttp_const_time_eq(auth::digest(body["password"].str()).c_str(),h.passwordHash.c_str()))
                return error(401,"Incorrect password");
        }else{
            auto key=body["key"].str();
            bool pair=body["pair"].boolean();
            if(!auth::valid(key)||!body["pair"].isBool())return error();
            if(pair ? h.deadline<=now||!h.pending.empty()||h.rtc : !grants(h.store).count(grant(route,key)))return error();
            string purpose=pair?(mesh?"mesh-pair":"pair"):(mesh?"mesh":"login");
            if(body["action"].str()=="challenge"&&h.nonces.size()<256){
                string nonce=auth::randomID();
                h.nonces[nonce]={now+30s,peer,key,purpose,route};
                out.set("nonce",nonce);return send();
            }
            auto nonce=body["nonce"].str();
            auto saved=h.nonces.extract(nonce);
            if(body["action"].str()!="prove" || !saved || saved.mapped().ip!=peer ||
                saved.mapped().key!=key || saved.mapped().purpose!=purpose || saved.mapped().route!=route ||
                !auth::verify(key,body["signature"].str(),"LanRemote-v1|"+purpose+"|"+nonce+"|"+key))return error();
            if(pair){
                h.pending=key;h.pendingIP=peer;h.pendingRoute=route;
                out.set("pending",true);return send();
            }
        }
        if(h.cookies.size()>=128)return error(429);
        string id=auth::randomID();
        h.cookies[id]={now+12h,peer,"","",route};
        return send("Set-Cookie: tr_direct="+id+(r.https?"; Secure":"")+"; Path=/; HttpOnly; SameSite=Strict\r\n");
    }
    if(!authorized)return error(401);
    bool own=h.rtc && h.owner==cookie;
    if(post && path=="/api/logout"){
        h.cookies.erase(cookie);if(own)h.drop();return send();
    }
    string prefix="/api/sessions/"+h.sessionID;
    if(own && method=="DELETE" && path==prefix){h.drop();return send();}
    if(own && get && path==prefix+"/stats")return send();
    bool renegotiate=own && path==prefix+"/audio" && h.sound;
    if(post && (path=="/api/offer"||renegotiate)){
        if(h.deadline>now || (h.rtc&&!own))return error(409,"Host busy");
        string sdp=body["sdp"].str();
        if(sdp.empty())return error(400);
        if(!renegotiate){
            h.drop();
            tailrtc_config_t config{};
            config.on_connected=[](void*){h.connected=true;};
            config.on_disconnected=[](void*){h.disconnected=true;};
            if(h.input)config.on_datachannel_message=message;
            config.max_bitrate_bps=12000000;
            config.tailscale_only=mesh;
            h.rtc=tailrtc_create(&config);
            if(!h.rtc)return error(503);
            h.owner=cookie;h.rtcRoute=route;h.sessionID=auth::randomID();h.firstFrameBy=now+30s;
            if(h.sound)h.opus=tailopus_create(48000,2,96000);
        }
        const char *ip=r.ip.c_str();
        char answer[32768]={};
        auto negotiate=renegotiate?tailrtc_renegotiate_offer:tailrtc_handle_offer;
        if(negotiate(h.rtc,sdp.c_str(),&ip,1,answer,sizeof answer)!=0){
            h.drop();return error(400,"Could not negotiate WebRTC");
        }
        out.set("sdp",answer).set("sessionID",h.sessionID);
        return send();
    }
    error(404,"Unsupported on this host");
}
void lanRequest(tailhttp_conn_t *conn,const tailhttp_req_t *req,void*){handle(conn,req,LAN);}
void meshRequest(tailhttp_conn_t *conn,const tailhttp_req_t *req,void*){handle(conn,req,MESH);}
}

// Write once via a private temporary file. Never put a private key in the export directory.
static bool saveFile(string path,const void *bytes,size_t size){
    string tmp=path+".XXXXXX";
    int fd=mkstemp(tmp.data());
    if(fd<0)return false;
    bool ok=write(fd,bytes,size)==(ssize_t)size;
    if(close(fd)==0 && ok && rename(tmp.c_str(),path.c_str())==0)return true;
    unlink(tmp.c_str());
    return false;
}
static bool certificate(const string &ip, const string &store,bool renew,lr_identity &id){
    in_addr addr{};
    if(inet_pton(AF_INET,ip.c_str(),&addr)!=1)return false;
    auto path=store+"-"+ip+".key";
    int fd=renew?-1:open(path.c_str(),O_RDONLY|O_NOFOLLOW);
    if(fd>=0){
        struct stat st{};
        bool ok=fstat(fd,&st)==0 && S_ISREG(st.st_mode) && st.st_uid==geteuid() &&
            !(st.st_mode&077) && st.st_size==sizeof(id) && read(fd,&id,sizeof(id))==sizeof(id);
        close(fd);
        if(!ok || id.ca_len<=0 || id.ca_len>1024)return false;
    }else if((!renew && errno!=ENOENT) || !lr_issue(&id,(unsigned char*)&addr,1) ||
             !saveFile(path,&id,sizeof(id)))return false;
    string folder=store+"-public";
    if(mkdir(folder.c_str(),0700)!=0 && errno!=EEXIST)return false;
    return saveFile(folder+"/LanRemote-"+ip+".crt",id.ca,id.ca_len);
}
static string text(const char *s){return s?s:"";}
// Caller holds h.mutex and the route is closed. Each listener binds only its own address.
static bool openRoute(int route,const string &ip,int tls){
    auto local=adapters();
    auto &r=h.at(route);
    // The local network always needs the long password. Mesh may rely on paired devices only.
    if(!local.count(ip) || lr_network(ip.c_str())!=route || (route==LAN && !h.strongPassword))return false;
    r.ip=ip;r.adapter=local[ip];r.https=tls!=0;
    if(r.https && !certificate(ip,h.store,tls==2,r.identity))return false;
    tailhttp_config_t config{};
    if(r.https)config.userdata=&r.identity;
    config.bind_addr=r.ip.c_str();config.port=7575;
    config.on_request=route==MESH?meshRequest:lanRequest;
    r.server=tailhttp_create(&config);
    if(r.server && tailhttp_start(r.server)==0)return true;
    if(r.server)tailhttp_destroy(r.server);
    r.server=nullptr;return false;
}
// Caller holds h.mutex. Ends everything that arrived on the route and returns its listener,
// which the caller destroys without h.mutex because the listener's workers wait for it.
static tailhttp_server_t *closeRoute(int route){
    auto &r=h.at(route);
    auto old=r.server;
    r.server=nullptr;
    if(h.rtc && h.rtcRoute==route)h.drop();
    if(h.pendingRoute==route)h.clearPair();
    for(auto map:{&h.cookies,&h.nonces})
        for(auto it=map->begin();it!=map->end();)
            if(it->second.route==route)it=map->erase(it);else ++it;
    return old;
}
// Caller holds h.control.
static void closeAll(){
    std::unique_lock lock(h.mutex);
    if(!h.running)return;
    h.running=false;h.drop();h.clearPair();h.cookies.clear();h.rates.clear();h.passwordHash.clear();
    tailhttp_server_t *old[]={closeRoute(LAN),closeRoute(MESH)};
    lock.unlock();
    for(auto server:old)if(server)tailhttp_destroy(server);
}
int lr_start(const char *web,const char *lan,const char *mesh,const char *password,const char *keys,
             int width,int height,int input,int audio,int lanTls,int meshTls,int meshPassword){
    std::lock_guard control(h.control);
    std::unique_lock lock(h.mutex);
    string lanIP=text(lan),meshIP=text(mesh),secret=text(password);
    if(h.running || (lanIP.empty() && meshIP.empty()) ||
        ((!lanIP.empty() || !secret.empty() || meshPassword) && secret.size()<12))return 0;
    h.web=text(web);h.store=text(keys);
    // Mesh takes the password only by its own choice, never because the local network has one.
    h.meshPassword=meshPassword;h.strongPassword=secret.size()>=12;
    h.passwordHash=auth::digest(secret);h.width=width;h.height=height;h.input=input;h.sound=audio;
    h.running=true;
    bool ok=(lanIP.empty() || openRoute(LAN,lanIP,lanTls)) && (meshIP.empty() || openRoute(MESH,meshIP,meshTls));
    lock.unlock();
    if(!ok)closeAll();
    return ok;
}
int lr_route(int route,const char *ip,int tls){
    if(route!=LAN && route!=MESH)return 0;
    std::lock_guard control(h.control);
    std::unique_lock lock(h.mutex);
    if(!h.running)return 0;
    auto old=closeRoute(route);
    lock.unlock();
    if(old)tailhttp_destroy(old);
    string address=text(ip);
    if(address.empty())return 1;
    lock.lock();
    return openRoute(route,address,tls);
}
void lr_stop(){
    std::lock_guard control(h.control);
    closeAll();
}
static string label(const string &line){
    auto pos=line.find(' ')+1;
    return line.substr(0,pos)+auth::fingerprint(line.substr(pos));
}
const char *lr_state(const char *keys){
    static thread_local string result;
    std::lock_guard lock(h.mutex);
    h.clean();
    auto d=MutJsonDoc::object();
    auto o=d.root();
    auto local=h.running?adapters():std::map<string,string>{};
    bool first=true;
    int listening=0,gone=0;
    auto routes=o.addArr("routes");
    for(int route:{LAN,MESH}){
        auto &r=h.at(route);
        if(!h.running || !r.server)continue;
        string url=r.origin(),hash=r.https?auth::hex(r.identity.fingerprint,32):"";
        auto item=routes.pushObj().set("route",route==MESH?"mesh":"lan").set("url",url);
        listening++;
        // A route whose address went away is lost on its own; the other route keeps serving.
        if(local[r.ip]!=r.adapter){item.set("lost",true);gone++;}
        if(r.https)item.set("fingerprint",hash);
        // Callers that read one address get the local network when it is on.
        if(first && r.https)o.set("fingerprint",hash);
        if(first)o.set("url",url);
        first=false;
    }
    o.set("running",h.running).set("pairing",h.deadline!=Time{}).set("lost",listening>0 && gone==listening);
    if(h.rtc)o.set("viewer",h.cookies.at(h.owner).ip);
    if(!h.pending.empty())o.set("code",auth::fingerprint(h.pending)).set("peer",h.pendingIP);
    auto list=o.addArr("devices");
    for(auto &k:grants(keys))list.push(label(k));
    result=d.dump();return result.c_str();
}
int lr_command(const char *keys,const char *action,const char *code){
    std::lock_guard lock(h.mutex);
    h.clean();
    string op=action;
    if(op=="forget"&&!h.running){
        auto trusted=grants(keys);
        for(auto it=trusted.begin();it!=trusted.end();++it)if(label(*it)==code){
            trusted.erase(it);return save(keys,trusted);
        }
    }
    if(!h.running||h.rtc||keys!=h.store)return 0;
    if(op=="cancel"){h.clearPair();return 1;}
    if(op=="pair"){h.clearPair();h.deadline=Clock::now()+120s;return 1;}
    if(op=="approve"&&!h.pending.empty()&&auth::fingerprint(h.pending)==code){
        auto trusted=grants(keys);
        trusted.insert(grant(h.pendingRoute,h.pending));
        if(!save(keys,trusted))return 0;
        h.clearPair();return 1;
    }
    return 0;
}
const char *lr_next_input(){
    static thread_local string result;
    std::lock_guard lock(h.queueMutex);
    if(h.events.empty())return nullptr;
    result=std::move(h.events.front());h.events.pop_front();return result.c_str();
}
void lr_video(const uint8_t *frame,size_t size,int keyframe,int avcc,
              const uint8_t *sps,size_t spsSize,const uint8_t *pps,size_t ppsSize){
    std::lock_guard lock(h.mutex);
    if(!h.rtc || !h.connected)return;
    auto us=std::chrono::duration_cast<std::chrono::microseconds>(Clock::now().time_since_epoch()).count();
    tailrtc_send_video_frame(h.rtc,frame,size,avcc,uint32_t(us*9/100),keyframe,sps,spsSize,pps,ppsSize);
}
void lr_audio(const float *samples,size_t n){
    std::lock_guard lock(h.mutex);
    if(!h.rtc || !h.connected || !h.opus)return;
    while(n){
        size_t chunk=std::min(n,1920-h.count);
        memcpy(h.pcm+h.count,samples,chunk*sizeof(float));
        n-=chunk;samples+=chunk;h.count+=chunk;
        if(h.count==1920){
            uint8_t packet[1275];
            int bytes=tailopus_encode_float(h.opus,h.pcm,960,packet,sizeof packet);
            if(bytes>0)tailrtc_send_audio_packet(h.rtc,packet,bytes,h.ts);
            h.ts+=960;h.count=0;
        }
    }
}
