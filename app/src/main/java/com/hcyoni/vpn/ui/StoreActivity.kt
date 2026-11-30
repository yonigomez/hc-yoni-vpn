package com.hcyoni.vpn.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.View
import android.view.ViewTreeObserver
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.hcyoni.vpn.R
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository
import com.hcyoni.vpn.databinding.ActivityStoreBinding
import java.util.Locale

class StoreActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStoreBinding
    private var initialStoreUrl: String = ""
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var tvFocusListener: ViewTreeObserver.OnGlobalFocusChangeListener? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult

        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityStoreBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootStore) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        initialStoreUrl = intent.getStringExtra(EXTRA_STORE_URL)?.trim().orEmpty()
        if (!initialStoreUrl.startsWith("http", ignoreCase = true)) {
            Toast.makeText(this, "La tienda no está disponible en este momento", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        applyThemeToStoreBar()
        setupWebView()
        setupButtons()
        setupBackNavigation()

        if (ConfigStore.isTvModeEnabled(this)) {
            TvModeHelper.prepareInteractiveHierarchy(binding.storeTopBar, true)
            tvFocusListener = TvModeHelper.attachWindowFocusHighlighter(
                window = window,
                context = this,
                isEnabledProvider = { ConfigStore.isTvModeEnabled(this) }
            )
        }

        binding.webStore.loadUrl(initialStoreUrl)
    }

    private fun applyThemeToStoreBar() {
        val cached = PanelRepository.loadCached(this)
        val theme = PanelRepository.resolveTheme(cached, ConfigStore.loadActiveThemeId(this))
        val dark = ContextCompat.getColor(this, R.color.bg_primary)
        val bgStart = safeColor(theme.bgStart, dark)
        val primary = safeColor(theme.accentPrimary, ContextCompat.getColor(this, R.color.accent_cyan))
        val secondary = safeColor(theme.accentSecondary, ContextCompat.getColor(this, R.color.accent_green))

        binding.rootStore.setBackgroundColor(bgStart)
        binding.storeTopBar.setBackgroundColor(bgStart)
        binding.btnStoreBack.setTextColor(primary)
        binding.btnStoreBack.iconTint = ColorStateList.valueOf(primary)
        binding.btnStoreReload.iconTint = ColorStateList.valueOf(secondary)
        binding.btnStoreBrowser.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnStoreBrowser.setTextColor(dark)
        binding.btnStoreBrowser.iconTint = ColorStateList.valueOf(dark)
        binding.progressStore.setIndicatorColor(primary)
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

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.webStore.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        binding.webStore.setDownloadListener { url, _, _, _, _ ->
            if (!url.isNullOrBlank()) {
                openInExternalBrowser(url)
            }
        }

        binding.webStore.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    binding.progressStore.visibility = View.VISIBLE
                    binding.progressStore.progress = newProgress
                } else {
                    binding.progressStore.visibility = View.GONE
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val clean = title?.trim().orEmpty()
                if (clean.isNotEmpty() && !clean.contains("http", ignoreCase = true)) {
                    binding.tvStoreTitle.text = clean
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@StoreActivity.filePathCallback?.onReceiveValue(null)
                this@StoreActivity.filePathCallback = filePathCallback
                return try {
                    val chooserIntent = fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                    fileChooserLauncher.launch(chooserIntent)
                    true
                } catch (_: Exception) {
                    this@StoreActivity.filePathCallback = null
                    false
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popupWeb = WebView(this@StoreActivity)
                var handled = false
                popupWeb.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        val uri = request?.url ?: return false
                        if (!handled) {
                            handled = true
                            routePopupUri(uri)
                            popupWeb.destroy()
                        }
                        return true
                    }

                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                        if (!handled && !url.isNullOrBlank()) {
                            handled = true
                            routePopupUri(Uri.parse(url))
                            popupWeb.stopLoading()
                            popupWeb.destroy()
                        }
                    }
                }
                transport.webView = popupWeb
                resultMsg.sendToTarget()
                return true
            }
        }

        binding.webStore.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.layoutStoreError.visibility = View.GONE
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    binding.progressStore.visibility = View.GONE
                    binding.layoutStoreError.visibility = View.VISIBLE
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                return handleExternalUri(uri)
            }
        }
    }

    private fun routePopupUri(uri: Uri) {
        if (!handleExternalUri(uri)) {
            binding.webStore.loadUrl(uri.toString())
        }
    }

    private fun handleExternalUri(uri: Uri): Boolean {
        val raw = uri.toString()
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        val lower = raw.lowercase(Locale.US)

        if (scheme == "intent") {
            return try {
                val parsedIntent = Intent.parseUri(raw, Intent.URI_INTENT_SCHEME)
                if (parsedIntent.resolveActivity(packageManager) != null) {
                    startActivity(parsedIntent)
                    true
                } else {
                    val fallback = parsedIntent.getStringExtra("browser_fallback_url")
                    if (!fallback.isNullOrBlank()) {
                        binding.webStore.loadUrl(fallback)
                    }
                    true
                }
            } catch (_: Exception) {
                true
            }
        }

        if (scheme != "http" && scheme != "https") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Exception) {
                Toast.makeText(this, "No se encontró aplicación para abrir este enlace", Toast.LENGTH_SHORT).show()
            }
            return true
        }

        val openExternally = lower.contains("wa.me/") ||
            lower.contains("api.whatsapp.com") ||
            lower.contains("chat.whatsapp.com") ||
            lower.contains("t.me/")

        if (openExternally) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun setupButtons() {
        binding.btnStoreBack.setOnClickListener {
            finish()
        }
        binding.btnStoreReload.setOnClickListener {
            binding.layoutStoreError.visibility = View.GONE
            binding.webStore.reload()
        }
        binding.btnStoreBrowser.setOnClickListener {
            val targetUrl = binding.webStore.url?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: initialStoreUrl
            openInExternalBrowser(targetUrl)
        }
        binding.btnStoreRetry.setOnClickListener {
            binding.layoutStoreError.visibility = View.GONE
            binding.webStore.reload()
        }
        binding.btnStoreErrorBrowser.setOnClickListener {
            openInExternalBrowser(initialStoreUrl)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.webStore.canGoBack()) {
                    binding.webStore.goBack()
                } else {
                    finish()
                }
            }
        })
    }

    private fun openInExternalBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "No se pudo abrir el navegador", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        binding.webStore.onResume()
    }

    override fun onPause() {
        binding.webStore.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        TvModeHelper.detachWindowFocusHighlighter(window, tvFocusListener)
        tvFocusListener = null
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        binding.webStore.stopLoading()
        binding.webStore.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_STORE_URL = "extra_store_url"
    }
}
