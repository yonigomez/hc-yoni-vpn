package com.hcyoni.vpn.ui

import android.annotation.SuppressLint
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
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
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
        onServerSelected: (PanelServerItem) -> Unit
    ) {
        container.removeAllViews()
        val density = context.resources.displayMetrics.density
        val cyan = ContextCompat.getColor(context, R.color.accent_cyan)
        val stroke = ContextCompat.getColor(context, R.color.stroke_subtle)
        val txtPrimary = ContextCompat.getColor(context, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(context, R.color.text_secondary)
        val green = ContextCompat.getColor(context, R.color.accent_green)

        for (srv in servers) {
            val isSelected = srv.id == selectedId
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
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
                    setColor(if (isSelected) Color.parseColor("#132544") else Color.parseColor("#0A1120"))
                    setStroke(
                        ((if (isSelected) 1.5f else 1f) * density).toInt(),
                        if (isSelected) cyan else stroke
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
                loadServerIconAsync(srv.iconUrl, ivIcon, tvIcon)
            }

            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvName = TextView(context).apply {
                text = srv.name
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isSelected) cyan else txtPrimary)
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
                if (srv.forceHwidAuth) add("🔑 HWID")
                if (srv.expiryDateMillis > 0L) {
                    val fmt = SimpleDateFormat("dd/MM", Locale.getDefault())
                    add("⏳ ${fmt.format(Date(srv.expiryDateMillis))}")
                }
            }.joinToString("  •  ")

            if (badges.isNotEmpty()) {
                val tvMeta = TextView(context).apply {
                    text = badges
                    textSize = 11f
                    setTextColor(green)
                }
                col.addView(tvMeta)
            }

            val tvCheck = TextView(context).apply {
                text = if (isSelected) "●" else "○"
                textSize = 16f
                setTextColor(if (isSelected) green else txtSecondary)
                setPadding((8 * density).toInt(), 0, 0, 0)
            }

            card.addView(iconHolder)
            card.addView(col)
            card.addView(tvCheck)
            card.setOnClickListener { onServerSelected(srv) }
            container.addView(card)
        }
    }

    private fun loadServerIconAsync(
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
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)

                        var sample = 1
                        while ((bounds.outWidth / sample) > 220 || (bounds.outHeight / sample) > 220) {
                            sample *= 2
                        }

                        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                        val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
                        if (bmp != null) {
                            if (iconCache.size > 60) iconCache.clear()
                            iconCache[url] = bmp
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

    fun showThemePickerDialog(
        context: Context,
        panelResponse: PanelSyncResponse,
        currentThemeId: String,
        onThemeChosen: (PanelTheme) -> Unit
    ) {
        val themes = PanelRepository.getAllThemes(panelResponse)
        val density = context.resources.displayMetrics.density

        val listView = ListView(context).apply { dividerHeight = 1 }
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
                        (14 * density).toInt(),
                        (12 * density).toInt(),
                        (14 * density).toInt(),
                        (12 * density).toInt()
                    )

                    val swatch = View(context).apply {
                        id = android.R.id.icon
                        val s = (34 * density).toInt()
                        layoutParams = LinearLayout.LayoutParams(s, s).apply {
                            marginEnd = (12 * density).toInt()
                        }
                    }
                    val title = TextView(context).apply {
                        id = android.R.id.text1
                        textSize = 14.5f
                        typeface = Typeface.DEFAULT_BOLD
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val mark = TextView(context).apply {
                        id = android.R.id.text2
                        textSize = 14f
                    }
                    addView(swatch)
                    addView(title)
                    addView(mark)
                }

                val c1 = safeColor(theme.bgStart, Color.BLACK)
                val c2 = safeColor(theme.accentPrimary, Color.CYAN)
                row.findViewById<View>(android.R.id.icon).background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(c1, c2)
                ).apply {
                    cornerRadius = 10f * density
                    setStroke((1.5f * density).toInt(), c2)
                }

                val tvTitle = row.findViewById<TextView>(android.R.id.text1)
                tvTitle.text = if (theme.isBuiltIn) theme.name else "${theme.name} (Panel)"
                tvTitle.setTextColor(ContextCompat.getColor(context, R.color.text_primary))

                val tvMark = row.findViewById<TextView>(android.R.id.text2)
                tvMark.text = if (isSelected) "✅" else ""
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
    }

    fun showUnreadNoticesIfAny(context: Context, notices: List<PanelNotice>) {
        if (notices.isEmpty()) return
        val seen = ConfigStore.getSeenNoticeIds(context)
        val unread = notices.filter { !seen.contains(it.id) && it.deliveryMode != "system" }
        if (unread.isEmpty()) return

        unread.forEach { ConfigStore.markNoticeSeen(context, it.id) }
        showNoticesListDialog(context, "📢 Avisos Importantes", unread)
    }

    fun showNoticesListDialog(context: Context, title: String, notices: List<PanelNotice>) {
        if (notices.isEmpty()) {
            MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setMessage("No hay avisos nuevos en este momento.")
                .setPositiveButton("Cerrar", null)
                .show()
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
                    text = "➜ Abrir enlace"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    isFocusable = true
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

        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Entendido", null)
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun showStoreDialog(context: Context, storeUrl: String) {
        val cleanUrl = storeUrl.trim()
        if (!cleanUrl.startsWith("http", ignoreCase = true)) {
            MaterialAlertDialogBuilder(context)
                .setTitle("Tienda HC YONI")
                .setMessage("La tienda todavía no está disponible en este momento.")
                .setPositiveButton("Cerrar", null)
                .show()
            return
        }

        val wv = WebView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.68).toInt()
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    val urlStr = uri.toString().lowercase(Locale.US)
                    if (urlStr.contains("wa.me") || urlStr.contains("whatsapp") ||
                        urlStr.contains("mercadopago") || urlStr.startsWith("tg:") ||
                        urlStr.startsWith("mailto:") || urlStr.startsWith("tel:")
                    ) {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                            return true
                        } catch (_: Exception) {
                        }
                    }
                    return false
                }
            }
            loadUrl(cleanUrl)
        }

        MaterialAlertDialogBuilder(context)
            .setTitle("🛒 Tienda Oficial")
            .setView(wv)
            .setPositiveButton("Cerrar") { _, _ -> wv.destroy() }
            .setNeutralButton("Abrir en navegador") { _, _ ->
                wv.destroy()
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(cleanUrl)))
                } catch (_: Exception) {
                }
            }
            .setOnCancelListener { wv.destroy() }
            .show()
    }

    fun checkAndShowUpdateDialog(activity: AppCompatActivity, update: PanelUpdateInfo?) {
        if (update == null || update.versionCode <= BuildConfig.VERSION_CODE) return
        if (update.downloadUrl.isBlank()) return

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(
                if (update.mandatory) "⚠️ Actualización Obligatoria (${update.versionName})"
                else "🚀 Nueva versión disponible (${update.versionName})"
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
