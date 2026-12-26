package io.github.beingnoability.uvuplayer.ext.danmaku

/**
 * 纯 JVM 确定性时间轴密度分桶归一化算法：
 * 将离散弹幕时间戳聚合为固定桶数（默认 96 桶，384 字节）的 `[0f, 1f]` 归一化曲线，
 * 经 3-tap `[0.25, 0.5, 0.25]` 平滑与 P95 鲁棒缩放（防单秒极端刷屏压扁整集高能轮廓）。
 */
public object DanmakuTimelineDensity {
    public const val DEFAULT_BUCKET_COUNT: Int = 96
    public const val MIN_ITEMS_FOR_DENSITY: Int = 20
    public const val MIN_DURATION_SEC: Double = 30.0

    public fun computeNormalizedBuckets(
        items: List<DanmakuItem>,
        durationSec: Double,
        timeOffsetSec: Double = 0.0,
        bucketCount: Int = DEFAULT_BUCKET_COUNT,
    ): FloatArray {
        if (!durationSec.isFinite() || durationSec < MIN_DURATION_SEC) return FloatArray(0)
        if (!timeOffsetSec.isFinite()) return FloatArray(0)
        if (items.size < MIN_ITEMS_FOR_DENSITY) return FloatArray(0)
        if (bucketCount !in 8..256) return FloatArray(0)

        val raw = FloatArray(bucketCount)
        var binnedCount = 0
        for (item in items) {
            val t = item.timeSec + timeOffsetSec
            if (!t.isFinite() || t < 0.0 || t > durationSec) continue
            val idx = ((t / durationSec) * bucketCount).toInt().coerceIn(0, bucketCount - 1)
            raw[idx] += 1f
            binnedCount++
        }
        if (binnedCount < MIN_ITEMS_FOR_DENSITY) return FloatArray(0)

        val smooth = FloatArray(bucketCount)
        for (i in 0 until bucketCount) {
            val prev = if (i > 0) raw[i - 1] else raw[0]
            val next = if (i < bucketCount - 1) raw[i + 1] else raw[bucketCount - 1]
            smooth[i] = 0.25f * prev + 0.50f * raw[i] + 0.25f * next
        }

        val positives = ArrayList<Float>(bucketCount)
        for (v in smooth) {
            if (v > 0f) positives.add(v)
        }
        if (positives.isEmpty()) return FloatArray(0)
        positives.sort()
        val p95Pos = (positives.size - 1) * 0.95
        val lo = p95Pos.toInt().coerceIn(0, positives.lastIndex)
        val hi = (lo + 1).coerceAtMost(positives.lastIndex)
        val frac = (p95Pos - lo).toFloat()
        val scale = (positives[lo] + (positives[hi] - positives[lo]) * frac).coerceAtLeast(1e-6f)

        val normalized = FloatArray(bucketCount)
        for (i in 0 until bucketCount) {
            normalized[i] = (smooth[i] / scale).coerceIn(0f, 1f)
        }
        return normalized
    }
}
