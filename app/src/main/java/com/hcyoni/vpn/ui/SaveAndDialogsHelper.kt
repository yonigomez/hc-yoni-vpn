package com.hcyoni.vpn.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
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
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.hcyoni.vpn.BuildConfig
import com.hcyoni.vpn.R
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository
import com.hcyoni.vpn.databinding.DialogSaveConfigBinding
import com.hcyoni.vpn.model.ServerMethodConfig
import com.hcyoni.vpn.model.VpnConfig
import com.hcyoni.vpn.ssh.WifiShareProxyServer
import com.hcyoni.vpn.util.BatteryAndSystemHelper
import com.hcyoni.vpn.util.HostCheckerHelper
import com.hcyoni.vpn.util.SecurityAndDeviceHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

object SaveAndDialogsHelper {

    data class SavedFileResult(
        val displayPath: String,
        val shareFile: File
    )

    private data class AppEntry(
        val label: String,
        val packageName: String,
        val icon: Drawable
    )

    private enum class HostFilterMode {
        ALL, CDN, CLOUDFLARE, CLOUDFRONT, ALIVE
    }

    private fun showDialogTvReady(context: Context, builder: MaterialAlertDialogBuilder): AlertDialog {
        val dialog = builder.create()
        dialog.show()
        TvModeHelper.enhanceDialog(context, dialog)
        return dialog
    }

    private fun resolveThemeAccents(context: Context): Pair<Int, Int> {
        val theme = PanelRepository.resolveTheme(
            PanelRepository.loadCached(context),
            ConfigStore.loadActiveThemeId(context)
        )
        val p = safeColor(theme.accentPrimary, ContextCompat.getColor(context, R.color.accent_cyan))
        val s = safeColor(theme.accentSecondary, ContextCompat.getColor(context, R.color.accent_green))
        return p to s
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

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun copyTextWithToast(context: Context, label: String, text: String, feedback: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, feedback, Toast.LENGTH_SHORT).show()
    }

    fun showHostCheckerDialog(
        activity: AppCompatActivity,
        currentConfig: VpnConfig,
        onApplyHost: (host: String, port: Int, asSni: Boolean) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        val (primaryAccent, secondaryAccent) = resolveThemeAccents(activity)
        val txtPrimary = ContextCompat.getColor(activity, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(activity, R.color.text_secondary)
        val darkText = ContextCompat.getColor(activity, R.color.bg_primary)
        val subtleStroke = ContextCompat.getColor(activity, R.color.stroke_subtle)
        val amber = ContextCompat.getColor(activity, R.color.accent_amber)
        val red = ContextCompat.getColor(activity, R.color.accent_red)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (16 * density).toInt(),
                (12 * density).toInt(),
                (16 * density).toInt(),
                (8 * density).toInt()
            )
        }

        val tvHint = TextView(activity).apply {
            text = "Pega un enlace web (https://...), dominio o lista de hosts. Detecta Cloudflare, CloudFront, Fastly, Akamai, Google y subdominios."
            textSize = 12f
            setTextColor(txtSecondary)
            setPadding(0, 0, 0, (8 * density).toInt())
        }

        val etInput = EditText(activity).apply {
            hint = "Ej: https://mioperadora.com  o  host1.com, host2.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 2
            maxLines = 4
            setTextColor(txtPrimary)
            setHintTextColor(txtSecondary)
            textSize = 13.5f
            isFocusable = true
            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * density
                setColor(ContextCompat.getColor(activity, R.color.bg_input))
                setStroke((1 * density).toInt(), withAlpha(primaryAccent, 100))
            }
        }

        val etProxy = EditText(activity).apply {
            hint = "Proxy opcional (ej: 104.16.x.x:80) — vacío = directo"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            maxLines = 1
            setTextColor(txtPrimary)
            setHintTextColor(txtSecondary)
            textSize = 12.5f
            isFocusable = true
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * density).toInt() }
            background = GradientDrawable().apply {
                cornerRadius = 12f * density
                setColor(ContextCompat.getColor(activity, R.color.bg_input))
                setStroke((1 * density).toInt(), subtleStroke)
            }
        }

        val swDiscover = MaterialSwitch(activity).apply {
            text = "Extraer enlaces de la web y buscar subdominios"
            isChecked = true
            isFocusable = true
            setTextColor(txtPrimary)
            textSize = 12.5f
            setPadding(0, (6 * density).toInt(), 0, (4 * density).toInt())
        }

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * density).toInt() }
        }

        val btnScan = MaterialButton(activity).apply {
            text = "Analizar Hosts"
            isFocusable = true
            backgroundTintList = ColorStateList.valueOf(primaryAccent)
            setTextColor(darkText)
            setIconResource(R.drawable.ic_bolt)
            iconTint = ColorStateList.valueOf(darkText)
            iconSize = (16 * density).toInt()
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginEnd = (6 * density).toInt()
            }
        }

        val btnCopyCdn = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Copiar CDN"
            isFocusable = true
            setTextColor(secondaryAccent)
            setIconResource(R.drawable.ic_copy)
            iconTint = ColorStateList.valueOf(secondaryAccent)
            iconSize = (15 * density).toInt()
            setStrokeColor(ColorStateList.valueOf(withAlpha(secondaryAccent, 120)))
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        actionRow.addView(btnScan)
        actionRow.addView(btnCopyCdn)

        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
            progressTintList = ColorStateList.valueOf(primaryAccent)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (4 * density).toInt() }
        }

        val tvSummary = TextView(activity).apply {
            text = "Listo para escanear hosts y detectar CDN."
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryAccent)
            setPadding(0, 0, 0, (6 * density).toInt())
        }

        val hsvFilters = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * density).toInt() }
        }
        val llFilters = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        hsvFilters.addView(llFilters)

        val scrollResults = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.40).toInt()
            )
        }
        val llResults = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollResults.addView(llResults)

        root.addView(tvHint)
        root.addView(etInput)
        root.addView(etProxy)
        root.addView(swDiscover)
        root.addView(actionRow)
        root.addView(progress)
        root.addView(tvSummary)
        root.addView(hsvFilters)
        root.addView(scrollResults)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Buscador Pro de Host & CDN")
            .setView(root)
            .setNegativeButton("Cerrar", null)
            .create()

        val allResults = mutableListOf<HostCheckerHelper.HostCheckResult>()
        var currentFilter = HostFilterMode.ALL
        var scanJob: Job? = null

        val canEditServer = !currentConfig.lockServerAndProxy && !currentConfig.usePanelMode
        val canEditProxy = (!currentConfig.lockServerAndProxy || currentConfig.unlockProxy) && !currentConfig.usePanelMode

        fun providerColor(provider: HostCheckerHelper.CdnProvider): Int {
            return when (provider) {
                HostCheckerHelper.CdnProvider.CLOUDFLARE -> Color.parseColor("#FF9F1C")
                HostCheckerHelper.CdnProvider.CLOUDFRONT -> Color.parseColor("#00F0FF")
                HostCheckerHelper.CdnProvider.FASTLY -> Color.parseColor("#FF3366")
                HostCheckerHelper.CdnProvider.AKAMAI -> Color.parseColor("#38BDF8")
                HostCheckerHelper.CdnProvider.GOOGLE -> Color.parseColor("#00FFA3")
                HostCheckerHelper.CdnProvider.AZURE -> Color.parseColor("#60A5FA")
                HostCheckerHelper.CdnProvider.BUNNY -> Color.parseColor("#FBBF24")
                HostCheckerHelper.CdnProvider.DIRECT -> Color.parseColor("#94A3B8")
                HostCheckerHelper.CdnProvider.UNRESOLVED -> red
            }
        }

        fun filteredList(): List<HostCheckerHelper.HostCheckResult> {
            val base = when (currentFilter) {
                HostFilterMode.ALL -> allResults
                HostFilterMode.CDN -> allResults.filter { it.isCdnMatch }
                HostFilterMode.CLOUDFLARE -> allResults.filter { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFLARE }
                HostFilterMode.CLOUDFRONT -> allResults.filter { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFRONT }
                HostFilterMode.ALIVE -> allResults.filter { it.isReachable }
            }
            return base.sortedWith(
                compareByDescending<HostCheckerHelper.HostCheckResult> { it.isCdnMatch }
                    .thenByDescending { it.isReachable }
                    .thenBy { if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE }
            )
        }

        fun renderFiltersAndCards() {
            llFilters.removeAllViews()
            val cfCount = allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFLARE }
            val cfrontCount = allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFRONT }
            val cdnCount = allResults.count { it.isCdnMatch }
            val aliveCount = allResults.count { it.isReachable }

            val filterItems = listOf(
                HostFilterMode.ALL to "Todos (${allResults.size})",
                HostFilterMode.CDN to "CDN ($cdnCount)",
                HostFilterMode.CLOUDFLARE to "Cloudflare ($cfCount)",
                HostFilterMode.CLOUDFRONT to "CloudFront ($cfrontCount)",
                HostFilterMode.ALIVE to "Activos ($aliveCount)"
            )

            for ((mode, label) in filterItems) {
                val selected = mode == currentFilter
                val pill = TextView(activity).apply {
                    text = label
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    isFocusable = true
                    isClickable = true
                    setTextColor(if (selected) darkText else txtPrimary)
                    setPadding((11 * density).toInt(), (5 * density).toInt(), (11 * density).toInt(), (5 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = (6 * density).toInt() }
                    background = GradientDrawable().apply {
                        cornerRadius = 50f * density
                        setColor(if (selected) primaryAccent else Color.parseColor("#0C1528"))
                        setStroke((1 * density).toInt(), if (selected) primaryAccent else subtleStroke)
                    }
                    setOnClickListener {
                        currentFilter = mode
                        renderFiltersAndCards()
                    }
                }
                llFilters.addView(pill)
            }

            llResults.removeAllViews()
            val list = filteredList()
            if (list.isEmpty()) {
                val empty = TextView(activity).apply {
                    text = if (allResults.isEmpty()) {
                        "Ingresa un enlace o dominio arriba y toca 'Analizar Hosts'."
                    } else {
                        "No hay resultados en este filtro."
                    }
                    textSize = 12.5f
                    setTextColor(txtSecondary)
                    gravity = Gravity.CENTER
                    setPadding(0, (24 * density).toInt(), 0, (24 * density).toInt())
                }
                llResults.addView(empty)
                return
            }

            for (res in list) {
                val pColor = providerColor(res.cdnProvider)
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    isFocusable = true
                    isClickable = true
                    setPadding((11 * density).toInt(), (9 * density).toInt(), (11 * density).toInt(), (9 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                    background = GradientDrawable().apply {
                        cornerRadius = 13f * density
                        setColor(if (res.isCdnMatch) withAlpha(pColor, 20) else Color.parseColor("#0B1222"))
                        setStroke((1.2f * density).toInt(), if (res.isCdnMatch) withAlpha(pColor, 150) else subtleStroke)
                    }
                }

                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val tvHost = TextView(activity).apply {
                    text = res.host
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(txtPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val tvCdnBadge = TextView(activity).apply {
                    text = res.cdnProvider.displayName
                    textSize = 10.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(darkText)
                    setPadding((8 * density).toInt(), (3 * density).toInt(), (8 * density).toInt(), (3 * density).toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = 50f * density
                        setColor(pColor)
                    }
                }

                topRow.addView(tvHost)
                topRow.addView(tvCdnBadge)

                val metaText = buildString {
                    if (res.primaryIp.isNotBlank()) append("IP: ${res.primaryIp}")
                    if (res.latencyMs > 0L) {
                        if (isNotEmpty()) append("  •  ")
                        append("${res.latencyMs} ms")
                    }
                    if (isNotEmpty()) append("  •  ")
                    append(res.bestStatusText())
                }
                val tvMeta = TextView(activity).apply {
                    text = metaText
                    textSize = 11.5f
                    setTextColor(if (res.isReachable) secondaryAccent else amber)
                    setPadding(0, (3 * density).toInt(), 0, 0)
                }

                val subInfo = buildString {
                    append(res.cdnReason)
                    if (res.reverseDns.isNotBlank()) append(" • PTR: ${res.reverseDns}")
                }
                val tvReason = TextView(activity).apply {
                    text = subInfo
                    textSize = 11f
                    setTextColor(txtSecondary)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, (6 * density).toInt(), 0, 0)
                }

                fun miniBtn(label: String, tint: Int, onClick: () -> Unit): TextView {
                    return TextView(activity).apply {
                        text = label
                        textSize = 11f
                        typeface = Typeface.DEFAULT_BOLD
                        isFocusable = true
                        isClickable = true
                        setTextColor(tint)
                        setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = (6 * density).toInt() }
                        background = GradientDrawable().apply {
                            cornerRadius = 8f * density
                            setColor(withAlpha(tint, 24))
                            setStroke((1f * density).toInt(), withAlpha(tint, 120))
                        }
                        setOnClickListener { onClick() }
                    }
                }

                btnRow.addView(miniBtn("Copiar", primaryAccent) {
                    copyTextWithToast(activity, "Host HC YONI", res.host, "Copiado: ${res.host}")
                })

                if (canEditServer) {
                    btnRow.addView(miniBtn("Usar SNI", secondaryAccent) {
                        onApplyHost(res.host, res.recommendedPort(), true)
                        dialog.dismiss()
                    })
                }
                if (canEditProxy) {
                    btnRow.addView(miniBtn("Usar Proxy", amber) {
                        onApplyHost(res.host, if (res.httpStatus > 0) 80 else res.recommendedPort(), false)
                        dialog.dismiss()
                    })
                }
                btnRow.addView(miniBtn("Detalles", txtPrimary) {
                    val details = buildString {
                        append("Host: ${res.host}\n")
                        append("CDN: ${res.cdnProvider.displayName} (${res.cdnReason})\n")
                        if (res.resolvedIps.isNotEmpty()) append("IPs: ${res.resolvedIps.joinToString(", ")}\n")
                        if (res.reverseDns.isNotBlank()) append("PTR: ${res.reverseDns}\n")
                        if (res.httpsStatusLine.isNotBlank()) append("HTTPS: ${res.httpsStatusLine}\n")
                        if (res.httpStatusLine.isNotBlank()) append("HTTP: ${res.httpStatusLine}\n")
                        if (res.tlsInfo.isNotBlank()) append("TLS/Cert: ${res.tlsInfo}\n")
                        if (res.headersPreview.isNotBlank()) append("\nCabeceras:\n${res.headersPreview}")
                    }
                    showDialogTvReady(
                        activity,
                        MaterialAlertDialogBuilder(activity)
                            .setTitle("Inspector de Host")
                            .setMessage(details.trim())
                            .setPositiveButton("Copiar Host") { _, _ ->
                                copyTextWithToast(activity, "Host", res.host, "Copiado: ${res.host}")
                            }
                            .setNegativeButton("Cerrar", null)
                    )
                })

                card.addView(topRow)
                card.addView(tvMeta)
                card.addView(tvReason)
                card.addView(btnRow)
                llResults.addView(card)
            }
            TvModeHelper.prepareInteractiveHierarchy(llResults, ConfigStore.isTvModeEnabled(activity))
        }

        renderFiltersAndCards()

        btnCopyCdn.setOnClickListener {
            val cdnHosts = allResults.filter { it.isCdnMatch }.map { it.host }.distinct()
            if (cdnHosts.isEmpty()) {
                Toast.makeText(activity, "No hay hosts de CDN detectados todavía", Toast.LENGTH_SHORT).show()
            } else {
                copyTextWithToast(
                    activity,
                    "Hosts CDN HC YONI",
                    cdnHosts.joinToString("\n"),
                    "Copiados ${cdnHosts.size} hosts CDN"
                )
            }
        }

        btnScan.setOnClickListener {
            if (scanJob?.isActive == true) {
                scanJob?.cancel()
                btnScan.text = "Analizar Hosts"
                progress.visibility = View.GONE
                tvSummary.text = "Análisis detenido (${allResults.size} analizados)."
                return@setOnClickListener
            }

            val rawInput = etInput.text?.toString()?.trim().orEmpty()
            if (rawInput.isEmpty()) {
                Toast.makeText(activity, "Escribe un enlace, dominio o lista de hosts", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val proxyRaw = etProxy.text?.toString()?.trim().orEmpty()
            val proxyHost = proxyRaw.substringBefore(':').trim()
            val proxyPort = proxyRaw.substringAfter(':', "80").toIntOrNull()?.coerceIn(1, 65535) ?: 80

            allResults.clear()
            currentFilter = HostFilterMode.ALL
            renderFiltersAndCards()

            btnScan.text = "Detener"
            progress.visibility = View.VISIBLE
            progress.isIndeterminate = true
            tvSummary.text = "Buscando y extrayendo hosts..."

            scanJob = activity.lifecycleScope.launch {
                try {
                    val discoveredHosts = if (swDiscover.isChecked) {
                        HostCheckerHelper.discoverHostsFromInput(rawInput, includeSubdomainDiscovery = true) { status ->
                            activity.runOnUiThread {
                                if (dialog.isShowing) tvSummary.text = status
                            }
                        }
                    } else {
                        HostCheckerHelper.parseDirectTargets(rawInput).map { it.first }
                    }

                    val directMap = HostCheckerHelper.parseDirectTargets(rawInput).toMap()
                    val targets = discoveredHosts.map { h -> h to directMap[h] }

                    if (targets.isEmpty()) {
                        progress.visibility = View.GONE
                        btnScan.text = "Analizar Hosts"
                        tvSummary.text = "No se encontraron hosts válidos en la entrada."
                        return@launch
                    }

                    progress.isIndeterminate = false
                    progress.max = targets.size
                    progress.progress = 0
                    tvSummary.text = "Analizando 0/${targets.size} hosts..."

                    HostCheckerHelper.scanHosts(
                        targets = targets,
                        proxyHost = proxyHost,
                        proxyPort = proxyPort,
                        concurrency = 8
                    ) { done, total, res ->
                        activity.runOnUiThread {
                            if (!dialog.isShowing) return@runOnUiThread
                            allResults.add(res)
                            progress.progress = done
                            val cf = allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFLARE }
                            val cfront = allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFRONT }
                            val others = allResults.count {
                                it.isCdnMatch &&
                                    it.cdnProvider != HostCheckerHelper.CdnProvider.CLOUDFLARE &&
                                    it.cdnProvider != HostCheckerHelper.CdnProvider.CLOUDFRONT
                            }
                            tvSummary.text = "Progreso $done/$total • CF: $cf • CFront: $cfront • Otros CDN: $others"
                            renderFiltersAndCards()
                        }
                    }

                    progress.visibility = View.GONE
                    btnScan.text = "Analizar Hosts"
                } catch (_: CancellationException) {
                } catch (e: Exception) {
                    progress.visibility = View.GONE
                    btnScan.text = "Analizar Hosts"
                    tvSummary.text = "Error: ${e.message ?: "fallo de análisis"}"
                }
            }
        }

        dialog.setOnDismissListener { scanJob?.cancel() }
        dialog.show()
        TvModeHelper.enhanceDialog(activity, dialog)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun configureBannerWebView(webView: WebView, context: Context) {
        webView.setBackgroundColor(Color.TRANSPARENT)
        webView.isNestedScrollingEnabled = true
        webView.isVerticalScrollBarEnabled = true
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        webView.settings.apply {
            javaScriptEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            loadsImagesAutomatically = true
            useWideViewPort = false
            loadWithOverviewMode = false
        }

        var downX = 0f
        var downY = 0f
        webView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (dx > dy * 1.35f && dx > 24f) {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    } else {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                view?.post { view.requestLayout() }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
                if (scheme == "http" || scheme == "https" || scheme == "whatsapp" || scheme == "tg") {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    } catch (_: Exception) {
                        Toast.makeText(context, "No se encontró aplicación para abrir el enlace", Toast.LENGTH_SHORT).show()
                    }
                }
                return true
            }
        }
    }

    fun renderHtmlIntoWebView(webView: WebView, rawContent: String) {
        val bodyHtml = if (rawContent.contains("<") && rawContent.contains(">")) {
            rawContent
        } else {
            val escaped = TextUtils.htmlEncode(rawContent).replace("\n", "<br>")
            val linked = escaped.replace(Regex("(https?://[^\\s<]+)"), "<a href=\"$1\">$1</a>")
            "<p align=\"center\">$linked</p>"
        }

        val doc = """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0">
            <style>
              * {
                max-width: 100% !important;
                box-sizing: border-box;
                overflow-wrap: anywhere;
                word-wrap: break-word;
              }
              html, body {
                margin: 0;
                padding: 8px 6px 24px 6px;
                background: transparent;
                color: #F8FAFC;
                font-family: sans-serif;
                font-size: 13px;
                line-height: 1.45;
              }
              hr {
                border: none;
                border-top: 1px solid #28354E;
                margin: 10px 0;
              }
              a {
                color: #00F0FF;
                text-decoration: none;
              }
            </style>
            </head>
            <body>$bodyHtml</body>
            </html>
        """.trimIndent()

        webView.onResume()
        webView.scrollTo(0, 0)
        webView.loadDataWithBaseURL(null, doc, "text/html", "UTF-8", null)
    }

    fun showBannerPreviewDialog(context: Context, rawBanner: String) {
        val content = rawBanner.trim()
        if (content.isEmpty()) {
            Toast.makeText(
                context,
                "Escribe primero un texto o código HTML para ver la demostración",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val density = context.resources.displayMetrics.density
        val (primaryAccent, _) = resolveThemeAccents(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (14 * density).toInt(),
                (12 * density).toInt(),
                (14 * density).toInt(),
                (8 * density).toInt()
            )
        }

        val tvTitle = TextView(context).apply {
            text = "VISTA PREVIA DEL BANNER"
            textSize = 12f
            letterSpacing = 0.06f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(primaryAccent)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_bell, 0, 0, 0)
            compoundDrawablePadding = (6 * density).toInt()
            setPadding(0, 0, 0, (8 * density).toInt())
        }

        val frame = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_cyber_banner_frame)
            setPadding(
                (8 * density).toInt(),
                (8 * density).toInt(),
                (8 * density).toInt(),
                (8 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.50).toInt()
            )
        }

        val wv = WebView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        configureBannerWebView(wv, context)
        renderHtmlIntoWebView(wv, content)

        wv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                try {
                    wv.stopLoading()
                    wv.destroy()
                } catch (_: Exception) {
                }
            }
        })

        frame.addView(wv)
        root.addView(tvTitle)
        root.addView(frame)

        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Demostración del Banner")
                .setView(root)
                .setPositiveButton("Volver a editar", null)
        )
    }

    fun showEncryptedSaveDialog(
        activity: AppCompatActivity,
        baseConfig: VpnConfig,
        myHwid: String,
        onReadyToExport: (filename: String, configToSave: VpnConfig, filePassword: String) -> Unit
    ) {
        if (baseConfig.hasAnyLock()) {
            showDialogTvReady(
                activity,
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Archivo protegido")
                    .setMessage("Esta configuración fue bloqueada por su creador y no se puede re-exportar. Usa el botón Borrar Configuración para crear una nueva desde cero.")
                    .setPositiveButton("Entendido", null)
            )
            return
        }

        val dlg = DialogSaveConfigBinding.inflate(activity.layoutInflater)
        val defaultName = baseConfig.profileName
            .ifBlank { "hc-yoni-server" }
            .replace(Regex("[^a-zA-Z0-9_-]"), "_")
        dlg.etSaveFilename.setText(defaultName)

        val rememberedCreator = baseConfig.creatorTag
            .ifBlank { ConfigStore.loadLastCreatorTag(activity) }
            .ifBlank { "by: Yoni Gómez" }
        dlg.etSaveCreatorTag.setText(rememberedCreator)

        val rememberedNote = baseConfig.configNote.ifBlank { ConfigStore.loadLastCreatorBanner(activity) }
        if (rememberedNote.isNotBlank()) {
            dlg.cbShowNote.isChecked = true
            dlg.tilSaveNote.visibility = View.VISIBLE
            dlg.btnPreviewBanner.visibility = View.VISIBLE
            dlg.etSaveNote.setText(rememberedNote)
        }

        val workingFallbacks = baseConfig.fallbackMethods.toMutableList()
        val density = activity.resources.displayMetrics.density
        val (primaryAccent, _) = resolveThemeAccents(activity)

        val btnManageFallbacks = MaterialButton(
            activity,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            isFocusable = true
            setTextColor(primaryAccent)
            setIconResource(R.drawable.ic_cloud_server)
            iconTint = ColorStateList.valueOf(primaryAccent)
            iconSize = (16 * density).toInt()
            setStrokeColor(ColorStateList.valueOf(withAlpha(primaryAccent, 110)))
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (6 * density).toInt()
                bottomMargin = (4 * density).toInt()
            }
        }

        fun updateFallbackBtnLabel() {
            btnManageFallbacks.text = if (workingFallbacks.isEmpty()) {
                "⚡ Agregar Métodos de Respaldo (Failover)"
            } else {
                "⚡ Métodos de Respaldo activos: ${workingFallbacks.size} (+1 principal)"
            }
        }
        updateFallbackBtnLabel()

        btnManageFallbacks.setOnClickListener {
            showBackupMethodsDialog(activity, baseConfig, workingFallbacks) {
                updateFallbackBtnLabel()
            }
        }

        val innerLayout = dlg.root.getChildAt(0) as? LinearLayout
        if (innerLayout != null) {
            val idx = (innerLayout.indexOfChild(dlg.cbUnlockProxy) + 1).coerceAtLeast(0)
            innerLayout.addView(btnManageFallbacks, idx)
        }

        var chosenExpiryMs = 0L
        val dateFmt = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())

        fun refreshLockModeExtras(checkedId: Int) {
            val isKeepUserPass = checkedId == R.id.rbLockKeepUserPass
            val isPayloadOnly = checkedId == R.id.rbLockPayloadOnly

            dlg.cbClearCredsOnExport.visibility = if (isKeepUserPass) View.VISIBLE else View.GONE
            if (isPayloadOnly) {
                dlg.cbUnlockProxy.isChecked = false
                dlg.cbUnlockProxy.isEnabled = false
                dlg.cbUnlockProxy.alpha = 0.55f
            } else {
                dlg.cbUnlockProxy.isEnabled = true
                dlg.cbUnlockProxy.alpha = 1.0f
            }
        }

        refreshLockModeExtras(dlg.rgLockMode.checkedRadioButtonId)
        dlg.rgLockMode.setOnCheckedChangeListener { _, checkedId ->
            refreshLockModeExtras(checkedId)
        }

        dlg.cbLockHwid.setOnCheckedChangeListener { _, checked ->
            dlg.tilSaveTargetHwid.visibility = if (checked) View.VISIBLE else View.GONE
            if (checked && dlg.etSaveTargetHwid.text.isNullOrBlank()) {
                dlg.etSaveTargetHwid.setText(myHwid)
            }
        }

        dlg.cbLockExpired.setOnCheckedChangeListener { _, checked ->
            dlg.btnPickExpiryDate.visibility = if (checked) View.VISIBLE else View.GONE
            if (!checked) {
                chosenExpiryMs = 0L
                dlg.btnPickExpiryDate.text = "Elegir fecha de vencimiento"
            }
        }

        dlg.btnPickExpiryDate.setOnClickListener {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, 7) }
            DatePickerDialog(
                activity,
                { _, year, month, day ->
                    val picked = Calendar.getInstance().apply {
                        set(year, month, day, 23, 59, 59)
                    }
                    chosenExpiryMs = picked.timeInMillis
                    dlg.btnPickExpiryDate.text = "Expira: ${dateFmt.format(Date(chosenExpiryMs))}"
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH)
            ).apply {
                datePicker.minDate = System.currentTimeMillis()
            }.show()
        }

        dlg.cbUseFilePassword.setOnCheckedChangeListener { _, checked ->
            dlg.tilSaveFilePassword.visibility = if (checked) View.VISIBLE else View.GONE
        }

        dlg.cbShowNote.setOnCheckedChangeListener { _, checked ->
            dlg.tilSaveNote.visibility = if (checked) View.VISIBLE else View.GONE
            dlg.btnPreviewBanner.visibility = if (checked) View.VISIBLE else View.GONE
        }

        dlg.btnPreviewBanner.setOnClickListener {
            showBannerPreviewDialog(activity, dlg.etSaveNote.text?.toString().orEmpty())
        }

        showDialogTvReady(
            activity,
            MaterialAlertDialogBuilder(activity)
                .setTitle("Guardar Archivo Encriptado (.yoni)")
                .setView(dlg.root)
                .setPositiveButton("Guardar") { _, _ ->
                    val rawName = dlg.etSaveFilename.text?.toString()?.trim().orEmpty().ifBlank { "hc-yoni" }
                    val cleanName = if (rawName.endsWith(".yoni", ignoreCase = true)) rawName else "$rawName.yoni"

                    val modeId = dlg.rgLockMode.checkedRadioButtonId
                    val authWithHwid = modeId == R.id.rbLockHwidAuth
                    val lockPayload = true
                    val lockServer = modeId != R.id.rbLockPayloadOnly
                    val unlockProxy = lockServer && dlg.cbUnlockProxy.isChecked
                    val lockCreds = (modeId == R.id.rbLockAll) || authWithHwid
                    val clearCredsForClient = (modeId == R.id.rbLockKeepUserPass) && dlg.cbClearCredsOnExport.isChecked
                    val allowWifi = dlg.cbAllowWifiShare.isChecked

                    val targetHwid = if (dlg.cbLockHwid.isChecked) {
                        dlg.etSaveTargetHwid.text?.toString()?.trim().orEmpty()
                    } else {
                        ""
                    }

                    val expiry = if (dlg.cbLockExpired.isChecked) {
                        if (chosenExpiryMs > 0L) chosenExpiryMs else (System.currentTimeMillis() + 7L * 86_400_000L)
                    } else {
                        0L
                    }

                    val filePass = if (dlg.cbUseFilePassword.isChecked) {
                        dlg.etSaveFilePassword.text?.toString().orEmpty()
                    } else {
                        ""
                    }

                    val creatorTag = dlg.etSaveCreatorTag.text?.toString()?.trim().orEmpty()
                        .ifBlank { "by: Yoni Gómez" }
                    ConfigStore.saveLastCreatorTag(activity, creatorTag)

                    val note = if (dlg.cbShowNote.isChecked) {
                        dlg.etSaveNote.text?.toString()?.trim().orEmpty()
                    } else {
                        ""
                    }
                    if (dlg.cbShowNote.isChecked) {
                        ConfigStore.saveLastCreatorBanner(activity, note)
                    }

                    val secured = baseConfig.copy(
                        usePanelMode = false,
                        selectedPanelServerId = "",
                        fallbackMethods = workingFallbacks.toList(),
                        username = if (authWithHwid || clearCredsForClient) "" else baseConfig.username,
                        password = if (authWithHwid || clearCredsForClient) "" else baseConfig.password,
                        privateKey = if (authWithHwid || clearCredsForClient) "" else baseConfig.privateKey,
                        useHwidWhenEmpty = true,
                        forceHwidAuth = authWithHwid,
                        allowWifiShare = allowWifi,
                        wifiShareEnabled = if (allowWifi) baseConfig.wifiShareEnabled else false,
                        lockPayload = lockPayload,
                        lockServerAndProxy = lockServer,
                        unlockProxy = unlockProxy,
                        lockCredentials = lockCreds,
                        mobileDataOnly = dlg.cbMobileDataOnly.isChecked,
                        blockRoot = dlg.cbBlockRoot.isChecked,
                        lockedHwid = targetHwid,
                        expiryDateMillis = expiry,
                        configNote = note,
                        creatorTag = creatorTag,
                        hideServerBanner = dlg.cbHideServerBanner.isChecked
                    )
                    onReadyToExport(cleanName, secured, filePass)
                }
                .setNegativeButton("Cancelar", null)
        )
    }

    private fun showBackupMethodsDialog(
        context: Context,
        baseConfig: VpnConfig,
        workingFallbacks: MutableList<ServerMethodConfig>,
        onChanged: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val (primaryAccent, secondaryAccent) = resolveThemeAccents(context)
        val txtPrimary = ContextCompat.getColor(context, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(context, R.color.text_secondary)
        val red = ContextCompat.getColor(context, R.color.accent_red)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * density).toInt(), (12 * density).toInt(), (18 * density).toInt(), (8 * density).toInt())
        }
        val tvInfo = TextView(context).apply {
            text = "Método 1 (Principal): ${baseConfig.sshHost}:${baseConfig.sshPort}" +
                if (baseConfig.proxyHost.isNotBlank()) " vía ${baseConfig.proxyHost}:${baseConfig.proxyPort}" else ""
            textSize = 12f
            setTextColor(secondaryAccent)
            setPadding(0, 0, 0, (10 * density).toInt())
        }
        val listContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val btnAdd = MaterialButton(context).apply {
            text = "+ Añadir Método de Respaldo"
            isFocusable = true
            backgroundTintList = ColorStateList.valueOf(primaryAccent)
            setTextColor(ContextCompat.getColor(context, R.color.bg_primary))
            cornerRadius = (12 * density).toInt()
        }

        fun refreshList() {
            listContainer.removeAllViews()
            if (workingFallbacks.isEmpty()) {
                listContainer.addView(TextView(context).apply {
                    text = "Sin métodos de respaldo todavía. Si falla el Método 1, la app cambiará automáticamente al 2, 3, etc."
                    textSize = 12f
                    setTextColor(txtSecondary)
                    setPadding(0, 0, 0, (10 * density).toInt())
                })
                return
            }
            workingFallbacks.forEachIndexed { idx, m ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                    background = GradientDrawable().apply {
                        cornerRadius = 10f * density
                        setColor(Color.parseColor("#0B1426"))
                        setStroke((1 * density).toInt(), withAlpha(primaryAccent, 95))
                    }
                }
                val info = TextView(context).apply {
                    val label = m.label.ifBlank { "Método ${idx + 2}" }
                    val via = if (m.proxyHost.isNotBlank()) " • Proxy ${m.proxyHost}:${m.proxyPort}" else ""
                    val tls = if (m.useTls) " • SSL" else ""
                    text = "$label\n${m.sshHost}:${m.sshPort}$via$tls"
                    textSize = 12f
                    setTextColor(txtPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val btnDel = TextView(context).apply {
                    text = "Quitar"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    isFocusable = true
                    isClickable = true
                    setTextColor(red)
                    setPadding((10 * density).toInt(), (6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt())
                    setOnClickListener {
                        workingFallbacks.removeAt(idx)
                        onChanged()
                        refreshList()
                    }
                }
                row.addView(info)
                row.addView(btnDel)
                listContainer.addView(row)
            }
        }

        btnAdd.setOnClickListener {
            val nextNum = workingFallbacks.size + 2
            val scroll = ScrollView(context)
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(40, 20, 40, 8)
            }
            val etLabel = EditText(context).apply { hint = "Nombre (ej: Método $nextNum - Respaldo)"; setText("Método $nextNum") }
            val etSshHost = EditText(context).apply { hint = "Host / IP SSH"; setText(baseConfig.sshHost) }
            val etSshPort = EditText(context).apply { hint = "Puerto SSH"; inputType = InputType.TYPE_CLASS_NUMBER; setText(baseConfig.sshPort.toString()) }
            val etProxyHost = EditText(context).apply { hint = "Proxy HTTP (opcional)"; setText(baseConfig.proxyHost) }
            val etProxyPort = EditText(context).apply { hint = "Puerto Proxy"; inputType = InputType.TYPE_CLASS_NUMBER; setText(baseConfig.proxyPort.toString()) }
            val swTls = MaterialSwitch(context).apply { text = "Usar SSL/TLS (SNI)"; isChecked = baseConfig.useTls }
            val etSni = EditText(context).apply { hint = "SNI / Bug Host (opcional)"; setText(baseConfig.sniHost) }
            val etPayload = EditText(context).apply {
                hint = "Payload HTTP"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 3
                setText(baseConfig.payload)
            }
            listOf(etLabel, etSshHost, etSshPort, etProxyHost, etProxyPort, swTls, etSni, etPayload).forEach { box.addView(it) }
            scroll.addView(box)

            showDialogTvReady(
                context,
                MaterialAlertDialogBuilder(context)
                    .setTitle("Nuevo Método de Respaldo")
                    .setView(scroll)
                    .setPositiveButton("Agregar") { _, _ ->
                        val host = etSshHost.text?.toString()?.trim().orEmpty()
                        if (host.isNotEmpty()) {
                            workingFallbacks.add(
                                ServerMethodConfig(
                                    label = etLabel.text?.toString()?.trim().orEmpty().ifBlank { "Método $nextNum" },
                                    sshHost = host,
                                    sshPort = etSshPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
                                    proxyHost = etProxyHost.text?.toString()?.trim().orEmpty(),
                                    proxyPort = etProxyPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 80,
                                    useTls = swTls.isChecked,
                                    sniHost = etSni.text?.toString()?.trim().orEmpty(),
                                    payload = etPayload.text?.toString().orEmpty(),
                                    udpgwPort = baseConfig.udpgwPort
                                )
                            )
                            onChanged()
                            refreshList()
                        }
                    }
                    .setNegativeButton("Cancelar", null)
            )
        }

        refreshList()
        root.addView(tvInfo)
        root.addView(listContainer)
        root.addView(btnAdd)

        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Métodos de Respaldo (Failover)")
                .setView(ScrollView(context).apply { addView(root) })
                .setPositiveButton("Listo", null)
        )
    }

    fun saveYoniToHcYoniFolder(
        context: Context,
        fileName: String,
        configToSave: VpnConfig,
        filePassword: String
    ): SavedFileResult {
        val encryptedText = SecurityAndDeviceHelper.encryptYoniConfig(configToSave, filePassword)
        val bytes = encryptedText.toByteArray(Charsets.UTF_8)

        val shareDir = File(context.filesDir, "shared_yoni").apply { mkdirs() }
        val shareFile = File(shareDir, fileName)
        shareFile.writeBytes(bytes)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val relPath = Environment.DIRECTORY_DOWNLOADS + "/HC YONI"
            try {
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                    arrayOf(fileName, "%HC YONI%"),
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        val existingUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        resolver.delete(existingUri, null, null)
                    }
                }
            } catch (_: Exception) {
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("No se pudo crear el archivo en Download/HC YONI")

            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IllegalStateException("No se pudo escribir en Download/HC YONI")

            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            return SavedFileResult("Download/HC YONI/$fileName", shareFile)
        } else {
            val hasPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED

            val targetDir = if (hasPerm) {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "HC YONI")
            } else {
                File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "HC YONI")
            }
            targetDir.mkdirs()
            val outFile = File(targetDir, fileName)
            outFile.writeBytes(bytes)
            val label = if (hasPerm) "Download/HC YONI/$fileName" else outFile.absolutePath
            return SavedFileResult(label, outFile)
        }
    }

    fun showSavedSuccessDialog(
        context: Context,
        result: SavedFileResult,
        onSaveOtherFolder: () -> Unit
    ) {
        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Servidor Guardado")
                .setMessage(
                    "Guardado en tu carpeta:\n${result.displayPath}\n\n" +
                        "Puedes enviarlo por WhatsApp ahora mismo o encontrarlo en Descargas → HC YONI."
                )
                .setPositiveButton("Compartir (WhatsApp)") { _, _ ->
                    shareYoniFile(context, result.shareFile)
                }
                .setNeutralButton("Otra carpeta") { _, _ ->
                    onSaveOtherFolder()
                }
                .setNegativeButton("Cerrar", null)
        )
    }

    fun shareYoniFile(context: Context, file: File) {
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Enviar servidor ${file.name}"))
        } catch (e: Exception) {
            Toast.makeText(context, "No se pudo compartir: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun showWifiShareDialog(
        context: Context,
        current: VpnConfig,
        onCopyProxyAddr: (String) -> Unit,
        onSave: (enabled: Boolean, port: Int) -> Unit
    ) {
        if (!current.allowWifiShare) {
            showDialogTvReady(
                context,
                MaterialAlertDialogBuilder(context)
                    .setTitle("Pasar Wi-Fi (Hotspot)")
                    .setMessage("Esta función fue bloqueada por el creador del servidor.")
                    .setPositiveButton("Entendido", null)
            )
            return
        }

        val lanIp = WifiShareProxyServer.detectHotspotIpAddress()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val swEnable = MaterialSwitch(context).apply {
            text = "Activar Proxy para Pasar Wi-Fi"
            isChecked = current.wifiShareEnabled
            isFocusable = true
        }
        val etPort = EditText(context).apply {
            hint = "Puerto del proxy (8080)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(current.wifiSharePort.toString())
        }
        val tvGuide = TextView(context).apply {
            setPadding(0, 18, 0, 0)
            textSize = 12.5f
            text = """
                IP detectada en tu Zona Wi-Fi: $lanIp
                Puerto: ${current.wifiSharePort}

                Nota: En Android sin Root, el otro teléfono debe poner IP y Puerto 1 sola vez (luego queda guardado en ese Wi-Fi):
                1. Activa aquí el Proxy y enciende tu Zona Wi-Fi.
                2. En el otro dispositivo: Ajustes Wi-Fi → Proxy → Manual.
                3. Servidor: $lanIp | Puerto: ${etPort.text}.
            """.trimIndent()
        }

        box.addView(swEnable)
        box.addView(etPort)
        box.addView(tvGuide)

        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Pasar Wi-Fi (Hotspot)")
                .setView(box)
                .setPositiveButton("Aplicar") { _, _ ->
                    val p = etPort.text?.toString()?.toIntOrNull()?.coerceIn(1024, 65535) ?: 8080
                    onSave(swEnable.isChecked, p)
                }
                .setNeutralButton("Copiar IP:Puerto") { _, _ ->
                    val p = etPort.text?.toString()?.toIntOrNull()?.coerceIn(1024, 65535) ?: 8080
                    onCopyProxyAddr("$lanIp:$p")
                }
                .setNegativeButton("Cancelar", null)
        )
    }

    fun showFullSettingsDialog(
        context: Context,
        current: VpnConfig,
        onApply: (updatedConfig: VpnConfig) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val (primaryAccent, secondaryAccent) = resolveThemeAccents(context)
        val amber = ContextCompat.getColor(context, R.color.accent_amber)
        val red = ContextCompat.getColor(context, R.color.accent_red)
        val txtSecondary = ContextCompat.getColor(context, R.color.text_secondary)
        val subtleStroke = ContextCompat.getColor(context, R.color.stroke_subtle)

        val scroll = ScrollView(context)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (20 * density).toInt(),
                (14 * density).toInt(),
                (20 * density).toInt(),
                (10 * density).toInt()
            )
        }

        fun sectionHeader(title: String): TextView {
            return TextView(context).apply {
                text = title
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryAccent)
                setPadding(0, (12 * density).toInt(), 0, (4 * density).toInt())
            }
        }

        val wasTvMode = ConfigStore.isTvModeEnabled(context)
        val isHardwareTv = BatteryAndSystemHelper.isTvDevice(context)
        val swTvMode = MaterialSwitch(context).apply {
            text = "Modo TV (Control Remoto / D-Pad)"
            isChecked = wasTvMode
            isFocusable = true
        }
        val tvModeDesc = TextView(context).apply {
            text = if (isHardwareTv) {
                "TV detectada automáticamente. Resalta cada apartado, prioriza Servidores del Panel y conecta automáticamente."
            } else {
                "Resalta cada apartado para control remoto, prioriza Servidores del Panel y conecta automáticamente."
            }
            textSize = 11.5f
            setTextColor(txtSecondary)
            setPadding(0, 0, 0, (6 * density).toInt())
        }

        val swUdpgw = CheckBox(context).apply {
            text = "Modo Juegos / UDP (BadVPN UDPGW)"
            isChecked = current.udpgwEnabled
            isFocusable = true
        }
        val etPort = EditText(context).apply {
            hint = "Puerto UDPGW (por defecto 7300)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(current.udpgwPort.toString())
        }
        val swDns = MaterialSwitch(context).apply {
            text = "Usar DNS personalizado (apagado = automático rápido)"
            isChecked = current.useCustomDns
            isFocusable = true
        }
        val etDns1 = EditText(context).apply {
            hint = "DNS 1 (ej: 1.1.1.1)"
            setText(current.dnsServer)
        }
        val etDns2 = EditText(context).apply {
            hint = "DNS 2 (ej: 8.8.8.8)"
            setText(current.secondaryDns)
        }
        val etKeepAlive = EditText(context).apply {
            hint = "Intervalo Ping SSH en segundos (25)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(current.keepAliveIntervalSec.toString())
        }
        val swReconnect = MaterialSwitch(context).apply {
            text = "Reconexión automática ante caídas"
            isChecked = current.autoReconnect
            isFocusable = true
        }
        val swBoot = MaterialSwitch(context).apply {
            text = "Iniciar automáticamente al encender el equipo"
            isChecked = current.autoStartOnBoot
            isFocusable = true
        }
        val swIpv6 = MaterialSwitch(context).apply {
            text = "Permitir reenvío IPv6 en el túnel"
            isChecked = current.enableIpv6
            isFocusable = true
        }

        val btnBattery = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setIconResource(R.drawable.ic_shield_lock)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * density).toInt()
            iconSize = (18 * density).toInt()
            setStrokeColor(ColorStateList.valueOf(subtleStroke))
            cornerRadius = (12 * density).toInt()
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (4 * density).toInt()
                bottomMargin = (6 * density).toInt()
            }
            setOnClickListener { showBatteryProtectionDialog(context) }
        }

        val btnPrivateDns = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setIconResource(R.drawable.ic_settings)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * density).toInt()
            iconSize = (18 * density).toInt()
            setStrokeColor(ColorStateList.valueOf(subtleStroke))
            cornerRadius = (12 * density).toInt()
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (6 * density).toInt()
            }
            setOnClickListener { BatteryAndSystemHelper.openPrivateDnsSettings(context) }
        }

        val btnAlwaysVpn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Configurar VPN siempre activa (Sistema)"
            setTextColor(primaryAccent)
            setIconResource(R.drawable.ic_lock)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * density).toInt()
            iconSize = (18 * density).toInt()
            iconTint = ColorStateList.valueOf(primaryAccent)
            setStrokeColor(ColorStateList.valueOf(subtleStroke))
            cornerRadius = (12 * density).toInt()
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { BatteryAndSystemHelper.openVpnSystemSettings(context) }
        }

        fun refreshSettingsStatusButtons() {
            val profile = BatteryAndSystemHelper.detectDeviceProfile(context)
            val okBat = profile.isIgnoringBattery && !profile.isBackgroundRestricted
            btnBattery.text = if (okBat) {
                "Optimizado (${profile.brand})"
            } else {
                "Optimizar para ${profile.brand}"
            }
            val batColor = if (okBat) secondaryAccent else amber
            btnBattery.setTextColor(batColor)
            btnBattery.iconTint = ColorStateList.valueOf(batColor)

            when (profile.privateDns.mode) {
                BatteryAndSystemHelper.PrivateDnsMode.OFF -> {
                    btnPrivateDns.text = "DNS Privado del Celular: Desactivado"
                    btnPrivateDns.setTextColor(secondaryAccent)
                    btnPrivateDns.iconTint = ColorStateList.valueOf(secondaryAccent)
                }
                BatteryAndSystemHelper.PrivateDnsMode.CUSTOM_HOSTNAME -> {
                    btnPrivateDns.text = "Desactivar DNS Privado (${profile.privateDns.hostname})"
                    btnPrivateDns.setTextColor(red)
                    btnPrivateDns.iconTint = ColorStateList.valueOf(red)
                }
                BatteryAndSystemHelper.PrivateDnsMode.AUTOMATIC -> {
                    btnPrivateDns.text = if (profile.isZteOrMotorola) {
                        "DNS Privado: Automático (Desactivar en ${profile.brand})"
                    } else {
                        "DNS Privado del Celular (Desactivar si falla)"
                    }
                    btnPrivateDns.setTextColor(amber)
                    btnPrivateDns.iconTint = ColorStateList.valueOf(amber)
                }
            }
        }

        refreshSettingsStatusButtons()

        listOf(
            sectionHeader("MODO TELEVISOR Y CONTROL REMOTO"),
            swTvMode,
            tvModeDesc,
            sectionHeader("MODO JUEGOS Y PUERTO UDP"),
            swUdpgw,
            etPort,
            sectionHeader("SERVIDORES DNS"),
            swDns,
            etDns1,
            etDns2,
            sectionHeader("ESTABILIDAD Y CONEXIÓN"),
            etKeepAlive,
            swReconnect,
            swBoot,
            swIpv6,
            sectionHeader("DETECTOR Y OPTIMIZACIÓN DEL EQUIPO"),
            btnBattery,
            btnPrivateDns,
            btnAlwaysVpn
        ).forEach { box.addView(it) }

        scroll.addView(box)
        scroll.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) scroll.post { refreshSettingsStatusButtons() }
        }

        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Ajustes de HC YONI")
                .setView(scroll)
                .setPositiveButton("Guardar") { _, _ ->
                    val tvOn = swTvMode.isChecked
                    ConfigStore.setTvModeEnabled(context, tvOn)

                    val port = etPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 7300
                    val d1 = etDns1.text?.toString()?.trim().orEmpty().ifBlank { "8.8.8.8" }
                    val d2 = etDns2.text?.toString()?.trim().orEmpty().ifBlank { "1.1.1.1" }
                    val ping = etKeepAlive.text?.toString()?.toIntOrNull()?.coerceIn(5, 120) ?: 25
                    val preferPanel = if (tvOn && !wasTvMode && !current.hasAnyLock()) {
                        true
                    } else {
                        current.usePanelMode
                    }
                    val autoBoot = if (tvOn) true else swBoot.isChecked

                    onApply(
                        current.copy(
                            usePanelMode = preferPanel,
                            udpgwEnabled = swUdpgw.isChecked,
                            udpgwPort = port,
                            useCustomDns = swDns.isChecked,
                            dnsServer = d1,
                            secondaryDns = d2,
                            keepAliveIntervalSec = ping,
                            useHwidWhenEmpty = true,
                            autoReconnect = swReconnect.isChecked,
                            autoStartOnBoot = autoBoot,
                            enableIpv6 = swIpv6.isChecked
                        )
                    )
                }
                .setNegativeButton("Cancelar", null)
        )
    }

    fun showBatteryProtectionDialog(context: Context) {
        val density = context.resources.displayMetrics.density
        val (primaryAccent, secondaryAccent) = resolveThemeAccents(context)
        val amber = ContextCompat.getColor(context, R.color.accent_amber)
        val red = ContextCompat.getColor(context, R.color.accent_red)
        val txtPrimary = ContextCompat.getColor(context, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(context, R.color.text_secondary)
        val darkText = ContextCompat.getColor(context, R.color.bg_primary)
        val subtleStroke = ContextCompat.getColor(context, R.color.stroke_subtle)

        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (18 * density).toInt(),
                (14 * density).toInt(),
                (18 * density).toInt(),
                (10 * density).toInt()
            )
        }

        val infoCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (14 * density).toInt(),
                (12 * density).toInt(),
                (14 * density).toInt(),
                (12 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * density).toInt() }
            background = GradientDrawable().apply {
                cornerRadius = 14f * density
                setColor(Color.parseColor("#0D1830"))
                setStroke((1.2f * density).toInt(), primaryAccent)
            }
        }

        val tvDeviceHeader = TextView(context).apply {
            text = "DISPOSITIVO DETECTADO"
            textSize = 11f
            letterSpacing = 0.06f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(primaryAccent)
            compoundDrawablePadding = (6 * density).toInt()
        }
        val tvDeviceName = TextView(context).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(txtPrimary)
            setPadding(0, (4 * density).toInt(), 0, (2 * density).toInt())
        }
        val tvAndroidVer = TextView(context).apply {
            textSize = 12f
            setTextColor(txtSecondary)
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        val tvStatusBattery = TextView(context).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        }
        val tvStatusDns = TextView(context).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, (4 * density).toInt(), 0, 0)
        }
        val tvStatusExtra = TextView(context).apply {
            textSize = 12f
            setPadding(0, (4 * density).toInt(), 0, 0)
            visibility = View.GONE
        }

        infoCard.addView(tvDeviceHeader)
        infoCard.addView(tvDeviceName)
        infoCard.addView(tvAndroidVer)
        infoCard.addView(tvStatusBattery)
        infoCard.addView(tvStatusDns)
        infoCard.addView(tvStatusExtra)

        val tvGuide = TextView(context).apply {
            textSize = 13f
            setTextColor(txtPrimary)
            setLineSpacing(4f, 1f)
            setPadding(0, 0, 0, (14 * density).toInt())
        }

        val btnPrimaryBattery = MaterialButton(context).apply {
            text = "1. Permitir sin restricciones de batería"
            setIconResource(R.drawable.ic_bolt)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * density).toInt()
            iconSize = (18 * density).toInt()
            iconTint = ColorStateList.valueOf(darkText)
            cornerRadius = (12 * density).toInt()
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * density).toInt() }
            setOnClickListener { BatteryAndSystemHelper.requestIgnoreBatteryOptimization(context) }
        }

        val btnPrivateDns = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Desactivar DNS Privado del Celular"
            setIconResource(R.drawable.ic_settings)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * density).toInt()
            iconSize = (18 * density).toInt()
            setStrokeColor(ColorStateList.valueOf(subtleStroke))
            cornerRadius = (12 * density).toInt()
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * density).toInt() }
            setOnClickListener { BatteryAndSystemHelper.openPrivateDnsSettings(context) }
        }

        val btnVendor = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isFocusable = true
            setTextColor(secondaryAccent)
            setIconResource(R.drawable.ic_shield_lock)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * density).toInt()
            iconSize = (18 * density).toInt()
            iconTint = ColorStateList.valueOf(secondaryAccent)
            setStrokeColor(ColorStateList.valueOf(subtleStroke))
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * density).toInt() }
            setOnClickListener { BatteryAndSystemHelper.openVendorBackgroundSettings(context) }
        }

        val btnAppBattery = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Ajustes de Batería de la App"
            isFocusable = true
            setTextColor(txtPrimary)
            setIconResource(R.drawable.ic_settings)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * density).toInt()
            iconSize = (18 * density).toInt()
            iconTint = ColorStateList.valueOf(txtPrimary)
            setStrokeColor(ColorStateList.valueOf(subtleStroke))
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * density).toInt() }
            setOnClickListener { BatteryAndSystemHelper.openAppBatterySettings(context) }
        }

        val btnAlwaysVpn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "VPN siempre activa (Sistema)"
            isFocusable = true
            setTextColor(primaryAccent)
            setIconResource(R.drawable.ic_lock)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * density).toInt()
            iconSize = (18 * density).toInt()
            iconTint = ColorStateList.valueOf(primaryAccent)
            setStrokeColor(ColorStateList.valueOf(subtleStroke))
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { BatteryAndSystemHelper.openVpnSystemSettings(context) }
        }

        fun refreshProfileUi() {
            val p = BatteryAndSystemHelper.detectDeviceProfile(context)
            tvDeviceHeader.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (p.isTvDevice) R.drawable.ic_tv else R.drawable.ic_bolt,
                0,
                0,
                0
            )
            tvDeviceName.text = p.displayName
            tvAndroidVer.text = if (p.isTvDevice) {
                "${p.androidVersion} • Smart TV / TV Box"
            } else {
                p.androidVersion
            }

            if (p.isIgnoringBattery) {
                tvStatusBattery.text = "Batería sin restricciones (Óptimo)"
                tvStatusBattery.setTextColor(secondaryAccent)
                btnPrimaryBattery.backgroundTintList = ColorStateList.valueOf(secondaryAccent)
                btnPrimaryBattery.setTextColor(darkText)
                btnPrimaryBattery.text = "Sin restricciones de batería activo"
            } else {
                tvStatusBattery.text = "Batería optimizada (Recomendado desactivar)"
                tvStatusBattery.setTextColor(amber)
                btnPrimaryBattery.backgroundTintList = ColorStateList.valueOf(primaryAccent)
                btnPrimaryBattery.setTextColor(darkText)
                btnPrimaryBattery.text = "1. Permitir sin restricciones de batería"
            }

            when (p.privateDns.mode) {
                BatteryAndSystemHelper.PrivateDnsMode.OFF -> {
                    tvStatusDns.text = "DNS Privado del celular: Desactivado (Óptimo)"
                    tvStatusDns.setTextColor(secondaryAccent)
                    btnPrivateDns.text = "DNS Privado: Desactivado"
                    btnPrivateDns.setTextColor(secondaryAccent)
                    btnPrivateDns.iconTint = ColorStateList.valueOf(secondaryAccent)
                }
                BatteryAndSystemHelper.PrivateDnsMode.CUSTOM_HOSTNAME -> {
                    tvStatusDns.text = "DNS Privado activo (${p.privateDns.hostname}) • Suele bloquear la VPN"
                    tvStatusDns.setTextColor(red)
                    btnPrivateDns.text = "Desactivar DNS Privado del Celular"
                    btnPrivateDns.setTextColor(red)
                    btnPrivateDns.iconTint = ColorStateList.valueOf(red)
                }
                BatteryAndSystemHelper.PrivateDnsMode.AUTOMATIC -> {
                    tvStatusDns.text = if (p.isZteOrMotorola) {
                        "DNS Privado en Automático • En ${p.brand} suele bloquear la VPN"
                    } else {
                        "DNS Privado en Automático • Desactívalo si no conecta"
                    }
                    tvStatusDns.setTextColor(amber)
                    btnPrivateDns.text = "Desactivar DNS Privado del Celular"
                    btnPrivateDns.setTextColor(amber)
                    btnPrivateDns.iconTint = ColorStateList.valueOf(amber)
                }
            }

            val warnings = buildList {
                if (p.isBackgroundRestricted) {
                    add("El sistema restringió el uso en segundo plano. Cámbialo en Ajustes de Batería.")
                }
                if (p.isPowerSaveMode) {
                    add("Tienes el Ahorro de Energía del teléfono activado (puede limitar velocidad).")
                }
            }
            if (warnings.isNotEmpty()) {
                tvStatusExtra.visibility = View.VISIBLE
                tvStatusExtra.text = warnings.joinToString("\n")
                tvStatusExtra.setTextColor(if (p.isBackgroundRestricted) red else amber)
            } else {
                tvStatusExtra.visibility = View.GONE
            }

            tvGuide.text = BatteryAndSystemHelper.getBackgroundProtectionGuide(p)

            val rawVendorLabel = BatteryAndSystemHelper.getVendorActionButtonLabel(p.vendor)
            if (rawVendorLabel != null) {
                btnVendor.visibility = View.VISIBLE
                btnVendor.text = rawVendorLabel.replace(Regex("^[^0-9A-Za-zÁÉÍÓÚáéíóúÑñ]+"), "").trim()
            } else {
                btnVendor.visibility = View.GONE
            }
        }

        refreshProfileUi()

        root.addView(infoCard)
        root.addView(tvGuide)
        root.addView(btnPrimaryBattery)
        root.addView(btnPrivateDns)
        root.addView(btnVendor)
        root.addView(btnAppBattery)
        root.addView(btnAlwaysVpn)
        scroll.addView(root)

        scroll.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) {
                scroll.post { refreshProfileUi() }
            }
        }

        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Optimizador de Dispositivo")
                .setView(scroll)
                .setPositiveButton("Cerrar", null)
        )
    }

    fun showZteMotorolaDnsDialog(context: Context) {
        val profile = BatteryAndSystemHelper.detectDeviceProfile(context)
        val dnsDesc = if (profile.privateDns.mode == BatteryAndSystemHelper.PrivateDnsMode.CUSTOM_HOSTNAME) {
            "activado (${profile.privateDns.hostname})"
        } else {
            "en modo Automático"
        }

        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Aviso para ${profile.brand}: DNS Privado")
                .setMessage(
                    "Detectamos un equipo ${profile.displayName} con el 'DNS privado' del sistema $dnsDesc.\n\n" +
                        "En muchos celulares ZTE y Motorola, esta opción bloquea la conexión VPN o deja la app sin internet.\n\n" +
                        "Toca 'Desactivar DNS Privado', entra a Red e internet (o Más ajustes de conexión) → DNS privado y selecciona 'Desactivado'."
                )
                .setPositiveButton("Desactivar DNS Privado") { _, _ ->
                    BatteryAndSystemHelper.openPrivateDnsSettings(context)
                }
                .setNegativeButton("Entendido", null)
        )
    }

    fun showServersGuideDialog(context: Context) {
        val density = context.resources.displayMetrics.density
        val (primaryAccent, secondaryAccent) = resolveThemeAccents(context)
        val amber = ContextCompat.getColor(context, R.color.accent_amber)
        val txtPrimary = ContextCompat.getColor(context, R.color.text_primary)

        val scroll = ScrollView(context)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (18 * density).toInt(),
                (12 * density).toInt(),
                (18 * density).toInt(),
                (10 * density).toInt()
            )
        }

        val cfCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (14 * density).toInt(),
                (12 * density).toInt(),
                (14 * density).toInt(),
                (12 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * density).toInt() }
            background = GradientDrawable().apply {
                cornerRadius = 14f * density
                setColor(Color.parseColor("#0B201B"))
                setStroke((1.5f * density).toInt(), secondaryAccent)
            }
        }
        val cfTitle = TextView(context).apply {
            text = "SERVIDORES CLOUDFLARE (RECOMENDADO)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(secondaryAccent)
        }
        val cfBody = TextView(context).apply {
            text = "• Máxima estabilidad: funcionan siempre y casi nunca se caen.\n" +
                "• Única condición: mantener tu chip activo con una recarga mínima (aunque sea $100 o $1.000) cada 2 o máximo 3 meses.\n" +
                "• Es la opción recomendada para tener internet estable todos los días sin caídas."
            textSize = 12.8f
            setTextColor(txtPrimary)
            setPadding(0, (6 * density).toInt(), 0, 0)
            setLineSpacing(4f, 1f)
        }
        cfCard.addView(cfTitle)
        cfCard.addView(cfBody)

        val cfrontCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (14 * density).toInt(),
                (12 * density).toInt(),
                (14 * density).toInt(),
                (12 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * density).toInt() }
            background = GradientDrawable().apply {
                cornerRadius = 14f * density
                setColor(Color.parseColor("#1B150A"))
                setStroke((1.3f * density).toInt(), amber)
            }
        }
        val cfrontTitle = TextView(context).apply {
            text = "SERVIDORES CLOUDFRONT (SIN RECARGA)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(amber)
        }
        val cfrontBody = TextView(context).apply {
            text = "• Conecta aunque no recargues nunca tu línea.\n" +
                "• Desventaja: el método puede caer entre los 7 y 30 días y requerir una actualización del servidor desde el Panel.\n" +
                "• Si buscas estabilidad continua, te recomendamos usar Cloudflare."
            textSize = 12.8f
            setTextColor(txtPrimary)
            setPadding(0, (6 * density).toInt(), 0, 0)
            setLineSpacing(4f, 1f)
        }
        cfrontCard.addView(cfrontTitle)
        cfrontCard.addView(cfrontBody)

        val tip = TextView(context).apply {
            text = "Consejo: si notas que la VPN conecta pero no navega (en ZTE, Motorola u otros equipos), entra a Ajustes → DNS Privado del Celular y déjalo en Desactivado."
            textSize = 12f
            setTextColor(primaryAccent)
            setPadding(0, (8 * density).toInt(), 0, 0)
        }

        box.addView(cfCard)
        box.addView(cfrontCard)
        box.addView(tip)
        scroll.addView(box)

        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Guía de Servidores")
                .setView(scroll)
                .setPositiveButton("Entendido", null)
        )
    }

    fun showImportPasswordPrompt(
        context: Context,
        onPasswordEntered: (String) -> Unit
    ) {
        val input = EditText(context).apply {
            hint = "Ingresa la contraseña del archivo"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(context).apply {
            setPadding(48, 24, 48, 8)
            addView(input)
        }
        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Archivo protegido con clave")
                .setView(box)
                .setPositiveButton("Abrir") { _, _ ->
                    onPasswordEntered(input.text?.toString().orEmpty())
                }
                .setNegativeButton("Cancelar", null)
        )
    }

    fun showUsageCreditsDialog(context: Context, myHwid: String, onCopyPhone: () -> Unit) {
        val profile = BatteryAndSystemHelper.detectDeviceProfile(context)
        val msg = """
            Aplicación: HC YONI VPN
            Creador: Jonathan Gastón Gómez
            WhatsApp / Soporte: +54 9 3873 063499
            
            Equipo detectado:
            ${profile.displayName} • ${profile.androidVersion}
            
            Tu identificador HWID único:
            $myHwid
            
            Diferencia entre servidores:
            • CLOUDFLARE (Recomendado): Funciona siempre y casi nunca cae. Condición: recarga mínima (desde $100 o $1.000) cada 2 o 3 meses como máximo.
            • CLOUDFRONT: Conecta sin recargar nunca, pero puede caerse cada 7 a 30 días y requerir actualización.
            
            Funciones principales:
            • Múltiples Métodos por servidor con Failover automático.
            • Buscador Pro de Host & CDN (Cloudflare, CloudFront, Fastly, Akamai).
            • Medidor de Ping real (ms) y selector de servidor más rápido.
            • Modo TV automático o manual con auto-conexión.
            • Modo Gaming Exclusivo: 100% de la velocidad solo en tus juegos.
        """.trimIndent()

        showDialogTvReady(
            context,
            MaterialAlertDialogBuilder(context)
                .setTitle("Avisos de Uso y Créditos")
                .setMessage(msg)
                .setPositiveButton("Cerrar", null)
                .setNeutralButton("Copiar número") { _, _ -> onCopyPhone() }
        )
    }

    fun showExcludedAppsPicker(
        activity: AppCompatActivity,
        currentExcluded: Set<String>,
        onSaved: (Set<String>) -> Unit
    ) {
        showAppIconSelectorDialog(
            activity = activity,
            title = "Apps fuera del túnel VPN",
            subtitle = "Las apps marcadas aquí usarán tu conexión normal sin pasar por la VPN.",
            initialSelected = currentExcluded,
            showEnableSwitch = false,
            initialSwitchOn = true,
            switchLabel = "",
            onSaved = { _, selected -> onSaved(selected) }
        )
    }

    fun showGamingModeDialog(
        activity: AppCompatActivity,
        current: VpnConfig,
        onSaved: (gamingOn: Boolean, gamingApps: Set<String>) -> Unit
    ) {
        showAppIconSelectorDialog(
            activity = activity,
            title = "Modo Gaming Exclusivo",
            subtitle = "Cuando está activo, SOLO los juegos/apps marcados reciben el internet de la VPN. El resto de apps no tendrán datos para evitar lag.",
            initialSelected = current.gamingAllowedApps,
            showEnableSwitch = true,
            initialSwitchOn = current.gamingModeOnly,
            switchLabel = "Concentrar internet solo en apps elegidas",
            onSaved = { enabled, selected ->
                if (enabled && selected.isEmpty()) {
                    Toast.makeText(activity, "Marca al menos 1 juego para activar Modo Gaming", Toast.LENGTH_LONG).show()
                    onSaved(false, selected)
                } else {
                    onSaved(enabled, selected)
                }
            }
        )
    }

    private fun showAppIconSelectorDialog(
        activity: AppCompatActivity,
        title: String,
        subtitle: String,
        initialSelected: Set<String>,
        showEnableSwitch: Boolean,
        initialSwitchOn: Boolean,
        switchLabel: String,
        onSaved: (enabled: Boolean, selected: Set<String>) -> Unit
    ) {
        Toast.makeText(activity, "Cargando aplicaciones e íconos...", Toast.LENGTH_SHORT).show()
        activity.lifecycleScope.launch {
            val installed = withContext(Dispatchers.IO) {
                val pm = activity.packageManager
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .asSequence()
                    .filter { it.packageName != activity.packageName }
                    .filter {
                        (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                            pm.getLaunchIntentForPackage(it.packageName) != null
                    }
                    .map { app ->
                        AppEntry(
                            label = app.loadLabel(pm).toString(),
                            packageName = app.packageName,
                            icon = app.loadIcon(pm)
                        )
                    }
                    .sortedWith(
                        compareByDescending<AppEntry> { initialSelected.contains(it.packageName) }
                            .thenBy { it.label.lowercase(Locale.getDefault()) }
                    )
                    .toList()
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch

            val selected = initialSelected.toMutableSet()
            var filtered = installed

            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(36, 16, 36, 8)
            }

            val tvSub = TextView(activity).apply {
                text = subtitle
                textSize = 12f
                setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                setPadding(4, 0, 4, 12)
            }
            box.addView(tvSub)

            val swToggle = if (showEnableSwitch) {
                MaterialSwitch(activity).apply {
                    text = switchLabel
                    isChecked = initialSwitchOn
                    isFocusable = true
                    setPadding(4, 0, 4, 12)
                }.also { box.addView(it) }
            } else {
                null
            }

            val search = EditText(activity).apply {
                hint = "Buscar aplicación..."
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            }
            box.addView(search)

            val list = ListView(activity).apply {
                dividerHeight = 1
            }

            val adapter = object : BaseAdapter() {
                override fun getCount(): Int = filtered.size
                override fun getItem(position: Int): AppEntry = filtered[position]
                override fun getItemId(position: Int): Long = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val item = filtered[position]
                    val density = activity.resources.displayMetrics.density
                    val row = (convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        val pH = (8 * density).toInt()
                        val pV = (10 * density).toInt()
                        setPadding(pH, pV, pH, pV)

                        val iv = ImageView(activity).apply {
                            id = android.R.id.icon
                            val size = (40 * density).toInt()
                            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                                marginEnd = (12 * density).toInt()
                            }
                        }
                        val textCol = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            val tvTitle = TextView(activity).apply {
                                id = android.R.id.text1
                                textSize = 14f
                                typeface = Typeface.DEFAULT_BOLD
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                            }
                            val tvPkg = TextView(activity).apply {
                                id = android.R.id.text2
                                textSize = 11f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                            }
                            addView(tvTitle)
                            addView(tvPkg)
                        }
                        val cb = CheckBox(activity).apply {
                            id = android.R.id.checkbox
                            isClickable = false
                            isFocusable = false
                        }
                        addView(iv)
                        addView(textCol)
                        addView(cb)
                    }

                    row.findViewById<ImageView>(android.R.id.icon).setImageDrawable(item.icon)
                    row.findViewById<TextView>(android.R.id.text1).text = item.label
                    row.findViewById<TextView>(android.R.id.text2).text = item.packageName
                    row.findViewById<CheckBox>(android.R.id.checkbox).isChecked = selected.contains(item.packageName)
                    return row
                }
            }

            list.adapter = adapter
            list.setOnItemClickListener { _, _, pos, _ ->
                val pkg = filtered[pos].packageName
                if (selected.contains(pkg)) selected.remove(pkg) else selected.add(pkg)
                adapter.notifyDataSetChanged()
            }

            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim()?.lowercase(Locale.getDefault()).orEmpty()
                    filtered = if (q.isEmpty()) installed else installed.filter {
                        it.label.lowercase(Locale.getDefault()).contains(q) ||
                            it.packageName.lowercase(Locale.getDefault()).contains(q)
                    }
                    adapter.notifyDataSetChanged()
                }
            })

            box.addView(
                list,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (activity.resources.displayMetrics.heightPixels * 0.45).toInt()
                )
            )

            showDialogTvReady(
                activity,
                MaterialAlertDialogBuilder(activity)
                    .setTitle(title)
                    .setView(box)
                    .setPositiveButton("Guardar") { _, _ ->
                        onSaved(swToggle?.isChecked ?: true, selected.toSet())
                    }
                    .setNegativeButton("Cancelar", null)
            )
        }
    }
}
