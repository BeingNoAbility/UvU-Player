package io.github.beingnoability.uvuplayer.platform

import android.os.Looper

/**
 * Returns `true` strictly when running on the real Android main Looper thread.
 *
 * Under pure JVM unit tests with `unitTests.isReturnDefaultValues = true`, both
 * `Looper.getMainLooper()` and `Looper.myLooper()` return `null`; guarding `main != null`
 * avoids false positives where `null == null` would otherwise evaluate to `true`.
 */
internal fun isOnAndroidMainThread(): Boolean {
    val main = runCatching { Looper.getMainLooper() }.getOrNull() ?: return false
    return runCatching { Looper.myLooper() === main }.getOrDefault(false)
}
