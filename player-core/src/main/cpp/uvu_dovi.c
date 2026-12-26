#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <android/log.h>

#include "uvu_dovi_core.h"
#include "uvu_jni_helpers.h"

#define LOG_TAG "UvUDovi"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct {
    int initialized;
    int available;
    void *h_dovi;
    UvuDoviVtable vtable;
} DoviApi;

static DoviApi g_dovi;
static pthread_once_t g_dovi_once = PTHREAD_ONCE_INIT;

static void init_dovi_once(void) {
    memset(&g_dovi, 0, sizeof(g_dovi));
    g_dovi.initialized = 1;

    g_dovi.h_dovi = dlopen("libdovi.so", RTLD_NOW | RTLD_NOLOAD);
    if (!g_dovi.h_dovi) {
        g_dovi.h_dovi = dlopen("libdovi.so", RTLD_NOW);
    }
    if (!g_dovi.h_dovi) {
        const char *err = dlerror();
        LOGE("dlopen(libdovi.so) failed: %s", err ? err : "unknown");
        return;
    }

    g_dovi.vtable.parse_unspec62 =
        (uvu_dovi_parse_unspec62_fn) dlsym(g_dovi.h_dovi, "dovi_parse_unspec62_nalu");
    g_dovi.vtable.convert_mode =
        (uvu_dovi_convert_mode_fn) dlsym(g_dovi.h_dovi, "dovi_convert_rpu_with_mode");
    g_dovi.vtable.write_unspec62 =
        (uvu_dovi_write_unspec62_fn) dlsym(g_dovi.h_dovi, "dovi_write_unspec62_nalu");
    g_dovi.vtable.rpu_free =
        (uvu_dovi_rpu_free_fn) dlsym(g_dovi.h_dovi, "dovi_rpu_free");
    g_dovi.vtable.data_free =
        (uvu_dovi_data_free_fn) dlsym(g_dovi.h_dovi, "dovi_data_free");

    if (!g_dovi.vtable.parse_unspec62 || !g_dovi.vtable.convert_mode ||
        !g_dovi.vtable.write_unspec62 || !g_dovi.vtable.rpu_free || !g_dovi.vtable.data_free) {
        LOGE("Missing libdovi C-API symbols");
        return;
    }

    g_dovi.available = 1;
}

static int ensure_dovi_api(void) {
    pthread_once(&g_dovi_once, init_dovi_once);
    return g_dovi.available;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuDoviBridge_nativeIsAvailable(
    JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return ensure_dovi_api() ? JNI_TRUE : JNI_FALSE;
}

/**
 * Convert a HEVC UNSPEC62 (NAL type 62, Dolby Vision RPU) payload from Profile 7
 * (MEL/FEL) to Profile 8.1 (mode = 2). Thin JNI wrapper over pure C11 uvu_dovi_core.
 */
JNIEXPORT jbyteArray JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuDoviBridge_nativeConvertDv7RpuTo81(
    JNIEnv *env, jclass clazz, jbyteArray jNalu, jint offset, jint length) {
    (void) clazz;
    if (!env || !ensure_dovi_api() || !jNalu || offset < 0 || length < 3) {
        return NULL;
    }

    jsize arr_len = (*env)->GetArrayLength(env, jNalu);
    if (jni_check_clear(env) || arr_len <= 0) {
        return NULL;
    }
    if (uvu_dovi_validate_nalu_slice((size_t) arr_len, (size_t) offset, (size_t) length, NULL) != 0) {
        return NULL;
    }

    jbyte *bytes = (*env)->GetByteArrayElements(env, jNalu, NULL);
    if (jni_check_clear(env) || !bytes) {
        return NULL;
    }

    uint8_t stack_buf[4096];
    UvuDoviScratchBuf scratch;
    uvu_dovi_scratch_init_inline(&scratch, stack_buf, sizeof(stack_buf));

    int conv_rc = uvu_dovi_convert_rpu_to_81_core(
        &g_dovi.vtable,
        (const uint8_t *) (bytes + offset),
        (size_t) length,
        &scratch);

    (*env)->ReleaseByteArrayElements(env, jNalu, bytes, JNI_ABORT);
    if (jni_check_clear(env) || conv_rc != 0 || scratch.len == 0u) {
        uvu_dovi_scratch_free(&scratch);
        return NULL;
    }

    jbyteArray result = (*env)->NewByteArray(env, (jsize) scratch.len);
    if (jni_check_clear(env) || !result) {
        uvu_dovi_scratch_free(&scratch);
        return NULL;
    }

    (*env)->SetByteArrayRegion(env, result, 0, (jsize) scratch.len, (const jbyte *) scratch.data);
    uvu_dovi_scratch_free(&scratch);
    if (jni_check_clear(env)) {
        (*env)->DeleteLocalRef(env, result);
        return NULL;
    }

    return result;
}
