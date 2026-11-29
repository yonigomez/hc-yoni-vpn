package com.hcyoni.vpn.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.hcyoni.vpn.model.PanelTheme
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.sin
import kotlin.random.Random

class CyberBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Particle(
        var x: Float,
        var y: Float,
        var radius: Float,
        var speedY: Float,
        var driftX: Float,
        var alpha: Int,
        var phase: Float,
        var useSecondaryColor: Boolean
    )

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.2f }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val particles = ArrayList<Particle>(70)
    private val loaderExecutor = Executors.newSingleThreadExecutor()

    private var colorStart = Color.parseColor("#050811")
    private var colorEnd = Color.parseColor("#0D1833")
    private var colorPrimary = Color.parseColor("#00F0FF")
    private var colorSecondary = Color.parseColor("#00FFA3")
    private var effectMode = "grid"
    private var currentImageUrl = ""
    private var remoteBitmap: Bitmap? = null
    private var animTick = 0f
    private var animating = true

    init {
        initParticles()
    }

    fun applyTheme(theme: PanelTheme) {
        colorStart = safeColor(theme.bgStart, Color.parseColor("#050811"))
        colorEnd = safeColor(theme.bgEnd, Color.parseColor("#0D1833"))
        colorPrimary = safeColor(theme.accentPrimary, Color.parseColor("#00F0FF"))
        colorSecondary = safeColor(theme.accentSecondary, Color.parseColor("#00FFA3"))
        effectMode = theme.effect.lowercase()

        rebuildShaders(width, height)

        val imgUrl = theme.backgroundImageUrl.trim()
        if (imgUrl != currentImageUrl) {
            currentImageUrl = imgUrl
            remoteBitmap = null
            if (imgUrl.startsWith("http")) {
                loadRemoteImage(imgUrl)
            }
        }
        invalidate()
    }

    fun setAnimationRunning(running: Boolean) {
        animating = running
        if (running) postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShaders(w, h)
        if (w > 0 && h > 0) {
            particles.forEach { p ->
                p.x = Random.nextFloat() * w
                p.y = Random.nextFloat() * h
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val bmp = remoteBitmap
        if (bmp != null && !bmp.isRecycled) {
            val scale = maxOf(w / bmp.width, h / bmp.height)
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            val left = (w - dw) / 2f
            val top = (h - dh) / 2f
            canvas.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), bitmapPaint)
            overlayPaint.color = Color.argb(150, 5, 8, 17)
            canvas.drawRect(0f, 0f, w, h, overlayPaint)
        }

        // Halo cósmico / ambiental
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        when (effectMode) {
            "grid" -> drawCyberGrid(canvas, w, h)
            "stars" -> drawParticles(canvas, w, h, falling = false)
            "snow" -> drawParticles(canvas, w, h, falling = true)
        }

        if (animating && effectMode != "none" && isAttachedToWindow) {
            animTick += 0.03f
            postInvalidateDelayed(33L)
        }
    }

    private fun drawCyberGrid(canvas: Canvas, w: Float, h: Float) {
        val step = 92f
        gridPaint.color = withAlpha(colorPrimary, 26)
        var x = 0f
        while (x < w) {
            canvas.drawLine(x, 0f, x, h, gridPaint)
            x += step
        }
        val offsetY = (animTick * 18f) % step
        var y = offsetY
        while (y < h) {
            canvas.drawLine(0f, y, w, y, gridPaint)
            y += step
        }
    }

    private fun drawParticles(canvas: Canvas, w: Float, h: Float, falling: Boolean) {
        val density = resources.displayMetrics.density
        for (p in particles) {
            if (animating) {
                if (falling) {
                    p.y += p.speedY * density
                    p.x += sin(animTick + p.phase) * p.driftX
                    if (p.y > h + 12f) {
                        p.y = -12f
                        p.x = Random.nextFloat() * w
                    }
                } else {
                    p.y -= p.speedY * 0.25f * density
                    if (p.y < -12f) {
                        p.y = h + 12f
                        p.x = Random.nextFloat() * w
                    }
                }
            }
            val twinkle = if (falling) 1f else (0.55f + 0.45f * sin(animTick * 1.4f + p.phase))
            val baseCol = if (p.useSecondaryColor) colorSecondary else Color.WHITE
            particlePaint.color = withAlpha(baseCol, (p.alpha * twinkle).toInt().coerceIn(25, 255))
            canvas.drawCircle(p.x, p.y, p.radius * density, particlePaint)
        }
    }

    private fun rebuildShaders(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        bgPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            colorStart, colorEnd, Shader.TileMode.CLAMP
        )
        glowPaint.shader = RadialGradient(
            w * 0.78f, h * 0.22f, maxOf(w, h) * 0.68f,
            intArrayOf(withAlpha(colorPrimary, 55), withAlpha(colorSecondary, 18), Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun initParticles() {
        particles.clear()
        repeat(65) {
            particles.add(
                Particle(
                    x = Random.nextFloat() * 1080f,
                    y = Random.nextFloat() * 1920f,
                    radius = 1.0f + Random.nextFloat() * 2.4f,
                    speedY = 0.7f + Random.nextFloat() * 1.6f,
                    driftX = 0.4f + Random.nextFloat() * 0.9f,
                    alpha = 110 + Random.nextInt(140),
                    phase = Random.nextFloat() * 6.28f,
                    useSecondaryColor = Random.nextBoolean()
                )
            )
        }
    }

    private fun loadRemoteImage(url: String) {
        loaderExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 8_000
                }
                if (conn.responseCode in 200..299) {
                    val bytes = conn.inputStream.readBytes()
                    val opts = BitmapFactory.Options().apply { inSampleSize = 1 }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    if (bmp != null && url == currentImageUrl) {
                        post {
                            remoteBitmap = bmp
                            invalidate()
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun safeColor(raw: String, fallback: Int): Int {
        val t = raw.trim()
        if (t.isEmpty()) return fallback
        val hex = if (t.startsWith("#")) t else "#$t"
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            fallback
        }
    }
}
