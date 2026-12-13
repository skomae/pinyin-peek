package com.pinyinpeek.floating

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.SweepGradient
import android.os.SystemClock
import android.view.View
import com.pinyinpeek.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The floating button: Pinyin Peek's own eye, so it is clear whose button it is. A small
 * cross means a tap stops what is going on. While something is being read a comet runs
 * around the eye, leaving sparkles.
 *
 * Everything stays inside the view: live mode ignores exactly that part of the screen, so
 * the animation can never be mistaken for the page changing.
 */
@SuppressLint("ViewConstructor")
class ButtonView(context: Context) : View(context) {

    /** Whether a tap stops something. */
    var stops = false
        set(value) { if (field != value) { field = value; describe(); invalidate() } }

    /** Whether text is being read or translated right now. */
    var working = false
        set(value) {
            if (field == value) return
            field = value
            val now = SystemClock.uptimeMillis()
            if (value) { if (now >= endsAt) startedAt = now; endsAt = Long.MAX_VALUE }
            // Quick reads would only make it blink.
            else endsAt = maxOf(now, startedAt + SHORTEST_MS) + FADE_MS
            describe(); invalidate()
        }

    private var startedAt = 0L
    private var endsAt = 0L

    private val eye = context.getDrawable(R.drawable.ic_launcher_foreground)!!.mutate()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val tail = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val turn = Matrix()
    private val star = Path()
    private var sweep: SweepGradient? = null

    init { describe() }

    private fun describe() {
        contentDescription = when {
            working -> "Pinyin Peek is reading. Tap to stop"
            stops -> "Stop Pinyin Peek"
            else -> "Pinyin Peek: read Chinese on this screen"
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        sweep = SweepGradient(w / 2f, h / 2f, intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, GLOW, Color.WHITE), floatArrayOf(0f, 0.25f, 0.92f, 1f))
        tail.shader = sweep
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val cx = width / 2f; val cy = height / 2f; val unit = min(width, height) / 48f
        val disc = 19f * unit; val ring = 20.5f * unit
        fill.color = DISC; canvas.drawCircle(cx, cy, disc, fill)

        // The eye takes up the middle 64 of the icon's 108.
        val half = (disc * 0.86f * 108 / 64).toInt()
        eye.setBounds(cx.toInt() - half, cy.toInt() - half, cx.toInt() + half, cy.toInt() + half)
        canvas.save(); canvas.clipRect(cx - disc, cy - disc, cx + disc, cy + disc); eye.draw(canvas); canvas.restore()

        // With animations turned off on the phone it simply lights up.
        val moves = ValueAnimator.areAnimatorsEnabled()
        val show = if (now >= endsAt) 0f else if (!moves) 1f else min(1f, min((now - startedAt) / FADE_MS.toFloat(), (endsAt - now) / FADE_MS.toFloat())).coerceAtLeast(0f)
        line.color = GLOW; line.strokeWidth = 1.5f * unit; line.alpha = (255 - 190 * show).toInt()
        canvas.drawCircle(cx, cy, ring, line)

        if (show > 0f) {
            val t = if (moves) now - startedAt else 0L
            val head = t % TURN_MS * 360f / TURN_MS
            turn.setRotate(head, cx, cy); sweep?.setLocalMatrix(turn)
            tail.alpha = (255 * show).toInt(); tail.strokeWidth = 3f * unit
            canvas.drawCircle(cx, cy, ring, tail)
            fill.color = Color.WHITE; fill.alpha = (255 * show).toInt()
            point(head, ring).let { (x, y) -> canvas.drawCircle(cx + x, cy + y, 2.2f * unit, fill) }
            if (moves) for (i in 0 until SPARKS) {
                // Each lights up as the comet passes and burns out behind it.
                val at = i * 360f / SPARKS
                val age = ((head - at + 360f) % 360f) / 360f
                if (age * 360f > head && t < TURN_MS) continue
                val glow = (1f - age * 1.7f).coerceAtLeast(0f) * (0.6f + 0.4f * sin(t / 45f + i * 2))
                if (glow <= 0.02f) continue
                val (x, y) = point(at + age * 25f, (if (i % 2 == 0) 20.6f else 18.4f) * unit)
                fill.color = if (i % 3 == 0) GOLD else Color.WHITE; fill.alpha = (255 * glow * show).toInt().coerceIn(0, 255)
                drawStar(canvas, cx + x, cy + y, (1.4f + 1.9f * glow) * unit)
            }
            if (moves) postInvalidateOnAnimation() else if (!working) postInvalidateDelayed(endsAt - now)
        }

        if (stops) {
            val r = 7f * unit; val bx = width - r - unit; val by = r + unit
            fill.color = DISC; canvas.drawCircle(bx, by, r, fill)
            fill.color = Color.WHITE; canvas.drawCircle(bx, by, r - 1.2f * unit, fill)
            line.color = DISC; line.strokeWidth = 1.8f * unit
            val c = 2.3f * unit
            canvas.drawLine(bx - c, by - c, bx + c, by + c, line); canvas.drawLine(bx - c, by + c, bx + c, by - c, line)
        }
    }

    private fun point(degrees: Float, r: Float): Pair<Float, Float> {
        val a = degrees * PI.toFloat() / 180f
        return cos(a) * r to sin(a) * r
    }

    private fun drawStar(canvas: Canvas, x: Float, y: Float, r: Float) {
        star.rewind(); star.moveTo(x, y - r)
        star.quadTo(x, y, x + r, y); star.quadTo(x, y, x, y + r); star.quadTo(x, y, x - r, y); star.quadTo(x, y, x, y - r)
        canvas.drawPath(star, fill)
    }

    private companion object {
        const val GLOW = 0xFF7EF29A.toInt()
        const val GOLD = 0xFFFFE9A8.toInt()
        const val DISC = 0xFF121B14.toInt()
        const val TURN_MS = 900L
        const val FADE_MS = 160L
        const val SHORTEST_MS = 450L
        const val SPARKS = 9
    }
}
