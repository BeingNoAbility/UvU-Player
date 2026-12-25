package io.github.beingnoability.uvuplayer.app

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/**
 * 参与进程级单活互斥的播放宿主（应用内 `PlayerActivity` 与外部拉起 `ExternalPlayerActivity` 共同实现）。
 */
internal interface ManagedPlayerHost {
    val hostId: Long

    /**
     * 被新播放宿主抢占时当场同步调用：
     * - 若仍处于已保存源确认弹窗态，取消弹窗并释放会话 token；
     * - 否则定格最终进度/结果回传、同步触发底层引擎释放并结束旧 Activity，返回异步释放完成信号。
     */
    fun preemptForNewHost(): Deferred<Unit>
}

/**
 * 进程级单活播放宿主协调器：
 * - 仅在新宿主完成全部安全校验（以及已保存源弹窗确认）后才调用 [claimHost] 抢占旧宿主，防止非法外部 Intent 掐断正在看的视频；
 * - 通过 [awaitPreviousRelease] 让新宿主在初始化新引擎前串行等待旧 libmpv / MediaCodec / Surface 释放完毕，
 *   彻底杜绝 32 位 2.8 GB TV 并发双引擎 OOM 与硬件解码器争抢。
 */
internal object ActivePlayerHostCoordinator {

    private const val DEFAULT_PREEMPT_AWAIT_TIMEOUT_MS = 3_000L

    private val hostIdSeq = AtomicLong(0L)
    private val lock = Any()
    private var activeHostId: Long = -1L
    private var activeHostRef: WeakReference<ManagedPlayerHost>? = null
    private val pendingReleases = mutableListOf<Deferred<Unit>>()

    fun allocateHostId(): Long = hostIdSeq.incrementAndGet()

    /** 认领进程唯一活跃播放权并抢占旧宿主（调用前必须已完成全部校验与用户确认）。 */
    fun claimHost(host: ManagedPlayerHost) {
        val previousToPreempt: ManagedPlayerHost? = synchronized(lock) {
            if (activeHostId == host.hostId && activeHostRef?.get() === host) {
                return
            }
            val prev = activeHostRef?.get()?.takeIf { it !== host }
            activeHostId = host.hostId
            activeHostRef = WeakReference(host)
            prev
        }
        if (previousToPreempt != null) {
            val deferred = runCatching { previousToPreempt.preemptForNewHost() }
                .getOrElse { CompletableDeferred(Unit) }
            synchronized(lock) {
                pendingReleases.removeAll { it.isCompleted }
                if (!deferred.isCompleted) {
                    pendingReleases += deferred
                }
            }
        }
    }

    /** 宿主正常结束或销毁时释放登记（仅释放自己，避免误清后续新宿主）。 */
    fun releaseHost(hostId: Long) {
        synchronized(lock) {
            if (activeHostId == hostId) {
                activeHostId = -1L
                activeHostRef = null
            }
        }
    }

    /** 在初始化新播放引擎前非阻塞挂起等待全部未完成旧宿主底层引擎释放完毕（防 A→B→C 快切漏等 A）。 */
    suspend fun awaitPreviousRelease(timeoutMs: Long = DEFAULT_PREEMPT_AWAIT_TIMEOUT_MS) {
        val snapshot = synchronized(lock) {
            pendingReleases.removeAll { it.isCompleted }
            pendingReleases.toList()
        }
        if (snapshot.isEmpty()) return
        withTimeoutOrNull(timeoutMs) {
            snapshot.forEach { d -> runSuspendCatching { d.await() } }
        }
        synchronized(lock) {
            pendingReleases.removeAll { it.isCompleted }
        }
    }

    internal fun resetForTesting() {
        synchronized(lock) {
            activeHostId = -1L
            activeHostRef = null
            pendingReleases.clear()
        }
    }
}
