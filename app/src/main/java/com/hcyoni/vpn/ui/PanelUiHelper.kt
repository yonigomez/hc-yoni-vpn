package com.hcyoni.vpn.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hcyoni.vpn.BuildConfig
import com.hcyoni.vpn.R
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository
import com.hcyoni.vpn.model.PanelNotice
import com.hcyoni.vpn.model.PanelServerItem
import com.hcyoni.vpn.model.PanelSyncResponse
import com.hcyoni.vpn.model.PanelTheme
import com.hcyoni.vpn.model.PanelUpdateInfo
import com.hcyoni.vpn.util.ServerPingHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object PanelUiHelper {

    private val iconCache = ConcurrentHashMap<String, Bitmap>()
    private val iconExecutor = Executors.newFixedThreadPool(3)

    fun populateServerList(
        context: Context,
        container: LinearLayout,
        servers: List<PanelServerItem>,
        selectedId: String,
        latencies: Map<String, Long> = emptyMap(),
        isPinging: Boolean = false,
        onServerSelected: (PanelServerItem) -> Unit
    ) {
        container.removeAllViews()
        val density = context.resources.displayMetrics.density
        val activeTheme = PanelRepository.resolveTheme(
            PanelRepository.loadCached(context),
            ConfigStore.loadActiveThemeId(context)
        )
        val primaryAccent = safeColor(
            activeTheme.accentPrimary,
            ContextCompat.getColor(context, R.color.accent_cyan)
        )
        val secondaryAccent = safeColor(
            activeTheme.accentSecondary,
            ContextCompat.getColor(context, R.color.accent_green)
        )
        val stroke = ContextCompat.getColor(context, R.color.stroke_subtle)
        val txtPrimary = ContextCompat.getColor(context, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(context, R.color.text_secondary)

        for (srv in servers) {
            val isSelected = srv.id == selectedId
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                contentDescription = "Servidor ${srv.name}"
                val pH = (12 * density).toInt()
                val pV = (11 * density).toInt()
                setPadding(pH, pV, pH, pV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
                background = GradientDrawable().apply {
                    cornerRadius = 14f * density
                    setColor(
                        if (isSelected) withAlpha(primaryAccent, 32)
                        else Color.parseColor("#B30A1120")
                    )
                    setStroke(
                        ((if (isSelected) 1.6f else 1f) * density).toInt(),
                        if (isSelected) primaryAccent else stroke
                    )
                }
            }

            val iconSize = (44 * density).toInt()
            val iconHolder = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                    marginEnd = (12 * density).toInt()
                }
            }

            val tvIcon = TextView(context).apply {
                text = srv.icon.ifBlank { "🚀" }
                textSize = 24f
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }

            val ivIcon = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.GONE
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, 10f * density)
                    }
                }
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }

            iconHolder.addView(tvIcon)
            iconHolder.addView(ivIcon)

            if (srv.iconUrl.isNotBlank()) {
                loadServerIconAsync(context.applicationContext, srv.iconUrl, ivIcon, tvIcon)
            }

            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvName = TextView(context).apply {
                text = srv.name
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isSelected) primaryAccent else txtPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(tvName)

            if (srv.description.isNotBlank()) {
                val tvDesc = TextView(context).apply {
                    text = srv.description
                    textSize = 12f
                    setTextColor(txtSecondary)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                col.addView(tvDesc)
            }

            val badges = buildList {
                if (srv.totalMethodsCount() > 1) add("⚡ ${srv.totalMethodsCount()} métodos")
                if (srv.forceHwidAuth) add("HWID")
                if (srv.expiryDateMillis > 0L) {
                    val fmt = SimpleDateFormat("dd/MM", Locale.getDefault())
                    add("Vence ${fmt.format(Date(srv.expiryDateMillis))}")
                }
            }.joinToString("  •  ")

            if (badges.isNotEmpty()) {
                val tvMeta = TextView(context).apply {
                    text = badges
                    textSize = 11f
                    setTextColor(secondaryAccent)
                }
                col.addView(tvMeta)
            }

            val pingMs = latencies[srv.id] ?: ServerPingHelper.getCachedPing(srv.id)
            val tvPing = TextView(context).apply {
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(
                    (8 * density).toInt(),
                    (3 * density).toInt(),
                    (8 * density).toInt(),
                    (3 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (6 * density).toInt()
                    marginEnd = (4 * density).toInt()
                }
                when {
                    pingMs != null -> {
                        val quality = ServerPingHelper.classifyQuality(pingMs)
                        val color = when (quality) {
                            ServerPingHelper.PingQuality.EXCELLENT -> secondaryAccent
                            ServerPingHelper.PingQuality.GOOD -> Color.parseColor("#FFB800")
                            ServerPingHelper.PingQuality.SLOW -> Color.parseColor("#FF7A59")
                            ServerPingHelper.PingQuality.OFFLINE -> Color.parseColor("#FF3366")
                        }
                        text = ServerPingHelper.formatPingLabel(pingMs)
                        setTextColor(color)
                        background = GradientDrawable().apply {
                            cornerRadius = 50f * density
                            setColor(withAlpha(color, 28))
                            setStroke((1f * density).toInt(), withAlpha(color, 130))
                        }
                    }
                    isPinging -> {
                        text = "•••"
                        setTextColor(txtSecondary)
                        background = GradientDrawable().apply {
                            cornerRadius = 50f * density
                            setColor(Color.parseColor("#1A263D"))
                            setStroke((1f * density).toInt(), stroke)
                        }
                    }
                    else -> {
                        visibility = View.GONE
                    }
                }
            }

            val tvCheck = TextView(context).apply {
                text = if (isSelected) "●" else "○"
                textSize = 16f
                setTextColor(if (isSelected) secondaryAccent else txtSecondary)
                setPadding((6 * density).toInt(), 0, 0, 0)
            }

            card.addView(iconHolder)
            card.addView(col)
            card.addView(tvPing)
            card.addView(tvCheck)
            card.setOnClickListener { onServerSelected(srv) }
            container.addView(card)
        }
    }

    fun showSmartRenewalDialog(
        context: Context,
        title: String,
        message: String,
        myHwid: String,
        storeUrl: String,
        onFallbackWhatsApp: (() -> Unit)? = null
    ) {
        val density = context.resources.displayMetrics.density
        val activeTheme = PanelRepository.resolveTheme(
            PanelRepository.loadCached(context),
            ConfigStore.loadActiveThemeId(context)
        )
        val primaryAccent = safeColor(activeTheme.accentPrimary, ContextCompat.getColor(context, R.color.accent_cyan))
        val secondaryAccent = safeColor(activeTheme.accentSecondary, ContextCompat.getColor(context, R.color.accent_green))
        val txtPrimary = ContextCompat.getColor(context, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(context, R.color.text_secondary)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (20 * density).toInt(),
                (14 * density).toInt(),
                (20 * density).toInt(),
                (8 * density).toInt()
            )
        }

        val tvMsg = TextView(context).apply {
            text = message
            textSize = 13.5f
            setTextColor(txtPrimary)
            setLineSpacing(4f, 1f)
        }

        val hwidCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (12 * density).toInt(),
                (10 * density).toInt(),
                (12 * density).toInt(),
                (10 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * density).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 12f * density
                setColor(Color.parseColor("#0A1324"))
                setStroke((1.2f * density).toInt(), withAlpha(primaryAccent, 140))
            }
        }

        val tvHwidTitle = TextView(context).apply {
            text = "TU IDENTIFICADOR HWID (SE COPIA AUTOMÁTICAMENTE)"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryAccent)
        }

        val tvHwidValue = TextView(context).apply {
            text = myHwid
            textSize = 14.5f
            typeface = Typeface.MONOSPACE
            setTextColor(secondaryAccent)
            setPadding(0, (4 * density).toInt(), 0, (2 * density).toInt())
        }

        val tvHwidTip = TextView(context).apply {
            text = "Al tocar WhatsApp o Tienda, tu HWID se copia automáticamente para agilizar la activación."
            textSize = 11.5f
            setTextColor(txtSecondary)
        }

        hwidCard.addView(tvHwidTitle)
        hwidCard.addView(tvHwidValue)
        hwidCard.addView(tvHwidTip)

        root.addView(tvMsg)
        root.addView(hwidCard)

        fun copyHwidNow() {
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("HWID HC YONI", myHwid))
                Toast.makeText(context, "HWID copiado: $myHwid", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(root)
            .setPositiveButton("Renovar por WhatsApp") { _, _ ->
                copyHwidNow()
                try {
                    val msg = URLEncoder.encode(
                        "Hola! Quiero renovar/activar mi acceso en HC YONI.\nMi HWID es: $myHwid",
                        "UTF-8"
                    )
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/5493873063499?text=$msg"))
                    )
                } catch (_: Exception) {
                    onFallbackWhatsApp?.invoke()
                }
            }
            .setNegativeButton("Cerrar", null)

        if (storeUrl.startsWith("http", ignoreCase = true)) {
            builder.setNeutralButton("Abrir Tienda") { _, _ ->
                copyHwidNow()
                showStoreDialog(context, storeUrl)
            }
        } else {
            builder.setNeutralButton("Copiar HWID") { _, _ ->
                copyHwidNow()
            }
        }

        val dialog = builder.create()
        dialog.show()
        TvModeHelper.enhanceDialog(context, dialog)
    }

    private fun loadServerIconAsync(
        appContext: Context,
        url: String,
        ivIcon: ImageView,
        tvFallback: TextView
    ) {
        val cached = iconCache[url]
        if (cached != null && !cached.isRecycled) {
            ivIcon.setImageBitmap(cached)
            ivIcon.visibility = View.VISIBLE
            tvFallback.visibility = View.GONE
            return
        }

        ivIcon.tag = url
        iconExecutor.execute {
            val cacheDir = File(appContext.filesDir, "icon_cache").apply { mkdirs() }
            val diskFile = File(cacheDir, urlCacheKey(url))

            if (diskFile.exists() && diskFile.length() in 64..2_097_152) {
                try {
                    val diskBytes = diskFile.readBytes()
                    val bmp = decodeDownsampledBitmap(diskBytes)
                    if (bmp != null) {
                        putIconInRam(url, bmp)
                        ivIcon.post {
                            if (ivIcon.tag == url) {
                                ivIcon.setImageBitmap(bmp)
                                ivIcon.visibility = View.VISIBLE
                                tvFallback.visibility = View.GONE
                            }
                        }
                        return@execute
                    }
                } catch (_: Exception) {
                }
            }

            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 6_000
                    instanceFollowRedirects = true
                }
                if (conn.responseCode in 200..299) {
                    val rawBytes = conn.inputStream.readBytes()
                    if (rawBytes.isNotEmpty() && rawBytes.size <= 2_097_152) {
                        val bmp = decodeDownsampledBitmap(rawBytes)
                        if (bmp != null) {
                            saveIconToDisk(cacheDir, diskFile, rawBytes)
                            putIconInRam(url, bmp)
                            ivIcon.post {
                                if (ivIcon.tag == url) {
                                    ivIcon.setImageBitmap(bmp)
                                    ivIcon.visibility = View.VISIBLE
                                    tvFallback.visibility = View.GONE
                                }
                            }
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

    private fun decodeDownsampledBitmap(rawBytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while ((bounds.outWidth / sample) > 220 || (bounds.outHeight / sample) > 220) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
    }

    private fun putIconInRam(url: String, bmp: Bitmap) {
        if (iconCache.size > 60) iconCache.clear()
        iconCache[url] = bmp
    }

    private fun saveIconToDisk(cacheDir: File, target: File, bytes: ByteArray) {
        try {
            val files = cacheDir.listFiles()
            if (files != null && files.size > 60) {
                files.sortedBy { it.lastModified() }.take(20).forEach { it.delete() }
            }
            val tmp = File(cacheDir, "${target.name}.tmp")
            FileOutputStream(tmp).use { it.write(bytes) }
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun urlCacheKey(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(28) + ".img"
    }

    fun showThemePickerDialog(
        context: Context,
        panelResponse: PanelSyncResponse,
        currentThemeId: String,
        onThemeChosen: (PanelTheme) -> Unit
    ) {
        val themes = PanelRepository.getAllThemes(panelResponse)
        val density = context.resources.displayMetrics.density
        val txtPrimary = ContextCompat.getColor(context, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(context, R.color.text_secondary)
        val darkText = ContextCompat.getColor(context, R.color.bg_primary)

        val listView = ListView(context).apply {
            dividerHeight = (1 * density).toInt()
        }
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = themes.size
            override fun getItem(position: Int): PanelTheme = themes[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val theme = themes[position]
                val isSelected = theme.id == currentThemeId
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        (16 * density).toInt(),
                        (12 * density).toInt(),
                        (16 * density).toInt(),
                        (12 * density).toInt()
                    )

                    val swatch = View(context).apply {
                        id = android.R.id.icon
                        val s = (38 * density).toInt()
                        layoutParams = LinearLayout.LayoutParams(s, s).apply {
                            marginEnd = (12 * density).toInt()
                        }
                    }
                    val col = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        val title = TextView(context).apply {
                            id = android.R.id.text1
                            textSize = 14.5f
                            typeface = Typeface.DEFAULT_BOLD
                        }
                        val sub = TextView(context).apply {
                            id = android.R.id.summary
                            textSize = 11.5f
                        }
                        addView(title)
                        addView(sub)
                    }
                    val badge = TextView(context).apply {
                        id = android.R.id.text2
                        textSize = 11f
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(
                            (10 * density).toInt(),
                            (4 * density).toInt(),
                            (10 * density).toInt(),
                            (4 * density).toInt()
                        )
                    }
                    addView(swatch)
                    addView(col)
                    addView(badge)
                }

                val c1 = safeColor(theme.bgStart, Color.BLACK)
                val c2 = safeColor(theme.accentPrimary, Color.CYAN)
                val c3 = safeColor(theme.accentSecondary, Color.GREEN)
                row.findViewById<View>(android.R.id.icon).background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(c1, c2, c3)
                ).apply {
                    cornerRadius = 12f * density
                    setStroke((1.5f * density).toInt(), c2)
                }

                val tvTitle = row.findViewById<TextView>(android.R.id.text1)
                tvTitle.text = if (theme.isBuiltIn) theme.name else "${theme.name} (Panel)"
                tvTitle.setTextColor(if (isSelected) c2 else txtPrimary)

                val tvSub = row.findViewById<TextView>(android.R.id.summary)
                tvSub.text = describeThemeEffect(theme)
                tvSub.setTextColor(txtSecondary)

                val tvBadge = row.findViewById<TextView>(android.R.id.text2)
                if (isSelected) {
                    tvBadge.visibility = View.VISIBLE
                    tvBadge.text = "ACTIVO"
                    tvBadge.setTextColor(darkText)
                    tvBadge.background = GradientDrawable().apply {
                        cornerRadius = 20f * density
                        setColor(c2)
                    }
                } else {
                    tvBadge.visibility = View.GONE
                }
                return row
            }
        }
        listView.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Temas HD 4K")
            .setView(listView)
            .setNegativeButton("Cerrar", null)
            .create()

        listView.setOnItemClickListener { _, _, pos, _ ->
            onThemeChosen(themes[pos])
            dialog.dismiss()
        }
        dialog.show()
        TvModeHelper.enhanceDialog(context, dialog)
    }

    private fun describeThemeEffect(theme: PanelTheme): String {
        if (theme.backgroundHtml.isNotBlank() || theme.backgroundHtmlUrl.startsWith("http", ignoreCase = true)) {
            return "Fondo HTML animado del Panel"
        }
        return when (theme.effect.trim().lowercase()) {
            "neurons", "neural", "network", "red_neuronal" -> "Red neuronal con pulsos 4K"
            "galaxy", "stars", "cosmos", "space" -> "Galaxia y estrellas fugaces 4K"
            "christmas_santa", "santa", "navidad", "christmas" -> "Nieve, Papá Noel y regalos 4K"
            "snow", "nieve" -> "Nieve cristalina 4K"
            "matrix", "code" -> "Lluvia digital Matrix 4K"
            "fire", "embers", "crimson" -> "Brasas y fuego Gamer 4K"
            "grid", "cyber" -> "Grilla Cyber Neón 4K"
            else -> if (theme.backgroundImageUrl.isNotBlank()) "Imagen HD personalizada" else "Tema degradado HD"
        }
    }

    fun showUnreadNoticesIfAny(context: Context, notices: List<PanelNotice>) {
        if (notices.isEmpty()) return
        val seen = ConfigStore.getSeenNoticeIds(context)
        val unread = notices.filter { !seen.contains(it.id) && it.deliveryMode != "system" }
        if (unread.isEmpty()) return

        unread.forEach { ConfigStore.markNoticeSeen(context, it.id) }
        showNoticesListDialog(context, "Avisos Importantes", unread)
    }

    fun showNoticesListDialog(context: Context, title: String, notices: List<PanelNotice>) {
        if (notices.isEmpty()) {
            val emptyDlg = MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setMessage("No hay avisos nuevos en este momento.")
                .setPositiveButton("Cerrar", null)
                .create()
            emptyDlg.show()
            TvModeHelper.enhanceDialog(context, emptyDlg)
            return
        }

        val scroll = ScrollView(context)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 12)
        }
        val density = context.resources.displayMetrics.density

        for (n in notices) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    (12 * density).toInt(),
                    (10 * density).toInt(),
                    (12 * density).toInt(),
                    (10 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
                background = GradientDrawable().apply {
                    cornerRadius = 12f * density
                    setColor(Color.parseColor("#0D1830"))
                    setStroke((1 * density).toInt(), ContextCompat.getColor(context, R.color.accent_cyan))
                }
            }

            val tvHead = TextView(context).apply {
                text = if (n.createdAt.isNotBlank()) "${n.title} • ${n.createdAt}" else n.title
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(context, R.color.accent_cyan))
            }
            val tvBody = TextView(context).apply {
                text = n.message
                textSize = 13f
                setPadding(0, (4 * density).toInt(), 0, 0)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            }
            card.addView(tvHead)
            card.addView(tvBody)

            if (n.linkUrl.startsWith("http", ignoreCase = true)) {
                val tvLink = TextView(context).apply {
                    text = "Abrir enlace →"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    isFocusable = true
                    isClickable = true
                    setPadding(0, (6 * density).toInt(), 0, 0)
                    setTextColor(ContextCompat.getColor(context, R.color.accent_green))
                    setOnClickListener {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(n.linkUrl)))
                        } catch (_: Exception) {
                        }
                    }
                }
                card.addView(tvLink)
            }
            box.addView(card)
        }
        scroll.addView(box)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Entendido", null)
            .create()
        dialog.show()
        TvModeHelper.enhanceDialog(context, dialog)
    }

    fun showStoreDialog(context: Context, storeUrl: String) {
        val cleanUrl = storeUrl.trim()
        if (!cleanUrl.startsWith("http", ignoreCase = true)) {
            val dlg = MaterialAlertDialogBuilder(context)
                .setTitle("Tienda HC YONI")
                .setMessage("La tienda todavía no está disponible en este momento.")
                .setPositiveButton("Cerrar", null)
                .create()
            dlg.show()
            TvModeHelper.enhanceDialog(context, dlg)
            return
        }

        val intent = Intent(context, StoreActivity::class.java).apply {
            putExtra(StoreActivity.EXTRA_STORE_URL, cleanUrl)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(intent)
    }

    fun checkAndShowUpdateDialog(activity: AppCompatActivity, update: PanelUpdateInfo?) {
        if (update == null || update.versionCode <= BuildConfig.VERSION_CODE) return
        if (update.downloadUrl.isBlank()) return

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(
                if (update.mandatory) "Actualización Obligatoria (${update.versionName})"
                else "Nueva versión disponible (${update.versionName})"
            )
            .setMessage(
                update.changelog.ifBlank { "Hay una nueva actualización disponible de HC YONI con mejoras importantes." }
            )
            .setCancelable(!update.mandatory)
            .setPositiveButton("Descargar e Instalar", null)

        if (!update.mandatory) {
            builder.setNegativeButton("Más tarde", null)
        }

        val dialog = builder.create()
        dialog.show()
        TvModeHelper.enhanceDialog(activity, dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!update.mandatory) dialog.dismiss()
            startApkDownloadAndInstall(activity, update)
        }
    }

    private fun startApkDownloadAndInstall(activity: AppCompatActivity, update: PanelUpdateInfo) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 24)
        }
        val tvProg = TextView(activity).apply {
            text = "Descargando actualización: 0%"
            textSize = 14f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            setPadding(0, 16, 0, 0)
        }
        box.addView(tvProg)
        box.addView(bar)

        val progDlg = MaterialAlertDialogBuilder(activity)
            .setTitle("Actualizando HC YONI")
            .setView(box)
            .setCancelable(false)
            .create()
        progDlg.show()
        TvModeHelper.enhanceDialog(activity, progDlg)

        activity.lifecycleScope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    PanelRepository.downloadApkUpdate(activity, update.downloadUrl) { pct ->
                        activity.runOnUiThread {
                            bar.progress = pct
                            tvProg.text = "Descargando actualización: $pct%"
                        }
                    }
                }
                progDlg.dismiss()
                installApkFile(activity, apkFile, update.downloadUrl)
            } catch (_: Exception) {
                progDlg.dismiss()
                Toast.makeText(
                    activity,
                    "No se pudo completar la descarga directa. Abriendo navegador...",
                    Toast.LENGTH_LONG
                ).show()
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.downloadUrl)))
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun installApkFile(context: Context, apkFile: File, fallbackUrl: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(
                context,
                "Activa 'Permitir instalar apps' y vuelve a tocar Instalar",
                Toast.LENGTH_LONG
            ).show()
            try {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                return
            } catch (_: Exception) {
            }
        }

        try {
            val apkUri = FileProvider.getUriForFile(
                context,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)))
            } catch (_: Exception) {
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
