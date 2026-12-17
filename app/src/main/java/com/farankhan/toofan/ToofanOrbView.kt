package com.farankhan.toofan

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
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
        var phase: Float,
        var bright: Boolean
    )

    private var state: OrbState = OrbState.OFF
    private var animTime = 0f
    private var lastFrameNs = 0L
    private var windowVisible = true

    private val sparks = List(160) {
        Spark(
            angle = Random.nextFloat() * (2f * PI.toFloat()),
            radiusFactor = 0.36f + Random.nextFloat() * 0.92f,
            speed = (0.30f + Random.nextFloat() * 1.10f) * if (Random.nextBoolean()) 1f else -1f,
            size = 1.4f + Random.nextFloat() * 3.4f,
            tilt = 0.32f + Random.nextFloat() * 0.68f,
            phase = Random.nextFloat() * (2f * PI.toFloat()),
            bright = Random.nextFloat() > 0.68f
        )
    }

    private val bgPaint = Paint()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val arcRect = RectF()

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

        val cx = w / 2f
        val cy = h * 0.43f
        val baseR = min(w, h) * 0.24f

        // 0. Deep OLED Black with Subtle Warm Gold Ambient Vignette
        bgPaint.shader = RadialGradient(
            cx, cy, min(w, h) * 0.78f,
            intArrayOf(Color.rgb(22, 13, 4), Color.rgb(6, 4, 2), Color.BLACK),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0.016f else ((now - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
        lastFrameNs = now

        val speedMult = when (state) {
            OrbState.OFF -> 0.28f
            OrbState.STANDBY -> 0.75f
            OrbState.LISTENING -> 1.55f
            OrbState.THINKING -> 2.45f
            OrbState.SPEAKING -> 1.95f
        }
        animTime += dt * speedMult

        val pulse = when (state) {
            OrbState.OFF -> 0.94f + 0.03f * sin(animTime * 1.4f)
            OrbState.STANDBY -> 0.98f + 0.04f * sin(animTime * 2.2f)
            OrbState.LISTENING -> 1.04f + 0.07f * sin(animTime * 4.8f)
            OrbState.THINKING -> 1.01f + 0.06f * sin(animTime * 7.0f)
            OrbState.SPEAKING -> 1.06f + 0.12f * sin(animTime * 8.5f) * cos(animTime * 3.3f)
        }
        val r = baseR * pulse

        // 1. Outer Solar Corona Halo
        val haloAlpha = if (state == OrbState.OFF) 95 else 185
        glowPaint.shader = RadialGradient(
            cx, cy, r * 2.35f,
            intArrayOf(
                Color.argb(haloAlpha, 255, 175, 20),
                Color.argb(haloAlpha / 3, 234, 88, 12),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 2.35f, glowPaint)

        // 2. Outer Faint Radar Ring + Rotating Tech HUD Arcs (Iron Man Style)
        val radarR = baseR * 1.72f
        arcPaint.strokeWidth = 1.6f
        arcPaint.color = Color.argb(55, 255, 183, 3)
        canvas.drawCircle(cx, cy, radarR, arcPaint)

        // Rotating Segmented Arc Brackets
        val bracketR = baseR * 1.54f
        arcRect.set(cx - bracketR, cy - bracketR, cx + bracketR, cy + bracketR)
        arcPaint.strokeWidth = 5f
        arcPaint.color = Color.argb(if (state == OrbState.OFF) 90 else 195, 255, 183, 3)
        val rot1 = (animTime * 28f) % 360f
        for (i in 0 until 4) {
            canvas.drawArc(arcRect, rot1 + i * 90f, 44f, false, arcPaint)
        }

        val bracketR2 = baseR * 1.38f
        arcRect.set(cx - bracketR2, cy - bracketR2, cx + bracketR2, cy + bracketR2)
        arcPaint.strokeWidth = 3f
        arcPaint.color = Color.argb(if (state == OrbState.OFF) 65 else 160, 251, 133, 0)
        val rot2 = (-animTime * 42f) % 360f
        for (i in 0 until 3) {
            canvas.drawArc(arcRect, rot2 + i * 120f, 58f, false, arcPaint)
        }

        // 3. Calibration Tick Ring + Dynamic Voice Equalizer Rays
        val tickR = baseR * 1.62f
        val isActiveWave = (state == OrbState.SPEAKING || state == OrbState.LISTENING)
        tickPaint.color = Color.argb(if (state == OrbState.OFF) 65 else 135, 255, 200, 60)
        for (i in 0 until 48) {
            val deg = i * 7.5f + animTime * 6f
            val rad = Math.toRadians(deg.toDouble())
            val inner = if (i % 4 == 0) tickR - 14f else tickR - 7f
            canvas.drawLine(
                cx + (cos(rad) * inner).toFloat(),
                cy + (sin(rad) * inner).toFloat(),
                cx + (cos(rad) * tickR).toFloat(),
                cy + (sin(rad) * tickR).toFloat(),
                tickPaint
            )

            if (isActiveWave && i % 2 == 0) {
                val waveAmp = if (state == OrbState.SPEAKING) 34f else 18f
                val len = (0.35f + 0.65f * kotlin.math.abs(sin(animTime * 7f + i * 0.65f))) * waveAmp
                rayPaint.strokeWidth = 3.2f
                rayPaint.color = Color.argb(175, 255, 195, 45)
                val startR = r * 0.78f
                val endR = startR + len
                canvas.drawLine(
                    cx + (cos(rad) * startR).toFloat(),
                    cy + (sin(rad) * startR).toFloat(),
                    cx + (cos(rad) * endR).toFloat(),
                    cy + (sin(rad) * endR).toFloat(),
                    rayPaint
                )
            }
        }

        // 4. Four 3D-Tilted Glowing Orbital Plasma Rings
        drawTiltedRing(canvas, cx, cy, r * 1.32f, animTime * 46f, 0.40f, 4.8f, Color.argb(220, 255, 183, 3))
        drawTiltedRing(canvas, cx, cy, r * 1.16f, -animTime * 62f + 50f, 0.50f, 3.8f, Color.argb(200, 251, 133, 0))
        drawTiltedRing(canvas, cx, cy, r * 1.00f, animTime * 80f + 115f, 0.35f, 3.0f, Color.argb(230, 255, 232, 145))
        drawTiltedRing(canvas, cx, cy, r * 0.86f, -animTime * 95f + 170f, 0.60f, 2.2f, Color.argb(185, 255, 140, 0))

        // 5. Swirling Golden & White-Hot Sparks
        val sparkBrightness = if (state == OrbState.OFF) 115 else 245
        for (s in sparks) {
            val a = s.angle + animTime * s.speed
            val orbitR = r * s.radiusFactor
            val px = cx + cos(a) * orbitR
            val py = cy + sin(a) * orbitR * s.tilt
            val alpha = ((0.40f + 0.60f * sin(a + s.phase)) * sparkBrightness).toInt().coerceIn(30, 255)
            sparkPaint.color = if (s.bright) {
                Color.argb(alpha, 255, 245, 200)
            } else {
                Color.argb(alpha, 255, 150, 15)
            }
            canvas.drawCircle(px, py, s.size, sparkPaint)
        }

        // 6. Central White-Gold Solar Reactor Core
        corePaint.shader = RadialGradient(
            cx, cy, r * 0.75f,
            intArrayOf(
                Color.argb(255, 255, 253, 240),
                Color.argb(250, 255, 198, 50),
                Color.argb(210, 234, 88, 12),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.32f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 0.75f, corePaint)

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