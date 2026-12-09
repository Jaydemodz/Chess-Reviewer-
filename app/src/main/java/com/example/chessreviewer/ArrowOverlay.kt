package com.example.chessreviewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * The best move, drawn on top of the game board: a thick green arrow from the piece to its
 * destination square and a ring on the square it lands on. "Knight g1 -> f3" is hard to
 * picture; the arrow is not.
 *
 * The view lives in its own see-through window (FLAG_NOT_TOUCHABLE), so the game underneath
 * still gets every tap. Screen capture photographs overlays too, so the capture loop fades
 * this window out for one frame before every screenshot; otherwise the arrow would be read
 * as extra chess pieces.
 */
class ArrowOverlay(context: Context) : View(context) {
    private var fromSq = -1
    private var toSq = -1
    private var whiteBottom = true

    private val green = 0xFF2ED573.toInt()
    private val haloColor = 0x70000000

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x402ED573
        style = Paint.Style.FILL
    }
    private val haloStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = haloColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val shaft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = green
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val haloFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = haloColor
        style = Paint.Style.FILL
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = green
        style = Paint.Style.FILL
    }

    init {
        setWillNotDraw(false)
    }

    fun hasMove(): Boolean = fromSq in 0..63 && toSq in 0..63 && fromSq != toSq

    fun setMove(from: Int, to: Int, whiteAtBottom: Boolean) {
        fromSq = from
        toSq = to
        whiteBottom = whiteAtBottom
        invalidate()
    }

    fun setOrientation(whiteAtBottom: Boolean) {
        if (whiteBottom == whiteAtBottom) return
        whiteBottom = whiteAtBottom
        invalidate()
    }

    fun clear() {
        if (fromSq == -1 && toSq == -1) return
        fromSq = -1
        toSq = -1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!hasMove()) return
        val side = min(width, height).toFloat()
        if (side <= 0f) return
        val cell = side / 8f

        val sx = centerX(fromSq, cell)
        val sy = centerY(fromSq, cell)
        val tx = centerX(toSq, cell)
        val ty = centerY(toSq, cell)

        val dx = tx - sx
        val dy = ty - sy
        val dist = hypot(dx, dy)
        if (dist < cell * 0.5f) return
        val ux = dx / dist
        val uy = dy / dist

        // stop short of both piece centres so the arrow does not hide the piece it is about
        val startX = sx + ux * cell * 0.22f
        val startY = sy + uy * cell * 0.22f
        val tipX = tx - ux * cell * 0.20f
        val tipY = ty - uy * cell * 0.20f
        val headLen = cell * 0.40f
        val headHalf = cell * 0.25f
        val baseX = tipX - ux * headLen
        val baseY = tipY - uy * headLen

        canvas.drawCircle(tx, ty, cell * 0.43f, ring)

        val width = cell * 0.18f
        haloStroke.strokeWidth = width * 1.5f
        shaft.strokeWidth = width
        canvas.drawLine(startX, startY, baseX, baseY, haloStroke)
        canvas.drawLine(startX, startY, baseX, baseY, shaft)

        val outer = Path()
        outer.moveTo(tipX + ux * headLen * 0.12f, tipY + uy * headLen * 0.12f)
        outer.lineTo(baseX - uy * headHalf * 1.16f, baseY + ux * headHalf * 1.16f)
        outer.lineTo(baseX + uy * headHalf * 1.16f, baseY - ux * headHalf * 1.16f)
        outer.close()
        canvas.drawPath(outer, haloFill)

        val inner = Path()
        inner.moveTo(tipX, tipY)
        inner.lineTo(baseX - uy * headHalf * 0.82f, baseY + ux * headHalf * 0.82f)
        inner.lineTo(baseX + uy * headHalf * 0.82f, baseY - ux * headHalf * 0.82f)
        inner.close()
        canvas.drawPath(inner, fill)
    }

    /** file = square % 8, rank = square / 8; the board can be shown with either colour at the bottom */
    private fun centerX(sq: Int, cell: Float): Float {
        val file = sq % 8
        val col = if (whiteBottom) file else 7 - file
        return (col + 0.5f) * cell
    }

    private fun centerY(sq: Int, cell: Float): Float {
        val rank = sq / 8
        val row = if (whiteBottom) 7 - rank else rank
        return (row + 0.5f) * cell
    }
}
