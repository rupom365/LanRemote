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
struct Record {
    Time until;
    string ip,key,purpose;
    int attempts=0;
};
struct Host {
    string ip,adapter,passwordHash,web,store,sessionID,owner,pending,pendingIP;
    lr_identity identity{};
    bool https=false;
    bool meshPassword=false,mesh=false,input=false,sound=false,running=false;
    int width=0,height=0;
    Time deadline{},firstFrameBy{};
    std::map<string,Record> cookies,nonces,rates;
    tailhttp_server_t *server=nullptr;
    tailrtc_t *rtc=nullptr;
    TailOpusEncoder *opus=nullptr;
    float pcm[1920];
    size_t count=0;
    uint32_t ts=0;
    std::atomic<bool> disconnected{false},connected{false};
    std::mutex mutex,queueMutex;
    std::deque<string> events;

    void clearPair(){deadline={};pending.clear();pendingIP.clear();nonces.clear();}
    void drop(){
        if(!rtc)return;
        tailrtc_destroy(rtc);rtc=nullptr;
        if(opus)tailopus_destroy(opus);
        opus=nullptr;count=0;ts=0;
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
    string grant(const string &key)const{return (mesh?"Mesh ":"LAN ")+key;}
} h;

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
void handle(tailhttp_conn_t *conn,const tailhttp_req_t *req,void*){
    string path=req->path,peer=req->peer_ip,method=req->method;
    bool get=method=="GET",post=method=="POST";
    auto header=[&](const char *k){auto v=tailhttp_header(req,k);return string(v?v:"");};
    std::unique_lock lock(h.mutex);
    auto error=[&](int code=403,const char *msg="Access denied"){
        lock.unlock();tailhttp_send_error(conn,code,msg,nullptr,code==401);
    };
    auto origin=header("Origin"),authority=h.ip+":7575";
    if(!h.running || lr_network(peer.c_str())!=(h.mesh?2:1) || header("Host")!=authority ||
        ((!get||!origin.empty()) && origin!=(h.https?"https://":"http://")+authority))return error();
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
    bool authorized=found && h.cookies.count(cookie) && h.cookies.at(cookie).ip==peer;
    if(get && (path=="/api/hello"||path=="/api/status")){
        if(path=="/api/status"&&!authorized)return error(401,"Sign in to connect");
        char name[256]={};gethostname(name,sizeof(name)-1);
#ifdef __APPLE__
        out.set("platform","macos");
#else
        out.set("platform","linux");
#endif
        out.set("service","lanremote").set("version",LR_VERSION).set("name",name).set("deviceType","desktop")
            .set("https",h.https).set("meshPassword",h.meshPassword).set("passwordRequired",true).set("passwordSet",true).set("authenticated",authorized).set("deviceTrust",true);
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
            if((h.mesh && !h.meshPassword) || !tailhttp_const_time_eq(auth::digest(body["password"].str()).c_str(),h.passwordHash.c_str()))
                return error(401,"Incorrect password");
        }else{
            auto key=body["key"].str();
            bool pair=body["pair"].boolean();
            if(!auth::valid(key)||!body["pair"].isBool())return error();
            if(pair ? h.deadline<=now||!h.pending.empty()||h.rtc : !grants(h.store).count(h.grant(key)))return error();
            string purpose=pair?(h.mesh?"mesh-pair":"pair"):(h.mesh?"mesh":"login");
            if(body["action"].str()=="challenge"&&h.nonces.size()<256){
                string nonce=auth::randomID();
                h.nonces[nonce]={now+30s,peer,key,purpose};
                out.set("nonce",nonce);return send();
            }
            auto nonce=body["nonce"].str();
            auto saved=h.nonces.extract(nonce);
            if(body["action"].str()!="prove" || !saved || saved.mapped().ip!=peer ||
                saved.mapped().key!=key || saved.mapped().purpose!=purpose ||
                !auth::verify(key,body["signature"].str(),"LanRemote-v1|"+purpose+"|"+nonce+"|"+key))return error();
            if(pair){
                h.pending=key;h.pendingIP=peer;
                out.set("pending",true);return send();
            }
        }
        if(h.cookies.size()>=128)return error(429);
        string id=auth::randomID();
        h.cookies[id]={now+12h,peer};
        return send("Set-Cookie: tr_direct="+id+(h.https?"; Secure":"")+"; Path=/; HttpOnly; SameSite=Strict\r\n");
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
            config.tailscale_only=h.mesh;
            h.rtc=tailrtc_create(&config);
            if(!h.rtc)return error(503);
            h.owner=cookie;h.sessionID=auth::randomID();h.firstFrameBy=now+30s;
            if(h.sound)h.opus=tailopus_create(48000,2,96000);
        }
        const char *ip=h.ip.c_str();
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
int lr_start(const char *web,const char *ip,const char *password,const char *keys,
             int width,int height,int input,int audio,int tls){
    std::lock_guard lock(h.mutex);
    auto local=adapters();
    if(h.server || !local.count(ip) || ((lr_network(ip)==1 || *password) && strlen(password)<12))return 0;
    h.web=web;h.ip=ip;h.adapter=local[ip];h.store=keys;h.mesh=lr_network(ip)==2;
    h.https=tls!=0;
    if(h.https && !certificate(ip,keys,tls==2,h.identity))return 0;
    h.meshPassword=h.mesh && *password;
    h.passwordHash=auth::digest(password);h.width=width;h.height=height;h.input=input;h.sound=audio;
    tailhttp_config_t config{};
    if(h.https)config.userdata=&h.identity;
    config.bind_addr=ip;config.port=7575;config.on_request=handle;
    h.server=tailhttp_create(&config);
    if(!h.server||tailhttp_start(h.server)!=0){
        if(h.server)tailhttp_destroy(h.server);
        h.server=nullptr;return 0;
    }
    h.running=true;return 1;
}
void lr_stop(){
    std::unique_lock lock(h.mutex);
    if(!h.running)return;
    h.running=false;h.drop();h.clearPair();h.cookies.clear();h.rates.clear();h.passwordHash.clear();
    auto old=h.server;
    lock.unlock();
    tailhttp_destroy(old);
    lock.lock();h.server=nullptr;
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
    o.set("running",h.running).set("pairing",h.deadline!=Time{})
        .set("lost",h.running && adapters()[h.ip]!=h.adapter);
    if(h.running)o.set("url",(h.https?"https://":"http://")+h.ip+":7575");
    if(h.running && h.https)o.set("fingerprint",auth::hex(h.identity.fingerprint,32));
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
        trusted.insert(h.grant(h.pending));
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
