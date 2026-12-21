package io.github.beingnoability.uvuplayer.danmaku.render

class ScrollLaneAllocator(private val laneCount: Int) {
    private val enterTime = DoubleArray(laneCount) { Double.NEGATIVE_INFINITY }
    private val lastWidth = FloatArray(laneCount)

    fun allocate(timeSec: Double, width: Float, speed: Float): Int {
        val lane = findAvailableLane(timeSec, speed)
        if (lane >= 0) occupy(lane, timeSec, width)
        return lane
    }

    fun findAvailableLane(timeSec: Double, speed: Float): Int {
        for (lane in 0 until laneCount) {
            val prev = enterTime[lane]
            if (prev.isInfinite() || (timeSec - prev) * speed >= lastWidth[lane]) {
                return lane
            }
        }
        return -1
    }

    fun occupy(lane: Int, timeSec: Double, width: Float) {
        require(lane in 0 until laneCount) { "滚动弹幕轨道越界: $lane" }
        enterTime[lane] = timeSec
        lastWidth[lane] = width
    }

    fun reset() {
        enterTime.fill(Double.NEGATIVE_INFINITY)
        lastWidth.fill(0f)
    }
}

class FixedLaneAllocator(private val laneCount: Int) {
    private val occupiedUntil = DoubleArray(laneCount) { Double.NEGATIVE_INFINITY }

    fun allocate(timeSec: Double, durationSec: Double): Int {
        val lane = findAvailableLane(timeSec)
        if (lane >= 0) occupy(lane, timeSec, durationSec)
        return lane
    }

    fun findAvailableLane(timeSec: Double): Int {
        for (lane in 0 until laneCount) {
            if (occupiedUntil[lane] <= timeSec) {
                return lane
            }
        }
        return -1
    }

    fun occupy(lane: Int, timeSec: Double, durationSec: Double) {
        require(lane in 0 until laneCount) { "固定弹幕轨道越界: $lane" }
        occupiedUntil[lane] = timeSec + durationSec
    }

    fun reset() {
        occupiedUntil.fill(Double.NEGATIVE_INFINITY)
    }
}
