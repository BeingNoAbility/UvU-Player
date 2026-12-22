package io.github.beingnoability.uvuplayer.smb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executor

/** 局域网 mDNS (`_smb._tcp.`) 被动发现的 SMB 服务条目（零权限、零 445 端口扫描）。 */
data class DiscoveredSmbService(
    val serviceName: String,
    val host: String,
    val port: Int,
)

/** 优先选择非回环、非 link-local 的 IPv4 地址，其次任意非回环地址，便于在输入框回填直观的局域网 IP。 */
internal fun selectPreferredSmbHostAddress(addresses: List<InetAddress>): String? {
    val valid = addresses.filterNot { it.isLoopbackAddress || it.isAnyLocalAddress }
    val preferredV4 = valid.firstOrNull { it is Inet4Address && !it.isLinkLocalAddress }
    val anyV4 = valid.firstOrNull { it is Inet4Address }
    val nonLinkLocal = valid.firstOrNull { !it.isLinkLocalAddress }
    return (preferredV4 ?: anyV4 ?: nonLinkLocal ?: valid.firstOrNull())
        ?.hostAddress
        ?.substringBefore('%')
        ?.takeIf { it.isNotBlank() }
}

/**
 * 轻量被动局域网 `_smb._tcp.` 服务发现（使用 Android 原生 [NsdManager]，严禁 445 端口盲扫）：
 * - API 34+ 使用 `registerServiceInfoCallback`；
 * - API 26–33 使用串行队列调用 `resolveService`，避免多台 NAS 并发解析触发 `FAILURE_ALREADY_ACTIVE`；
 * - 弹窗关闭时自动注销发现监听与回调。
 */
@Composable
internal fun rememberDiscoveredSmbServices(enabled: Boolean = true): State<List<DiscoveredSmbService>> {
    val context = LocalContext.current.applicationContext
    val servicesState = remember { mutableStateOf<List<DiscoveredSmbService>>(emptyList()) }

    DisposableEffect(context, enabled) {
        if (!enabled) {
            servicesState.value = emptyList()
            return@DisposableEffect onDispose { }
        }
        val nsdManager = runCatching {
            context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        }.getOrNull() ?: return@DisposableEffect onDispose { }

        val lock = Any()
        var disposed = false
        val discovered = LinkedHashMap<String, DiscoveredSmbService>()
        val resolveQueue = ArrayDeque<NsdServiceInfo>()
        var resolvingLegacy = false
        val api34Callbacks = mutableListOf<NsdManager.ServiceInfoCallback>()
        // 使用永不关闭的 MainExecutor 包装：Android 14+ NsdManager 在 unregisterServiceInfoCallback 后
        // 仍会在 ConnectivityThread 异步投递 onServiceInfoCallbackUnregistered，绝不可使用会被 shutdown 的线程池否则触发 RejectedExecutionException
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val safeCallbackExecutor = Executor { runnable ->
            runCatching {
                mainExecutor.execute {
                    val stillActive = synchronized(lock) { !disposed }
                    if (stillActive) runCatching(runnable::run)
                }
            }
        }

        fun publishLocked() {
            val snapshot = discovered.values.sortedBy { it.serviceName.lowercase() }
            servicesState.value = snapshot
        }

        fun recordResolved(serviceName: String, host: String?, port: Int) {
            val cleanHost = host?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val validPort = port.takeIf { it in 1..65535 } ?: 445
            synchronized(lock) {
                if (disposed) return
                val key = serviceName.lowercase()
                discovered[key] = DiscoveredSmbService(
                    serviceName = serviceName,
                    host = cleanHost,
                    port = validPort,
                )
                publishLocked()
            }
        }

        fun drainLegacyResolveQueueLocked() {
            if (disposed || resolvingLegacy) return
            val next = resolveQueue.removeFirstOrNull() ?: return
            resolvingLegacy = true
            @Suppress("DEPRECATION")
            val resolveListener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(lock) {
                        resolvingLegacy = false
                        drainLegacyResolveQueueLocked()
                    }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val hostAddr = serviceInfo.host?.let { selectPreferredSmbHostAddress(listOf(it)) }
                    recordResolved(serviceInfo.serviceName.orEmpty(), hostAddr, serviceInfo.port)
                    synchronized(lock) {
                        resolvingLegacy = false
                        drainLegacyResolveQueueLocked()
                    }
                }
            }
            val started = runCatching {
                @Suppress("DEPRECATION")
                nsdManager.resolveService(next, resolveListener)
            }.isSuccess
            if (!started) {
                resolvingLegacy = false
                drainLegacyResolveQueueLocked()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { nsdManager.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { nsdManager.stopServiceDiscovery(this) }
            }

            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val svcName = serviceInfo.serviceName?.takeIf { it.isNotBlank() } ?: return
                if (Build.VERSION.SDK_INT >= 34) {
                    val callback = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit

                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            val host = selectPreferredSmbHostAddress(info.hostAddresses)
                            recordResolved(info.serviceName.orEmpty().ifBlank { svcName }, host, info.port)
                        }

                        override fun onServiceLost() {
                            synchronized(lock) {
                                if (!disposed && discovered.remove(svcName.lowercase()) != null) {
                                    publishLocked()
                                }
                            }
                        }

                        override fun onServiceInfoCallbackUnregistered() = Unit
                    }
                    synchronized(lock) {
                        if (disposed) return
                        api34Callbacks += callback
                    }
                    runCatching {
                        nsdManager.registerServiceInfoCallback(serviceInfo, safeCallbackExecutor, callback)
                    }
                } else {
                    synchronized(lock) {
                        if (disposed) return
                        if (resolveQueue.none { it.serviceName == svcName }) {
                            resolveQueue.addLast(serviceInfo)
                        }
                        drainLegacyResolveQueueLocked()
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val svcName = serviceInfo.serviceName ?: return
                synchronized(lock) {
                    if (!disposed && discovered.remove(svcName.lowercase()) != null) {
                        publishLocked()
                    }
                }
            }
        }

        val started = runCatching {
            nsdManager.discoverServices(SMB_NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.isSuccess

        onDispose {
            val callbacksToUnregister = synchronized(lock) {
                disposed = true
                resolveQueue.clear()
                api34Callbacks.toList().also { api34Callbacks.clear() }
            }
            if (started) {
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }
            if (Build.VERSION.SDK_INT >= 34) {
                callbacksToUnregister.forEach { cb ->
                    runCatching { nsdManager.unregisterServiceInfoCallback(cb) }
                }
            }
        }
    }

    return servicesState
}

private const val SMB_NSD_SERVICE_TYPE = "_smb._tcp."
