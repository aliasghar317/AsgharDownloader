package com.asghar.downloader.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * Download progress line that uses the same colours and the same animation style as the
 * "ASGHAR DOWNLOADER" title (sky-blue -> violet -> pink flowing gradient, soft pink glow and a
 * fast white/yellow light streak).
 *
 * The fill follows the real progress smoothly: the shown value glides toward the latest real value
 * every frame (time based), never jumps and never moves backwards while downloading.
 */
class AnimatedProgressBar @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private var displayed = 0f          // value currently drawn (0..100)
    private var target = 0f             // latest real value (0..100)
    private var indeterminate = false
    private var lastFrameNs = 0L

    private var phaseSlow = 0f          // flowing gradient (3 s loop, same as the title)
    private var phaseFast = 0f          // light streak (1.2 s loop, same as the title)
    private var boltAlpha = 0f
    private var animator: ValueAnimator? = null
    private var animatedOn = true       // false = static drawing (paused / failed / finished rows)

    private val skyBlue = 0xFF38BDF8.toInt()
    private val violet = 0xFF6D28D9.toInt()
    private val pink = 0xFFEC4899.toInt()
    private val yellow = 0xFFFACC15.toInt()

    init {
        isFocusable = false
        bgPaint.color = 0xFF2A2A33.toInt()
    }

    /** [value] 0..100. Values only move forward unless [allowBackward] is true (e.g. a new download). */
    fun setProgress(value: Int, animate: Boolean = true) = setProgress(value.toFloat(), animate)

    fun setProgress(value: Float, animate: Boolean = true, allowBackward: Boolean = false) {
        val next = value.coerceIn(0f, 100f)
        target = if (allowBackward || next >= target || !animate) next else target
        indeterminate = false
        if (!animate) {
            displayed = target
            invalidate()
        }
        ensureRunning()
    }

    /** Shows a moving light segment while the download is still starting (no bytes yet). */
    fun setIndeterminate(on: Boolean) {
        if (indeterminate == on) return
        indeterminate = on
        if (on) { target = 0f; displayed = 0f }
        ensureRunning()
        invalidate()
    }

    /** Starts/stops the flowing animation. Only downloading rows need it; others are drawn still. */
    fun setAnimated(on: Boolean) {
        animatedOn = on
        if (on) ensureRunning() else { animator?.cancel(); animator = null; invalidate() }
    }

    /** Forget the previous download's value (the list reuses row views for different downloads). */
    fun reset() {
        target = 0f; displayed = 0f; indeterminate = false
        invalidate()
    }

    private fun ensureRunning() {
        if (!animatedOn || animator?.isRunning == true || !isAttachedToWindow) return
        lastFrameNs = 0L
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = System.nanoTime()
                val dt = if (lastFrameNs == 0L) 16f else ((now - lastFrameNs) / 1_000_000f).coerceIn(1f, 100f)
                lastFrameNs = now
                phaseSlow = it.animatedValue as Float
                phaseFast = (phaseFast + dt / 1200f) % 1f
                val v = (phaseFast + 0f)
                boltAlpha = if (v < 0.15f) v / 0.15f else if (v < 0.35f) 1f else 1f - ((v - 0.35f) / 0.65f)
                // Time-based glide toward the real value: smooth, no jumping.
                val gap = target - displayed
                if (kotlin.math.abs(gap) < 0.05f) displayed = target
                else displayed += gap * (1f - Math.exp((-dt / 320f).toDouble()).toFloat())
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureRunning()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = h / 2f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, bgPaint)

        // Filled area: real progress, or a travelling segment while starting.
        val left: Float
        val right: Float
        if (indeterminate) {
            val segment = w * 0.30f
            val pos = phaseSlow * (w + segment) - segment
            left = pos.coerceAtLeast(0f)
            right = (pos + segment).coerceAtMost(w)
            if (right <= left) return
        } else {
            if (displayed <= 0.05f) return
            left = 0f
            right = (w * displayed / 100f).coerceAtLeast(h)   // never thinner than a dot
        }
        val fillWidth = right - left
        rect.set(left, 0f, right, h)

        // Flowing sky-blue / violet / pink gradient (same colours as the title).
        val gw = fillWidth.coerceAtLeast(1f) * 0.9f + 1f
        val off = phaseSlow * (fillWidth + gw) - gw
        fillPaint.shader = LinearGradient(
            left + off, 0f, left + off + gw, 0f,
            intArrayOf(skyBlue, violet, pink, violet, skyBlue),
            floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f),
            Shader.TileMode.MIRROR
        )
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        fillPaint.shader = null

        // Soft pink glow that pulses like the title's glow.
        glowPaint.color = pink
        glowPaint.alpha = (70f * (0.4f + 0.6f * kotlin.math.abs(kotlin.math.sin(phaseSlow * 6.28f)))).toInt()
        canvas.drawRoundRect(rect, radius, radius, glowPaint)

        // Fast white/yellow light streak.
        val sw = fillWidth * 0.4f + 1f
        val so = phaseFast * (fillWidth + sw) - sw
        boltPaint.shader = LinearGradient(
            left + so, 0f, left + so + sw, 0f,
            intArrayOf(Color.TRANSPARENT, yellow, Color.WHITE, yellow, Color.TRANSPARENT),
            floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        boltPaint.alpha = (200f * boltAlpha).toInt()
        canvas.save()
        canvas.clipRect(rect)
        canvas.drawRoundRect(rect, radius, radius, boltPaint)
        canvas.restore()
        boltPaint.shader = null
    }
}
