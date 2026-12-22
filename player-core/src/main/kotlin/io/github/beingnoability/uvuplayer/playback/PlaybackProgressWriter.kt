package io.github.beingnoability.uvuplayer.playback

import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * 协程原生单消费者播放进度持久化队列（取代 recordQueue / recordAdmission / PlaybackRecordWriteGate / runBlocking）。
 *
 * - 周期写、切集写、ON_STOP 与 onCleared 最终写均通过非阻塞 [enqueueWrite] 严格 FIFO 入队；
 * - 续播读取、最近播放刷新与删除历史（deleteByKey/deleteByPrefix/deleteAll）通过 [flush] / [runBarrier]
 *   形成 happens-before 屏障，保证快退快进 Read-Your-Own-Writes 且杜绝“删后复活”；
 * - 生产默认惰性进程级单例运行在 `SupervisorJob() + Dispatchers.IO`，不强依赖 Application.onCreate 初始化；
 *   单测可通过内部构造函数注入隔离 Scope。
 */
class PlaybackProgressWriter internal constructor(
    private val scope: CoroutineScope,
) {
    private sealed interface ProgressOp {
        data class Write(
            val description: String,
            val logger: AppLogger?,
            val action: suspend () -> Unit,
        ) : ProgressOp

        data class Flush(
            val completion: CompletableDeferred<Unit>,
        ) : ProgressOp

        data class Barrier<T>(
            val action: suspend () -> T,
            val completion: CompletableDeferred<T>,
        ) : ProgressOp
    }

    private class WriterLoopMarker(val writer: PlaybackProgressWriter) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<WriterLoopMarker>
    }

    private val channel = Channel<ProgressOp>(Channel.UNLIMITED)

    private val consumerJob: Job = scope.launch(WriterLoopMarker(this)) {
        for (op in channel) {
            when (op) {
                is ProgressOp.Write -> executeWrite(op)
                is ProgressOp.Flush -> op.completion.complete(Unit)
                is ProgressOp.Barrier<*> -> executeBarrier(op)
            }
        }
    }

    private suspend fun executeWrite(op: ProgressOp.Write) {
        try {
            withContext(NonCancellable) { op.action() }
        } catch (error: Throwable) {
            if (error is CancellationException && !scope.isActive) throw error
            runCatching {
                op.logger?.appEvent(
                    "player",
                    "${op.description} failed: ${error.javaClass.simpleName}: ${error.message}",
                    LogLevel.WARN,
                )
            }
        }
    }

    private suspend fun <T> executeBarrier(op: ProgressOp.Barrier<T>) {
        try {
            val value = withContext(NonCancellable) { op.action() }
            op.completion.complete(value)
        } catch (error: Throwable) {
            op.completion.completeExceptionally(error)
            if (error is CancellationException && !scope.isActive) throw error
        }
    }

    /** 非阻塞入队一次进度写入，安全适用于主线程 ON_STOP / onCleared 与周期写。 */
    fun enqueueWrite(
        description: String = "write playback progress",
        logger: AppLogger? = null,
        action: suspend () -> Unit,
    ): Boolean = channel.trySend(ProgressOp.Write(description, logger, action)).isSuccess

    /** 等待在此之前已入队的全部写操作串行落盘完成后再继续。 */
    suspend fun flush() {
        if (coroutineContext[WriterLoopMarker]?.writer === this) return
        val done = CompletableDeferred<Unit>()
        if (channel.trySend(ProgressOp.Flush(done)).isSuccess) {
            done.await()
        }
    }

    /** 在同一单消费者 FIFO 屏障上串行执行读/删操作（如删除历史防复活）。 */
    suspend fun <T> runBarrier(block: suspend () -> T): T {
        if (coroutineContext[WriterLoopMarker]?.writer === this) return block()
        val done = CompletableDeferred<T>()
        if (!channel.trySend(ProgressOp.Barrier(block, done)).isSuccess) {
            return block()
        }
        return done.await()
    }

    internal suspend fun closeAndJoin() {
        channel.close()
        consumerJob.join()
    }

    companion object {
        val default: PlaybackProgressWriter by lazy {
            PlaybackProgressWriter(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        }
    }
}
