package com.example.chessreviewer

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class Templates(val tpl: Array<FloatArray>, val lumThreshold: Float, val occThreshold: Float) {
    fun serialize(): String =
        "$lumThreshold,$occThreshold\n" + tpl.joinToString("\n") { t -> t.joinToString(",") }

    companion object {
        fun parse(s: String): Templates? {
            return try {
                val lines = s.split("\n")
                if (lines.size != 7) return null
                val head = lines[0].split(",")
                if (head.size != 2) return null
                val t = Array(6) { i -> lines[i + 1].split(",").map { it.toFloat() }.toFloatArray() }
                if (t.any { it.size != Vision.G * Vision.G }) null
                else Templates(t, head[0].toFloat(), head[1].toFloat())
            } catch (e: Exception) {
                null
            }
        }
    }
}

class LearnResult(val templates: Templates?, val whiteBottom: Boolean, val error: String?)

/**
 * Turns a screenshot of the board into a position.
 *
 * A highlight (the red check square, a last-move mark, a selection glow) is treated as part of
 * the square's background: the reader fits a smooth surface to the square, so the highlight is
 * absorbed into that surface and a piece is whatever does not follow it. A king in check is
 * therefore read like any other king, and an empty highlighted square stays empty.
 *
 * Each square is then read the old way: find pixels that differ from the square's own fitted
 * background, fill holes to get the piece silhouette, and compare it with templates learned
 * from the starting position.
 */
object Vision {
    const val N = 40          // pixels per square after downscaling
    const val B = N * 8       // board size after downscaling
    const val G = N / 2       // feature grid per square
    private const val DIFF = 60

    // a silhouette filling more than this much of the square was sealed by a border highlight
    private const val SEALED = 0.60f
    // how close to the square's edge a thin highlight border can sit
    private const val RING_BAND = 8
    private const val BAND_R2 = 196          // 14 px from the square's centre: outside is background

    /** why the last readPosition() returned null (shown to the user) */
    var lastProblem: String = ""


    /** score = how "piece-like" the square is (higher = more likely a piece is on it) */
    class Sq(val score: Float, val feat: FloatArray, val lum: Float)

    /** Box-average a square s x s board down to B x B. */
    fun downscale(src: IntArray, s: Int): IntArray {
        val out = IntArray(B * B)
        for (y in 0 until B) {
            val y0 = y * s / B
            val y1 = maxOf(y0 + 1, (y + 1) * s / B)
            for (x in 0 until B) {
                val x0 = x * s / B
                val x1 = maxOf(x0 + 1, (x + 1) * s / B)
                var r = 0; var g = 0; var b = 0; var n = 0
                for (yy in y0 until y1) {
                    val row = yy * s
                    for (xx in x0 until x1) {
                        val p = src[row + xx]
                        r += (p shr 16) and 255
                        g += (p shr 8) and 255
                        b += p and 255
                        n++
                    }
                }
                out[y * B + x] = ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        return out
    }

    // -------------------------------------------------------------------- colour model

    /** Median colour of the ring around the square's centre, where a piece does not reach. */
    private fun bandColor(px: IntArray, ox: Int, oy: Int): Int {
        val cap = 512
        val rs = IntArray(cap)
        val gs = IntArray(cap)
        val bs = IntArray(cap)
        var n = 0
        for (y in 0 until N step 2) {
            for (x in 0 until N step 2) {
                val dx = x - 20
                val dy = y - 20
                if (dx * dx + dy * dy < BAND_R2) continue
                if (n >= cap) break
                val p = px[(oy + y) * B + ox + x]
                rs[n] = (p shr 16) and 255
                gs[n] = (p shr 8) and 255
                bs[n] = p and 255
                n++
            }
            if (n >= cap) break
        }
        if (n == 0) return 0
        Arrays.sort(rs, 0, n)
        Arrays.sort(gs, 0, n)
        Arrays.sort(bs, 0, n)
        return (rs[n / 2] shl 16) or (gs[n / 2] shl 8) or bs[n / 2]
    }

    /**
     * The two normal square colours of the board (index 0 and 1 = the two parities), as
     * [r,g,b] per parity. Each is the median over the 32 squares of that parity, so the few
     * squares with a highlight on them do not move it.
     */
    fun parityColors(px: IntArray): IntArray {
        val channels = Array(2) { IntArray(96) }
        val counts = IntArray(2)
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val p = bandColor(px, c * N, r * N)
                val par = (r + c) and 1
                val k = counts[par] * 3
                channels[par][k] = (p shr 16) and 255
                channels[par][k + 1] = (p shr 8) and 255
                channels[par][k + 2] = p and 255
                counts[par]++
            }
        }
        val out = IntArray(6)
        for (par in 0 until 2) {
            val n = counts[par]
            if (n == 0) continue
            for (ch in 0 until 3) {
                val vals = IntArray(n) { channels[par][it * 3 + ch] }
                Arrays.sort(vals)
                out[par * 3 + ch] = vals[n / 2]
            }
        }
        return out
    }

    /** model colour of channel [ch] at pixel (x,y): a plane, the simplest smooth background. */
    private fun model(coef: FloatArray, ch: Int, x: Int, y: Int): Float {
        val nx = (x - 20) / 20f
        val ny = (y - 20) / 20f
        return coef[ch * 3] + coef[ch * 3 + 1] * nx + coef[ch * 3 + 2] * ny
    }

    /** Solve a 3x3 system; returns false when the design is degenerate. */
    private fun solve3(m: Array<DoubleArray>, rhs: DoubleArray, out: DoubleArray): Boolean {
        val a = Array(3) { doubleArrayOf(m[it][0], m[it][1], m[it][2], rhs[it]) }
        for (col in 0 until 3) {
            var pivot = col
            for (i in col + 1 until 3) {
                if (abs(a[i][col]) > abs(a[pivot][col])) pivot = i
            }
            if (abs(a[pivot][col]) < 1e-9) return false
            val t = a[col]; a[col] = a[pivot]; a[pivot] = t
            val inv = 1.0 / a[col][col]
            for (j in col until 4) a[col][j] *= inv
            for (i in 0 until 3) {
                if (i == col) continue
                val f = a[i][col]
                if (abs(f) < 1e-12) continue
                for (j in col until 4) a[i][j] -= f * a[col][j]
            }
        }
        for (i in 0 until 3) out[i] = a[i][3]
        return true
    }

    /**
     * Fit a plane to the square's background. A tint or a lighting gradient is planar and stays
     * in the model; the piece is rejected by a few rounds of robust reweighting.
     */
    private fun fitSurface(px: IntArray, ox: Int, oy: Int, weights: FloatArray, coef: FloatArray): Boolean {
        val s = Array(3) { DoubleArray(3) }
        val rr = DoubleArray(3)
        val rg = DoubleArray(3)
        val rb = DoubleArray(3)
        val f = DoubleArray(3)
        for (y in 0 until N) {
            for (x in 0 until N) {
                val w = weights[y * N + x].toDouble()
                if (w <= 0.0) continue
                f[0] = 1.0
                f[1] = (x - 20) / 20.0
                f[2] = (y - 20) / 20.0
                val p = px[(oy + y) * B + ox + x]
                val pr = ((p shr 16) and 255).toDouble()
                val pg = ((p shr 8) and 255).toDouble()
                val pb = (p and 255).toDouble()
                for (j in 0 until 3) {
                    val wf = w * f[j]
                    for (k in 0 until 3) s[j][k] += wf * f[k]
                    rr[j] += wf * pr
                    rg[j] += wf * pg
                    rb[j] += wf * pb
                }
            }
        }
        val c = DoubleArray(3)
        if (!solve3(s, rr, c)) return false
        coef[0] = c[0].toFloat(); coef[1] = c[1].toFloat(); coef[2] = c[2].toFloat()
        if (!solve3(s, rg, c)) return false
        coef[3] = c[0].toFloat(); coef[4] = c[1].toFloat(); coef[5] = c[2].toFloat()
        if (!solve3(s, rb, c)) return false
        coef[6] = c[0].toFloat(); coef[7] = c[1].toFloat(); coef[8] = c[2].toFloat()
        return true
    }

    // -------------------------------------------------------------------- one square

    /**
     * [ref] is [parityColors] of the frame.
     *
     * A highlight (the red check square, a last-move mark, a selection glow) belongs to the
     * square's background: the fitted surface follows it, so a piece is whatever does not
     * follow the surface. Reading the residual instead of guessing the highlight's colour and
     * opacity keeps a king standing on a red square readable, and keeps an empty highlighted
     * square empty.
     */
    fun analyzeSquare(px: IntArray, row: Int, col: Int, ref: IntArray): Sq {
        val ox = col * N
        val oy = row * N
        val par = (row + col) and 1
        val e0 = ref[par * 3].toFloat()
        val e1 = ref[par * 3 + 1].toFloat()
        val e2 = ref[par * 3 + 2].toFloat()

        // 1. smooth background model of the square. The first fit leans on the square's outer
        // area; a few rounds of robust reweighting then reject the piece. A tint or a glow is
        // smooth, so it stays in the model.
        val weights = FloatArray(N * N) { i ->
            val dx = (i % N) - 20
            val dy = (i / N) - 20
            if (dx * dx + dy * dy < 144) 0f else 1f
        }
        val coef = FloatArray(9)
        val res = FloatArray(N * N)
        if (!fitSurface(px, ox, oy, weights, coef)) {
            for (i in 0 until N * N) res[i] = 0f
        }
        for (pass in 0 until 3) {
            fillResidual(px, ox, oy, coef, res)
            val sample = FloatArray(400)
            var sn = 0
            var i = 0
            while (i < N * N && sn < sample.size) {
                sample[sn++] = res[i]
                i += 4
            }
            if (sn == 0) break
            Arrays.sort(sample, 0, sn)
            // the 40th percentile: below it is plain background, above it is the piece
            val scale = max(4f, 2.0f * sample[(sn * 2) / 5])
            for (j in 0 until N * N) {
                val v = res[j] / scale
                weights[j] = 1f / (1f + v * v * v * v)
            }
            if (!fitSurface(px, ox, oy, weights, coef)) break
        }
        fillResidual(px, ox, oy, coef, res)

        // 2. piece mask: pixels that do not follow the square's own smooth background.
        // A highlight blends a colour over both the background and the piece, which shrinks
        // the piece's contrast by the same factor. When the fitted background has moved away
        // from the square's normal colour, use a lower threshold so a white piece on a tinted
        // light square is still found.
        val bgShift = abs(coef[0] - e0) + abs(coef[3] - e1) + abs(coef[6] - e2)
        val thr = if (bgShift >= 25f) DIFF * 0.5f else DIFF.toFloat()
        val mask = BooleanArray(N * N)
        var energy = 0
        for (y in 0 until N) {
            for (x in 0 until N) {
                val i = y * N + x
                mask[i] = res[i] > thr
                if (x in 10 until 30 && y in 10 until 30) energy += minOf(res[i].toInt(), 200)
            }
        }
        var sil = silhouette(mask)
        var total = 0
        for (v in sil) if (v) total++

        // A thin border highlight can close a ring around the square and make the whole square
        // look like one big piece. When that happens, erase edge pixels that are not part of a
        // solid 5x5 blob and fill again.
        if (total > (SEALED * N * N).toInt()) {
            val clean = mask.copyOf()
            for (y in 0 until N) {
                for (x in 0 until N) {
                    if (minOf(x, y, N - 1 - x, N - 1 - y) > RING_BAND) continue
                    var solid = true
                    loop@ for (dy in -2..2) {
                        for (dx in -2..2) {
                            val xx = x + dx
                            val yy = y + dy
                            if (xx < 0 || yy < 0 || xx >= N || yy >= N || !mask[yy * N + xx]) {
                                solid = false
                                break@loop
                            }
                        }
                    }
                    if (!solid) clean[y * N + x] = false
                }
            }
            sil = silhouette(clean)
            total = 0
            for (v in sil) if (v) total++
        }

        val score = total + energy / 20f

        val feat = FloatArray(G * G)
        for (gy in 0 until G) for (gx in 0 until G) {
            var c = 0
            for (dy in 0..1) for (dx in 0..1) if (sil[(gy * 2 + dy) * N + gx * 2 + dx]) c++
            feat[gy * G + gx] = c / 4f
        }

        // 3. how the piece stands out from its square, in luminance. A tint blends the same
        // colour over background and piece, so this difference keeps its sign however strong
        // the highlight is: a white piece stays brighter than its square and a black piece
        // stays darker.
        var contrast = 0f
        var ln = 0
        for (y in 10 until 30) for (x in 10 until 30) {
            if (sil[y * N + x]) {
                val p = px[(oy + y) * B + ox + x]
                val pl = 0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) +
                    0.114f * (p and 255)
                val bl = 0.299f * model(coef, 0, x, y) + 0.587f * model(coef, 1, x, y) +
                    0.114f * model(coef, 2, x, y)
                contrast += pl - bl
                ln++
            }
        }
        val lum = if (ln > 0) contrast / ln else 0f
        return Sq(score, feat, lum)
    }

    /** colour distance of every pixel from the fitted background surface */
    private fun fillResidual(px: IntArray, ox: Int, oy: Int, coef: FloatArray, res: FloatArray) {
        for (y in 0 until N) {
            for (x in 0 until N) {
                val p = px[(oy + y) * B + ox + x]
                res[y * N + x] = abs(((p shr 16) and 255) - model(coef, 0, x, y)) +
                    abs(((p shr 8) and 255) - model(coef, 1, x, y)) +
                    abs((p and 255) - model(coef, 2, x, y))
            }
        }
    }

    /** mask pixels plus everything they enclose (holes), reached from the square's border. */
    private fun silhouette(mask: BooleanArray): BooleanArray {
        val reached = BooleanArray(N * N)
        val queue = IntArray(N * N)
        var head = 0
        var tail = 0
        fun push(i: Int) {
            if (!mask[i] && !reached[i]) {
                reached[i] = true
                queue[tail] = i
                tail++
            }
        }
        for (i in 0 until N) {
            push(i); push((N - 1) * N + i); push(i * N); push(i * N + N - 1)
        }
        while (head < tail) {
            val i = queue[head]; head++
            val y = i / N
            val x = i % N
            if (y > 0) push(i - N)
            if (y < N - 1) push(i + N)
            if (x > 0) push(i - 1)
            if (x < N - 1) push(i + 1)
        }
        return BooleanArray(N * N) { mask[it] || !reached[it] }
    }

    // -------------------------------------------------------------------- whole board

    /** Learn piece shapes from a screenshot of the starting position. */
    fun learn(px: IntArray): LearnResult {
        val ref = parityColors(px)
        val sq = Array(64) { analyzeSquare(px, it / 8, it % 8, ref) }

        // we know exactly 32 squares hold pieces: take the 32 most piece-like squares and compare with the start layout
        val order = (0 until 64).sortedByDescending { sq[it].score }
        val top = order.take(32).toSet()
        val missing = ArrayList<Int>()
        val extra = ArrayList<Int>()
        for (i in 0 until 64) {
            val r = i / 8
            val expected = r <= 1 || r >= 6
            val seen = i in top
            if (expected && !seen) missing.add(i)
            if (!expected && seen) extra.add(i)
        }
        // a couple of odd squares are tolerated (e.g. one highlighted or selected piece)
        if (missing.size + extra.size > 2) {
            fun lbl(list: List<Int>): String =
                list.take(6).joinToString(", ") { "col ${it % 8 + 1}/row ${it / 8 + 1}" }
            var msg = "Start position not recognised."
            if (missing.isNotEmpty()) msg += " Can't see a piece at: " + lbl(missing) + "."
            if (extra.isNotEmpty()) msg += " Saw something on an empty square at: " + lbl(extra) + "."
            msg += " (Counted from the board's top-left corner.) Make sure the board is in its starting position (no piece selected or highlighted) and no arrows, hints or pop-ups cover it."
            return LearnResult(null, true, msg)
        }

        // squares we trust as real pieces of the start layout
        val use = BooleanArray(64)
        for (i in 0 until 64) {
            val r = i / 8
            use[i] = (r <= 1 || r >= 6) && (i in top)
        }

        var minGood = Float.MAX_VALUE
        var maxEmpty = 0f
        for (i in 0 until 64) {
            val r = i / 8
            val expected = r <= 1 || r >= 6
            if (use[i]) minGood = minOf(minGood, sq[i].score)
            else if (!expected && i !in top) maxEmpty = maxOf(maxEmpty, sq[i].score)
        }
        val occ = if (minGood > maxEmpty) (minGood + maxEmpty) / 2f else minGood * 0.85f

        fun avg(rows: IntRange): Float {
            var s = 0f
            var n = 0
            for (r in rows) for (c in 0 until 8) {
                if (use[r * 8 + c]) { s += sq[r * 8 + c].lum; n++ }
            }
            return if (n > 0) s / n else 0f
        }
        val bottomLum = avg(6..7)
        val topLum = avg(0..1)
        val whiteBottom = bottomLum > topLum
        val whiteLum = if (whiteBottom) bottomLum else topLum
        val blackLum = if (whiteBottom) topLum else bottomLum
        if (whiteLum - blackLum < 30f) {
            return LearnResult(null, true, "Can't tell the white pieces from the black ones (colours too similar). Try a different piece set or board theme.")
        }

        val backW = if (whiteBottom) "RNBQKBNR" else "RNBKQBNR"
        val backB = if (whiteBottom) "rnbqkbnr" else "rnbkqbnr"

        val sum = Array(6) { FloatArray(G * G) }
        val cnt = IntArray(6)
        for (i in 0 until 64) {
            val r = i / 8
            val c = i % 8
            if (r in 2..5) continue
            if (!use[i]) continue
            val ch: Char =
                if (r == 0) (if (whiteBottom) backB[c] else backW[c])
                else if (r == 1) (if (whiteBottom) 'p' else 'P')
                else if (r == 6) (if (whiteBottom) 'P' else 'p')
                else (if (whiteBottom) backW[c] else backB[c])
            val t = "pnbrqk".indexOf(ch.lowercaseChar())
            val f = sq[i].feat
            for (j in f.indices) sum[t][j] += f[j]
            cnt[t]++
        }
        for (t in 0 until 6) if (cnt[t] == 0) {
            return LearnResult(null, true, "Couldn't learn every piece type. Reset the board to the start position and try again.")
        }
        val tpl = Array(6) { t -> FloatArray(G * G) { j -> sum[t][j] / cnt[t] } }
        // the contrast is signed: brighter than the square is white, darker is black. Sit the
        // threshold a little below zero (the learned halfway point, kept close to zero) so a
        // strong highlight, which only shrinks the contrast, cannot flip a piece's colour.
        val lumThreshold = ((whiteLum + blackLum) / 2f).coerceIn(-10f, 0f)
        return LearnResult(Templates(tpl, lumThreshold, occ), whiteBottom, null)
    }

    private fun classify(s: Sq, t: Templates): Char {
        var best = 0
        var bd = Float.MAX_VALUE
        for (i in 0 until 6) {
            val tp = t.tpl[i]
            var d = 0f
            for (j in tp.indices) {
                val e = s.feat[j] - tp[j]
                d += e * e
            }
            if (d < bd) { bd = d; best = i }
        }
        val ch = "pnbrqk"[best]
        return if (s.lum > t.lumThreshold) ch.uppercaseChar() else ch
    }

    /**
     * If one king is missing and its square still holds something, put it back where the last
     * good position had it. A king that has really moved leaves its old square empty, so this
     * never moves a king back after a legal king move.
     */
    private fun repairKings(pos: CharArray, previous: CharArray?): Boolean {
        if (previous == null) return false
        var wk = 0
        var bk = 0
        for (ch in pos) {
            if (ch == 'K') wk++
            if (ch == 'k') bk++
        }
        if (wk == 1 && bk == 1) return false
        var diff = 0
        for (i in 0 until 64) if (pos[i] != previous[i]) diff++
        if (diff > 8) return false
        val needWhite = wk == 0 && bk >= 1
        val needBlack = bk == 0 && wk >= 1
        if (!needWhite && !needBlack) return false
        val king = if (needWhite) 'K' else 'k'
        var target = -1
        for (i in 0 until 64) if (previous[i] == king) { target = i; break }
        if (target < 0 || pos[target] == king || pos[target] == '.') return false
        pos[target] = king
        return true
    }

    /** Reads the whole board. Returns null if the result isn't a sane chess position. */
    fun readPosition(
        px: IntArray,
        t: Templates,
        whiteAtBottom: Boolean,
        previous: CharArray? = null
    ): CharArray? {
        val ref = parityColors(px)
        val pos = CharArray(64) { '.' }
        for (r in 0 until 8) for (c in 0 until 8) {
            val s = analyzeSquare(px, r, c, ref)
            if (s.score < t.occThreshold) continue
            val file = if (whiteAtBottom) c else 7 - c
            val rank = if (whiteAtBottom) 7 - r else r
            pos[rank * 8 + file] = classify(s, t)
        }
        // a highlight that is too strong to undo can still hide a king. While a check is on
        // screen the king has not moved, so if its square is occupied but read as something
        // else, put it back from the last good position.
        repairKings(pos, previous)
        var wk = 0
        var bk = 0
        var n = 0
        for (ch in pos) {
            if (ch == 'K') wk++
            if (ch == 'k') bk++
            if (ch != '.') n++
        }
        if (wk != 1 || bk != 1) {
            lastProblem = "I see $n pieces, $wk white king(s), $bk black king(s)"
            return null
        }
        for (f in 0..7) {
            if (pos[f] == 'P' || pos[f] == 'p' || pos[56 + f] == 'P' || pos[56 + f] == 'p') {
                lastProblem = "a pawn looks like it is on the first or last rank"
                return null
            }
        }
        lastProblem = ""
        return pos
    }
}
