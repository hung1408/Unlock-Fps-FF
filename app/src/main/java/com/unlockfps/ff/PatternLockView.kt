package com.unlockfps.ff

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * Custom 3x3 swipe pattern view matching Xiaomi / Android lockscreen feel.
 * Maps dots 1..9 (row-major: 1 2 3 / 4 5 6 / 7 8 9).
 */
class PatternLockView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val selected = mutableListOf<Int>()
    private var isDragging = false
    private var fingerX = 0f
    private var fingerY = 0f

    var onPatternChanged: ((String) -> Unit)? = null

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.parseColor("#2E2E3B")
    }

    private val selectedRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = Color.parseColor("#3B82F6")
    }

    private val selectedHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#261D6FE8")
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#71717A")
    }

    private val selectedDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#60A5FA")
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#1D6FE8")
    }

    private val linePath = Path()

    fun setInitialPattern(pattern: String) {
        selected.clear()
        pattern.forEach { ch ->
            val d = ch - '0'
            if (d in 1..9 && d !in selected) selected.add(d)
        }
        invalidate()
    }

    fun clearPattern() {
        selected.clear()
        isDragging = false
        onPatternChanged?.invoke("")
        invalidate()
    }

    fun getPatternString(): String = selected.joinToString("")

    private fun nodeCenter(dot: Int): Pair<Float, Float> {
        val side = min(width, height).toFloat()
        val ox = (width - side) / 2f
        val oy = (height - side) / 2f
        val cell = side / 3f
        val col = (dot - 1) % 3
        val row = (dot - 1) / 3
        return (ox + (col + 0.5f) * cell) to (oy + (row + 0.5f) * cell)
    }

    private fun hitDot(x: Float, y: Float): Int? {
        val side = min(width, height).toFloat()
        val hitRadius = (side / 3f) * 0.36f
        for (dot in 1..9) {
            val (cx, cy) = nodeCenter(dot)
            if (hypot((x - cx).toDouble(), (y - cy).toDouble()) <= hitRadius) {
                return dot
            }
        }
        return null
    }

    private fun addDotWithIntermediate(dot: Int) {
        if (dot in selected) return
        val last = selected.lastOrNull()
        if (last != null) {
            val r1 = (last - 1) / 3
            val c1 = (last - 1) % 3
            val r2 = (dot - 1) / 3
            val c2 = (dot - 1) % 3
            if ((r1 + r2) % 2 == 0 && (c1 + c2) % 2 == 0) {
                val mid = ((r1 + r2) / 2) * 3 + ((c1 + c2) / 2) + 1
                if (mid !in selected) {
                    selected.add(mid)
                }
            }
        }
        selected.add(dot)
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        onPatternChanged?.invoke(getPatternString())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                selected.clear()
                isDragging = true
                fingerX = event.x
                fingerY = event.y
                hitDot(fingerX, fingerY)?.let { addDotWithIntermediate(it) }
                onPatternChanged?.invoke(getPatternString())
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                fingerX = event.x
                fingerY = event.y
                hitDot(fingerX, fingerY)?.let { addDotWithIntermediate(it) }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = min(width, height).toFloat()
        if (side <= 0f) return
        val outerR = (side / 3f) * 0.27f
        val innerR = outerR * 0.34f

        if (selected.isNotEmpty()) {
            linePath.reset()
            val (sx, sy) = nodeCenter(selected.first())
            linePath.moveTo(sx, sy)
            for (i in 1 until selected.size) {
                val (nx, ny) = nodeCenter(selected[i])
                linePath.lineTo(nx, ny)
            }
            if (isDragging) {
                linePath.lineTo(fingerX, fingerY)
            }
            canvas.drawPath(linePath, linePaint)
        }

        for (dot in 1..9) {
            val (cx, cy) = nodeCenter(dot)
            val isSel = dot in selected
            if (isSel) {
                canvas.drawCircle(cx, cy, outerR * 1.15f, selectedHaloPaint)
                canvas.drawCircle(cx, cy, outerR, selectedRingPaint)
                canvas.drawCircle(cx, cy, innerR * 1.2f, selectedDotPaint)
            } else {
                canvas.drawCircle(cx, cy, outerR, ringPaint)
                canvas.drawCircle(cx, cy, innerR, dotPaint)
            }
        }
    }
}
