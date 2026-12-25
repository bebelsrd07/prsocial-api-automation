package com.prworker.ig

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.view.inputmethod.EditorInfo

/**
 * Petit navigateur PR.SOCIAL integre (compte, solde, retraits, cle API).
 * L'API worker n'a pas d'endpoint de balance/paiement : tout cela reste sur le site,
 * donc connexion manuelle ici, dans un WebView separe de l'executor Instagram.
 * Aucune donnee n'est partagee avec des tiers : la page chargee est pr.social uniquement.
 */
class BrowserActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var titleTv: TextView
    private lateinit var urlEt: EditText

    override fun attachBaseContext(newBase: Context) {
        // Meme regle de theme que l'ecran principal (clair/sombre/systeme).
        try {
            val mode = newBase.getSharedPreferences("prworkerig", Context.MODE_PRIVATE)
                .getString("theme_mode", "system") ?: "system"
            val night = when (mode) {
                "dark" -> Configuration.UI_MODE_NIGHT_YES
                "light" -> Configuration.UI_MODE_NIGHT_NO
                else -> -1
            }
            if (night > 0) {
                val config = Configuration(newBase.resources.configuration)
                config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                super.attachBaseContext(newBase.createConfigurationContext(config))
                return
            }
        } catch (e: Exception) { }
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)

        val savedUrl = try {
            getSharedPreferences("prworkerig", Context.MODE_PRIVATE)
                .getString("browser_url", "https://pr.social/")
        } catch (e: Exception) {
            null
        }
        val url = intent.getStringExtra("url")?.ifBlank { null } ?: savedUrl?.ifBlank { null } ?: "https://pr.social/"
        val title = intent.getStringExtra("title")?.ifBlank { null } ?: "PR.SOCIAL"

        titleTv = findViewById(R.id.browserTitle)
        titleTv.text = title
        progress = findViewById(R.id.browserProgress)
        webView = findViewById(R.id.browserWeb)

        urlEt = findViewById(R.id.browserUrlEt)
        urlEt.setText(url)
        fun loadEdited() {
            val raw = urlEt.text?.toString()?.trim().orEmpty()
            val normalized = when {
                raw.isBlank() -> "https://pr.social/"
                raw.startsWith("http://") || raw.startsWith("https://") -> raw
                else -> "https://$raw"
            }
            // Le lien tape ici devient le lien d'entree par defaut (parrainage possible).
            try {
                getSharedPreferences("prworkerig", Context.MODE_PRIVATE)
                    .edit().putString("browser_url", normalized).apply()
            } catch (e: Exception) { }
            urlEt.setText(normalized)
            webView.loadUrl(normalized)
        }
        findViewById<Button>(R.id.btnBrowserGo).setOnClickListener { loadEdited() }
        urlEt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                loadEdited()
                true
            } else false
        }

        findViewById<Button>(R.id.btnBrowserClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnBrowserReload).setOnClickListener { webView.reload() }
        findViewById<Button>(R.id.btnBrowserBack).setOnClickListener {
            if (webView.canGoBack()) webView.goBack()
        }

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        // Cookies persistants : la session PR.SOCIAL doit survivre a la fermeture
        // du navigateur integre (flush explicites ci-dessous et dans onPause).
        try {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, true)
        } catch (e: Exception) { }
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 9; Moto Z3 Play) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) android.view.View.GONE else android.view.View.VISIBLE
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                if (!title.isNullOrBlank()) titleTv.text = title
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                progress.visibility = android.view.View.GONE
                try {
                    if (!urlEt.hasFocus() && !url.isNullOrBlank()) {
                        urlEt.setText(url)
                    }
                } catch (e: Exception) { }
                try { CookieManager.getInstance().flush() } catch (e: Exception) { }
            }
        }
        webView.loadUrl(url)
    }

    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    override fun onPause() {
        try { CookieManager.getInstance().flush() } catch (e: Exception) { }
        super.onPause()
    }

    override fun onDestroy() {
        try { CookieManager.getInstance().flush() } catch (e: Exception) { }
        try {
            webView.stopLoading()
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (e: Exception) { }
        super.onDestroy()
    }
}
