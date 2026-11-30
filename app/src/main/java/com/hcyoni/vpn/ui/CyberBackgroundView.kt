package com.hcyoni.vpn.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.hcyoni.vpn.model.PanelTheme
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

class CyberBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private val canvasLayer = Native4kCanvasView(context)
    private var htmlWebView: WebView? = null
    private var currentHtmlKey = ""

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        addView(
            canvasLayer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = true

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    fun applyTheme(theme: PanelTheme) {
        canvasLayer.applyTheme(theme)

        val htmlBody = theme.backgroundHtml.trim()
        val htmlUrl = theme.backgroundHtmlUrl.trim()
        val hasHtml = htmlBody.isNotEmpty() || htmlUrl.startsWith("http", ignoreCase = true)

        if (!hasHtml) {
            currentHtmlKey = ""
            htmlWebView?.let { wv ->
                wv.visibility = View.GONE
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.onPause()
            }
            return
        }

        val nextKey = if (htmlBody.isNotEmpty()) "RAW:${htmlBody.hashCode()}" else "URL:$htmlUrl"
        val wv = ensureHtmlWebView()
        wv.visibility = View.VISIBLE
        wv.onResume()

        if (nextKey != currentHtmlKey) {
            currentHtmlKey = nextKey
            if (htmlBody.isNotEmpty()) {
                val doc = wrapHtmlIfNeeded(htmlBody)
                wv.loadDataWithBaseURL(null, doc, "text/html", "UTF-8", null)
            } else {
                wv.loadUrl(htmlUrl)
            }
        }
    }

    fun setAnimationRunning(running: Boolean) {
        canvasLayer.setAnimationRunning(running)
        htmlWebView?.let { wv ->
            if (running && wv.visibility == View.VISIBLE) {
                wv.onResume()
            } else {
                wv.onPause()
            }
        }
    }

    override fun onDetachedFromWindow() {
        htmlWebView?.let { wv ->
            try {
                wv.stopLoading()
                removeView(wv)
                wv.destroy()
            } catch (_: Exception) {
            }
        }
        htmlWebView = null
        currentHtmlKey = ""
        super.onDetachedFromWindow()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureHtmlWebView(): WebView {
        htmlWebView?.let { return it }
        val wv = WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            isLongClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            webViewClient = WebViewClient()
        }
        addView(wv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        htmlWebView = wv
        return wv
    }

    private fun wrapHtmlIfNeeded(raw: String): String {
        if (raw.contains("<html", ignoreCase = true)) return raw
        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
            <style>
              html, body {
                margin: 0;
                padding: 0;
                width: 100%;
                height: 100%;
                overflow: hidden;
                background: transparent;
              }
            </style>
            </head>
            <body>$raw</body>
            </html>
        """.trimIndent()
    }

    private class Native4kCanvasView(context: Context) : View(context) {

        private data class Particle(
            var x: Float,
            var y: Float,
            var vx: Float,
            var vy: Float,
            var radius: Float,
            var alpha: Int,
            var phase: Float,
            var depth: Float,
            var useSecondary: Boolean
        )

        private data class FestiveDrop(
            var x: Float,
            var y: Float,
            var speedY: Float,
            var swayPhase: Float,
            var size: Float,
            var tiltDeg: Float,
            var isSantaHat: Boolean
        )

        private data class ShootingStar(
            var active: Boolean = false,
            var x: Float = 0f,
            var y: Float = 0f,
            var vx: Float = 0f,
            var vy: Float = 0f,
            var life: Float = 0f,
            var maxLife: Float = 1f
        )

        private data class MatrixStream(
            var x: Float,
            var y: Float,
            var speed: Float,
            var length: Int,
            var charSeed: Int
        )

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowPaint2 = Paint(Paint.ANTI_ALIAS_FLAG)
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.3f }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val matrixPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
        }
        private val workPath = Path()
        private val workRect = RectF()

        private val particles = ArrayList<Particle>(90)
        private val neuralNodes = ArrayList<Particle>(38)
        private val festiveDrops = ArrayList<FestiveDrop>(12)
        private val matrixStreams = ArrayList<MatrixStream>(26)
        private val shootingStar = ShootingStar()
        private val loaderExecutor = Executors.newSingleThreadExecutor()

        private var colorStart = Color.parseColor("#050811")
        private var colorEnd = Color.parseColor("#0D1833")
        private var colorPrimary = Color.parseColor("#00F0FF")
        private var colorSecondary = Color.parseColor("#00FFA3")
        private var effectMode = "grid"
        private var currentImageUrl = ""
        private var remoteBitmap: Bitmap? = null

        private var animTick = 0f
        private var lastFrameNs = 0L
        private var nextShootingStarIn = 1.8f
        private var animating = true

        init {
            initActors(1080f, 1920f)
        }

        fun applyTheme(theme: PanelTheme) {
            colorStart = safeColor(theme.bgStart, Color.parseColor("#050811"))
            colorEnd = safeColor(theme.bgEnd, Color.parseColor("#0D1833"))
            colorPrimary = safeColor(theme.accentPrimary, Color.parseColor("#00F0FF"))
            colorSecondary = safeColor(theme.accentSecondary, Color.parseColor("#00FFA3"))
            effectMode = normalizeEffect(theme.effect)

            rebuildShaders(width, height)

            val imgUrl = theme.backgroundImageUrl.trim()
            if (imgUrl != currentImageUrl) {
                currentImageUrl = imgUrl
                remoteBitmap = null
                if (imgUrl.startsWith("http", ignoreCase = true)) {
                    loadRemoteImage(imgUrl)
                }
            }
            invalidate()
        }

        fun setAnimationRunning(running: Boolean) {
            animating = running
            lastFrameNs = 0L
            if (running) postInvalidateOnAnimation()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            rebuildShaders(w, h)
            if (w > 0 && h > 0) {
                initActors(w.toFloat(), h.toFloat())
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val nowNs = System.nanoTime()
            val dt = if (lastFrameNs == 0L) 0.016f else ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.004f, 0.045f)
            lastFrameNs = nowNs
            if (animating) animTick += dt

            canvas.drawRect(0f, 0f, w, h, bgPaint)

            val bmp = remoteBitmap
            if (bmp != null && !bmp.isRecycled) {
                val scale = maxOf(w / bmp.width, h / bmp.height)
                val dw = bmp.width * scale
                val dh = bmp.height * scale
                val left = (w - dw) / 2f
                val top = (h - dh) / 2f
                workRect.set(left, top, left + dw, top + dh)
                canvas.drawBitmap(bmp, null, workRect, bitmapPaint)
                overlayPaint.color = Color.argb(145, 5, 8, 17)
                canvas.drawRect(0f, 0f, w, h, overlayPaint)
            }

            canvas.drawRect(0f, 0f, w, h, glowPaint)
            canvas.drawRect(0f, 0f, w, h, glowPaint2)

            when (effectMode) {
                "neurons" -> drawNeuralNetwork4k(canvas, w, h, dt)
                "galaxy" -> drawGalaxy4k(canvas, w, h, dt)
                "christmas_santa" -> drawChristmasSanta4k(canvas, w, h, dt)
                "snow" -> drawSnow4k(canvas, w, h, dt, festiveAccents = false)
                "matrix" -> drawMatrix4k(canvas, w, h, dt)
                "fire" -> drawFireEmbers4k(canvas, w, h, dt)
                "grid" -> drawCyberGrid4k(canvas, w, h, dt)
            }

            if (animating && effectMode != "none" && isAttachedToWindow) {
                postInvalidateOnAnimation()
            }
        }

        private fun drawCyberGrid4k(canvas: Canvas, w: Float, h: Float, dt: Float) {
            val density = resources.displayMetrics.density
            val step = 46f * density
            gridPaint.color = withAlpha(colorPrimary, 30)
            gridPaint.strokeWidth = 1.0f * density

            var x = (animTick * 12f * density) % step
            while (x < w) {
                canvas.drawLine(x, 0f, x, h, gridPaint)
                x += step
            }
            val offsetY = (animTick * 26f * density) % step
            var y = offsetY
            while (y < h) {
                canvas.drawLine(0f, y, w, y, gridPaint)
                y += step
            }

            // Motas neón flotantes
            for (i in 0 until minOf(35, particles.size)) {
                val p = particles[i]
                if (animating) {
                    p.y -= p.vy * 16f * dt * density
                    if (p.y < -10f) {
                        p.y = h + 10f
                        p.x = Random.nextFloat() * w
                    }
                }
                val pulse = 0.55f + 0.45f * sin(animTick * 2.2f + p.phase)
                particlePaint.color = withAlpha(if (p.useSecondary) colorSecondary else colorPrimary, (170 * pulse).toInt())
                canvas.drawCircle(p.x, p.y, p.radius * 0.9f * density, particlePaint)
            }
        }

        private fun drawNeuralNetwork4k(canvas: Canvas, w: Float, h: Float, dt: Float) {
            val density = resources.displayMetrics.density
            val maxDist = 135f * density
            val count = neuralNodes.size

            for (i in 0 until count) {
                val n = neuralNodes[i]
                if (animating) {
                    n.x += n.vx * dt * density
                    n.y += n.vy * dt * density
                    if (n.x < 0f) {
                        n.x = 0f; n.vx = -n.vx
                    } else if (n.x > w) {
                        n.x = w; n.vx = -n.vx
                    }
                    if (n.y < 0f) {
                        n.y = 0f; n.vy = -n.vy
                    } else if (n.y > h) {
                        n.y = h; n.vy = -n.vy
                    }
                }
            }

            linePaint.strokeWidth = 1.25f * density
            for (i in 0 until count) {
                val a = neuralNodes[i]
                for (j in i + 1 until count) {
                    val b = neuralNodes[j]
                    val dx = b.x - a.x
                    val dy = b.y - a.y
                    val dist = hypot(dx, dy)
                    if (dist < maxDist) {
                        val ratio = 1f - (dist / maxDist)
                        val alpha = (ratio * ratio * 185f).toInt().coerceIn(8, 195)
                        val col = if ((i + j) % 3 == 0) colorSecondary else colorPrimary
                        linePaint.color = withAlpha(col, alpha)
                        canvas.drawLine(a.x, a.y, b.x, b.y, linePaint)

                        // Pulso sináptico viajando por la conexión activa
                        if (ratio > 0.35f && (i + j) % 4 == 0) {
                            val t = (animTick * 0.85f + a.phase) % 1f
                            val px = a.x + dx * t
                            val py = a.y + dy * t
                            particlePaint.color = withAlpha(Color.WHITE, (220 * ratio).toInt())
                            canvas.drawCircle(px, py, 2.0f * density, particlePaint)
                        }
                    }
                }
            }

            for (n in neuralNodes) {
                val pulse = 0.65f + 0.35f * sin(animTick * 2.4f + n.phase)
                val baseCol = if (n.useSecondary) colorSecondary else colorPrimary
                val r = n.radius * density
                particlePaint.color = withAlpha(baseCol, (70 * pulse).toInt())
                canvas.drawCircle(n.x, n.y, r * 2.6f, particlePaint)
                particlePaint.color = withAlpha(baseCol, (215 * pulse).toInt())
                canvas.drawCircle(n.x, n.y, r * 1.15f, particlePaint)
                particlePaint.color = withAlpha(Color.WHITE, (200 * pulse).toInt())
                canvas.drawCircle(n.x, n.y, r * 0.45f, particlePaint)
            }
        }

        private fun drawGalaxy4k(canvas: Canvas, w: Float, h: Float, dt: Float) {
            val density = resources.displayMetrics.density
            for (p in particles) {
                if (animating) {
                    p.y -= p.vy * 5.5f * p.depth * dt * density
                    p.x += sin(animTick * 0.4f + p.phase) * 3f * dt * density
                    if (p.y < -12f) {
                        p.y = h + 12f
                        p.x = Random.nextFloat() * w
                    }
                }
                val twinkle = 0.45f + 0.55f * sin(animTick * 2.1f + p.phase)
                val col = if (p.useSecondary) colorSecondary else if (p.depth > 1.05f) Color.WHITE else colorPrimary
                val r = p.radius * p.depth * 0.72f * density
                if (p.depth > 1.05f) {
                    particlePaint.color = withAlpha(col, (55 * twinkle).toInt())
                    canvas.drawCircle(p.x, p.y, r * 2.7f, particlePaint)
                }
                particlePaint.color = withAlpha(col, (p.alpha * twinkle).toInt().coerceIn(30, 255))
                canvas.drawCircle(p.x, p.y, r, particlePaint)
            }

            // Estrellas fugaces periódicas
            if (animating) {
                if (!shootingStar.active) {
                    nextShootingStarIn -= dt
                    if (nextShootingStarIn <= 0f) {
                        shootingStar.active = true
                        shootingStar.x = w * (0.15f + Random.nextFloat() * 0.75f)
                        shootingStar.y = h * (0.05f + Random.nextFloat() * 0.35f)
                        shootingStar.vx = -380f * density
                        shootingStar.vy = 210f * density
                        shootingStar.life = 0f
                        shootingStar.maxLife = 0.75f
                        nextShootingStarIn = 3.2f + Random.nextFloat() * 3.8f
                    }
                } else {
                    shootingStar.life += dt
                    shootingStar.x += shootingStar.vx * dt
                    shootingStar.y += shootingStar.vy * dt
                    if (shootingStar.life >= shootingStar.maxLife) {
                        shootingStar.active = false
                    }
                }
            }

            if (shootingStar.active) {
                val p = 1f - (shootingStar.life / shootingStar.maxLife)
                val tailX = shootingStar.x - shootingStar.vx * 0.14f
                val tailY = shootingStar.y - shootingStar.vy * 0.14f
                linePaint.strokeWidth = 2.4f * density
                linePaint.color = withAlpha(colorPrimary, (190 * p).toInt())
                canvas.drawLine(shootingStar.x, shootingStar.y, tailX, tailY, linePaint)
                particlePaint.color = withAlpha(Color.WHITE, (245 * p).toInt())
                canvas.drawCircle(shootingStar.x, shootingStar.y, 2.8f * density, particlePaint)
            }
        }

        private fun drawSnow4k(canvas: Canvas, w: Float, h: Float, dt: Float, festiveAccents: Boolean) {
            val density = resources.displayMetrics.density
            for (p in particles) {
                if (animating) {
                    p.y += p.vy * 32f * p.depth * dt * density
                    p.x += sin(animTick * 1.4f + p.phase) * 18f * p.depth * dt * density
                    if (p.y > h + 16f) {
                        p.y = -16f
                        p.x = Random.nextFloat() * w
                    }
                }
                val r = p.radius * p.depth * 0.85f * density
                val col = if (festiveAccents && p.useSecondary) colorSecondary else Color.WHITE
                particlePaint.color = withAlpha(col, p.alpha.coerceIn(70, 245))
                if (p.depth > 1.15f) {
                    drawCrystalSnowflake(canvas, p.x, p.y, r * 1.6f, animTick + p.phase, particlePaint)
                } else {
                    canvas.drawCircle(p.x, p.y, r, particlePaint)
                }
            }
        }

        private fun drawChristmasSanta4k(canvas: Canvas, w: Float, h: Float, dt: Float) {
            drawSnow4k(canvas, w, h, dt, festiveAccents = true)
            val density = resources.displayMetrics.density

            for (item in festiveDrops) {
                if (animating) {
                    item.y += item.speedY * dt * density
                    item.x += sin(animTick * 1.1f + item.swayPhase) * 20f * dt * density
                    if (item.y > h + 48f * density) {
                        item.y = -48f * density
                        item.x = Random.nextFloat() * w
                    }
                }
                val swayTilt = item.tiltDeg + sin(animTick * 1.6f + item.swayPhase) * 10f
                canvas.save()
                canvas.translate(item.x, item.y)
                canvas.rotate(swayTilt)
                val sz = item.size * density
                if (item.isSantaHat) {
                    drawVectorSantaHat(canvas, sz)
                } else {
                    drawVectorGiftBox(canvas, sz)
                }
                canvas.restore()
            }
        }

        private fun drawCrystalSnowflake(
            canvas: Canvas,
            cx: Float,
            cy: Float,
            radius: Float,
            angleRad: Float,
            paint: Paint
        ) {
            val prevWidth = paint.strokeWidth
            paint.strokeWidth = (radius * 0.28f).coerceAtLeast(1.2f)
            for (i in 0 until 3) {
                val a = angleRad + i * (Math.PI.toFloat() / 3f)
                val dx = cos(a) * radius
                val dy = sin(a) * radius
                canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, paint)
            }
            paint.strokeWidth = prevWidth
        }

        private fun drawVectorSantaHat(canvas: Canvas, s: Float) {
            // Cuerpo rojo del gorro
            shapePaint.style = Paint.Style.FILL
            shapePaint.color = Color.argb(235, 228, 30, 56)
            workPath.reset()
            workPath.moveTo(-s * 0.55f, s * 0.25f)
            workPath.quadTo(-s * 0.1f, -s * 0.72f, s * 0.55f, -s * 0.28f)
            workPath.quadTo(s * 0.22f, -s * 0.12f, s * 0.45f, s * 0.25f)
            workPath.close()
            canvas.drawPath(workPath, shapePaint)

            // Borde blanco del gorro
            shapePaint.color = Color.argb(245, 248, 250, 252)
            workRect.set(-s * 0.62f, s * 0.18f, s * 0.52f, s * 0.44f)
            canvas.drawRoundRect(workRect, s * 0.13f, s * 0.13f, shapePaint)

            // Pompón blanco en la punta
            canvas.drawCircle(s * 0.58f, -s * 0.26f, s * 0.17f, shapePaint)
        }

        private fun drawVectorGiftBox(canvas: Canvas, s: Float) {
            // Caja verde esmeralda / roja festiva
            shapePaint.style = Paint.Style.FILL
            shapePaint.color = Color.argb(225, 0, 200, 130)
            workRect.set(-s * 0.44f, -s * 0.34f, s * 0.44f, s * 0.44f)
            canvas.drawRoundRect(workRect, s * 0.1f, s * 0.1f, shapePaint)

            // Cinta dorada
            shapePaint.color = Color.argb(245, 255, 215, 0)
            workRect.set(-s * 0.1f, -s * 0.36f, s * 0.1f, s * 0.45f)
            canvas.drawRect(workRect, shapePaint)
            workRect.set(-s * 0.46f, -s * 0.04f, s * 0.46f, s * 0.14f)
            canvas.drawRect(workRect, shapePaint)

            // Moño superior
            canvas.drawCircle(-s * 0.16f, -s * 0.42f, s * 0.12f, shapePaint)
            canvas.drawCircle(s * 0.16f, -s * 0.42f, s * 0.12f, shapePaint)
        }

        private fun drawMatrix4k(canvas: Canvas, w: Float, h: Float, dt: Float) {
            val density = resources.displayMetrics.density
            val glyphSize = 13f * density
            matrixPaint.textSize = glyphSize
            val chars = "01HCYONIVPN7300#@$%&"

            for (stream in matrixStreams) {
                if (animating) {
                    stream.y += stream.speed * dt * density
                    if (stream.y - stream.length * glyphSize > h) {
                        stream.y = -glyphSize
                        stream.x = Random.nextFloat() * w
                    }
                }
                for (k in 0 until stream.length) {
                    val gy = stream.y - k * glyphSize
                    if (gy < -glyphSize || gy > h + glyphSize) continue
                    val idx = ((animTick * 4f).toInt() + stream.charSeed + k) % chars.length
                    val ch = chars[Math.floorMod(idx, chars.length)].toString()
                    if (k == 0) {
                        matrixPaint.color = Color.argb(240, 215, 255, 235)
                    } else {
                        val fade = 1f - (k.toFloat() / stream.length.toFloat())
                        matrixPaint.color = withAlpha(colorPrimary, (200 * fade).toInt().coerceIn(15, 210))
                    }
                    canvas.drawText(ch, stream.x, gy, matrixPaint)
                }
            }
        }

        private fun drawFireEmbers4k(canvas: Canvas, w: Float, h: Float, dt: Float) {
            val density = resources.displayMetrics.density
            for (p in particles) {
                if (animating) {
                    p.y -= p.vy * 48f * p.depth * dt * density
                    p.x += sin(animTick * 2.5f + p.phase) * 24f * dt * density
                    if (p.y < -16f) {
                        p.y = h + 16f
                        p.x = Random.nextFloat() * w
                    }
                }
                val heightFactor = (p.y / h).coerceIn(0f, 1f)
                val col = if (p.useSecondary) colorSecondary else colorPrimary
                val r = p.radius * p.depth * 0.9f * density
                particlePaint.color = withAlpha(col, (p.alpha * (0.35f + 0.65f * heightFactor)).toInt().coerceIn(20, 240))
                canvas.drawCircle(p.x, p.y, r, particlePaint)
            }
        }

        private fun normalizeEffect(raw: String): String {
            return when (raw.trim().lowercase()) {
                "neurons", "neural", "network", "red_neuronal" -> "neurons"
                "galaxy", "stars", "cosmos", "space", "estrellas", "galaxia" -> "galaxy"
                "christmas_santa", "santa", "navidad", "papanoel", "christmas" -> "christmas_santa"
                "snow", "nieve" -> "snow"
                "matrix", "code", "hacker" -> "matrix"
                "fire", "embers", "crimson", "fuego" -> "fire"
                "none", "off" -> "none"
                else -> "grid"
            }
        }

        private fun rebuildShaders(w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            bgPaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                colorStart, colorEnd, Shader.TileMode.CLAMP
            )
            glowPaint.shader = RadialGradient(
                w * 0.80f, h * 0.18f, maxOf(w, h) * 0.65f,
                intArrayOf(withAlpha(colorPrimary, 58), withAlpha(colorSecondary, 20), Color.TRANSPARENT),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
            glowPaint2.shader = RadialGradient(
                w * 0.18f, h * 0.85f, maxOf(w, h) * 0.55f,
                intArrayOf(withAlpha(colorSecondary, 44), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        private fun initActors(w: Float, h: Float) {
            particles.clear()
            repeat(85) {
                particles.add(
                    Particle(
                        x = Random.nextFloat() * w,
                        y = Random.nextFloat() * h,
                        vx = (Random.nextFloat() - 0.5f) * 20f,
                        vy = 0.7f + Random.nextFloat() * 1.4f,
                        radius = 1.1f + Random.nextFloat() * 2.2f,
                        alpha = 110 + Random.nextInt(140),
                        phase = Random.nextFloat() * 6.28f,
                        depth = 0.55f + Random.nextFloat() * 0.85f,
                        useSecondary = Random.nextBoolean()
                    )
                )
            }

            neuralNodes.clear()
            repeat(36) {
                neuralNodes.add(
                    Particle(
                        x = Random.nextFloat() * w,
                        y = Random.nextFloat() * h,
                        vx = (if (Random.nextBoolean()) 1f else -1f) * (10f + Random.nextFloat() * 18f),
                        vy = (if (Random.nextBoolean()) 1f else -1f) * (10f + Random.nextFloat() * 18f),
                        radius = 2.0f + Random.nextFloat() * 2.2f,
                        alpha = 200,
                        phase = Random.nextFloat() * 6.28f,
                        depth = 1f,
                        useSecondary = Random.nextInt(3) == 0
                    )
                )
            }

            festiveDrops.clear()
            repeat(12) { idx ->
                festiveDrops.add(
                    FestiveDrop(
                        x = Random.nextFloat() * w,
                        y = Random.nextFloat() * h,
                        speedY = 28f + Random.nextFloat() * 34f,
                        swayPhase = Random.nextFloat() * 6.28f,
                        size = 11f + Random.nextFloat() * 7f,
                        tiltDeg = -18f + Random.nextFloat() * 36f,
                        isSantaHat = idx % 2 == 0
                    )
                )
            }

            matrixStreams.clear()
            repeat(24) { idx ->
                matrixStreams.add(
                    MatrixStream(
                        x = (idx / 24f) * w + Random.nextFloat() * 24f,
                        y = Random.nextFloat() * h,
                        speed = 65f + Random.nextFloat() * 95f,
                        length = 8 + Random.nextInt(10),
                        charSeed = Random.nextInt(500)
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
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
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
}
