package com.farankhan.toofan

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class ToofanOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class OrbState { OFF, STANDBY, LISTENING, THINKING, SPEAKING }

    private data class Spark(
        var angle: Float,
        var radiusFactor: Float,
        var speed: Float,
        var size: Float,
        var tilt: Float,
        var phase: Float
    )

    private var state: OrbState = OrbState.OFF
    private var animTime = 0f
    private var lastFrameNs = 0L
    private var windowVisible = true

    private val sparks = List(110) {
        Spark(
            angle = Random.nextFloat() * (2f * PI.toFloat()),
            radiusFactor = 0.42f + Random.nextFloat() * 0.72f,
            speed = (0.35f + Random.nextFloat() * 0.95f) * if (Random.nextBoolean()) 1f else -1f,
            size = 1.6f + Random.nextFloat() * 3.0f,
            tilt = 0.35f + Random.nextFloat() * 0.65f,
            phase = Random.nextFloat() * (2f * PI.toFloat())
        )
    }

    private val bgPaint = Paint().apply { color = Color.BLACK }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.argb(75, 255, 183, 3)
    }

    fun setOrbState(newState: OrbState) {
        if (state != newState) {
            state = newState
            invalidate()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = (visibility == VISIBLE)
        if (windowVisible) {
            lastFrameNs = System.nanoTime()
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0.016f else ((now - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
        lastFrameNs = now

        val speedMult = when (state) {
            OrbState.OFF -> 0.25f
            OrbState.STANDBY -> 0.7f
            OrbState.LISTENING -> 1.45f
            OrbState.THINKING -> 2.3f
            OrbState.SPEAKING -> 1.85f
        }
        animTime += dt * speedMult

        val cx = w / 2f
        val cy = h * 0.44f
        val baseR = min(w, h) * 0.23f

        val pulse = when (state) {
            OrbState.OFF -> 0.94f + 0.03f * sin(animTime * 1.4f)
            OrbState.STANDBY -> 0.98f + 0.04f * sin(animTime * 2.0f)
            OrbState.LISTENING -> 1.03f + 0.07f * sin(animTime * 4.5f)
            OrbState.THINKING -> 1.00f + 0.05f * sin(animTime * 6.5f)
            OrbState.SPEAKING -> 1.06f + 0.11f * sin(animTime * 8.0f) * cos(animTime * 3.1f)
        }
        val r = baseR * pulse

        // 1. Outer Solar Halo
        val haloAlpha = if (state == OrbState.OFF) 85 else 165
        glowPaint.shader = RadialGradient(
            cx, cy, r * 2.15f,
            intArrayOf(
                Color.argb(haloAlpha, 255, 165, 0),
                Color.argb(haloAlpha / 3, 234, 88, 12),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 2.15f, glowPaint)

        // 2. Subtle HUD Outer Calibration Ring
        val hudR = baseR * 1.52f
        for (i in 0 until 36) {
            val deg = i * 10f + animTime * 8f
            val rad = Math.toRadians(deg.toDouble())
            val inner = if (i % 3 == 0) hudR - 14f else hudR - 7f
            canvas.drawLine(
                cx + (cos(rad) * inner).toFloat(),
                cy + (sin(rad) * inner).toFloat(),
                cx + (cos(rad) * hudR).toFloat(),
                cy + (sin(rad) * hudR).toFloat(),
                tickPaint
            )
        }

        // 3. Three 3D-Tilted Orbital Rings (JARVIS Core)
        drawTiltedRing(canvas, cx, cy, r * 1.28f, animTime * 48f, 0.42f, 4.5f, Color.argb(210, 255, 183, 3))
        drawTiltedRing(canvas, cx, cy, r * 1.12f, -animTime * 64f + 55f, 0.52f, 3.5f, Color.argb(190, 251, 133, 0))
        drawTiltedRing(canvas, cx, cy, r * 0.96f, animTime * 82f + 120f, 0.36f, 2.8f, Color.argb(220, 255, 224, 130))

        // 4. Swirling Golden Sparks
        val sparkBrightness = if (state == OrbState.OFF) 110 else 235
        for (s in sparks) {
            val a = s.angle + animTime * s.speed
            val orbitR = r * s.radiusFactor
            val px = cx + cos(a) * orbitR
            val py = cy + sin(a) * orbitR * s.tilt
            val alpha = ((0.45f + 0.55f * sin(a + s.phase)) * sparkBrightness).toInt().coerceIn(30, 255)
            sparkPaint.color = if (s.size > 3.2f) {
                Color.argb(alpha, 255, 240, 180)
            } else {
                Color.argb(alpha, 255, 155, 20)
            }
            canvas.drawCircle(px, py, s.size, sparkPaint)
        }

        // 5. Inner Glowing Plasma Core
        corePaint.shader = RadialGradient(
            cx, cy, r * 0.72f,
            intArrayOf(
                Color.argb(255, 255, 250, 225),
                Color.argb(245, 255, 190, 40),
                Color.argb(200, 234, 88, 12),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.35f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 0.72f, corePaint)

        // Animate smoothly ONLY while visible on screen (0% battery drain when minimized!)
        if (windowVisible && isAttachedToWindow) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawTiltedRing(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        rotationDeg: Float,
        tiltY: Float,
        strokeW: Float,
        color: Int
    ) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotationDeg)
        canvas.scale(1f, tiltY)
        ringPaint.strokeWidth = strokeW
        ringPaint.color = color
        canvas.drawCircle(0f, 0f, radius, ringPaint)
        canvas.restore()
    }
}