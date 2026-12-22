#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <android/log.h>

#define LOG_TAG "UvUDovi"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Exact #[repr(C)] layout from quietvoid/dovi_tool dolby_vision/src/c_structs/buffers.rs. */
typedef struct DoviData {
    const uint8_t *data;
    size_t len;
} DoviData;

typedef struct RpuOpaque RpuOpaque;

typedef RpuOpaque *(*fn_dovi_parse_unspec62_nalu)(const uint8_t *buf, size_t len);
typedef int32_t (*fn_dovi_convert_rpu_with_mode)(RpuOpaque *ptr, uint8_t mode);
typedef const DoviData *(*fn_dovi_write_unspec62_nalu)(RpuOpaque *ptr);
typedef void (*fn_dovi_rpu_free)(RpuOpaque *ptr);
typedef void (*fn_dovi_data_free)(const DoviData *data);

typedef struct {
    int initialized;
    int available;
    void *h_dovi;
    fn_dovi_parse_unspec62_nalu parse_unspec62;
    fn_dovi_convert_rpu_with_mode convert_mode;
    fn_dovi_write_unspec62_nalu write_unspec62;
    fn_dovi_rpu_free rpu_free;
    fn_dovi_data_free data_free;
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
        LOGE("dlopen(libdovi.so) failed: %s", dlerror());
        return;
    }

    g_dovi.parse_unspec62 = (fn_dovi_parse_unspec62_nalu) dlsym(g_dovi.h_dovi, "dovi_parse_unspec62_nalu");
    g_dovi.convert_mode = (fn_dovi_convert_rpu_with_mode) dlsym(g_dovi.h_dovi, "dovi_convert_rpu_with_mode");
    g_dovi.write_unspec62 = (fn_dovi_write_unspec62_nalu) dlsym(g_dovi.h_dovi, "dovi_write_unspec62_nalu");
    g_dovi.rpu_free = (fn_dovi_rpu_free) dlsym(g_dovi.h_dovi, "dovi_rpu_free");
    g_dovi.data_free = (fn_dovi_data_free) dlsym(g_dovi.h_dovi, "dovi_data_free");

    if (!g_dovi.parse_unspec62 || !g_dovi.convert_mode ||
        !g_dovi.write_unspec62 || !g_dovi.rpu_free || !g_dovi.data_free) {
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
    return ensure_dovi_api() ? JNI_TRUE : JNI_FALSE;
}

/**
 * Convert a HEVC UNSPEC62 (NAL type 62, Dolby Vision RPU) payload in-place from
 * Profile 7 (MEL/FEL) to Profile 8.1 (mode = 2).
 *
 * Input [jNalu] starts at [offset] with [length] bytes (NAL header 0x7C 0x01 + RPU payload,
 * no start code / length prefix). Returns converted UNSPEC62 NAL bytes or NULL on error.
 */
JNIEXPORT jbyteArray JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuDoviBridge_nativeConvertDv7RpuTo81(
    JNIEnv *env, jclass clazz, jbyteArray jNalu, jint offset, jint length) {
    if (!ensure_dovi_api() || !jNalu || offset < 0 || length <= 2) return NULL;
    jsize arr_len = (*env)->GetArrayLength(env, jNalu);
    if ((int64_t) offset + (int64_t) length > (int64_t) arr_len) return NULL;

    jbyte *bytes = (*env)->GetByteArrayElements(env, jNalu, NULL);
    if (!bytes) return NULL;

    RpuOpaque *rpu = g_dovi.parse_unspec62((const uint8_t *) (bytes + offset), (size_t) length);
    (*env)->ReleaseByteArrayElements(env, jNalu, bytes, JNI_ABORT);
    if (!rpu) return NULL;

    jbyteArray result = NULL;
    /* Mode 2: Convert Dolby Vision RPU to Profile 8.1 (strips EL/NLQ mapping). */
    if (g_dovi.convert_mode(rpu, 2) == 0) {
        const DoviData *out = g_dovi.write_unspec62(rpu);
        if (out && out->data && out->len > 0 && out->len <= (size_t) (4 * 1024 * 1024)) {
            result = (*env)->NewByteArray(env, (jsize) out->len);
            if (result) {
                (*env)->SetByteArrayRegion(env, result, 0, (jsize) out->len, (const jbyte *) out->data);
            }
        }
        if (out) {
            g_dovi.data_free(out);
        }
    }

    g_dovi.rpu_free(rpu);
    return result;
}
