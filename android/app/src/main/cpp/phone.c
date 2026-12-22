// Thin JNI layer between PhoneLink.kt and TailRTC, the transport used by the desktop hosts.
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include "tailrtc.h"
#include "tailrtc_internal.h"

static JavaVM *vm;
static pthread_key_t attached;
static jmethodID onConnected, onDisconnected, onKeyframe, onBitrate, onMessage;

typedef struct {
    tailrtc_t *rtc;
    jobject owner;
    _Atomic uint64_t heard;
} link_t;

static void detach(void *unused) { (void)unused; (*vm)->DetachCurrentThread(vm); }

// Every callback arrives on TailRTC's one I/O thread. Attach it once and detach when it exits.
static JNIEnv *callback_env(void) {
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
    JavaVMAttachArgs args = {JNI_VERSION_1_6, "phone-rtc", NULL};
    if ((*vm)->AttachCurrentThread(vm, &env, &args) != JNI_OK) return NULL;
    pthread_setspecific(attached, env);
    return env;
}
static void check(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); (*env)->ExceptionClear(env); }
}
static void call(void *user, jmethodID method) {
    JNIEnv *env = callback_env();
    if (!env) return;
    (*env)->CallVoidMethod(env, ((link_t *)user)->owner, method);
    check(env);
}
static void connected(void *u) { call(u, onConnected); }
static void disconnected(void *u) { call(u, onDisconnected); }
static void keyframe(void *u) { call(u, onKeyframe); }
static void bitrate(void *u, uint32_t bps) {
    JNIEnv *env = callback_env();
    if (!env) return;
    (*env)->CallVoidMethod(env, ((link_t *)u)->owner, onBitrate, (jint)bps);
    check(env);
}
static void message(void *u, const uint8_t *data, size_t len) {
    link_t *link = u;
    if (!len || len > 8192) return;
    atomic_store(&link->heard, tailrtc_now_ms());
    // Answer probes here so the measured round trip excludes Java scheduling.
    if (data[0] == 'p' && len <= 32) {
        (void)tailrtc_send_datachannel(link->rtc, (const char *)data, len);
        return;
    }
    JNIEnv *env = callback_env();
    if (!env) return;
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len);
    if (bytes) {
        (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)len, (const jbyte *)data);
        (*env)->CallVoidMethod(env, link->owner, onMessage, bytes);
        (*env)->DeleteLocalRef(env, bytes);
    }
    check(env);
}

static void destroy(JNIEnv *env, jobject self, jlong handle) {
    (void)self;
    link_t *link = (link_t *)(intptr_t)handle;
    if (!link) return;
    tailrtc_destroy(link->rtc); // joins the I/O thread, so no callback can follow
    (*env)->DeleteGlobalRef(env, link->owner);
    free(link);
}
static jlong create(JNIEnv *env, jobject self, jint min, jint max, jlong network) {
    link_t *link = calloc(1, sizeof *link);
    if (!link) return 0;
    link->owner = (*env)->NewGlobalRef(env, self);
    tailrtc_config_t config = {
        .user_data = link, .on_connected = connected, .on_disconnected = disconnected,
        .on_request_keyframe = keyframe, .on_target_bitrate = bitrate, .on_datachannel_message = message,
        .min_bitrate_bps = (uint32_t)min, .max_bitrate_bps = (uint32_t)max,
    };
    link->rtc = link->owner ? tailrtc_create(&config) : NULL;
    if (!link->rtc || tailrtc_use_network(link->rtc, (uint64_t)network) != 0) {
        tailrtc_destroy(link->rtc);
        if (link->owner) (*env)->DeleteGlobalRef(env, link->owner);
        free(link);
        return 0;
    }
    return (jlong)(intptr_t)link;
}
static jstring offer(JNIEnv *env, jobject self, jlong handle, jstring sdp, jstring ip) {
    (void)self;
    link_t *link = (link_t *)(intptr_t)handle;
    char answer[32768] = {0};
    const char *text = (*env)->GetStringUTFChars(env, sdp, NULL);
    const char *host = text ? (*env)->GetStringUTFChars(env, ip, NULL) : NULL;
    int rc = host ? tailrtc_handle_offer(link->rtc, text, &host, 1, answer, sizeof answer) : -1;
    if (host) (*env)->ReleaseStringUTFChars(env, ip, host);
    if (text) (*env)->ReleaseStringUTFChars(env, sdp, text);
    return rc == 0 ? (*env)->NewStringUTF(env, answer) : NULL;
}
// True when the browser accepted H.264 High. Everything else gets a baseline stream.
static jboolean high(JNIEnv *env, jobject self, jlong handle) {
    (void)env; (void)self;
    tailrtc_stats_t stats;
    tailrtc_get_stats(((link_t *)(intptr_t)handle)->rtc, &stats);
    return strncmp(stats.negotiated_profile_level_id, "64", 2) == 0;
}
// The encoder's direct buffer is packetized in place. There is no intermediate copy.
static jint video(JNIEnv *env, jobject self, jlong handle, jobject buffer, jint offset, jint size,
                  jlong micros, jboolean key, jbyteArray sps, jbyteArray pps) {
    (void)self;
    const uint8_t *data = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!data || offset < 0 || size <= 0 || (jlong)offset + size > capacity) return -1;
    uint8_t s[256], p[256];
    jsize sn = 0, pn = 0;
    if (key && sps && pps) {
        sn = (*env)->GetArrayLength(env, sps);
        pn = (*env)->GetArrayLength(env, pps);
        if (sn > (jsize)sizeof s || pn > (jsize)sizeof p) return -1;
        (*env)->GetByteArrayRegion(env, sps, 0, sn, (jbyte *)s);
        (*env)->GetByteArrayRegion(env, pps, 0, pn, (jbyte *)p);
    }
    return tailrtc_send_video_frame(((link_t *)(intptr_t)handle)->rtc, data + offset, (size_t)size, 0,
        (uint32_t)((uint64_t)micros * 9u / 100u), key, s, (size_t)sn, p, (size_t)pn);
}
// One Opus packet. The encoder's direct buffer goes straight into the priority audio ring.
static jint audio(JNIEnv *env, jobject self, jlong handle, jobject buffer, jint offset, jint size, jint ts) {
    (void)self;
    const uint8_t *data = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!data || offset < 0 || size <= 0 || (jlong)offset + size > capacity) return -1;
    return tailrtc_send_audio_packet(((link_t *)(intptr_t)handle)->rtc, data + offset, (size_t)size, (uint32_t)ts);
}
static void sendText(JNIEnv *env, jobject self, jlong handle, jbyteArray text) {
    (void)self;
    char out[1024];
    jsize n = (*env)->GetArrayLength(env, text);
    if (n <= 0 || n > (jsize)sizeof out) return;
    (*env)->GetByteArrayRegion(env, text, 0, n, (jbyte *)out);
    (void)tailrtc_send_datachannel(((link_t *)(intptr_t)handle)->rtc, out, (size_t)n);
}
// [rtt ms, target bps, bytes sent, frames sent, dropped packets, retransmitted packets, ms since last message]
static jdoubleArray stats(JNIEnv *env, jobject self, jlong handle) {
    (void)self;
    link_t *link = (link_t *)(intptr_t)handle;
    tailrtc_stats_t s;
    tailrtc_get_stats(link->rtc, &s);
    uint64_t heard = atomic_load(&link->heard), now = tailrtc_now_ms();
    jdouble v[7] = {s.rtt_ms, s.target_bitrate_bps, (double)s.bytes_sent, (double)s.frames_sent,
        (double)s.slab_drops, (double)s.retransmitted_packets_sent, heard && now > heard ? (double)(now - heard) : 0};
    jdoubleArray out = (*env)->NewDoubleArray(env, 7);
    if (out) (*env)->SetDoubleArrayRegion(env, out, 0, 7, v);
    return out;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *java, void *reserved) {
    (void)reserved;
    vm = java;
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || pthread_key_create(&attached, detach)) return JNI_ERR;
    jclass type = (*env)->FindClass(env, "dev/rupom/lanremote/host/PhoneLink");
    if (!type) return JNI_ERR;
    onConnected = (*env)->GetMethodID(env, type, "onConnected", "()V");
    onDisconnected = (*env)->GetMethodID(env, type, "onDisconnected", "()V");
    onKeyframe = (*env)->GetMethodID(env, type, "onKeyframe", "()V");
    onBitrate = (*env)->GetMethodID(env, type, "onBitrate", "(I)V");
    onMessage = (*env)->GetMethodID(env, type, "onMessage", "([B)V");
    if (!onConnected || !onDisconnected || !onKeyframe || !onBitrate || !onMessage) return JNI_ERR;
    static const JNINativeMethod methods[] = {
        {"create", "(IIJ)J", create},
        {"destroy", "(J)V", destroy},
        {"offer", "(JLjava/lang/String;Ljava/lang/String;)Ljava/lang/String;", offer},
        {"high", "(J)Z", high},
        {"video", "(JLjava/nio/ByteBuffer;IIJZ[B[B)I", video},
        {"audio", "(JLjava/nio/ByteBuffer;III)I", audio},
        {"sendText", "(J[B)V", sendText},
        {"stats", "(J)[D", stats},
    };
    if ((*env)->RegisterNatives(env, type, methods, sizeof methods / sizeof *methods)) return JNI_ERR;
    return JNI_VERSION_1_6;
}
