// One blocking connection per HTTP worker. The signing key lives only during issuance.
#include "lr_https.h"
#include <mbedtls/ssl.h>
#include <mbedtls/sha256.h>
#include <mbedtls/oid.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#define rng tailrtc_cng_random
#define THREAD_LOCAL __declspec(thread)
#else
#include <sys/socket.h>
#include <arpa/inet.h>
typedef int SOCKET;
#define THREAD_LOCAL _Thread_local
#ifdef __APPLE__
#define rng tailrtc_apple_random
#else
#define rng tailrtc_linux_random
#endif
#endif
#ifndef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0
#endif
extern int rng(void *,unsigned char *,size_t);

static int new_key(mbedtls_pk_context *k) {
    return !mbedtls_pk_setup(k,mbedtls_pk_info_from_type(MBEDTLS_PK_ECKEY)) &&
        !mbedtls_ecp_gen_key(MBEDTLS_ECP_DP_SECP256R1,mbedtls_pk_ec(*k),rng,NULL);
}
static int utc(char *s,time_t when) {
    struct tm result;
#ifdef _WIN32
    if (gmtime_s(&result,&when)) return 0;
#else
    if (!gmtime_r(&when,&result)) return 0;
#endif
    return strftime(s,15,"%Y%m%d%H%M%S",&result)==14;
}
static int issue_cert(unsigned char *out, const char *issuer, mbedtls_pk_context *ca,
                      mbedtls_pk_context *key, const unsigned char *ips, int count) {
    mbedtls_x509write_cert c;
    unsigned char serial[16],san[122]={0x30};
    const unsigned char eku[]={0x30,10,6,8,43,6,1,5,5,7,3,1}; // serverAuth
    char start[15],end[15];
    int n=0, root=ca==key;
    time_t now=time(NULL);
    if (rng(NULL,serial,sizeof(serial)) || !utc(start,now-3600) ||
        !utc(end,now+(root?365:180)*86400)) return 0;
    serial[0]=(serial[0]&63)|64;
    mbedtls_x509write_crt_init(&c);
    mbedtls_x509write_crt_set_version(&c,MBEDTLS_X509_CRT_VERSION_3);
    mbedtls_x509write_crt_set_issuer_key(&c,ca);
    mbedtls_x509write_crt_set_subject_key(&c,key);
    mbedtls_x509write_crt_set_md_alg(&c,MBEDTLS_MD_SHA256);
    if (mbedtls_x509write_crt_set_serial_raw(&c,serial,sizeof(serial)) ||
        mbedtls_x509write_crt_set_issuer_name(&c,issuer) ||
        mbedtls_x509write_crt_set_subject_name(&c,root?issuer:"CN=LanRemote Host") ||
        mbedtls_x509write_crt_set_validity(&c,start,end) ||
        mbedtls_x509write_crt_set_basic_constraints(&c,root,root?0:-1) ||
        mbedtls_x509write_crt_set_subject_key_identifier(&c) ||
        mbedtls_x509write_crt_set_authority_key_identifier(&c) ||
        mbedtls_x509write_crt_set_key_usage(&c,root ?
            MBEDTLS_X509_KU_KEY_CERT_SIGN|MBEDTLS_X509_KU_CRL_SIGN : MBEDTLS_X509_KU_DIGITAL_SIGNATURE)) goto done;
    if (!root) {
        // DER GeneralNames, each iPAddress is exactly four octets.
        san[1]=(unsigned char)(6*count);
        for (int i=0;i<count;i++) {
            san[2+i*6]=0x87;
            san[3+i*6]=4;
            memcpy(san+4+i*6,ips+4*i,4);
        }
        if (mbedtls_x509write_crt_set_extension(&c,MBEDTLS_OID_SUBJECT_ALT_NAME,
                MBEDTLS_OID_SIZE(MBEDTLS_OID_SUBJECT_ALT_NAME),0,san,2+san[1]) ||
            mbedtls_x509write_crt_set_extension(&c,MBEDTLS_OID_EXTENDED_KEY_USAGE,
                MBEDTLS_OID_SIZE(MBEDTLS_OID_EXTENDED_KEY_USAGE),0,eku,sizeof(eku))) goto done;
    }
    n=mbedtls_x509write_crt_der(&c,out,1024,rng,NULL);
    if (n>0) memmove(out,out+1024-n,n);
done:
    mbedtls_x509write_crt_free(&c);
    return n;
}
int lr_issue(lr_identity *id,const unsigned char *ips,int count) {
    unsigned char uid[8];
    char name[64];
    mbedtls_pk_context root,leaf;
    int ok=0;
    if (count<1 || count>20 || rng(NULL,uid,8)) return 0;
    snprintf(name,sizeof(name),"CN=LanRemote CA %02x%02x%02x%02x%02x%02x%02x%02x",
        uid[0],uid[1],uid[2],uid[3],uid[4],uid[5],uid[6],uid[7]);
    mbedtls_pk_init(&root);
    mbedtls_pk_init(&leaf);
    memset(id,0,sizeof(*id));
    if (new_key(&root) && new_key(&leaf)) {
        id->ca_len=issue_cert(id->ca,name,&root,&root,NULL,0);
        id->cert_len=issue_cert(id->cert,name,&root,&leaf,ips,count);
        id->key_len=mbedtls_pk_write_key_der(&leaf,id->key,sizeof(id->key));
        ok=id->ca_len>0 && id->cert_len>0 && id->key_len>0 &&
            !mbedtls_sha256(id->ca,id->ca_len,id->fingerprint,0);
    }
    mbedtls_pk_free(&leaf);
    mbedtls_pk_free(&root);
    return ok;
}
typedef struct {
    SOCKET fd;
    mbedtls_ssl_context ssl;
    mbedtls_ssl_config config;
    mbedtls_pk_context key;
    mbedtls_x509_crt cert;
    int ready;
} connection;
static THREAD_LOCAL connection *current;
static int transmit(void *ctx,const unsigned char *buf,size_t size) {
    return send(((connection*)ctx)->fd,(const char*)buf,(int)size,MSG_NOSIGNAL);
}
static int receive(void *ctx,unsigned char *buf,size_t size) {
    return recv(((connection*)ctx)->fd,(char*)buf,(int)size,0);
}
void lr_tls_end(void) {
    connection *c=current;
    if (!c) return;
    if (c->ready) mbedtls_ssl_close_notify(&c->ssl);
    mbedtls_ssl_free(&c->ssl);
    mbedtls_ssl_config_free(&c->config);
    mbedtls_pk_free(&c->key);
    mbedtls_x509_crt_free(&c->cert);
    free(c);
    current=NULL;
}
// Only the bare viewer URL can bootstrap a browser. Never dispatch a cleartext
// request to the application or construct a redirect from client-provided data.
static void redirect_viewer(SOCKET fd) {
    struct sockaddr_in local;
#ifdef _WIN32
    int len=sizeof(local);
#else
    socklen_t len=sizeof(local);
#endif
    char ip[INET_ADDRSTRLEN],request[4096],response[256];
    const char prefix[]="GET / HTTP/1.1\r\n";
    size_t used=0;
    if (getsockname(fd,(struct sockaddr*)&local,&len) || local.sin_family!=AF_INET ||
        !inet_ntop(AF_INET,&local.sin_addr,ip,sizeof(ip))) return;
    while (used<sizeof(request)-1) {
        int n=(int)recv(fd,request+used,(int)(sizeof(request)-1-used),0);
        if (n<=0) return;
        used+=(size_t)n;
        request[used]=0;
        if (memcmp(request,prefix,used<sizeof(prefix)-1?used:sizeof(prefix)-1)) return;
        if (!strstr(request,"\r\n\r\n")) continue;
        int total=snprintf(response,sizeof(response),
            "HTTP/1.1 307 Temporary Redirect\r\nLocation: https://%s:%u/\r\n"
            "Cache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            ip,(unsigned)ntohs(local.sin_port));
        if (total<=0 || (size_t)total>=sizeof(response)) return;
        for (int sent=0;sent<total;) {
            int written=(int)send(fd,response+sent,total-sent,MSG_NOSIGNAL);
            if (written<=0) return;
            sent+=written;
        }
        return;
    }
}
int lr_tls_begin(uintptr_t fd,const lr_identity *id) {
    char first;
    if (recv((SOCKET)fd,&first,1,MSG_PEEK)!=1) return 0;
    if (first=='G') {
        redirect_viewer((SOCKET)fd);
        return 0;
    }
    if (!id || id->cert_len<=0 || id->cert_len>1024 || id->key_len<=0 || id->key_len>256) return 0;
    connection *c=current=calloc(1,sizeof(connection));
    if (!c) return 0;
    c->fd=(SOCKET)fd;
    mbedtls_ssl_init(&c->ssl);
    mbedtls_ssl_config_init(&c->config);
    mbedtls_pk_init(&c->key);
    mbedtls_x509_crt_init(&c->cert);
    if (mbedtls_pk_parse_key(&c->key,id->key+256-id->key_len,id->key_len,NULL,0,rng,NULL) ||
        mbedtls_x509_crt_parse_der(&c->cert,id->cert,id->cert_len) ||
        mbedtls_ssl_config_defaults(&c->config,MBEDTLS_SSL_IS_SERVER,MBEDTLS_SSL_TRANSPORT_STREAM,MBEDTLS_SSL_PRESET_DEFAULT)) goto fail;
    mbedtls_ssl_conf_rng(&c->config,rng,NULL);
    if (mbedtls_ssl_conf_own_cert(&c->config,&c->cert,&c->key) || mbedtls_ssl_setup(&c->ssl,&c->config)) goto fail;
    mbedtls_ssl_set_bio(&c->ssl,c,transmit,receive,NULL);
    if (mbedtls_ssl_handshake(&c->ssl)) goto fail;
    c->ready=1;
    return 1;
fail:
    lr_tls_end();
    return 0;
}
int lr_tls_read(uintptr_t fd,char *data,int len) {
    return current ? mbedtls_ssl_read(&current->ssl,(unsigned char*)data,len) : recv((SOCKET)fd,data,len,0);
}
int lr_tls_write(uintptr_t fd,const char *data,int len) {
    return current ? mbedtls_ssl_write(&current->ssl,(const unsigned char*)data,len>16384?16384:len) : send((SOCKET)fd,data,len,MSG_NOSIGNAL);
}
