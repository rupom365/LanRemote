#pragma once
#include <string>
#include <array>
#include <algorithm>
#include <cstdlib>
#ifdef __APPLE__
#include <CommonCrypto/CommonDigest.h>
#include <Security/Security.h>
#else
#include <openssl/sha.h>
#include <openssl/rand.h>
#include <openssl/evp.h>
#include <openssl/x509.h>
#endif

namespace auth {
using std::string;
static string hex(const unsigned char *buf, size_t n) {
    string s;
    for(size_t i=0;i<n;i++) {
        const char *digits="0123456789abcdef";
        s+=digits[buf[i]>>4]; s+=digits[buf[i]&15];
    }
    return s;
}
static string digest(const string &s) {
    unsigned char hash[32];
#ifdef __APPLE__
    CC_SHA256(s.data(),(CC_LONG)s.size(),hash);
#else
    SHA256((const unsigned char*)s.data(),s.size(),hash);
#endif
    return hex(hash,sizeof hash);
}
static string randomID() {
    unsigned char data[16];
#ifdef __APPLE__
    arc4random_buf(data,sizeof data);
#else
    if(RAND_bytes(data,sizeof data)!=1) std::abort();
#endif
    return hex(data,sizeof data);
}
static string fingerprint(const string &key) {
    string s=digest(key).substr(0,12);
    for(char &c:s) if(c>='a' && c<='f') c-=32;
    return s.insert(8," ").insert(4," ");
}
static bool valid(const string &s) {
    return s.size()==128 && s.find_first_not_of("0123456789abcdef")==string::npos;
}
static string raw(const string &s) {
    string data;
    for(size_t i=0;i<s.size();i+=2) data+=char(strtol(s.substr(i,2).c_str(),nullptr,16));
    return data;
}
static bool verify(const string &key,const string &sig,const string &message) {
    if(!valid(key)||!valid(sig))return false;
    string point="\x04"+raw(key),signature=raw(sig);
#ifdef __APPLE__
    const void *keys[]={kSecAttrKeyType,kSecAttrKeyClass};
    const void *values[]={kSecAttrKeyTypeECSECPrimeRandom,kSecAttrKeyClassPublic};
    auto attrs=CFDictionaryCreate(nullptr,keys,values,2,nullptr,nullptr);
    auto data=[](const string &s){return CFDataCreate(nullptr,(const UInt8*)s.data(),s.size());};
    auto pub=data(point),msg=data(message),proof=data(signature);
    auto pk=SecKeyCreateWithData(pub,attrs,nullptr);
    bool ok=pk && SecKeyVerifySignature(pk,kSecKeyAlgorithmECDSASignatureMessageRFC4754SHA256,msg,proof,nullptr);
    if(pk)CFRelease(pk);
    CFRelease(pub);CFRelease(msg);CFRelease(proof);CFRelease(attrs);
    return ok;
#else
    // P-256 SubjectPublicKeyInfo header followed by the uncompressed point.
    string spki=raw("3059301306072a8648ce3d020106082a8648ce3d030107034200")+point;
    const unsigned char *p=(const unsigned char*)spki.data();
    auto pub=d2i_PUBKEY(nullptr,&p,spki.size());
    if(!pub)return false;
    auto proof=ECDSA_SIG_new();
    const unsigned char *b=(const unsigned char*)signature.data();
    ECDSA_SIG_set0(proof,BN_bin2bn(b,32,nullptr),BN_bin2bn(b+32,32,nullptr));
    unsigned char der[80],*out=der;
    int n=i2d_ECDSA_SIG(proof,&out);
    auto ctx=EVP_MD_CTX_new();
    bool ok=n>0 && EVP_DigestVerifyInit(ctx,nullptr,EVP_sha256(),nullptr,pub)==1 &&
        EVP_DigestVerify(ctx,der,n,(const unsigned char*)message.data(),message.size())==1;
    EVP_MD_CTX_free(ctx);ECDSA_SIG_free(proof);EVP_PKEY_free(pub);
    return ok;
#endif
}
}
