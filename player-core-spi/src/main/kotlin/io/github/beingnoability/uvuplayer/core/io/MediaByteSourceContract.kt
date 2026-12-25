package io.github.beingnoability.uvuplayer.core.io

import java.io.IOException

/**
 * 统一随机访问字节流抽象（供 Media3 通用 ByteSourceDataSource、并行 EBML/MP4 探测器、
 * MKV 字体提取器、流式 `.sup` PGS / VobSub 及按需 LoopbackRangeBridge 共用）。
 */
public interface MediaByteSource : AutoCloseable {
    /** 字节总长度；未知时返回 -1L。 */
    public val length: Long

    /**
     * 从 [offset] 处最多读取 [count] 字节写入 [buffer] 的 [dstOffset] 起；
     * 返回实际读取字节数（`> 0`），到达 EOF 返回 `-1`。
     */
    @Throws(IOException::class)
    public fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int = 0, count: Int = buffer.size - dstOffset): Int

    /** 无锁快速取消当前阻塞读（用于切集/退出）。 */
    public fun abort() {}
}

/**
 * 数据源无关的随机读字节会话（封装底层连接复用，如 SMB2/3 连接池或第三方网盘会话），
 * 供 Media3 通用 ByteSourceDataSource、MPV LoopbackRangeBridge 与播前容器探测共用。
 */
public interface PlaybackByteSession : AutoCloseable {
    public val isClosedOrAborted: Boolean
    public fun openMainByteSource(): MediaByteSource
    public fun openSiblingByteSource(siblingFileName: String): MediaByteSource? = null
    public fun registerOnClose(listener: () -> Unit) {}
    public fun abortSession() {}
}

public fun interface PlaybackByteSessionFactory {
    public fun openSession(): PlaybackByteSession
}

/** 有序章节 / 片段链接 MKV 的同目录兄弟文件描述符（数据源无关）。 */
public data class OrderedChapterSibling(
    val fileName: String,
    val openByteSource: () -> MediaByteSource?,
)
