package tv.projectivy.plugin.wallpaperprovider.bokeh

/**
 * A small H.264 encoder (Constrained Baseline) that needs nothing from the device: no codec, no GPU,
 * no native library. It only does what these soft, slow scenes need. Every macroblock is predicted
 * either from its neighbours (key frames) or from the same place in the frame before (all others).
 *
 * That also makes the [bands] of a picture fully independent of each other, so each can be encoded
 * on its own thread. Within a band, the frames must come in order.
 */
internal class H264Encoder(private val width: Int, private val height: Int, private val fps: Int, private val bands: Int) {
    /** Delivers 16 rows of the picture as luma, and the 8 rows of both chroma planes that go with them. */
    fun interface Source { fun read(row: Int, y: IntArray, u: IntArray, v: IntArray) }

    private val across = width / 16
    private val down = height / 16

    // The picture as the decoder will see it. Prediction is always from the same place, so one is enough.
    val lumaPlane = ByteArray(width * height)
    val chromaPlanes = Array(2) { ByteArray(width * height / 4) }

    init { require(width % 16 == 0 && height % 16 == 0 && bands in 1..down) }

    /** Sequence and picture parameters, without a start code or length. */
    val sps: ByteArray = BitWriter().run {
        bits(0x67, 8)
        bits(66, 8); bits(0xC0, 8); bits(40, 8)     // Constrained Baseline, level 4.0
        ue(0)
        ue(4)                                       // frame numbers have 8 bits
        ue(2)                                       // shown in the order they are stored
        ue(1); bits(0, 1)                           // one reference frame
        ue(across - 1); ue(down - 1)
        bits(1, 1); bits(1, 1); bits(0, 1)          // progressive, not cropped
        bits(1, 1)                                  // more about the video:
        bits(0, 1); bits(0, 1)
        bits(1, 1); bits(5, 3); bits(0, 1); bits(1, 1); bits(1, 8); bits(1, 8); bits(1, 8)  // BT.709, limited range
        bits(0, 1)
        bits(1, 1); bits(0, 16); bits(1, 16); bits(0, 16); bits(2 * fps, 16); bits(1, 1)    // fixed frame rate
        bits(0, 1); bits(0, 1); bits(0, 1)
        bits(1, 1); bits(1, 1); ue(0); ue(0); ue(16); ue(16); ue(0); ue(1)                  // no reordering
        end()
        nal(prefix = 0)
    }
    val pps: ByteArray = BitWriter().run {
        bits(0x68, 8)
        ue(0); ue(0); bits(0, 1); bits(0, 1); ue(0); ue(0); ue(0); bits(0, 1); bits(0, 2)
        se(0); se(0); se(0)
        bits(1, 1); bits(0, 1); bits(0, 1)          // each slice says whether to smooth block edges
        end()
        nal(prefix = 0)
    }

    private val workers = List(bands) { Band(down * it / bands, down * (it + 1) / bands) }

    /**
     * Encodes one band of a frame and returns it with its length in front, as MP4 files want it.
     * [number] counts from the last key frame, which is 0; [key] counts the key frames.
     */
    fun encode(band: Int, number: Int, key: Int, qp: Int, source: Source): ByteArray = workers[band].encode(number, key, qp, source)

    private inner class Band(private val first: Int, private val end: Int) {
        private val out = BitWriter()
        private val y = IntArray(width * 16)
        private val c = Array(2) { IntArray(width * 4) }

        // How many coefficients the blocks above and to the left have; the code tables depend on it
        private val aboveY = IntArray(across * 4)
        private val leftY = IntArray(4)
        private val aboveC = Array(2) { IntArray(across * 2) }
        private val leftC = Array(2) { IntArray(2) }

        private val levels = IntArray(16 * 16)      // luma, in zigzag order
        private val levelsC = IntArray(8 * 16)
        private val dcY = IntArray(16)
        private val dcC = IntArray(8)
        private val block = IntArray(16)
        private val coefficients = IntArray(16 * 16)
        private val coefficientsC = IntArray(8 * 16)
        private val hadamard = IntArray(16)
        private val scan = IntArray(16)
        private val prediction = IntArray(256)
        private val candidate = IntArray(256)
        private val predictionC = Array(2) { IntArray(64) }
        private val candidateC = Array(2) { IntArray(64) }
        private val edgeTop = IntArray(17)
        private val edgeLeft = IntArray(17)

        private var qpY = 0
        private var qpC = 0
        private var storedQp = 0    // of the last macroblock that has one
        private var rounding = 0    // out of 64
        private var least = 0       // the smallest sum of differences in a block that can leave anything after quantizing

        private fun precision(qp: Int, round: Int) {
            qpY = qp
            qpC = if (qp < 30) qp else CHROMA_QP[qp - 30]
            rounding = round
            // No coefficient is larger than 4 times the sum, and those have the middle factor
            least = ((1 shl (15 + qp / 6)) - (rounding shl (9 + qp / 6))) / (4 * FACTOR[qp % 6 * 3 + 1])
        }

        fun encode(number: Int, key: Int, qp: Int, source: Source): ByteArray {
            val intra = number == 0
            precision(qp, if (intra) 26 else 20)
            storedQp = qp
            out.clear()
            out.bits(if (intra) 0x65 else 0x61, 8)
            out.ue(first * across)
            out.ue(if (intra) 7 else 5)
            out.ue(0)
            out.bits(number and 255, 8)
            if (intra) { out.ue(key); out.bits(0, 2) } else out.bits(0, 3)
            out.se(qp - 26)
            out.ue(1)               // no smoothing of block edges
            aboveY.fill(0); aboveC.forEach { it.fill(0) }
            var skipped = 0
            for (row in first until end) {
                source.read(row, y, c[0], c[1])
                leftY.fill(0); leftC.forEach { it.fill(0) }
                for (column in 0 until across) {
                    if (intra) keyBlock(column, row)
                    else if (!isBlack(column)) { if (deltaBlock(column, row, skipped)) skipped = 0 else skipped++ }
                    else if (wasBlack(column, row)) {
                        aboveY.fill(0, column * 4, column * 4 + 4); leftY.fill(0)
                        for (p in 0..1) { aboveC[p].fill(0, column * 2, column * 2 + 2); leftC[p].fill(0) }
                        skipped++
                    } else {
                        // What has moved on must not leave a trace on pure black, however faint: OLED TVs show
                        // it. Differences can't express that little, but a flat area is always exact.
                        out.ue(skipped)
                        skipped = 0
                        precision(FLAT_QP, 32)
                        keyBlock(column, row, flat = true)
                        precision(qp, 20)
                    }
                }
            }
            if (skipped > 0) out.ue(skipped)
            out.end()
            return out.nal(prefix = 4)
        }

        private fun isBlack(column: Int): Boolean {
            for (i in 0 until 16) for (at in i * width + column * 16 until i * width + column * 16 + 16) if (y[at] != 16) return false
            for (i in 0 until 8) for (at in i * width / 2 + column * 8 until i * width / 2 + column * 8 + 8) if (c[0][at] != 128 || c[1][at] != 128) return false
            return true
        }

        private fun wasBlack(column: Int, row: Int): Boolean {
            val at = row * 16 * width + column * 16
            for (i in 0 until 16) for (j in 0 until 16) if (lumaPlane[at + i * width + j].toInt() != 16) return false
            val half = row * 4 * width + column * 8
            for (i in 0 until 8) for (j in 0 until 8) for (p in 0..1) if (chromaPlanes[p][half + i * width / 2 + j].toInt() != -128) return false
            return true
        }

        private fun writeQp() {
            val step = qpY - storedQp       // goes around in circles of 52
            out.se(if (step < -26) step + 52 else if (step > 25) step - 52 else step)
            storedQp = qpY
        }

        /** A macroblock as the difference to the frame before. Returns false if there is none worth storing. */
        private fun deltaBlock(column: Int, row: Int, skipped: Int): Boolean {
            val at = row * 16 * width + column * 16
            var pattern = 0
            for (b in 0 until 16) {
                val x = BLOCK_X[b] * 4
                val v = BLOCK_Y[b] * 4
                var sum = 0
                for (i in 0 until 4) {
                    val from = (v + i) * width + column * 16 + x
                    val to = at + (v + i) * width + x
                    for (j in 0 until 4) {
                        val d = y[from + j] - (lumaPlane[to + j].toInt() and 255)
                        block[i * 4 + j] = d
                        sum += if (d < 0) -d else d
                    }
                }
                val worth = sum >= least
                if (worth) forward(block)
                if (worth && quantize(block, qpY, 0, levels, b * 16)) pattern = pattern or (1 shl (b shr 2)) else levels.fill(0, b * 16, b * 16 + 16)
            }
            val chroma = chroma(column, row, null)
            pattern = pattern or (chroma shl 4)
            if (pattern == 0) {
                val x = column * 4
                aboveY.fill(0, x, x + 4); leftY.fill(0)
                for (p in 0..1) { aboveC[p].fill(0, column * 2, column * 2 + 2); leftC[p].fill(0) }
                return false
            }
            out.ue(skipped)
            out.ue(0)                       // one vector for the whole block,
            out.bits(3, 2)                  // which is zero
            out.ue(INTER_PATTERN[pattern])
            writeQp()
            for (b in 0 until 16) {
                val coded = pattern shr (b shr 2) and 1 != 0
                val total = if (coded) lumaBlock(column, row, b, 0) else 0
                aboveY[column * 4 + BLOCK_X[b]] = total
                leftY[BLOCK_Y[b]] = total
                if (total > 0) {
                    dequantize(levels, b * 16, block, qpY)
                    add(block, lumaPlane, at + BLOCK_Y[b] * 4 * width + BLOCK_X[b] * 4, width)
                }
            }
            writeChroma(column, row, chroma)
            return true
        }

        /** A macroblock on its own. [flat] is for one of a single color between other frames' differences. */
        private fun keyBlock(column: Int, row: Int, flat: Boolean = false) {
            val at = row * 16 * width + column * 16
            val mode = predictLuma(column, row, flat)
            for (b in 0 until 16) {
                val x = BLOCK_X[b] * 4
                val v = BLOCK_Y[b] * 4
                for (i in 0 until 4) for (j in 0 until 4) {
                    block[i * 4 + j] = y[(v + i) * width + column * 16 + x + j] - prediction[(v + i) * 16 + x + j]
                }
                forward(block)
                hadamard[BLOCK_Y[b] * 4 + BLOCK_X[b]] = block[0]
                block.copyInto(coefficients, b * 16)
            }
            var pattern = 0
            for (b in 0 until 16) {
                coefficients.copyInto(block, 0, b * 16, b * 16 + 16)
                if (quantize(block, qpY, 1, levels, b * 16)) pattern = 15
            }
            hadamard4(hadamard)
            for (i in 0 until 16) dcY[i] = quantizeDc(hadamard[ZIGZAG[i]] shr 1, qpY)

            val modeC = predictChroma(column, row, flat)
            val chroma = chroma(column, row, predictionC)
            out.ue((if (flat) 6 else 1) + mode + 4 * chroma + (if (pattern != 0) 12 else 0))
            out.ue(modeC)
            writeQp()
            dcY.copyInto(scan)
            residual(16, context(column, row, 0))
            for (b in 0 until 16) {
                val total = if (pattern != 0) lumaBlock(column, row, b, 1) else 0
                aboveY[column * 4 + BLOCK_X[b]] = total
                leftY[BLOCK_Y[b]] = total
            }
            writeChroma(column, row, chroma)

            for (i in 0 until 16) hadamard[ZIGZAG[i]] = dcY[i]
            hadamard4(hadamard)
            val scale = 16 * SCALE[qpY % 6 * 3]
            val shift = qpY / 6
            for (i in 0 until 16) for (j in 0 until 16) {
                lumaPlane[at + i * width + j] = prediction[i * 16 + j].toByte()
            }
            for (b in 0 until 16) {
                dequantize(levels, b * 16, block, qpY)
                val dc = hadamard[BLOCK_Y[b] * 4 + BLOCK_X[b]] * scale
                block[0] = if (shift >= 6) dc shl (shift - 6) else (dc + (1 shl (5 - shift))) shr (6 - shift)
                add(block, lumaPlane, at + BLOCK_Y[b] * 4 * width + BLOCK_X[b] * 4, width)
            }
        }

        /**
         * Transforms and quantizes both chroma planes, against [from] or else the frame before.
         * Returns what has to be stored: 0 nothing, 1 only the averages, 2 everything.
         */
        private fun chroma(column: Int, row: Int, from: Array<IntArray>?): Int {
            val half = width / 2
            val at = row * 8 * half + column * 8
            var result = 0
            for (p in 0..1) {
                val source = c[p]
                val plane = chromaPlanes[p]
                for (b in 0 until 4) {
                    val x = (b and 1) * 4
                    val v = (b shr 1) * 4
                    for (i in 0 until 4) for (j in 0 until 4) {
                        val before = if (from != null) from[p][(v + i) * 8 + x + j] else plane[at + (v + i) * half + x + j].toInt() and 255
                        block[i * 4 + j] = source[(v + i) * half + column * 8 + x + j] - before
                    }
                    forward(block)
                    hadamard[b] = block[0]
                    if (quantize(block, qpC, 1, levelsC, (p * 4 + b) * 16)) result = 2
                }
                hadamard2(hadamard)
                for (b in 0 until 4) {
                    dcC[p * 4 + b] = quantizeDc(hadamard[b], qpC)
                    if (dcC[p * 4 + b] != 0 && result == 0) result = 1
                }
            }
            return result
        }

        /** Stores the chroma levels, and brings the picture up to date with them. */
        private fun writeChroma(column: Int, row: Int, pattern: Int) {
            val half = width / 2
            val at = row * 8 * half + column * 8
            if (pattern > 0) for (p in 0..1) {
                for (b in 0 until 4) scan[b] = dcC[p * 4 + b]
                residual(4, -1)
            }
            for (p in 0..1) for (b in 0 until 4) {
                val x = b and 1
                val v = b shr 1
                var total = 0
                if (pattern == 2) {
                    val o = (p * 4 + b) * 16
                    for (i in 1 until 16) scan[i - 1] = levelsC[o + i]
                    total = residual(15, neighbours(leftC[p][v], x > 0 || column > 0, aboveC[p][column * 2 + x], v > 0 || row > first))
                }
                aboveC[p][column * 2 + x] = total
                leftC[p][v] = total
            }
            if (predicted) for (p in 0..1) for (i in 0 until 8) for (j in 0 until 8) {
                chromaPlanes[p][at + i * half + j] = predictionC[p][i * 8 + j].toByte()
            }
            predicted = false
            if (pattern == 0) return
            for (p in 0..1) {
                for (b in 0 until 4) hadamard[b] = dcC[p * 4 + b]
                hadamard2(hadamard)
                for (b in 0 until 4) {
                    if (pattern == 2) dequantize(levelsC, (p * 4 + b) * 16, block, qpC) else block.fill(0)
                    block[0] = hadamard[b] * 16 * SCALE[qpC % 6 * 3] shl (qpC / 6) shr 5
                    add(block, chromaPlanes[p], at + (b shr 1) * 4 * half + (b and 1) * 4, half)
                }
            }
        }

        private fun lumaBlock(column: Int, row: Int, b: Int, skip: Int): Int {
            for (i in skip until 16) scan[i - skip] = levels[b * 16 + i]
            return residual(16 - skip, context(column, row, b))
        }

        private fun context(column: Int, row: Int, b: Int): Int {
            val x = BLOCK_X[b]
            val v = BLOCK_Y[b]
            return neighbours(leftY[v], x > 0 || column > 0, aboveY[column * 4 + x], v > 0 || row > first)
        }

        private fun neighbours(left: Int, hasLeft: Boolean, above: Int, hasAbove: Boolean) =
            if (hasLeft && hasAbove) (left + above + 1) shr 1 else if (hasLeft) left else if (hasAbove) above else 0

        // ---- Prediction inside key frames ----

        private var predicted = false

        /** Fills [prediction] with the best of the four ways and returns its number. */
        private fun predictLuma(column: Int, row: Int, flat: Boolean): Int {
            val at = row * 16 * width + column * 16
            val hasTop = row > first
            val hasLeft = column > 0
            if (hasTop) for (i in 0 until 16) edgeTop[i + 1] = lumaPlane[at - width + i].toInt() and 255
            if (hasLeft) for (i in 0 until 16) edgeLeft[i + 1] = lumaPlane[at + i * width - 1].toInt() and 255
            if (hasTop && hasLeft) { edgeTop[0] = lumaPlane[at - width - 1].toInt() and 255; edgeLeft[0] = edgeTop[0] }
            var best = Int.MAX_VALUE
            var chosen = 2
            for (mode in 0..3) {
                if (mode == 0 && !hasTop || mode == 1 && !hasLeft || mode == 3 && !(hasTop && hasLeft) || flat && mode != 2) continue
                when (mode) {
                    0 -> for (i in 0 until 256) candidate[i] = edgeTop[(i and 15) + 1]
                    1 -> for (i in 0 until 256) candidate[i] = edgeLeft[(i shr 4) + 1]
                    2 -> {
                        var sum = 0
                        for (i in 1..16) { if (hasTop) sum += edgeTop[i]; if (hasLeft) sum += edgeLeft[i] }
                        candidate.fill(if (hasTop && hasLeft) (sum + 16) shr 5 else if (hasTop || hasLeft) (sum + 8) shr 4 else 128)
                    }
                    else -> plane(edgeTop, edgeLeft, 16, 5, candidate)
                }
                var cost = 0
                for (i in 0 until 256) {
                    val d = y[(i shr 4) * width + column * 16 + (i and 15)] - candidate[i]
                    cost += if (d < 0) -d else d
                }
                if (cost < best) { best = cost; chosen = mode; candidate.copyInto(prediction) }
            }
            return chosen
        }

        private fun predictChroma(column: Int, row: Int, flat: Boolean): Int {
            val half = width / 2
            val at = row * 8 * half + column * 8
            val hasTop = row > first
            val hasLeft = column > 0
            var best = Int.MAX_VALUE
            var chosen = 0
            for (mode in 0..3) {
                if (mode == 2 && !hasTop || mode == 1 && !hasLeft || mode == 3 && !(hasTop && hasLeft) || flat && mode != 0) continue
                var cost = 0
                for (p in 0..1) {
                    val plane = chromaPlanes[p]
                    val target = candidateC[p]
                    if (hasTop) for (i in 0 until 8) edgeTop[i + 1] = plane[at - half + i].toInt() and 255
                    if (hasLeft) for (i in 0 until 8) edgeLeft[i + 1] = plane[at + i * half - 1].toInt() and 255
                    if (hasTop && hasLeft) { edgeTop[0] = plane[at - half - 1].toInt() and 255; edgeLeft[0] = edgeTop[0] }
                    when (mode) {
                        0 -> for (b in 0 until 4) {
                            val x = b and 1
                            val v = b shr 1
                            var top = 0
                            var left = 0
                            for (i in 1..4) { top += edgeTop[x * 4 + i]; left += edgeLeft[v * 4 + i] }
                            val useTop = hasTop && (x == v || x == 1 || !hasLeft)
                            val useLeft = hasLeft && (x == v || v == 1 || !hasTop)
                            val value = if (useTop && useLeft) (top + left + 4) shr 3 else if (useTop) (top + 2) shr 2 else if (useLeft) (left + 2) shr 2 else 128
                            for (i in 0 until 4) for (j in 0 until 4) target[(v * 4 + i) * 8 + x * 4 + j] = value
                        }
                        1 -> for (i in 0 until 64) target[i] = edgeLeft[(i shr 3) + 1]
                        2 -> for (i in 0 until 64) target[i] = edgeTop[(i and 7) + 1]
                        else -> plane(edgeTop, edgeLeft, 8, 34, target)
                    }
                    for (i in 0 until 64) {
                        val d = c[p][(i shr 3) * half + column * 8 + (i and 7)] - target[i]
                        cost += if (d < 0) -d else d
                    }
                }
                if (cost < best) { best = cost; chosen = mode; for (p in 0..1) candidateC[p].copyInto(predictionC[p]) }
            }
            predicted = true
            return chosen
        }

        /** A flat, tilted surface through the edges: just right for soft gradients. */
        private fun plane(top: IntArray, left: IntArray, size: Int, factor: Int, target: IntArray) {
            val middle = size / 2
            var h = 0
            var v = 0
            for (i in 1..middle) {
                h += i * (top[middle + i] - top[middle - i])
                v += i * (left[middle + i] - left[middle - i])
            }
            val b = (factor * h + 32) shr 6
            val c = (factor * v + 32) shr 6
            val a = 16 * (left[size] + top[size]) + 16 - (middle - 1) * (b + c)
            for (i in 0 until size) for (j in 0 until size) target[i * size + j] = clip((a + b * j + c * i) shr 5)
        }

        // ---- Transform ----

        private fun forward(d: IntArray) {
            for (i in 0 until 4) {
                val o = i * 4
                val s03 = d[o] + d[o + 3]; val d03 = d[o] - d[o + 3]
                val s12 = d[o + 1] + d[o + 2]; val d12 = d[o + 1] - d[o + 2]
                d[o] = s03 + s12; d[o + 1] = 2 * d03 + d12; d[o + 2] = s03 - s12; d[o + 3] = d03 - 2 * d12
            }
            for (i in 0 until 4) {
                val s03 = d[i] + d[i + 12]; val d03 = d[i] - d[i + 12]
                val s12 = d[i + 4] + d[i + 8]; val d12 = d[i + 4] - d[i + 8]
                d[i] = s03 + s12; d[i + 4] = 2 * d03 + d12; d[i + 8] = s03 - s12; d[i + 12] = d03 - 2 * d12
            }
        }

        /** Undoes [forward] exactly as every decoder does, and adds the result to the picture. */
        private fun add(d: IntArray, plane: ByteArray, at: Int, stride: Int) {
            for (i in 0 until 4) {
                val o = i * 4
                val a = d[o] + d[o + 2]; val b = d[o] - d[o + 2]
                val e = (d[o + 1] shr 1) - d[o + 3]; val f = d[o + 1] + (d[o + 3] shr 1)
                d[o] = a + f; d[o + 1] = b + e; d[o + 2] = b - e; d[o + 3] = a - f
            }
            for (i in 0 until 4) {
                val a = d[i] + d[i + 8]; val b = d[i] - d[i + 8]
                val e = (d[i + 4] shr 1) - d[i + 12]; val f = d[i + 4] + (d[i + 12] shr 1)
                val o = at + i
                plane[o] = clip((plane[o].toInt() and 255) + ((a + f + 32) shr 6)).toByte()
                plane[o + stride] = clip((plane[o + stride].toInt() and 255) + ((b + e + 32) shr 6)).toByte()
                plane[o + 2 * stride] = clip((plane[o + 2 * stride].toInt() and 255) + ((b - e + 32) shr 6)).toByte()
                plane[o + 3 * stride] = clip((plane[o + 3 * stride].toInt() and 255) + ((a - f + 32) shr 6)).toByte()
            }
        }

        private fun hadamard4(d: IntArray) {
            for (pass in 0..1) {
                val step = if (pass == 0) 1 else 4
                val next = if (pass == 0) 4 else 1
                for (i in 0 until 4) {
                    val o = i * next
                    val a = d[o] + d[o + step]; val b = d[o] - d[o + step]
                    val e = d[o + 2 * step] + d[o + 3 * step]; val f = d[o + 2 * step] - d[o + 3 * step]
                    d[o] = a + e; d[o + step] = a - e; d[o + 2 * step] = b - f; d[o + 3 * step] = b + f
                }
            }
        }

        private fun hadamard2(d: IntArray) {
            val a = d[0] + d[1]; val b = d[0] - d[1]; val e = d[2] + d[3]; val f = d[2] - d[3]
            d[0] = a + e; d[1] = b + f; d[2] = a - e; d[3] = b - f
        }

        /** Writes the levels from [skip] on in zigzag order; returns whether any is not zero. */
        private fun quantize(d: IntArray, qp: Int, skip: Int, target: IntArray, at: Int): Boolean {
            val shift = 15 + qp / 6
            val round = rounding shl (shift - 6)
            val row = qp % 6 * 3
            var any = 0
            target[at] = 0
            for (i in skip until 16) {
                val position = ZIGZAG[i]
                val value = d[position]
                val factor = FACTOR[row + KIND[position]]
                val level = if (value >= 0) minOf((value * factor + round) shr shift, MAX_LEVEL) else -minOf((-value * factor + round) shr shift, MAX_LEVEL)
                target[at + i] = level
                any = any or level
            }
            return any != 0
        }

        private fun quantizeDc(value: Int, qp: Int): Int {
            val shift = 16 + qp / 6
            val round = rounding shl (shift - 6)
            val factor = FACTOR[qp % 6 * 3]
            return if (value >= 0) minOf((value * factor + round) shr shift, MAX_LEVEL) else -minOf((-value * factor + round) shr shift, MAX_LEVEL)
        }

        private fun dequantize(from: IntArray, at: Int, d: IntArray, qp: Int) {
            val shift = qp / 6
            val row = qp % 6 * 3
            for (i in 0 until 16) {
                val position = ZIGZAG[i]
                d[position] = from[at + i] * SCALE[row + KIND[position]] shl shift
            }
        }

        // ---- Entropy coding (CAVLC) ----

        private val nonZero = IntArray(16)
        private val runs = IntArray(16)

        /** Writes the first [size] levels of [scan]. [context] is -1 for the chroma averages. Returns how many are not zero. */
        private fun residual(size: Int, context: Int): Int {
            var total = 0
            var run = 0
            var zeros = 0
            for (i in 0 until size) {
                if (scan[i] == 0) run++ else {
                    nonZero[total] = scan[i]; runs[total] = run
                    zeros += run; run = 0; total++
                }
            }
            var ones = 0
            while (ones < 3 && ones < total) {
                val level = nonZero[total - 1 - ones]
                if (level != 1 && level != -1) break
                ones++
            }
            val token = total * 4 + ones
            when {
                context < 0 -> out.bits(CHROMA_TOKEN_BITS[token], CHROMA_TOKEN_LENGTH[token])
                context >= 8 -> out.bits(if (total == 0) 3 else (total - 1) * 4 + ones, 6)
                else -> {
                    val table = if (context < 2) 0 else if (context < 4) 1 else 2
                    out.bits(TOKEN_BITS[table][token], TOKEN_LENGTH[table][token])
                }
            }
            if (total == 0) return 0
            for (i in 1..ones) out.bits(if (nonZero[total - i] < 0) 1 else 0, 1)
            var suffix = if (total > 10 && ones < 3) 1 else 0
            for (i in ones until total) {
                val level = nonZero[total - 1 - i]
                val size1 = if (level < 0) -level else level
                var code = if (level > 0) 2 * level - 2 else -2 * level - 1
                if (i == ones && ones < 3) code -= 2
                if (suffix == 0 && code < 14) out.bits(1, code + 1)
                else if (suffix == 0 && code < 30) { out.bits(1, 15); out.bits(code - 14, 4) }
                else if (suffix == 0) { out.bits(1, 16); out.bits(code - 30, 12) }
                else if (code < 15 shl suffix) { out.bits(1, (code shr suffix) + 1); out.bits(code and ((1 shl suffix) - 1), suffix) }
                else { out.bits(1, 16); out.bits(code - (15 shl suffix), 12) }
                if (suffix == 0) suffix = 1
                if (size1 > 3 shl (suffix - 1) && suffix < 6) suffix++
            }
            if (total < size) {
                if (size == 4) out.bits(CHROMA_ZEROS_BITS[total - 1][zeros], CHROMA_ZEROS_LENGTH[total - 1][zeros])
                else out.bits(ZEROS_BITS[total - 1][zeros], ZEROS_LENGTH[total - 1][zeros])
            }
            var left = zeros
            for (i in total - 1 downTo 1) {
                if (left == 0) break
                val table = minOf(left, 7) - 1
                out.bits(RUN_BITS[table][runs[i]], RUN_LENGTH[table][runs[i]])
                left -= runs[i]
            }
            return total
        }
    }

    internal class BitWriter {
        private var data = ByteArray(64 * 1024)
        private var size = 0
        private var pending = 0L
        private var count = 0

        fun clear() { size = 0; pending = 0; count = 0 }

        fun bits(value: Int, length: Int) {
            pending = (pending shl length) or value.toLong()
            count += length
            while (count >= 8) {
                if (size == data.size) data = data.copyOf(size * 2)
                count -= 8
                data[size++] = (pending shr count).toByte()
            }
        }

        fun ue(value: Int) {
            val length = 32 - Integer.numberOfLeadingZeros(value + 1)
            bits(0, length - 1)
            bits(value + 1, length)
        }

        fun se(value: Int) = ue(if (value > 0) 2 * value - 1 else -2 * value)

        fun end() { bits(1, 1); if (count > 0) bits(0, 8 - count) }

        /** The finished unit after [prefix] bytes for its length, with nothing in it that looks like a start code. */
        fun nal(prefix: Int): ByteArray {
            var extra = 0
            var zeros = 0
            for (i in 0 until size) {
                val b = data[i].toInt()
                if (zeros >= 2 && b in 0..3) { extra++; zeros = 0 }
                zeros = if (b == 0) zeros + 1 else 0
            }
            val result = ByteArray(prefix + size + extra)
            for (i in 0 until prefix) result[i] = (size + extra shr (8 * (prefix - 1 - i))).toByte()
            var o = prefix
            zeros = 0
            for (i in 0 until size) {
                val b = data[i].toInt()
                if (zeros >= 2 && b in 0..3) { result[o++] = 3; zeros = 0 }
                result[o++] = b.toByte()
                zeros = if (b == 0) zeros + 1 else 0
            }
            return result
        }
    }

    private companion object {
        const val MAX_LEVEL = 2000
        const val FLAT_QP = 10      // fine enough to be exact, and even white next to black stays within MAX_LEVEL

        fun clip(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

        val BLOCK_X = intArrayOf(0, 1, 0, 1, 2, 3, 2, 3, 0, 1, 0, 1, 2, 3, 2, 3)
        val BLOCK_Y = intArrayOf(0, 0, 1, 1, 0, 0, 1, 1, 2, 2, 3, 3, 2, 2, 3, 3)
        val ZIGZAG = intArrayOf(0, 1, 4, 8, 5, 2, 3, 6, 9, 12, 13, 10, 7, 11, 14, 15)

        /** Which column of the two tables below is for which position. */
        val KIND = intArrayOf(0, 2, 0, 2, 2, 1, 2, 1, 0, 2, 0, 2, 2, 1, 2, 1)
        val FACTOR = intArrayOf(
            13107, 5243, 8066, 11916, 4660, 7490, 10082, 4194, 6554, 9362, 3647, 5825, 8192, 3355, 5243, 7282, 2893, 4559
        )
        val SCALE = intArrayOf(10, 16, 13, 11, 18, 14, 13, 20, 16, 14, 23, 18, 16, 25, 20, 18, 29, 23)
        val CHROMA_QP = intArrayOf(29, 30, 31, 32, 32, 33, 34, 34, 35, 35, 36, 36, 37, 37, 37, 38, 38, 38, 39, 39, 39, 39)

        /** From the blocks that have something in them to the number that stands for it. */
        val INTER_PATTERN = IntArray(48).also {
            intArrayOf(
                0, 16, 1, 2, 4, 8, 32, 3, 5, 10, 12, 15, 47, 7, 11, 13, 14, 6, 9, 31, 35, 37, 42, 44,
                33, 34, 36, 40, 39, 43, 45, 46, 17, 18, 20, 24, 19, 21, 26, 28, 23, 27, 29, 30, 22, 25, 38, 41
            ).forEachIndexed { code, pattern -> it[pattern] = code }
        }

        // The code tables of the standard, section 9.2. Index: number of levels * 4 + trailing ones.
        val TOKEN_LENGTH = arrayOf(
            intArrayOf(
                1, 0, 0, 0, 6, 2, 0, 0, 8, 6, 3, 0, 9, 8, 7, 5, 10, 9, 8, 6, 11, 10, 9, 7, 13, 11, 10, 8, 13, 13, 11, 9, 13, 13, 13, 10,
                14, 14, 13, 11, 14, 14, 14, 13, 15, 15, 14, 14, 15, 15, 15, 14, 16, 15, 15, 15, 16, 16, 16, 15, 16, 16, 16, 16, 16, 16, 16, 16
            ),
            intArrayOf(
                2, 0, 0, 0, 6, 2, 0, 0, 6, 5, 3, 0, 7, 6, 6, 4, 8, 6, 6, 4, 8, 7, 7, 5, 9, 8, 8, 6, 11, 9, 9, 6, 11, 11, 11, 7,
                12, 11, 11, 9, 12, 12, 12, 11, 12, 12, 12, 11, 13, 13, 13, 12, 13, 13, 13, 13, 13, 14, 13, 13, 14, 14, 14, 13, 14, 14, 14, 14
            ),
            intArrayOf(
                4, 0, 0, 0, 6, 4, 0, 0, 6, 5, 4, 0, 6, 5, 5, 4, 7, 5, 5, 4, 7, 5, 5, 4, 7, 6, 6, 4, 7, 6, 6, 4, 8, 7, 7, 5,
                8, 8, 7, 6, 9, 8, 8, 7, 9, 9, 8, 8, 9, 9, 9, 8, 10, 9, 9, 9, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10
            )
        )
        val TOKEN_BITS = arrayOf(
            intArrayOf(
                1, 0, 0, 0, 5, 1, 0, 0, 7, 4, 1, 0, 7, 6, 5, 3, 7, 6, 5, 3, 7, 6, 5, 4, 15, 6, 5, 4, 11, 14, 5, 4, 8, 10, 13, 4,
                15, 14, 9, 4, 11, 10, 13, 12, 15, 14, 9, 12, 11, 10, 13, 8, 15, 1, 9, 12, 11, 14, 13, 8, 7, 10, 9, 12, 4, 6, 5, 8
            ),
            intArrayOf(
                3, 0, 0, 0, 11, 2, 0, 0, 7, 7, 3, 0, 7, 10, 9, 5, 7, 6, 5, 4, 4, 6, 5, 6, 7, 6, 5, 8, 15, 6, 5, 4, 11, 14, 13, 4,
                15, 10, 9, 4, 11, 14, 13, 12, 8, 10, 9, 8, 15, 14, 13, 12, 11, 10, 9, 12, 7, 11, 6, 8, 9, 8, 10, 1, 7, 6, 5, 4
            ),
            intArrayOf(
                15, 0, 0, 0, 15, 14, 0, 0, 11, 15, 13, 0, 8, 12, 14, 12, 15, 10, 11, 11, 11, 8, 9, 10, 9, 14, 13, 9, 8, 10, 9, 8, 15, 14, 13, 13,
                11, 14, 10, 12, 15, 10, 13, 12, 11, 14, 9, 12, 8, 10, 13, 8, 13, 7, 9, 12, 9, 12, 11, 10, 5, 8, 7, 6, 1, 4, 3, 2
            )
        )
        val CHROMA_TOKEN_LENGTH = intArrayOf(2, 0, 0, 0, 6, 1, 0, 0, 6, 6, 3, 0, 6, 7, 7, 6, 6, 8, 8, 7)
        val CHROMA_TOKEN_BITS = intArrayOf(1, 0, 0, 0, 7, 1, 0, 0, 4, 6, 1, 0, 3, 3, 2, 5, 2, 3, 2, 0)

        val ZEROS_LENGTH = arrayOf(
            intArrayOf(1, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 9), intArrayOf(3, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 6, 6, 6, 6),
            intArrayOf(4, 3, 3, 3, 4, 4, 3, 3, 4, 5, 5, 6, 5, 6), intArrayOf(5, 3, 4, 4, 3, 3, 3, 4, 3, 4, 5, 5, 5),
            intArrayOf(4, 4, 4, 3, 3, 3, 3, 3, 4, 5, 4, 5), intArrayOf(6, 5, 3, 3, 3, 3, 3, 3, 4, 3, 6),
            intArrayOf(6, 5, 3, 3, 3, 2, 3, 4, 3, 6), intArrayOf(6, 4, 5, 3, 2, 2, 3, 3, 6), intArrayOf(6, 6, 4, 2, 2, 3, 2, 5),
            intArrayOf(5, 5, 3, 2, 2, 2, 4), intArrayOf(4, 4, 3, 3, 1, 3), intArrayOf(4, 4, 2, 1, 3), intArrayOf(3, 3, 1, 2),
            intArrayOf(2, 2, 1), intArrayOf(1, 1)
        )
        val ZEROS_BITS = arrayOf(
            intArrayOf(1, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 1), intArrayOf(7, 6, 5, 4, 3, 5, 4, 3, 2, 3, 2, 3, 2, 1, 0),
            intArrayOf(5, 7, 6, 5, 4, 3, 4, 3, 2, 3, 2, 1, 1, 0), intArrayOf(3, 7, 5, 4, 6, 5, 4, 3, 3, 2, 2, 1, 0),
            intArrayOf(5, 4, 3, 7, 6, 5, 4, 3, 2, 1, 1, 0), intArrayOf(1, 1, 7, 6, 5, 4, 3, 2, 1, 1, 0),
            intArrayOf(1, 1, 5, 4, 3, 3, 2, 1, 1, 0), intArrayOf(1, 1, 1, 3, 3, 2, 2, 1, 0), intArrayOf(1, 0, 1, 3, 2, 1, 1, 1),
            intArrayOf(1, 0, 1, 3, 2, 1, 1), intArrayOf(0, 1, 1, 2, 1, 3), intArrayOf(0, 1, 1, 1, 1), intArrayOf(0, 1, 1, 1),
            intArrayOf(0, 1, 1), intArrayOf(0, 1)
        )
        val CHROMA_ZEROS_LENGTH = arrayOf(intArrayOf(1, 2, 3, 3), intArrayOf(1, 2, 2), intArrayOf(1, 1))
        val CHROMA_ZEROS_BITS = arrayOf(intArrayOf(1, 1, 1, 0), intArrayOf(1, 1, 0), intArrayOf(1, 0))
        val RUN_LENGTH = arrayOf(
            intArrayOf(1, 1), intArrayOf(1, 2, 2), intArrayOf(2, 2, 2, 2), intArrayOf(2, 2, 2, 3, 3), intArrayOf(2, 2, 3, 3, 3, 3),
            intArrayOf(2, 3, 3, 3, 3, 3, 3), intArrayOf(3, 3, 3, 3, 3, 3, 3, 4, 5, 6, 7, 8, 9, 10, 11)
        )
        val RUN_BITS = arrayOf(
            intArrayOf(1, 0), intArrayOf(1, 1, 0), intArrayOf(3, 2, 1, 0), intArrayOf(3, 2, 1, 1, 0), intArrayOf(3, 2, 3, 2, 1, 0),
            intArrayOf(3, 0, 1, 3, 2, 5, 4), intArrayOf(7, 6, 5, 4, 3, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1)
        )
    }
}
