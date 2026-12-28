package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import kotlin.random.Random

internal sealed interface QueueStepPreview {
    data class Target(val index: Int) : QueueStepPreview
    data object AtFirst : QueueStepPreview
    data object AtLast : QueueStepPreview
    data object SingleOrEmpty : QueueStepPreview
}

/**
 * 纯 Kotlin 播放队列导航器（零 Android 依赖）：
 * - 统一承载 5 态播放模式（顺序连播 / 列表循环 / 单集循环 / 随机播放 / 播完暂停）的步进预览、防抖提交/回滚、手动选集与 EOF 自动推进；
 * - 随机模式采用锚定当前集的 Fisher-Yates 洗牌牌堆：单轮内绝不重复、跨轮边界不连续复播同一集、支持确定性上一集回退与有界历史裁剪。
 */
internal class PlaybackQueueNavigator(
    private val random: Random = Random.Default,
    private val maxHistory: Int = 256,
) {
    private val historyCap: Int = maxHistory.coerceAtLeast(0)
    private var queueIdentity: List<String>? = null
    private var lastSyncedMode: PlaybackEndBehavior? = null
    private val deck = mutableListOf<Int>()
    private var committedCursor: Int = 0
    private var previewCursor: Int? = null
    private var prePreviewDeckSize: Int? = null
    private var previewLinearIndex: Int? = null

    fun syncQueue(queue: PlaybackQueue?, mode: PlaybackEndBehavior) {
        if (queue == null || queue.items.size <= 1) {
            resetAll()
            return
        }
        val id = identityOf(queue)
        val safeCurrent = queue.currentIndex.coerceIn(0, queue.items.lastIndex)
        val queueChanged = queueIdentity != id
        val modeChanged = lastSyncedMode != null && lastSyncedMode != mode

        if (queueChanged) {
            queueIdentity = id
            deck.clear()
            committedCursor = 0
            previewCursor = null
            prePreviewDeckSize = null
            previewLinearIndex = null
            if (mode == PlaybackEndBehavior.SHUFFLE) {
                rebuildShuffleDeck(queue.items.size, safeCurrent)
            }
        } else {
            if (modeChanged) {
                rollbackPreview()
                if (mode != PlaybackEndBehavior.SHUFFLE) {
                    deck.clear()
                    committedCursor = 0
                }
            }
            if (mode == PlaybackEndBehavior.SHUFFLE) {
                val activePreview = previewCursor
                val matchesPreview = !modeChanged && activePreview != null && deck.getOrNull(activePreview) == safeCurrent
                if (!matchesPreview && (deck.isEmpty() || deck.getOrNull(committedCursor) != safeCurrent)) {
                    rollbackPreview()
                    rebuildShuffleDeck(queue.items.size, safeCurrent)
                }
            }
        }
        lastSyncedMode = mode
    }

    fun previewStep(queue: PlaybackQueue?, mode: PlaybackEndBehavior, delta: Int): QueueStepPreview {
        if (queue == null || queue.items.size <= 1) {
            syncQueue(queue, mode)
            return QueueStepPreview.SingleOrEmpty
        }
        syncQueue(queue, mode)
        val size = queue.items.size
        val safeCurrent = queue.currentIndex.coerceIn(0, size - 1)
        if (delta == 0) return QueueStepPreview.Target(safeCurrent)

        return when (mode) {
            PlaybackEndBehavior.AUTO_NEXT,
            PlaybackEndBehavior.REPEAT_ONE,
            PlaybackEndBehavior.PAUSE,
            -> {
                val base = previewLinearIndex ?: safeCurrent
                val next = base + delta
                when {
                    next < 0 -> QueueStepPreview.AtFirst
                    next >= size -> QueueStepPreview.AtLast
                    else -> {
                        previewLinearIndex = next
                        QueueStepPreview.Target(next)
                    }
                }
            }
            PlaybackEndBehavior.LOOP_LIST -> {
                val base = previewLinearIndex ?: safeCurrent
                val wrapped = ((base + delta) % size + size) % size
                previewLinearIndex = wrapped
                QueueStepPreview.Target(wrapped)
            }
            PlaybackEndBehavior.SHUFFLE -> {
                val baseCursor = previewCursor ?: committedCursor
                val targetCursor = baseCursor + delta
                if (targetCursor < 0) return QueueStepPreview.AtFirst
                if (prePreviewDeckSize == null) {
                    prePreviewDeckSize = deck.size
                }
                while (targetCursor >= deck.size) {
                    appendNextShuffleRound(size)
                }
                previewCursor = targetCursor
                QueueStepPreview.Target(deck[targetCursor])
            }
        }
    }

    fun commitPreview(queue: PlaybackQueue?, mode: PlaybackEndBehavior): Int? {
        if (queue == null || queue.items.size <= 1) {
            resetAll()
            return null
        }
        if (identityOf(queue) != queueIdentity) {
            syncQueue(queue, mode)
            return null
        }
        lastSyncedMode = mode
        return if (mode == PlaybackEndBehavior.SHUFFLE) {
            val targetCursor = previewCursor ?: return null
            previewCursor = null
            prePreviewDeckSize = null
            if (targetCursor !in deck.indices) return null
            committedCursor = targetCursor
            trimHistoryIfNeeded()
            deck.getOrNull(committedCursor)
        } else {
            val target = previewLinearIndex ?: return null
            previewLinearIndex = null
            target.takeIf { it in queue.items.indices }
        }
    }

    fun rollbackPreview() {
        previewLinearIndex = null
        val savedSize = prePreviewDeckSize
        if (savedSize != null && savedSize in 0..deck.size) {
            deck.subList(savedSize, deck.size).clear()
        }
        previewCursor = null
        prePreviewDeckSize = null
    }

    fun onManualSelect(queue: PlaybackQueue?, mode: PlaybackEndBehavior, targetIndex: Int) {
        rollbackPreview()
        if (queue == null || queue.items.size <= 1) {
            resetAll()
            return
        }
        if (targetIndex !in queue.items.indices) {
            syncQueue(queue, mode)
            return
        }
        val id = identityOf(queue)
        val sameQueue = queueIdentity == id
        if (mode != PlaybackEndBehavior.SHUFFLE) {
            if (!sameQueue || deck.isNotEmpty()) {
                queueIdentity = id
                deck.clear()
                committedCursor = 0
            }
            lastSyncedMode = mode
            return
        }
        if (!sameQueue || lastSyncedMode != PlaybackEndBehavior.SHUFFLE || deck.isEmpty() || committedCursor !in deck.indices) {
            queueIdentity = id
            lastSyncedMode = mode
            rebuildShuffleDeck(queue.items.size, targetIndex)
            return
        }
        lastSyncedMode = mode
        if (deck[committedCursor] == targetIndex) return
        val remIdx = (committedCursor + 1 until deck.size).firstOrNull { deck[it] == targetIndex }
        if (remIdx != null) {
            deck.removeAt(remIdx)
            deck.add(committedCursor + 1, targetIndex)
        } else {
            deck.add(committedCursor + 1, targetIndex)
        }
        committedCursor += 1
        trimHistoryIfNeeded()
    }

    fun peekNextAutoIndex(queue: PlaybackQueue?, mode: PlaybackEndBehavior): Int? {
        if (queue == null || queue.items.size <= 1) return null
        val size = queue.items.size
        val safeCurrent = queue.currentIndex.coerceIn(0, size - 1)
        return when (mode) {
            PlaybackEndBehavior.AUTO_NEXT -> (safeCurrent + 1).takeIf { it < size }
            PlaybackEndBehavior.LOOP_LIST -> (safeCurrent + 1) % size
            PlaybackEndBehavior.SHUFFLE -> {
                syncQueue(queue, mode)
                if (committedCursor >= deck.lastIndex) {
                    appendNextShuffleRound(size)
                }
                deck.getOrNull(committedCursor + 1)
            }
            PlaybackEndBehavior.REPEAT_ONE,
            PlaybackEndBehavior.PAUSE,
            -> null
        }
    }

    fun commitAutoAdvance(queue: PlaybackQueue?, mode: PlaybackEndBehavior, targetIndex: Int) {
        rollbackPreview()
        if (queue == null || queue.items.size <= 1 || targetIndex !in queue.items.indices) {
            syncQueue(queue, mode)
            return
        }
        if (mode != PlaybackEndBehavior.SHUFFLE) {
            queueIdentity = identityOf(queue)
            if (deck.isNotEmpty()) {
                deck.clear()
                committedCursor = 0
            }
            lastSyncedMode = mode
            return
        }
        val id = identityOf(queue)
        if (queueIdentity == id &&
            lastSyncedMode == PlaybackEndBehavior.SHUFFLE &&
            deck.getOrNull(committedCursor + 1) == targetIndex
        ) {
            committedCursor += 1
            trimHistoryIfNeeded()
        } else {
            onManualSelect(queue, mode, targetIndex)
        }
    }

    fun hasPrevious(queue: PlaybackQueue?, mode: PlaybackEndBehavior): Boolean {
        if (queue == null || queue.items.size <= 1) return false
        return when (mode) {
            PlaybackEndBehavior.LOOP_LIST -> true
            PlaybackEndBehavior.SHUFFLE -> {
                syncQueue(queue, mode)
                (previewCursor ?: committedCursor) > 0
            }
            PlaybackEndBehavior.AUTO_NEXT,
            PlaybackEndBehavior.REPEAT_ONE,
            PlaybackEndBehavior.PAUSE,
            -> (previewLinearIndex ?: queue.currentIndex.coerceIn(0, queue.items.lastIndex)) > 0
        }
    }

    fun hasNext(queue: PlaybackQueue?, mode: PlaybackEndBehavior): Boolean {
        if (queue == null || queue.items.size <= 1) return false
        return when (mode) {
            PlaybackEndBehavior.LOOP_LIST,
            PlaybackEndBehavior.SHUFFLE,
            -> true
            PlaybackEndBehavior.AUTO_NEXT,
            PlaybackEndBehavior.REPEAT_ONE,
            PlaybackEndBehavior.PAUSE,
            -> (previewLinearIndex ?: queue.currentIndex.coerceIn(0, queue.items.lastIndex)) < queue.items.lastIndex
        }
    }

    private fun identityOf(queue: PlaybackQueue): List<String> =
        queue.items.map { it.mediaKey ?: it.contentUri ?: it.url }

    private fun resetAll() {
        queueIdentity = null
        lastSyncedMode = null
        deck.clear()
        committedCursor = 0
        previewCursor = null
        prePreviewDeckSize = null
        previewLinearIndex = null
    }

    private fun rebuildShuffleDeck(size: Int, anchorIndex: Int) {
        deck.clear()
        deck.add(anchorIndex)
        val remaining = ArrayList<Int>(size - 1)
        for (i in 0 until size) {
            if (i != anchorIndex) remaining.add(i)
        }
        fisherYatesShuffle(remaining)
        deck.addAll(remaining)
        committedCursor = 0
    }

    private fun appendNextShuffleRound(size: Int) {
        val round = ArrayList<Int>(size)
        for (i in 0 until size) round.add(i)
        fisherYatesShuffle(round)
        val lastPlayed = deck.lastOrNull()
        if (lastPlayed != null && size >= 2 && round[0] == lastPlayed) {
            val swapIndex = 1 + random.nextInt(size - 1)
            val tmp = round[0]
            round[0] = round[swapIndex]
            round[swapIndex] = tmp
        }
        deck.addAll(round)
    }

    private fun fisherYatesShuffle(list: MutableList<Int>) {
        for (i in list.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = list[i]
            list[i] = list[j]
            list[j] = tmp
        }
    }

    private fun trimHistoryIfNeeded() {
        if (committedCursor > historyCap) {
            val dropCount = committedCursor - historyCap
            deck.subList(0, dropCount).clear()
            committedCursor -= dropCount
        }
    }
}
