package com.prworker.ig

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.net.Uri
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import com.prworker.ig.data.Store
import com.prworker.ig.data.IgAccount
import com.prworker.ig.data.UsernameNorm
import com.prworker.ig.worker.IgCookies
import com.prworker.ig.worker.WorkerEngine

/**
 * Executeur Instagram : ouvre la cible dans un WebView connecte au bon compte.
 *
 * - Si un sessionid est importe pour ce compte, les cookies sont remplaces avant chargement
 *   (aucun mot de passe Instagram n'est jamais demande ni stocke).
 * - Boutons manuels par defaut : l'utilisateur fait reellement le like/follow,
 *   puis touche "J'ai fait l'action" -> l'app envoie /check ou /report.
 * - Auto-clic experimental (desactive par defaut) : clique le coeur / Suivre quand la page
 *   est chargee, apres un delai. Instagram peut detecter l'automatisation :
 *   checkpoint, limite d'action, voire bannissement. Comptes secondaires uniquement.
 */
class ExecutorActivity : Activity() {

    private lateinit var store: Store
    private lateinit var webView: WebView
    private lateinit var tvAccount: TextView
    private lateinit var tvSub: TextView
    private lateinit var tvTtl: TextView
    private lateinit var progress: ProgressBar
    private lateinit var autoHint: TextView

    private var account: String = ""
    private var orderId: Long = 0L
    private var reward: Double = 0.0
    private var action: String = ""
    private var deadlineMs: Long = 0L
    private var confirmOnly: Boolean = false
    private var allowAuto: Boolean = false
    private var finished = false
    private var browseOnly: Boolean = false

    // Comptes Instagram detectes dans les pages visitees (profil courant, navigation,
    // selecteur de comptes Meta) : proposes au choix lors de la validation de session.
    private val detectedAccounts = LinkedHashSet<String>()

    private val reservedSegments = setOf(
        "accounts", "explore", "direct", "reels", "reel", "p", "stories", "login",
        "signup", "challenge", "invite", "legal", "about", "blog", "developer",
        "terms", "privacy", "help", "tv", "notifications", "messages", "settings",
        "switcher", "session", "auth", "watch", "music", "sound"
    )

    private val handler = Handler(Looper.getMainLooper())

    private val countdownTick = object : Runnable {
        override fun run() {
            if (finished) return
            if (deadlineMs > 0L && orderId > 0L) {
                val left = deadlineMs - System.currentTimeMillis()
                if (left <= 0L) {
                    // TTL depasse : on libere proprement, PR.SOCIAL repondra order_not_taken si besoin.
                    finishWith(WorkerEngine.RESULT_IGNORE, expired = true)
                    return
                }
                val m = left / 60000L
                val s = (left / 1000L) % 60L
                tvTtl.text = "%d:%02d".format(m, s)
                tvTtl.setTextColor(if (left < 120_000L) 0xFFE74C3C.toInt() else 0xFFF5B041.toInt())
            } else {
                tvTtl.text = "—"
            }
            handler.postDelayed(this, 300L)
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun actionConfirmed() {
            handler.post { if (!finished) finishWith(WorkerEngine.RESULT_DONE, fromAuto = true) }
        }

        @JavascriptInterface
        fun checkpointDetected(detail: String) {
            handler.post { if (!finished) finishWith(WorkerEngine.RESULT_CHECKPOINT) }
        }

        @JavascriptInterface
        fun sessionExpired() {
            handler.post { if (!finished) finishWith(WorkerEngine.RESULT_SESSION) }
        }

        @JavascriptInterface
        fun linkBroken() {
            handler.post {
                if (!finished) {
                    tvSub.text = "Lien Instagram indisponible : annulation automatique, tache suivante..."
                    finishWith(WorkerEngine.RESULT_CANCEL)
                }
            }
        }

        @JavascriptInterface
        fun alreadyDone() {
            handler.post {
                if (!finished) {
                    tvSub.text = "Action deja faite sur Instagram : ordre libere sans rapport"
                    finishWith(WorkerEngine.RESULT_IGNORE)
                }
            }
        }

        @JavascriptInterface
        fun requested() {
            handler.post {
                if (!finished) {
                    tvSub.text = "Compte prive : demande envoyee (pas un suivi) : ordre libere, tache suivante"
                    finishWith(WorkerEngine.RESULT_REQUESTED)
                }
            }
        }

        @JavascriptInterface
        fun accountsDetected(csv: String) {
            handler.post {
                csv.split(",").forEach { raw ->
                    val u = raw.trim().lowercase().removePrefix("@")
                    if (u.isNotBlank() && u !in reservedSegments) detectedAccounts.add(u)
                }
            }
        }

        @JavascriptInterface
        fun log(msg: String) {
            handler.post { tvSub.text = "Instagram : $msg" }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_executor)
        store = Store(this)

        account = intent.getStringExtra("account").orEmpty()
        orderId = intent.getLongExtra("order_id", 0L)
        reward = intent.getDoubleExtra("reward", 0.0)
        action = intent.getStringExtra("action").orEmpty()
        deadlineMs = intent.getLongExtra("deadline_ms", 0L)
        confirmOnly = intent.getBooleanExtra("confirm_only", false)
        allowAuto = intent.getBooleanExtra("allow_auto", false)
        browseOnly = intent.getBooleanExtra("browse_only", false)
        val url = intent.getStringExtra("url").orEmpty().ifBlank { "https://www.instagram.com/" }

        tvAccount = findViewById(R.id.tvAccount)
        tvSub = findViewById(R.id.tvOrderSub)
        tvTtl = findViewById(R.id.tvTtl)
        progress = findViewById(R.id.webProgress)
        autoHint = findViewById(R.id.autoHint)
        webView = findViewById(R.id.webView)

        tvAccount.text = "@$account"
        tvSub.text = buildSub()
        val btnDone = findViewById<Button>(R.id.btnDone)
        btnDone.text = when {
            browseOnly -> "✓  Choisir le compte et valider"
            action == "interfollow" -> "✓  J'ai suivi ce compte"
            confirmOnly -> "♥  J'ai liké ce post"
            else -> "♥  J'ai fait l'action"
        }
        if (store.autoClickOn && allowAuto) autoHint.visibility = View.VISIBLE

        findViewById<Button>(R.id.btnBack).setOnClickListener { onBackPressed() }
        btnDone.setOnClickListener {
            if (browseOnly) validateBrowseSession() else finishWith(WorkerEngine.RESULT_DONE)
        }
        findViewById<Button>(R.id.btnIgnore).setOnClickListener { finishWith(WorkerEngine.RESULT_IGNORE) }
        findViewById<Button>(R.id.btnCancel).setOnClickListener { finishWith(WorkerEngine.RESULT_CANCEL) }

        configureWebView(url)
        handler.post(countdownTick)
    }

    private fun buildSub(): String {
        val money = String.format(java.util.Locale.US, "$%.4f", reward)
        return if (browseOnly) {
            "Reconnexion @$account : connecte-toi a Instagram, choisis le BON compte (un compte Meta peut contenir plusieurs comptes IG), puis touche Choisir le compte et valider"
        } else if (action == "interfollow") {
            "Inter-follow interne : @${account} suit ce profil (hors PR.SOCIAL, rien a reporter)"
        } else if (confirmOnly) {
            "Confirmation du compte · like le post puis reviens"
        } else {
            "Ordre #$orderId · $action · $money · fais l'action sur ce compte"
        }
    }

    private fun configureWebView(startUrl: String) {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        // Economie de donnees : pas de photos/videos Instagram chargees si active.
        settings.loadsImagesAutomatically = !store.blockImages
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        // UA mobile Android 9 : Instagram web fonctionne, pas besoin d'un UA desktop trompeur.
        settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 9; Moto Z3 Play) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(Bridge(), "AndroidBridge")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                try {
                    val code = errorResponse?.statusCode ?: 0
                    if (!browseOnly && request?.isForMainFrame == true && (code == 404 || code == 410)) {
                        finishWith(WorkerEngine.RESULT_CANCEL)
                    }
                } catch (e: Exception) { }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                progress.visibility = View.GONE
                // Capture la session Instagram complete de ce compte (mode tache uniquement ;
                // en reconnexion, la capture se fait au moment de la validation explicite).
                if (!browseOnly && !url.isNullOrBlank() && url.contains("instagram.com")) {
                    try { IgCookies.capture(store, account) } catch (e: Exception) { }
                }
                addUrlCandidate(url)
                detectAccountsPage(view)
                detectBlockedPage(view)
                if (store.autoClickOn && allowAuto && !finished) {
                    handler.postDelayed({ injectAutoClick() }, 2500L)
                }
            }
        }
        webView.setDownloadListener { _, _, _, _, _ -> }

        if (startUrl.contains("instagram.com")) {
            // IMPORTANT : pas de removeAllCookies() ici. Le CookieManager est partage
            // avec le navigateur PR.SOCIAL : tout effacer detruirait sa connexion
            // a chaque ouverture de l'Executor. On restaure seulement la session
            // complete du compte Instagram concerne (cf. IgCookies).
            IgCookies.apply(store, account)
        }
        webView.loadUrl(startUrl)
    }

    /** Detection checkpoint / limite Instagram / session expiree a partir du texte visible. */
    private fun detectBlockedPage(view: WebView?) {
        if (view == null || finished) return
        // Mode reconnexion : la page de login / de challenge est volontairement ouverte
        // pour que l'utilisateur se connecte. Ne jamais fermer l'ecran automatiquement.
        if (browseOnly) return
        val js = """
            (function(){
              try {
                var u = location.href.toLowerCase();
                var t = ((document.body ? document.body.innerText : '') + '').toLowerCase().split('’').join("'");
                var broken = ["this page isn't available","this page is not available","sorry, this page isn't available","the link may be broken","this page may have been removed","page not found","cette page n'est malheureusement pas disponible","cette page n'est pas disponible","le lien que vous avez suivi peut-être rompu","la page a été supprimée","esta página no está disponible","esta página não está disponível"];
                var isBroken = false;
                for (var b = 0; b < broken.length; b++) { if (t.indexOf(broken[b]) >= 0) { isBroken = true; break; } }
                if (isBroken || u.indexOf('/404') >= 0) { window.AndroidBridge.linkBroken(); return; }
                var phrases = ['try again later','we limit how often','temporarily blocked','suspicious activity','confirm your identity','help us confirm','we detected unusual','action blocked','unusual activity','challenge required','we restrict certain activity','reessayer plus tard','réessayer plus tard','nous limitons la fréquence','nous limitons la frequence','action bloquée','action bloquee','nous restreignons certaines activités','veuillez réessayer plus tard'];
                var hit = '';
                for (var i=0;i<phrases.length;i++){ if (t.indexOf(phrases[i]) >= 0) { hit = phrases[i]; break; } }
                if (u.indexOf('/challenge') >= 0 || hit) { window.AndroidBridge.checkpointDetected(hit || u); return; }
                if (u.indexOf('/accounts/login') >= 0) { window.AndroidBridge.sessionExpired(); return; }
              } catch(e) {}
            })();
        """.trimIndent()
        try { view.evaluateJavascript(js, null) } catch (e: Exception) { }
    }

    private fun injectAutoClick() {
        if (finished) return
        val js = """
            (function(){
              function log(m){ try{ window.AndroidBridge.log(m); }catch(e){} }
              var done=false;
              function confirmLater(){
                if(done) return; done=true;
                setTimeout(function(){ try{ window.AndroidBridge.actionConfirmed(); }catch(e){} }, 1800);
              }
              try {
                // LIKE : bouton coeur. Apres un like, l'aria-label devient Unlike / Je n'aime plus.
                var unlikeSvg = document.querySelector('svg[aria-label="Unlike"], svg[aria-label="Unlike"], svg[aria-label*="Unlike"]');
                if (unlikeSvg) { log('deja like : liberation sans rapport'); try{ window.AndroidBridge.alreadyDone(); }catch(e){} return 'already'; }
                var likeSvg = document.querySelector('svg[aria-label="Like"]');
                if (!likeSvg) {
                  var all = document.querySelectorAll('svg[aria-label]');
                  for (var i=0;i<all.length;i++){
                    var lab = all[i].getAttribute('aria-label') || '';
                    if (lab === 'Like' || lab === "J\u2019aime") { likeSvg = all[i]; break; }
                  }
                }
                if (likeSvg) {
                  var b1 = likeSvg.closest('button') || likeSvg.parentElement;
                  if (b1) { b1.click(); log('coeur clique'); confirmLater(); return 'liked'; }
                }
                // FOLLOW : bouton avec le texte exact.
                var btns = document.querySelectorAll('button');
                for (var r=0;r<btns.length;r++){
                  var rt = (btns[r].innerText || '').trim();
                  if (rt === 'Requested' || rt === 'Demandé' || rt === 'Demandée') {
                    log('compte prive : demande envoyee, pas un suivi valide');
                    try{ window.AndroidBridge.requested(); }catch(e){}
                    return 'requested';
                  }
                }
                for (var k=0;k<btns.length;k++){
                  var tt = (btns[k].innerText || '').trim();
                  if (tt === 'Following' || tt === 'Followed' || tt === 'Abonné' || tt === 'Abonnée' || tt === 'Suivi' || tt === 'Suivie') {
                    log('deja suivi : liberation sans rapport'); try{ window.AndroidBridge.alreadyDone(); }catch(e){} return 'already-follow';
                  }
                }
                for (var j=0;j<btns.length;j++){
                  var t = (btns[j].innerText || '').trim();
                  if (t === 'Follow' || t === 'Suivre' || t === 'Suivre' ) {
                    btns[j].click(); log('suivre clique'); confirmLater(); return 'followed';
                  }
                }
                log('bouton introuvable : fais-le a la main puis J\'ai fait l\'action');
                return 'notfound';
              } catch(e) { log('erreur auto : '+e); return 'error'; }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            tvSub.text = "Auto-clic : $result"
        }
    }

    private fun addUrlCandidate(url: String?) {
        if (url.isNullOrBlank()) return
        try {
            val first = Uri.parse(url).pathSegments.firstOrNull()
                ?.lowercase()?.removePrefix("@").orEmpty()
            if (first.matches(Regex("[a-z0-9._]{2,30}")) && first !in reservedSegments) {
                detectedAccounts.add(first)
            }
        } catch (e: Exception) { }
    }

    /**
     * Cherche les pseudos Instagram visibles dans la page :
     * URL de profil courante, og:title "( @pseudo )", et liens de navigation
     * (barre latérale / bas de page = profil du compte connecte).
     * Retourne les candidats en CSV via le bridge et en valeur de retour.
     */
    private fun scrapeAccountsScript(): String = """
        (function(){
          var reserved = {'accounts':1,'explore':1,'direct':1,'reels':1,'reel':1,'p':1,'stories':1,'login':1,'signup':1,'challenge':1,'invite':1,'legal':1,'about':1,'blog':1,'developer':1,'terms':1,'privacy':1,'help':1,'tv':1,'notifications':1,'messages':1,'settings':1,'switcher':1,'auth':1};
          var out = [];
          function valid(u){ return u && /^[a-z0-9._]{2,30}$/.test(u) && !reserved[u]; }
          function add(u){ if(!u) return; u = String(u).toLowerCase().replace(/^@/,''); if(valid(u) && out.indexOf(u) < 0) out.push(u); }
          function fromHref(h){ try { var parts = new URL(h, location.href).pathname.split('/').filter(Boolean); if (parts.length >= 1) add(parts[0]); } catch(e){} }
          var seg = location.pathname.split('/').filter(Boolean);
          if (seg.length >= 1) add(seg[0]);
          try {
            var m = document.querySelector('meta[property="og:title"]');
            if (m) { var tx = m.getAttribute('content') || ''; var mm = tx.match(/\(@([a-z0-9._]+)\)/i); if (mm) add(mm[1]); }
          } catch(e){}
          try {
            var links = document.querySelectorAll('header a[href], nav a[href], [role="navigation"] a[href]');
            for (var i = 0; i < links.length; i++) fromHref(links[i].href);
          } catch(e){}
          try { window.AndroidBridge.accountsDetected(out.join(',')); } catch(e){}
          return out.join(',');
        })();
    """.trimIndent()

    private fun detectAccountsPage(view: WebView?) {
        if (view == null || finished) return
        try {
            view.evaluateJavascript(scrapeAccountsScript()) { result ->
                val cleaned = result?.trim()?.trim('"').orEmpty()
                cleaned.split(",").forEach { raw ->
                    val u = raw.trim().lowercase().removePrefix("@")
                    if (u.isNotBlank() && u !in reservedSegments) detectedAccounts.add(u)
                }
            }
        } catch (e: Exception) { }
    }

    /** Mode reconnexion : scrape une derniere fois puis laisse choisir le compte a valider. */
    private fun validateBrowseSession() {
        if (finished) return
        try {
            webView.evaluateJavascript(scrapeAccountsScript()) { result ->
                val cleaned = result?.trim()?.trim('"').orEmpty()
                cleaned.split(",").forEach { raw ->
                    val u = raw.trim().lowercase().removePrefix("@")
                    if (u.isNotBlank() && u !in reservedSegments) detectedAccounts.add(u)
                }
                if (!finished) showAccountSelectionDialog()
            }
        } catch (e: Exception) {
            showAccountSelectionDialog()
        }
    }

    private fun showAccountSelectionDialog() {
        if (finished || isFinishing) return
        val candidates = ArrayList<String>()
        for (u in detectedAccounts) {
            if (u.isNotBlank() && u !in candidates) candidates.add(u)
        }
        val requested = account.lowercase()
        if (requested.isNotBlank() && requested !in candidates) candidates.add(requested)
        if (candidates.isEmpty()) candidates.add(requested)
        var selectedIdx = candidates.indexOf(requested)
        if (selectedIdx < 0) selectedIdx = 0
        val items = candidates.map { u ->
            if (u.equals(requested, ignoreCase = true)) "@$u (compte demande)" else "@$u"
        }.toTypedArray()
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Valider le compte Instagram")
        builder.setMessage(
            "Un compte Meta peut contenir plusieurs comptes Instagram. Choisis CELUI auquel appartient cette session, puis Valider : la session sera enregistree pour ce compte uniquement.\n\n" +
                "Si le bon compte n'est pas dans la liste, connecte-toi avec ce compte dans la page (selecteur Meta), reviens ici et continue."
        )
        builder.setSingleChoiceItems(items, selectedIdx) { _, which -> selectedIdx = which }
        builder.setPositiveButton("Valider") { _, _ ->
            validateChosenAccount(candidates[selectedIdx])
        }
        builder.setNegativeButton("Pas encore") { d, _ -> d.dismiss() }
        builder.show()
    }

    private fun validateChosenAccount(chosenRaw: String) {
        if (finished) return
        val chosen = chosenRaw.trim().lowercase().removePrefix("@")
        val cookie = try {
            CookieManager.getInstance().getCookie("https://www.instagram.com") ?: ""
        } catch (e: Exception) {
            ""
        }
        val sid = UsernameNorm.extractSessionId(cookie)
        if (sid.isBlank()) {
            val b = AlertDialog.Builder(this)
            b.setTitle("Session introuvable")
            b.setMessage(
                "Aucune session Instagram active n'a ete detectee dans le navigateur. Termine d'abord la connexion dans la page (avec le bon compte Meta), puis touche a nouveau Choisir le compte et valider.\n\n" +
                    "Si tu as deja importe un sessionid pour @$chosen, tu peux simplement quitter cette page."
            )
            b.setPositiveButton("Compris") { d, _ -> d.dismiss() }
            b.setNeutralButton("Quitter sans valider") { _, _ -> finishWith(WorkerEngine.RESULT_IGNORE) }
            b.show()
            return
        }
        try {
            if (store.getAccount(chosen) == null) store.upsertAccount(IgAccount(chosen))
            store.setSession(chosen, sid)
            // Session complete conservee pour ce compte (comme un profil de la reference).
            try { store.setCookies(chosen, cookie) } catch (e: Exception) { }
            store.clearHealth(chosen)
            store.setWaitUntil(chosen, 0L)
        } catch (e: Exception) { }
        account = chosen
        finishWith(WorkerEngine.RESULT_DONE)
    }

    fun finishWith(result: String, expired: Boolean = false, fromAuto: Boolean = false) {
        if (finished) return
        finished = true
        handler.removeCallbacks(countdownTick)
        val data = Intent()
        data.putExtra("result_action", result)
        data.putExtra("order_id", orderId)
        data.putExtra("account", account)
        data.putExtra("confirm_only", confirmOnly)
        data.putExtra("browse_only", intent.getBooleanExtra("browse_only", false))
        data.putExtra("local_confirm", intent.getBooleanExtra("local_confirm", false))
        data.putExtra("detected_account", account)
        data.putExtra("detected_accounts", detectedAccounts.joinToString(","))
        data.putExtra("expired", expired)
        data.putExtra("from_auto", fromAuto)
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    override fun onBackPressed() {
        if (finished) return
        if (orderId <= 0L) {
            finishWith(WorkerEngine.RESULT_IGNORE)
            return
        }
        androidxDialogIgnoreOnly()
    }

    private fun androidxDialogIgnoreOnly() {
        val builder = android.app.AlertDialog.Builder(this)
        builder.setTitle("Libérer cet ordre ?")
        builder.setMessage("Si tu reviens sans faire l'action, l'app envoie /ignore et le compte redevient libre. Tu peux aussi rester sur la page (environ 8 min avant expiration automatique).")
        builder.setPositiveButton("Libérer (/ignore)") { _, _ -> finishWith(WorkerEngine.RESULT_IGNORE) }
        builder.setNegativeButton("Rester") { d, _ -> d.dismiss() }
        builder.show()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try {
            webView.stopLoading()
            webView.clearHistory()
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (e: Exception) {
            // deja detruit
        }
        super.onDestroy()
    }
}
