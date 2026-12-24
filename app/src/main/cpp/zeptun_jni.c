/* SPDX-License-Identifier: MIT
 * Copyright (c) 2026 Noisemux (Zeptun), WayOut adaptation below.
 *
 * Upstream src/jni/zeptun_jni.c copied whole, linked in CI
 * against the shared libzeptun.so instead of the static
 * archive the release zip's bridge carries. That static copy
 * is why a separate shim cannot work: the handle lives in
 * this file's static Context inside the other engine copy.
 * Named adaptations, and only these: a flow handler global
 * ref bound to the start/stop cycle, zeptun_set_flow_callback
 * registered before the engine thread starts, the callback
 * forwarding the tuple to Kotlin and always returning
 * ZEPTUN_FLOW_PROXY, attach/detach around zeptun_run, and
 * ABI static asserts. Attribution never changes routing.
 */
#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>

#include "zeptun.h"

#define ZEPTUN_JNI_CLASS "dev/zeptun/Zeptun"

typedef struct {
    Zeptun *tun;
    JavaVM *vm;
    jobject service;
    jmethodID protect;
    jobject flow_handler;
    jmethodID on_flow;
    pthread_t thread;
    int running;
} Context;

/* ZeptunFlow ABI pin, zeptun v1.1.3 header: a drift here
 * fails the CI build instead of silently misreading flows. */
_Static_assert(sizeof(ZeptunFlow) == 38, "ZeptunFlow size drift");
_Static_assert(offsetof(ZeptunFlow, source) == 2, "ZeptunFlow source drift");
_Static_assert(offsetof(ZeptunFlow, destination) == 18, "ZeptunFlow destination drift");
_Static_assert(offsetof(ZeptunFlow, source_port) == 34, "ZeptunFlow source_port drift");
_Static_assert(offsetof(ZeptunFlow, destination_port) == 36, "ZeptunFlow destination_port drift");

static Context context;

static JNIEnv *attach(int *attached) {
    JNIEnv *env = NULL;
    *attached = 0;
    if ((*context.vm)->GetEnv(context.vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*context.vm)->AttachCurrentThread(context.vm, &env, NULL) != JNI_OK) return NULL;
    *attached = 1;
    return env;
}

static bool protect_socket(void *ctx, int fd) {
    (void)ctx;
    if (context.vm == NULL || context.service == NULL || context.protect == NULL) return true;
    int attached = 0;
    JNIEnv *env = attach(&attached);
    if (env == NULL) return false;
    jboolean ok = (*env)->CallBooleanMethod(env, context.service, context.protect, (jint)fd);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        ok = JNI_FALSE;
    }
    if (attached) (*context.vm)->DetachCurrentThread(context.vm);
    return ok == JNI_TRUE;
}

/* Flow callback: inline on the engine worker thread, in
 * packet processing, must not block. Builds the two address
 * arrays, calls Kotlin, which only enqueues, clears any
 * exception, and always proxies as configured. */
static uint32_t flow_callback(void *ctx, const ZeptunFlow *flow) {
    (void)ctx;
    if (context.vm == NULL || context.flow_handler == NULL ||
        context.on_flow == NULL || flow == NULL) {
        return ZEPTUN_FLOW_PROXY;
    }
    int attached = 0;
    JNIEnv *env = attach(&attached);
    if (env == NULL) return ZEPTUN_FLOW_PROXY;
    jint address_len = flow->family == 6 ? 16 : 4;
    jbyteArray source = (*env)->NewByteArray(env, address_len);
    jbyteArray destination = (*env)->NewByteArray(env, address_len);
    if (source != NULL && destination != NULL) {
        (*env)->SetByteArrayRegion(
            env, source, 0, address_len, (const jbyte *)flow->source);
        (*env)->SetByteArrayRegion(
            env, destination, 0, address_len, (const jbyte *)flow->destination);
        (*env)->CallVoidMethod(
            env, context.flow_handler, context.on_flow,
            (jint)flow->protocol, source, (jint)flow->source_port,
            destination, (jint)flow->destination_port);
    }
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (source != NULL) (*env)->DeleteLocalRef(env, source);
    if (destination != NULL) (*env)->DeleteLocalRef(env, destination);
    if (attached) (*context.vm)->DetachCurrentThread(context.vm);
    return ZEPTUN_FLOW_PROXY;
}

static void *run_engine(void *arg) {
    (void)arg;
    /* Attach once for the engine life: flow and protect
     * callbacks then hit GetEnv instead of attaching per
     * call on the packet road. */
    int attached = 0;
    JNIEnv *env = attach(&attached);
    (void)env;
    zeptun_run(context.tun);
    if (attached) (*context.vm)->DetachCurrentThread(context.vm);
    return NULL;
}

static jint start(JNIEnv *env, jobject self, jobject service, jint fd, jstring config, jobject flow_handler) {
    (void)self;
    if (context.tun != NULL) return ZEPTUN_ERR_ALREADY_RUNNING;
    memset(&context, 0, sizeof context);
    (*env)->GetJavaVM(env, &context.vm);
    if (service != NULL) {
        context.service = (*env)->NewGlobalRef(env, service);
        jclass cls = (*env)->GetObjectClass(env, service);
        context.protect = (*env)->GetMethodID(env, cls, "protect", "(I)Z");
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    if (flow_handler != NULL) {
        context.flow_handler = (*env)->NewGlobalRef(env, flow_handler);
        jclass cls = (*env)->GetObjectClass(env, flow_handler);
        context.on_flow = (*env)->GetMethodID(
            env, cls, "onFlow", "(I[BI[BI)V");
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            context.on_flow = NULL;
        }
    }

    int rc;
    if (config != NULL) {
        const char *text = (*env)->GetStringUTFChars(env, config, NULL);
        if (text == NULL) return ZEPTUN_ERR_INVALID_ARGUMENT;
        rc = zeptun_create_from_toml(text, strlen(text), &context.tun);
        (*env)->ReleaseStringUTFChars(env, config, text);
    } else {
        ZeptunConfig cfg;
        rc = zeptun_config_init(&cfg, ZEPTUN_PRESET_MOBILE);
        if (rc == ZEPTUN_OK) {
            cfg.device_kind = ZEPTUN_DEVICE_FD;
            cfg.tun_fd = fd;
            rc = zeptun_create(&cfg, &context.tun);
        }
    }
    if (rc != ZEPTUN_OK) return rc;

    if (config != NULL) zeptun_set_device_fd(context.tun, fd);
    zeptun_set_protect_callback(context.tun, protect_socket, NULL);
    /* Before start, hard contract: after zeptun_run the
     * setter refuses. A failed registration loses app
     * attribution only, never the tunnel, so the result is
     * deliberately not a start failure. */
    if (context.flow_handler != NULL && context.on_flow != NULL) {
        (void)zeptun_set_flow_callback(context.tun, flow_callback, NULL);
    }
    if (pthread_create(&context.thread, NULL, run_engine, NULL) != 0) {
        zeptun_destroy(context.tun);
        context.tun = NULL;
        return ZEPTUN_ERR_OUT_OF_MEMORY;
    }
    context.running = 1;
    return ZEPTUN_OK;
}

static void stop(JNIEnv *env, jobject self) {
    (void)self;
    if (context.tun == NULL) return;
    zeptun_stop(context.tun);
    if (context.running) {
        pthread_join(context.thread, NULL);
        context.running = 0;
    }
    zeptun_destroy(context.tun);
    context.tun = NULL;
    if (context.service != NULL) {
        (*env)->DeleteGlobalRef(env, context.service);
        context.service = NULL;
    }
    if (context.flow_handler != NULL) {
        (*env)->DeleteGlobalRef(env, context.flow_handler);
        context.flow_handler = NULL;
        context.on_flow = NULL;
    }
}

static jstring version(JNIEnv *env, jobject self) {
    (void)self;
    return (*env)->NewStringUTF(env, zeptun_version_string());
}

static jlong counter(JNIEnv *env, jobject self, jint index) {
    (void)env;
    (void)self;
    if (context.tun == NULL) return -1;
    ZeptunStats stats;
    if (zeptun_stats(context.tun, &stats) != ZEPTUN_OK) return -1;
    const uint64_t *fields = &stats.rx_packets;
    size_t count = (sizeof(ZeptunStats) - offsetof(ZeptunStats, rx_packets)) / sizeof(uint64_t);
    if (index < 0 || (size_t)index >= count) return -1;
    return (jlong)fields[index];
}

static const JNINativeMethod methods[] = {
    { "nativeStart", "(Ljava/lang/Object;ILjava/lang/String;Ldev/zeptun/Zeptun$FlowHandler;)I", (void *)start },
    { "nativeStop", "()V", (void *)stop },
    { "nativeVersion", "()Ljava/lang/String;", (void *)version },
    { "nativeCounter", "(I)J", (void *)counter },
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, ZEPTUN_JNI_CLASS);
    if (cls == NULL) return JNI_VERSION_1_6;
    if ((*env)->RegisterNatives(env, cls, methods, sizeof methods / sizeof methods[0]) != JNI_OK) return JNI_ERR;
    return JNI_VERSION_1_6;
}
