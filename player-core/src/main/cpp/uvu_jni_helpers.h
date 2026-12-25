#ifndef UVU_JNI_HELPERS_H
#define UVU_JNI_HELPERS_H

#include <jni.h>

/**
 * Checks whether a JNI exception is pending on [env]. If so, clears it and
 * returns 1 so callers can safely execute cleanup JNI calls (such as
 * ReleaseStringUTFChars / ReleaseByteArrayElements / DeleteLocalRef) and
 * return a safe error value (0 / NULL / JNI_FALSE) without invoking JNI with
 * a pending exception.
 */
static inline int jni_check_clear(JNIEnv *env) {
    if (env && (*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return 1;
    }
    return 0;
}

#endif /* UVU_JNI_HELPERS_H */
