package io.github.beingnoability.uvuplayer.bridge

/**
 * 零外部依赖纯 Kotlin QR Code 矩阵生成器（ISO/IEC 18004 Byte 模式，ECC Level M，支持 Version 1–10，最多 213 UTF-8 字节）。
 * 专用于 TV 临时局域网扫码桥 URL（约 45–80 ASCII 字节），避免拉入第三方 ZXing 体积。
 */
data class QrCodeMatrix(
    val size: Int,
    val modules: BooleanArray,
) {
    operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]

    override fun equals(other: Any?): Boolean =
        other is QrCodeMatrix && size == other.size && modules.contentEquals(other.modules)

    override fun hashCode(): Int = 31 * size + modules.contentHashCode()
}

object PureKotlinQrGenerator {
    // Version 1..10 ECC Level M parameters: (totalCodewords, ecCodewordsPerBlock, numBlocksGroup1, dataCwGroup1, numBlocksGroup2, dataCwGroup2)
    private data class VersionSpec(
        val version: Int,
        val totalCodewords: Int,
        val ecPerBlock: Int,
        val g1Blocks: Int,
        val g1DataCw: Int,
        val g2Blocks: Int = 0,
        val g2DataCw: Int = 0,
    ) {
        val totalDataCodewords: Int get() = g1Blocks * g1DataCw + g2Blocks * g2DataCw
        val byteCapacity: Int get() {
            val charCountBits = if (version <= 9) 8 else 16
            return (totalDataCodewords * 8 - 4 - charCountBits) / 8
        }
    }

    private val VERSION_SPECS_M = listOf(
        VersionSpec(1, 26, 10, 1, 16),
        VersionSpec(2, 44, 16, 1, 28),
        VersionSpec(3, 70, 26, 1, 44),
        VersionSpec(4, 100, 18, 2, 32),
        VersionSpec(5, 134, 24, 2, 43),
        VersionSpec(6, 172, 16, 4, 27),
        VersionSpec(7, 196, 18, 4, 31),
        VersionSpec(8, 242, 22, 2, 38, 2, 39),
        VersionSpec(9, 292, 22, 3, 36, 2, 37),
        VersionSpec(10, 346, 26, 4, 43, 1, 44),
    )

    private val ALIGNMENT_CENTERS = arrayOf(
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50),
    )

    // Precomputed BCH(15,5) format strings for ECC Level M (00) and mask 0..7, XORed with 0x5412
    private val FORMAT_BITS_M = intArrayOf(
        0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4AA0,
    )

    // Precomputed Golay(18,6) version info bits for versions 7..10
    private val VERSION_INFO_BITS = mapOf(
        7 to 0x07C94,
        8 to 0x085BC,
        9 to 0x09A99,
        10 to 0x0A4D3,
    )

    fun encode(text: String): QrCodeMatrix {
        val data = text.toByteArray(Charsets.UTF_8)
        val spec = VERSION_SPECS_M.firstOrNull { data.size <= it.byteCapacity }
            ?: throw IllegalArgumentException("QR payload too large (${data.size} bytes; max ${VERSION_SPECS_M.last().byteCapacity})")

        val dataCodewords = encodeByteModeData(data, spec)
        val allCodewords = interleaveAndAddEcc(dataCodewords, spec)
        val size = spec.version * 4 + 17
        val baseModules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)

        drawFunctionPatterns(spec.version, size, baseModules, isFunction)
        placeCodewords(size, allCodewords, baseModules, isFunction)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestModules = baseModules
        for (mask in 0..7) {
            val candidate = baseModules.copyOf()
            applyMask(size, candidate, isFunction, mask)
            drawFormatBits(size, candidate, FORMAT_BITS_M[mask])
            val penalty = computePenaltyScore(size, candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestModules = candidate
            }
        }
        // Keep bestMask referenced cleanly
        check(bestMask in 0..7)
        return QrCodeMatrix(size = size, modules = bestModules)
    }

    private fun encodeByteModeData(data: ByteArray, spec: VersionSpec): ByteArray {
        val totalBits = spec.totalDataCodewords * 8
        val bits = BooleanArray(totalBits)
        var bitPos = 0

        fun appendBits(value: Int, count: Int) {
            for (i in (count - 1) downTo 0) {
                bits[bitPos++] = ((value ushr i) and 1) != 0
            }
        }

        // Mode indicator: Byte = 0100
        appendBits(0b0100, 4)
        val countBits = if (spec.version <= 9) 8 else 16
        appendBits(data.size, countBits)
        for (b in data) {
            appendBits(b.toInt() and 0xFF, 8)
        }
        // Terminator (up to 4 zero bits)
        val terminator = minOf(4, totalBits - bitPos)
        bitPos += terminator
        // Pad to byte boundary
        while (bitPos % 8 != 0) bitPos++
        // Pad codewords 0xEC, 0x11 alternating
        val out = ByteArray(spec.totalDataCodewords)
        val filledBytes = bitPos / 8
        for (i in 0 until filledBytes) {
            var v = 0
            for (b in 0 until 8) {
                if (bits[i * 8 + b]) v = v or (1 shl (7 - b))
            }
            out[i] = v.toByte()
        }
        var padIndex = 0
        for (i in filledBytes until spec.totalDataCodewords) {
            out[i] = if (padIndex++ % 2 == 0) 0xEC.toByte() else 0x11.toByte()
        }
        return out
    }

    private fun interleaveAndAddEcc(data: ByteArray, spec: VersionSpec): ByteArray {
        val generator = reedSolomonGenerator(spec.ecPerBlock)
        val dataBlocks = ArrayList<ByteArray>(spec.g1Blocks + spec.g2Blocks)
        val ecBlocks = ArrayList<ByteArray>(spec.g1Blocks + spec.g2Blocks)
        var offset = 0
        repeat(spec.g1Blocks) {
            val block = data.copyOfRange(offset, offset + spec.g1DataCw)
            offset += spec.g1DataCw
            dataBlocks += block
            ecBlocks += reedSolomonRemainder(block, generator)
        }
        repeat(spec.g2Blocks) {
            val block = data.copyOfRange(offset, offset + spec.g2DataCw)
            offset += spec.g2DataCw
            dataBlocks += block
            ecBlocks += reedSolomonRemainder(block, generator)
        }
        val result = ByteArray(spec.totalCodewords)
        var outIdx = 0
        val maxDataLen = maxOf(spec.g1DataCw, spec.g2DataCw)
        for (i in 0 until maxDataLen) {
            for (block in dataBlocks) {
                if (i < block.size) result[outIdx++] = block[i]
            }
        }
        for (i in 0 until spec.ecPerBlock) {
            for (ec in ecBlocks) {
                result[outIdx++] = ec[i]
            }
        }
        return result
    }

    private fun gfMultiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z
    }

    private fun reedSolomonGenerator(degree: Int): IntArray {
        val result = IntArray(degree)
        result[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                result[j] = gfMultiply(result[j], root)
                if (j + 1 < degree) {
                    result[j] = result[j] xor result[j + 1]
                }
            }
            root = gfMultiply(root, 0x02)
        }
        return result
    }

    private fun reedSolomonRemainder(data: ByteArray, generator: IntArray): ByteArray {
        val deg = generator.size
        val rem = IntArray(deg)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, deg - 1)
            rem[deg - 1] = 0
            for (j in 0 until deg) {
                rem[j] = rem[j] xor gfMultiply(generator[j], factor)
            }
        }
        return ByteArray(deg) { rem[it].toByte() }
    }

    private fun drawFunctionPatterns(
        version: Int,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray,
    ) {
        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                modules[y * size + x] = dark
                isFunction[y * size + x] = true
            }
        }

        // Timing patterns
        for (i in 0 until size) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        // Finder patterns + separators
        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    setFunc(cx + dx, cy + dy, dist != 2 && dist != 4)
                }
            }
        }
        drawFinder(3, 3)
        drawFinder(size - 4, 3)
        drawFinder(3, size - 4)

        // Alignment patterns
        val centers = ALIGNMENT_CENTERS[version - 1]
        for (cy in centers) {
            for (cx in centers) {
                val overlapsFinder = (cx == 6 && cy == 6) ||
                    (cx == 6 && cy == size - 7) ||
                    (cx == size - 7 && cy == 6)
                if (overlapsFinder) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        setFunc(cx + dx, cy + dy, dist != 1)
                    }
                }
            }
        }

        // Reserve format info areas & dark module
        for (i in 0..5) setFunc(8, i, false)
        setFunc(8, 7, false)
        setFunc(8, 8, false)
        setFunc(7, 8, false)
        for (i in 9 until 15) setFunc(14 - i, 8, false)
        for (i in 0..7) setFunc(size - 1 - i, 8, false)
        for (i in 8 until 15) setFunc(8, size - 15 + i, false)
        setFunc(8, size - 8, true)

        // Version info (version >= 7)
        VERSION_INFO_BITS[version]?.let { bits ->
            for (i in 0 until 18) {
                val bit = ((bits ushr i) and 1) != 0
                val a = size - 11 + (i % 3)
                val b = i / 3
                setFunc(a, b, bit)
                setFunc(b, a, bit)
            }
        }
    }

    private fun drawFormatBits(size: Int, modules: BooleanArray, bits: Int) {
        fun setMod(x: Int, y: Int, dark: Boolean) {
            modules[y * size + x] = dark
        }
        for (i in 0..5) setMod(8, i, ((bits ushr i) and 1) != 0)
        setMod(8, 7, ((bits ushr 6) and 1) != 0)
        setMod(8, 8, ((bits ushr 7) and 1) != 0)
        setMod(7, 8, ((bits ushr 8) and 1) != 0)
        for (i in 9 until 15) setMod(14 - i, 8, ((bits ushr i) and 1) != 0)
        for (i in 0..7) setMod(size - 1 - i, 8, ((bits ushr i) and 1) != 0)
        for (i in 8 until 15) setMod(8, size - 15 + i, ((bits ushr i) and 1) != 0)
        setMod(8, size - 8, true)
    }

    private fun placeCodewords(
        size: Int,
        codewords: ByteArray,
        modules: BooleanArray,
        isFunction: BooleanArray,
    ) {
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            val upward = ((right + 1) and 2) == 0
            for (vert in 0 until size) {
                val y = if (upward) size - 1 - vert else vert
                for (j in 0..1) {
                    val x = right - j
                    val idx = y * size + x
                    if (!isFunction[idx]) {
                        val dark = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[idx] = dark
                        bitIdx++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyMask(size: Int, modules: BooleanArray, isFunction: BooleanArray, mask: Int) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (isFunction[idx]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                }
                if (invert) modules[idx] = !modules[idx]
            }
        }
    }

    private fun computePenaltyScore(size: Int, modules: BooleanArray): Int {
        var penalty = 0
        // Horizontal and vertical runs of >= 5 same-color modules
        for (y in 0 until size) {
            var runColor = modules[y * size]
            var runLen = 1
            for (x in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                    if (runLen == 5) penalty += 3 else if (runLen > 5) penalty += 1
                } else {
                    runColor = c
                    runLen = 1
                }
            }
        }
        for (x in 0 until size) {
            var runColor = modules[x]
            var runLen = 1
            for (y in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                    if (runLen == 5) penalty += 3 else if (runLen > 5) penalty += 1
                } else {
                    runColor = c
                    runLen = 1
                }
            }
        }
        // 2x2 blocks of same color
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y * size + x]
                if (c == modules[y * size + x + 1] &&
                    c == modules[(y + 1) * size + x] &&
                    c == modules[(y + 1) * size + x + 1]
                ) {
                    penalty += 3
                }
            }
        }
        return penalty
    }
}
