package com.prworker.ig.worker

import android.content.Context
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.prworker.ig.AppCore
import com.prworker.ig.data.Store
import com.prworker.ig.data.WorkOrder

/**
 * Execution SANS ECRAN (experimentale, desactivee par defaut).
 *
 * Charge la cible Instagram dans un WebView de service avec le cookie du compte,
 * detecte checkpoint/page de login, clique coeur/Suivre via JS apres delai,
 * puis confirme au moteur (qui appelle /check ou /report).
 *
 * Honnetete : Instagram peut bloquer le chargement headless, demander un checkpoint
 * ou ne pas rendre les boutons. En cas de doute le moteur libere (/ignore) a 520s.
 * Ne remplace pas la verification visuelle du mode ecran.
 */
class HeadlessExecutor private constructor(
    private val context: Context,
    private val order: WorkOrder,
    private val store: Store,
    private val onResult: (String) -> Unit
) {
    companion object {
        fun start(context: Context, order: WorkOrder, store: Store, onResult: (String) -> Unit) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                HeadlessExecutor(context.applicationContext, order, store, onResult).begin()
            }
        }
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var webView: WebView? = null
    @Volatile private var finished = false

    inner class Bridge {
        @JavascriptInterface
        fun actionConfirmed() {
            handler.post { finish(WorkerEngine.RESULT_DONE) }
        }

        @JavascriptInterface
        fun checkpointDetected(detail: String) {
            handler.post { finish(WorkerEngine.RESULT_CHECKPOINT) }
        }

        @JavascriptInterface
        fun sessionExpired() {
            handler.post { finish(WorkerEngine.RESULT_SESSION) }
        }

        @JavascriptInterface
        fun log(msg: String) {
            try { AppCore.engine.log("Headless @${order.account} : $msg") } catch (e: Exception) { }
        }
    }

    private fun finish(result: String) {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        try {
            webView?.stopLoading()
            webView?.destroy()
        } catch (e: Exception) { }
        webView = null
        onResult(result)
    }

    fun begin() {
        try {
            val wv = WebView(context)
            webView = wv
            val settings = wv.settings
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = store.uaFor(
                order.account,
                listOf(
                    "Mozilla/5.0 (Linux; Android 9; Moto Z3 Play) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36",
                    "Mozilla/5.0 (Linux; Android 9; moto z3 play) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.6045.193 Mobile Safari/537.36",
                    "Mozilla/5.0 (Linux; Android 10; Moto Z3 Play) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.6167.164 Mobile Safari/537.36"
                )
            )
            wv.addJavascriptInterface(Bridge(), "AndroidBridge")
            wv.webChromeClient = WebChromeClient()
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (finished) return
                    detectBlockedPage(view)
                    handler.postDelayed({ injectAutoClick(view) }, 3000L)
                }
            }
            handler.postDelayed({
                if (!finished) {
                    AppCore.engine.log("Headless @${order.account} : timeout interne 90s, liberation")
                    finish(WorkerEngine.RESULT_IGNORE)
                }
            }, 90_000L)

            val sessionId = store.getSessionPlain(order.account)
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
            if (sessionId.isNotBlank() && order.url.contains("instagram.com")) {
                cm.removeAllCookies {
                    cm.setCookie("https://www.instagram.com", "sessionid=$sessionId; path=/; domain=.instagram.com")
                    cm.flush()
                    wv.loadUrl(order.url)
                }
            } else {
                wv.loadUrl(order.url)
            }
        } catch (e: Exception) {
            try { AppCore.engine.log("Headless echec creation WebView : ${e.message}") } catch (ex: Exception) { }
            finish(WorkerEngine.RESULT_IGNORE)
        }
    }

    private fun detectBlockedPage(view: WebView?) {
        if (view == null || finished) return
        val js = """
            (function(){
              try {
                var u = location.href.toLowerCase();
                var t = (document.body ? document.body.innerText : '').toLowerCase();
                var phrases = ['try again later','we limit how often','temporarily blocked','suspicious activity','confirm your identity','help us confirm','we detected unusual','action blocked','unusual activity','challenge required'];
                var hit = '';
                for (var i=0;i<phrases.length;i++){ if (t.indexOf(phrases[i]) >= 0) { hit = phrases[i]; break; } }
                if (u.indexOf('/challenge') >= 0 || hit) { window.AndroidBridge.checkpointDetected(hit || u); return; }
                if (u.indexOf('/accounts/login') >= 0 || u.indexOf('accounts/login') >= 0) { window.AndroidBridge.sessionExpired(); return; }
              } catch(e) {}
            })();
        """.trimIndent()
        try { view.evaluateJavascript(js, null) } catch (e: Exception) { }
    }

    private fun injectAutoClick(view: WebView?) {
        if (view == null || finished) return
        val js = """
            (function(){
              function log(m){ try{ window.AndroidBridge.log(m); }catch(e){} }
              var done=false;
              function confirmLater(){
                if(done) return; done=true;
                setTimeout(function(){ try{ window.AndroidBridge.actionConfirmed(); }catch(e){} }, 2000);
              }
              try {
                var unlikeSvg = document.querySelector('svg[aria-label="Unlike"]');
                if (unlikeSvg) { log('deja like'); confirmLater(); return; }
                var likeSvg = document.querySelector('svg[aria-label="Like"]');
                if (likeSvg) {
                  var b1 = likeSvg.closest('button') || likeSvg.parentElement;
                  if (b1) { b1.click(); log('coeur clique'); confirmLater(); return; }
                }
                var btns = document.querySelectorAll('button');
                for (var j=0;j<btns.length;j++){
                  var t = (btns[j].innerText || '').trim();
                  if (t === 'Follow' || t === 'Suivre') {
                    btns[j].click(); log('suivre clique'); confirmLater(); return;
                  }
                }
                log('bouton introuvable en headless : liberation');
                window.AndroidBridge.log('introuvable');
              } catch(e) { log('erreur headless : '+e); }
            })();
        """.trimIndent()
        try { view.evaluateJavascript(js, null) } catch (e: Exception) { }
    }
}
