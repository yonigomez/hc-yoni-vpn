package com.hcyoni.vpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hcyoni.vpn.R
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository
import com.hcyoni.vpn.databinding.ActivityHostCheckerBinding
import com.hcyoni.vpn.util.HostCheckerHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class HostCheckerActivity : AppCompatActivity() {

    private enum class HostFilterMode {
        ALL, CDN, CLOUDFLARE, CLOUDFRONT, ALIVE
    }

    private lateinit var binding: ActivityHostCheckerBinding
    private var tvFocusListener: ViewTreeObserver.OnGlobalFocusChangeListener? = null

    private var canEditServer = false
    private var canEditProxy = false
    private var canEditPayload = false

    private var primaryAccent = Color.CYAN
    private var secondaryAccent = Color.GREEN

    private val allResults = mutableListOf<HostCheckerHelper.HostCheckResult>()
    private var currentFilter = HostFilterMode.ALL
    private var scanJob: Job? = null
    private var isSearchCollapsed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityHostCheckerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        canEditServer = intent.getBooleanExtra(EXTRA_CAN_EDIT_SERVER, false)
        canEditProxy = intent.getBooleanExtra(EXTRA_CAN_EDIT_PROXY, false)
        canEditPayload = intent.getBooleanExtra(EXTRA_CAN_EDIT_PAYLOAD, false)

        ViewCompat.setOnApplyWindowInsetsListener(binding.hostContentRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        applyTheme()
        setupListeners()
        renderFiltersAndCards()

        if (ConfigStore.isTvModeEnabled(this)) {
            TvModeHelper.prepareInteractiveHierarchy(binding.root, true)
            tvFocusListener = TvModeHelper.attachWindowFocusHighlighter(
                window = window,
                context = this,
                isEnabledProvider = { ConfigStore.isTvModeEnabled(this) }
            )
        }
    }

    override fun onStart() {
        super.onStart()
        binding.hostCyberBg.setAnimationRunning(true)
    }

    override fun onStop() {
        binding.hostCyberBg.setAnimationRunning(false)
        super.onStop()
    }

    override fun onDestroy() {
        scanJob?.cancel()
        TvModeHelper.detachWindowFocusHighlighter(window, tvFocusListener)
        tvFocusListener = null
        super.onDestroy()
    }

    private fun applyTheme() {
        val cached = PanelRepository.loadCached(this)
        val theme = PanelRepository.resolveTheme(cached, ConfigStore.loadActiveThemeId(this))
        binding.hostCyberBg.applyTheme(theme)

        val defaultCyan = ContextCompat.getColor(this, R.color.accent_cyan)
        val defaultGreen = ContextCompat.getColor(this, R.color.accent_green)
        val dark = ContextCompat.getColor(this, R.color.bg_primary)

        primaryAccent = safeColor(theme.accentPrimary, defaultCyan)
        secondaryAccent = safeColor(theme.accentSecondary, defaultGreen)

        binding.btnHostBack.setTextColor(primaryAccent)
        binding.btnHostBack.iconTint = ColorStateList.valueOf(primaryAccent)
        binding.btnToggleSearchBox.setTextColor(secondaryAccent)

        binding.btnStartScan.backgroundTintList = ColorStateList.valueOf(primaryAccent)
        binding.btnStartScan.setTextColor(dark)
        binding.btnStartScan.iconTint = ColorStateList.valueOf(dark)

        binding.btnCopyMenu.setTextColor(secondaryAccent)
        binding.btnCopyMenu.iconTint = ColorStateList.valueOf(secondaryAccent)
        binding.btnCopyMenu.strokeColor = ColorStateList.valueOf(withAlpha(secondaryAccent, 120))

        binding.tvScanSummary.setTextColor(primaryAccent)
        binding.progressScan.setIndicatorColor(primaryAccent)
    }

    private fun setupListeners() {
        binding.btnHostBack.setOnClickListener { finish() }

        binding.btnToggleSearchBox.setOnClickListener {
            setSearchBoxCollapsed(!isSearchCollapsed)
        }

        binding.btnCopyMenu.setOnClickListener {
            showCopySelectorDialog()
        }

        binding.btnStartScan.setOnClickListener {
            if (scanJob?.isActive == true) {
                scanJob?.cancel()
                binding.btnStartScan.text = "Analizar Hosts"
                binding.progressScan.visibility = View.GONE
                binding.tvScanSummary.text = "Análisis detenido (${allResults.size} analizados)."
                return@setOnClickListener
            }
            startHostScan()
        }
    }

    private fun setSearchBoxCollapsed(collapsed: Boolean) {
        isSearchCollapsed = collapsed
        binding.cardSearchInputs.visibility = if (collapsed) View.GONE else View.VISIBLE
        binding.btnToggleSearchBox.text = if (collapsed) "Buscar" else "Ocultar"
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(binding.etHostInput.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun startHostScan() {
        val rawInput = binding.etHostInput.text?.toString()?.trim().orEmpty()
        if (rawInput.isEmpty()) {
            Toast.makeText(this, "Escribe un enlace, dominio o lista de hosts", Toast.LENGTH_SHORT).show()
            return
        }
        hideKeyboard()

        val proxyRaw = binding.etHostProxy.text?.toString()?.trim().orEmpty()
        val proxyHost = proxyRaw.substringBefore(':').trim()
        val proxyPort = proxyRaw.substringAfter(':', "80").toIntOrNull()?.coerceIn(1, 65535) ?: 80
        val discoverEnabled = binding.swDiscoverSubdomains.isChecked

        allResults.clear()
        currentFilter = HostFilterMode.ALL
        renderFiltersAndCards()

        binding.btnStartScan.text = "Detener"
        binding.progressScan.visibility = View.VISIBLE
        binding.progressScan.isIndeterminate = true
        binding.tvScanSummary.text = "Buscando y extrayendo hosts..."

        scanJob = lifecycleScope.launch {
            try {
                val discoveredHosts = if (discoverEnabled) {
                    HostCheckerHelper.discoverHostsFromInput(rawInput, includeSubdomainDiscovery = true) { status ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                binding.tvScanSummary.text = status
                            }
                        }
                    }
                } else {
                    HostCheckerHelper.parseDirectTargets(rawInput).map { it.first }
                }

                val directMap = HostCheckerHelper.parseDirectTargets(rawInput).toMap()
                val targets = discoveredHosts.map { h -> h to directMap[h] }

                if (targets.isEmpty()) {
                    binding.progressScan.visibility = View.GONE
                    binding.btnStartScan.text = "Analizar Hosts"
                    binding.tvScanSummary.text = "No se encontraron hosts válidos en la entrada."
                    return@launch
                }

                binding.progressScan.isIndeterminate = false
                binding.progressScan.max = targets.size
                binding.progressScan.progress = 0
                binding.tvScanSummary.text = "Analizando 0/${targets.size} hosts..."

                HostCheckerHelper.scanHosts(
                    targets = targets,
                    proxyHost = proxyHost,
                    proxyPort = proxyPort,
                    concurrency = 8
                ) { done, total, res ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        allResults.add(res)
                        binding.progressScan.progress = done
                        val cf = allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFLARE }
                        val cfront = allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFRONT }
                        val others = allResults.count {
                            it.isCdnMatch &&
                                it.cdnProvider != HostCheckerHelper.CdnProvider.CLOUDFLARE &&
                                it.cdnProvider != HostCheckerHelper.CdnProvider.CLOUDFRONT
                        }
                        binding.tvScanSummary.text =
                            "Progreso $done/$total • CF: $cf • CFront: $cfront • Otros CDN: $others"
                        renderFiltersAndCards()
                    }
                }

                binding.progressScan.visibility = View.GONE
                binding.btnStartScan.text = "Analizar Hosts"
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                binding.progressScan.visibility = View.GONE
                binding.btnStartScan.text = "Analizar Hosts"
                binding.tvScanSummary.text = "Error: ${e.message ?: "fallo de análisis"}"
            }
        }
    }

    private fun filteredList(): List<HostCheckerHelper.HostCheckResult> {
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

    private fun renderFiltersAndCards() {
        val density = resources.displayMetrics.density
        val darkText = ContextCompat.getColor(this, R.color.bg_primary)
        val txtPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val subtleStroke = ContextCompat.getColor(this, R.color.stroke_subtle)
        val amber = ContextCompat.getColor(this, R.color.accent_amber)

        binding.llHostFilters.removeAllViews()
        val cfCount = allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFLARE }
        val cfrontCount = allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFRONT }
        val cdnCount = allResults.count { it.isCdnMatch }
        val aliveCount = allResults.count { it.isReachable }

        val filterItems = listOf(
            HostFilterMode.ALL to "Todos (${allResults.size})",
            HostFilterMode.CDN to "Solo CDN ($cdnCount)",
            HostFilterMode.CLOUDFLARE to "Cloudflare ($cfCount)",
            HostFilterMode.CLOUDFRONT to "CloudFront ($cfrontCount)",
            HostFilterMode.ALIVE to "Activos ($aliveCount)"
        )

        for ((mode, label) in filterItems) {
            val selected = mode == currentFilter
            val pill = TextView(this).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                isFocusable = true
                isClickable = true
                setTextColor(if (selected) darkText else txtPrimary)
                setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (7 * density).toInt() }
                background = GradientDrawable().apply {
                    cornerRadius = 50f * density
                    setColor(if (selected) primaryAccent else Color.parseColor("#B30A1120"))
                    setStroke((1 * density).toInt(), if (selected) primaryAccent else subtleStroke)
                }
                setOnClickListener {
                    currentFilter = mode
                    renderFiltersAndCards()
                }
            }
            binding.llHostFilters.addView(pill)
        }

        binding.llHostResults.removeAllViews()
        val list = filteredList()
        if (list.isEmpty()) {
            val emptyCard = TextView(this).apply {
                text = if (allResults.isEmpty()) {
                    "Pega un enlace web, dominio o lista de hosts arriba y toca 'Analizar Hosts'.\n\nDetecta CDN (Cloudflare, CloudFront, Fastly, Akamai...), puertos abiertos, país/compañía y genera payloads listos."
                } else {
                    "No hay resultados en este filtro."
                }
                textSize = 13f
                setTextColor(txtSecondary)
                gravity = Gravity.CENTER
                setPadding((16 * density).toInt(), (32 * density).toInt(), (16 * density).toInt(), (32 * density).toInt())
            }
            binding.llHostResults.addView(emptyCard)
            return
        }

        for (res in list) {
            val pColor = providerColor(res.cdnProvider)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((13 * density).toInt(), (11 * density).toInt(), (13 * density).toInt(), (11 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
                background = GradientDrawable().apply {
                    cornerRadius = 15f * density
                    setColor(if (res.isCdnMatch) withAlpha(pColor, 24) else Color.parseColor("#CC0A1222"))
                    setStroke((1.3f * density).toInt(), if (res.isCdnMatch) withAlpha(pColor, 165) else subtleStroke)
                }
            }

            // Fila 1: Host + Badge CDN
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val tvHost = TextView(this).apply {
                text = res.host
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(txtPrimary)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * density).toInt()
                }
            }

            val tvCdnBadge = TextView(this).apply {
                text = res.cdnProvider.displayName
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(darkText)
                setPadding((9 * density).toInt(), (4 * density).toInt(), (9 * density).toInt(), (4 * density).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 50f * density
                    setColor(pColor)
                }
            }

            topRow.addView(tvHost)
            topRow.addView(tvCdnBadge)

            // Fila 2: Estado HTTP/HTTPS, Latencia e IP
            val statusSummary = buildString {
                append(res.bestStatusText())
                if (res.latencyMs > 0L) append("  •  ${res.latencyMs} ms")
                if (res.primaryIp.isNotBlank()) append("  •  IP: ${res.primaryIp}")
            }
            val tvStatus = TextView(this).apply {
                text = statusSummary
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (res.isReachable) secondaryAccent else amber)
                setPadding(0, (5 * density).toInt(), 0, (2 * density).toInt())
            }

            // Fila 3: Puertos
            val tvPorts = TextView(this).apply {
                text = "Puertos → ${res.portsSummaryText()}"
                textSize = 11.5f
                setTextColor(primaryAccent)
                setPadding(0, (2 * density).toInt(), 0, (2 * density).toInt())
            }

            // Fila 4: País / Nodo + Compañía / Red
            val tvCountry = TextView(this).apply {
                text = "País/Nodo: ${res.countryInfo}"
                textSize = 11.5f
                setTextColor(txtPrimary)
                setPadding(0, (2 * density).toInt(), 0, 0)
            }

            val tvCompany = TextView(this).apply {
                text = "Compañía/Red: ${res.companyInfo}"
                textSize = 11.5f
                setTextColor(txtSecondary)
                setPadding(0, (2 * density).toInt(), 0, 0)
            }

            val tvCompat = TextView(this).apply {
                text = res.compatibilityNote
                textSize = 11f
                setTextColor(txtSecondary)
                setPadding(0, (4 * density).toInt(), 0, (6 * density).toInt())
            }

            fun actionButton(label: String, tint: Int, onClick: () -> Unit): TextView {
                return TextView(this).apply {
                    text = label
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    maxLines = 1
                    isFocusable = true
                    isClickable = true
                    setTextColor(tint)
                    setPadding((8 * density).toInt(), (7 * density).toInt(), (8 * density).toInt(), (7 * density).toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = 10f * density
                        setColor(withAlpha(tint, 26))
                        setStroke((1.1f * density).toInt(), withAlpha(tint, 130))
                    }
                    setOnClickListener { onClick() }
                }
            }

            // Fila 5A: Copiar | Crear Payload | Detalles (siempre simétricos, nunca se aplastan)
            val rowActionsA = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (2 * density).toInt() }
            }

            val btnCopy = actionButton("Copiar", primaryAccent) {
                copyWithToast("Host HC YONI", res.host, "Copiado: ${res.host}")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (6 * density).toInt()
                }
            }

            val btnPayload = actionButton("Payload", secondaryAccent) {
                showPayloadBuilderDialog(res)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                    marginEnd = (6 * density).toInt()
                }
            }

            val btnDetails = actionButton("Detalles", txtPrimary) {
                showHostDetailsDialog(res)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            rowActionsA.addView(btnCopy)
            rowActionsA.addView(btnPayload)
            rowActionsA.addView(btnDetails)

            card.addView(topRow)
            card.addView(tvStatus)
            card.addView(tvPorts)
            card.addView(tvCountry)
            card.addView(tvCompany)
            card.addView(tvCompat)
            card.addView(rowActionsA)

            // Fila 5B: Usar como SNI | Usar como Proxy (solo si el perfil actual permite editar)
            if (canEditServer || canEditProxy) {
                val rowActionsB = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (6 * density).toInt() }
                }
                if (canEditServer) {
                    val btnUseSni = actionButton("Usar como SNI", secondaryAccent) {
                        returnResult(
                            type = RESULT_SNI,
                            host = res.host,
                            port = res.recommendedPort(),
                            payload = "",
                            useTls = true
                        )
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (canEditProxy) marginEnd = (6 * density).toInt()
                        }
                    }
                    rowActionsB.addView(btnUseSni)
                }
                if (canEditProxy) {
                    val btnUseProxy = actionButton("Usar como Proxy", amber) {
                        val p = if (res.httpStatus > 0 || 80 in res.openPorts) 80 else res.recommendedPort()
                        returnResult(
                            type = RESULT_PROXY,
                            host = res.host,
                            port = p,
                            payload = "",
                            useTls = false
                        )
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    rowActionsB.addView(btnUseProxy)
                }
                card.addView(rowActionsB)
            }

            binding.llHostResults.addView(card)
        }

        TvModeHelper.prepareInteractiveHierarchy(binding.llHostResults, ConfigStore.isTvModeEnabled(this))
    }

    private fun showCopySelectorDialog() {
        if (allResults.isEmpty()) {
            Toast.makeText(this, "Primero analiza al menos un host", Toast.LENGTH_SHORT).show()
            return
        }

        val visible = filteredList()
        val options = listOf(
            HostCheckerHelper.CopyExportMode.ALL_SCANNED to "Todos los hosts analizados (${allResults.size})",
            HostCheckerHelper.CopyExportMode.CDN_ONLY to "Solo hosts con CDN (${allResults.count { it.isCdnMatch }})",
            HostCheckerHelper.CopyExportMode.CLOUDFLARE_ONLY to "Solo Cloudflare (${allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFLARE }})",
            HostCheckerHelper.CopyExportMode.CLOUDFRONT_ONLY to "Solo CloudFront (${allResults.count { it.cdnProvider == HostCheckerHelper.CdnProvider.CLOUDFRONT }})",
            HostCheckerHelper.CopyExportMode.ACTIVE_ONLY to "Solo activos que responden (${allResults.count { it.isReachable }})",
            HostCheckerHelper.CopyExportMode.CURRENT_FILTER to "Solo el filtro visible (${visible.size})",
            HostCheckerHelper.CopyExportMode.ROTATE_FORMAT to "Formato Rotador [rotate=a;b;c] (${visible.size})",
            HostCheckerHelper.CopyExportMode.FULL_REPORT to "Informe completo (Host + CDN + País + Puertos)"
        )

        val labels = options.map { it.second }.toTypedArray()
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("¿Qué deseas copiar?")
            .setItems(labels) { _, which ->
                val mode = options[which].first
                val (text, count) = HostCheckerHelper.formatCopyExport(allResults, visible, mode)
                if (count == 0 || text.isBlank()) {
                    Toast.makeText(this, "No hay hosts que coincidan con esa opción", Toast.LENGTH_SHORT).show()
                } else {
                    copyWithToast("HC YONI Hosts", text, "Copiado ($count resultado(s))")
                }
            }
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.show()
        TvModeHelper.enhanceDialog(this, dialog)
    }

    private fun showPayloadBuilderDialog(res: HostCheckerHelper.HostCheckResult) {
        val templates = HostCheckerHelper.buildPayloadsForHost(res)
        val density = resources.displayMetrics.density
        val txtPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val txtSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val darkText = ContextCompat.getColor(this, R.color.bg_primary)
        val subtleStroke = ContextCompat.getColor(this, R.color.stroke_subtle)

        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (8 * density).toInt())
        }

        val tvHeader = TextView(this).apply {
            text = "Host: ${res.host} (${res.cdnProvider.displayName})\nPuertos detectados: ${res.openPorts.ifEmpty { listOf(res.recommendedPort()) }.joinToString(", ")}"
            textSize = 12f
            setTextColor(primaryAccent)
            setPadding(0, 0, 0, (10 * density).toInt())
        }
        box.addView(tvHeader)

        lateinit var dialog: androidx.appcompat.app.AlertDialog

        for (item in templates) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
                background = GradientDrawable().apply {
                    cornerRadius = 13f * density
                    setColor(Color.parseColor("#0A1324"))
                    setStroke((1.1f * density).toInt(), withAlpha(primaryAccent, 120))
                }
            }

            val tvTitle = TextView(this).apply {
                text = item.title
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(txtPrimary)
            }
            val tvSub = TextView(this).apply {
                text = item.subtitle
                textSize = 11.5f
                setTextColor(txtSecondary)
                setPadding(0, (2 * density).toInt(), 0, (6 * density).toInt())
            }
            val tvCode = TextView(this).apply {
                text = item.payload
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(secondaryAccent)
                setTextIsSelectable(true)
                setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 9f * density
                    setColor(Color.parseColor("#060910"))
                    setStroke((1 * density).toInt(), subtleStroke)
                }
            }

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (8 * density).toInt(), 0, 0)
            }

            val btnCopy = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Copiar"
                isFocusable = true
                insetTop = 0
                insetBottom = 0
                setTextColor(primaryAccent)
                setStrokeColor(ColorStateList.valueOf(withAlpha(primaryAccent, 120)))
                cornerRadius = (10 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(0, (38 * density).toInt(), 1f).apply {
                    if (canEditPayload) marginEnd = (6 * density).toInt()
                }
                setOnClickListener {
                    copyWithToast("Payload HC YONI", item.payload, "Payload copiado")
                }
            }
            btnRow.addView(btnCopy)

            if (canEditPayload) {
                val btnUse = MaterialButton(this).apply {
                    text = "Usar Payload"
                    isFocusable = true
                    insetTop = 0
                    insetBottom = 0
                    backgroundTintList = ColorStateList.valueOf(secondaryAccent)
                    setTextColor(darkText)
                    cornerRadius = (10 * density).toInt()
                    layoutParams = LinearLayout.LayoutParams(0, (38 * density).toInt(), 1.15f)
                    setOnClickListener {
                        dialog.dismiss()
                        returnResult(
                            type = RESULT_PAYLOAD,
                            host = res.host,
                            port = item.recommendedPort,
                            payload = item.payload,
                            useTls = item.recommendedTls
                        )
                    }
                }
                btnRow.addView(btnUse)
            }

            card.addView(tvTitle)
            card.addView(tvSub)
            card.addView(tvCode)
            card.addView(btnRow)
            box.addView(card)
        }

        scroll.addView(box)
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Estructura de Payload")
            .setView(scroll)
            .setNegativeButton("Cerrar", null)
            .create()
        dialog.show()
        TvModeHelper.enhanceDialog(this, dialog)
    }

    private fun showHostDetailsDialog(res: HostCheckerHelper.HostCheckResult) {
        val details = buildString {
            append("Host: ${res.host}\n")
            append("CDN / Tecnología: ${res.cdnProvider.displayName} (${res.cdnReason})\n")
            append("País / Nodo: ${res.countryInfo}\n")
            append("Compañía / Red: ${res.companyInfo}\n")
            append("Puertos: ${res.portsSummaryText()}\n")
            if (res.resolvedIps.isNotEmpty()) append("IP(s): ${res.resolvedIps.joinToString(", ")}\n")
            if (res.reverseDns.isNotBlank()) append("PTR / Reverso: ${res.reverseDns}\n")
            if (res.httpsStatusLine.isNotBlank()) append("HTTPS: ${res.httpsStatusLine}\n")
            if (res.httpStatusLine.isNotBlank()) append("HTTP: ${res.httpStatusLine}\n")
            if (res.tlsInfo.isNotBlank()) append("TLS / Certificado: ${res.tlsInfo}\n")
            append("\nRecomendación:\n${res.compatibilityNote}\n")
            if (res.headersPreview.isNotBlank()) append("\nCabeceras:\n${res.headersPreview}")
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Inspector Completo")
            .setMessage(details.trim())
            .setPositiveButton("Copiar Host") { _, _ ->
                copyWithToast("Host", res.host, "Copiado: ${res.host}")
            }
            .setNeutralButton("Copiar Informe") { _, _ ->
                copyWithToast("Informe Host", details.trim(), "Informe completo copiado")
            }
            .setNegativeButton("Cerrar", null)
            .create()
        dialog.show()
        TvModeHelper.enhanceDialog(this, dialog)
    }

    private fun returnResult(
        type: String,
        host: String,
        port: Int,
        payload: String,
        useTls: Boolean
    ) {
        val data = Intent().apply {
            putExtra(RESULT_TYPE, type)
            putExtra(RESULT_HOST, host)
            putExtra(RESULT_PORT, port)
            putExtra(RESULT_PAYLOAD, payload)
            putExtra(RESULT_USE_TLS, useTls)
        }
        setResult(RESULT_OK, data)
        finish()
    }

    private fun providerColor(provider: HostCheckerHelper.CdnProvider): Int {
        return when (provider) {
            HostCheckerHelper.CdnProvider.CLOUDFLARE -> Color.parseColor("#FF9F1C")
            HostCheckerHelper.CdnProvider.CLOUDFRONT -> Color.parseColor("#00F0FF")
            HostCheckerHelper.CdnProvider.FASTLY -> Color.parseColor("#FF3366")
            HostCheckerHelper.CdnProvider.AKAMAI -> Color.parseColor("#38BDF8")
            HostCheckerHelper.CdnProvider.GOOGLE -> Color.parseColor("#00FFA3")
            HostCheckerHelper.CdnProvider.AZURE -> Color.parseColor("#60A5FA")
            HostCheckerHelper.CdnProvider.BUNNY -> Color.parseColor("#FBBF24")
            HostCheckerHelper.CdnProvider.DIRECT -> Color.parseColor("#94A3B8")
            HostCheckerHelper.CdnProvider.UNRESOLVED -> ContextCompat.getColor(this, R.color.accent_red)
        }
    }

    private fun copyWithToast(label: String, text: String, feedback: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, feedback, Toast.LENGTH_SHORT).show()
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

    companion object {
        const val EXTRA_CAN_EDIT_SERVER = "extra_can_edit_server"
        const val EXTRA_CAN_EDIT_PROXY = "extra_can_edit_proxy"
        const val EXTRA_CAN_EDIT_PAYLOAD = "extra_can_edit_payload"

        const val RESULT_TYPE = "result_type"
        const val RESULT_HOST = "result_host"
        const val RESULT_PORT = "result_port"
        const val RESULT_PAYLOAD = "result_payload"
        const val RESULT_USE_TLS = "result_use_tls"

        const val RESULT_SNI = "sni"
        const val RESULT_PROXY = "proxy"
        const val RESULT_PAYLOAD_APPLY = "payload"
    }
}
