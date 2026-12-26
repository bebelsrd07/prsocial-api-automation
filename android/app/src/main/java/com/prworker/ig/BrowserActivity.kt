package com.prworker.ig

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.view.inputmethod.EditorInfo
import com.prworker.ig.data.Store
import com.prworker.ig.worker.IgCookies

/**
 * Petit navigateur PR.SOCIAL integre (compte, solde, retraits, cle API).
 * L'API worker n'a pas d'endpoint de balance/paiement : tout cela reste sur le site,
 * donc connexion manuelle ici, dans un WebView separe de l'executor Instagram.
 * Aucune donnee n'est partagee avec des tiers : la page chargee est pr.social uniquement.
 *
 * v5 : boutons "Pilote" = pilote de missions du site (reecriture propre inspiree du
 * fonctionnement de la reference "SocialBot", aucun code repris) :
 * tri meilleures offres, ouverture de la meilleure fiche, Commencer, action
 * Instagram dans ce meme navigateur (session du compte choisi), retour, Verifier,
 * tache suivante quand les places sont prises ou le type ne convient pas.
 * Le pilote lit aussi les compteurs du tableau de bord (aujourd'hui, verification,
 * rejetees, verse) et les conserve dans le stockage.
 */
class BrowserActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var titleTv: TextView
    private lateinit var urlEt: EditText
    private lateinit var btnPilot: Button
    private lateinit var pilotStatusTv: TextView
    private lateinit var store: Store

    private val handler = Handler(Looper.getMainLooper())

    // Etat du pilote de missions.
    private var pilotPhase: String = "idle" // idle | onIg
    private var pilotIgType: String = "follow"
    private var pilotVerifyPending: Boolean = false
    private var pilotReturnUrl: String = ""
    private var pilotLastPrUrl: String = ""
    private var pilotIgRetries: Int = 0
    private var pilotPausedUntil: Long = 0L

    inner class PilotBridge {
        @JavascriptInterface
        fun pilotLink(url: String, type: String) {
            handler.post { onPilotLink(url, type) }
        }

        @JavascriptInterface
        fun pilotLog(msg: String) {
            handler.post {
                setPilotStatus(msg)
                logEngine("Pilote : $msg")
            }
        }

        @JavascriptInterface
        fun pilotStats(csv: String) {
            handler.post { onPilotStats(csv) }
        }

        @JavascriptInterface
        fun pilotVerifyResult(kind: String) {
            handler.post {
                pilotVerifyPending = false
                logEngine("Pilote : verification $kind")
            }
        }

        @JavascriptInterface
        fun igConfirmed() {
            handler.post { pilotBackToPr("action Instagram faite, retour a la verification") }
        }

        @JavascriptInterface
        fun igAlready() {
            handler.post { pilotBackToPr("action deja presente sur Instagram, retour PR.SOCIAL") }
        }

        @JavascriptInterface
        fun igRequested() {
            handler.post { pilotBackToPr("compte prive : demande envoyee (pas un suivi), retour PR.SOCIAL") }
        }

        @JavascriptInterface
        fun igNotFound() {
            handler.post { onPilotIgNotFound() }
        }

        @JavascriptInterface
        fun igBlocked(kind: String) {
            handler.post { onPilotIgBlocked(kind) }
        }
    }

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
        store = Store(this)

        val savedUrl = store.browserUrl
        val url = intent.getStringExtra("url")?.ifBlank { null } ?: savedUrl.ifBlank { "https://pr.social/" }
        val title = intent.getStringExtra("title")?.ifBlank { null } ?: "PR.SOCIAL"
        if (url.contains("pr.social")) pilotLastPrUrl = url

        titleTv = findViewById(R.id.browserTitle)
        titleTv.text = title
        progress = findViewById(R.id.browserProgress)
        webView = findViewById(R.id.browserWeb)
        btnPilot = findViewById(R.id.btnPilot)
        pilotStatusTv = findViewById(R.id.pilotStatus)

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
            try { store.browserUrl = normalized } catch (e: Exception) { }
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
        btnPilot.setOnClickListener { onPilotToggle() }

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        // Economie de donnees : pas de photos/instagram chargees inutilement dans le pilote.
        try { settings.loadsImagesAutomatically = !store.blockImages } catch (e: Exception) { }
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
        webView.addJavascriptInterface(PilotBridge(), "PilotBridge")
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
                val u = url.orEmpty()
                if (u.contains("instagram.com") && pilotPhase == "onIg") {
                    val acct = store.missionPilotAccount
                    if (acct.isNotBlank()) {
                        try { IgCookies.capture(store, acct) } catch (e: Exception) { }
                    }
                    detectPilotBlocked(view)
                    handler.postDelayed({
                        if (pilotPhase == "onIg" && !isFinishing) injectPilotIgClick(view, pilotIgType)
                    }, 2800L)
                } else if (u.contains("pr.social")) {
                    pilotLastPrUrl = u
                    if (store.missionPilotOn && System.currentTimeMillis() >= pilotPausedUntil) {
                        injectPilotAgent(view)
                    }
                }
            }
        }
        refreshPilotUi()
        webView.loadUrl(url)
    }

    // ---------- Pilote de missions ----------

    private fun logEngine(msg: String) {
        try { AppCore.engine.log(msg) } catch (e: Exception) { }
    }

    private fun setPilotStatus(msg: String) {
        try {
            pilotStatusTv.text = msg
            pilotStatusTv.visibility = android.view.View.VISIBLE
        } catch (e: Exception) { }
    }

    private fun refreshPilotUi() {
        val on = store.missionPilotOn
        btnPilot.text = if (on) "■ Pilote" else "▶ Pilote"
        val acct = store.missionPilotAccount
        pilotStatusTv.text = when {
            on && acct.isNotBlank() -> "Pilote actif (@$acct)"
            on -> "Pilote actif"
            else -> "Pilote missions : desactive"
        }
        pilotStatusTv.visibility = android.view.View.VISIBLE
    }

    private fun onPilotToggle() {
        if (store.missionPilotOn) {
            store.missionPilotOn = false
            pilotVerifyPending = false
            pilotPhase = "idle"
            try { webView.evaluateJavascript("if(window.__mpStop)window.__mpStop();", null) } catch (e: Exception) { }
            refreshPilotUi()
            setPilotStatus("Pilote arrete")
            logEngine("Pilote de missions arrete")
            return
        }
        val acct = store.missionPilotAccount
        if (acct.isNotBlank() && store.getSessionPlain(acct).isNotBlank()) {
            turnPilotOn()
        } else {
            pickPilotAccount()
        }
    }

    private fun turnPilotOn() {
        store.missionPilotOn = true
        pilotPausedUntil = 0L
        refreshPilotUi()
        setPilotStatus("Pilote demarre (@${store.missionPilotAccount}) : ouverture des missions...")
        logEngine("Pilote de missions demarre pour @${store.missionPilotAccount}")
        val u = webView.url ?: ""
        if (u.contains("pr.social")) injectPilotAgent(webView)
    }

    private fun pickPilotAccount() {
        val ready = store.allAccounts().filter { store.getSessionPlain(it.username).isNotBlank() }
        if (ready.isEmpty()) {
            val b = AlertDialog.Builder(this)
            b.setTitle("Pilote : aucun compte pret")
            b.setMessage(
                "Le pilote agit sur Instagram avec un compte dont la session est importee. " +
                    "Va d'abord dans l'onglet Comptes, importe/valide la session d'un compte (Reconnecter), puis reviens ici."
            )
            b.setPositiveButton("Compris") { d, _ -> d.dismiss() }
            b.show()
            return
        }
        val names = ready.map { "@" + it.username }.toTypedArray()
        var sel = ready.indexOfFirst { it.username == store.missionPilotAccount }
        if (sel < 0) sel = 0
        val b = AlertDialog.Builder(this)
        b.setTitle("Compte du pilote")
        b.setMessage("Ce compte fera les actions Instagram des missions du site, avec sa propre session conservee.")
        b.setSingleChoiceItems(names, sel) { _, which -> sel = which }
        b.setPositiveButton("Valider et demarrer") { _, _ ->
            store.missionPilotAccount = ready[sel].username
            turnPilotOn()
        }
        b.setNegativeButton("Annuler") { d, _ -> d.dismiss() }
        b.show()
    }

    private fun injectPilotAgent(view: WebView?) {
        if (view == null || isFinishing) return
        // __mpStarted permet a l'agent (nouvelle page apres le retour d'Instagram)
        // de reprendre directement sur Verification plutot que de recommencer.
        val prefix = "window.__mpAllowLike=${store.missionPilotAllowLike};" +
            "window.__mpStarted=$pilotVerifyPending;"
        try {
            view.evaluateJavascript(prefix + "\n" + PILOT_AGENT_JS, null)
        } catch (e: Exception) { }
    }

    private fun onPilotLink(url: String, type: String) {
        if (pilotPhase == "onIg") return // deja en cours d'action
        val acct = store.missionPilotAccount
        if (acct.isBlank()) {
            setPilotStatus("Pilote : aucun compte choisi, arret")
            store.missionPilotOn = false
            refreshPilotUi()
            return
        }
        pilotPhase = "onIg"
        pilotIgType = if (type == "like") "like" else "follow"
        pilotVerifyPending = true
        pilotIgRetries = 0
        pilotReturnUrl = pilotLastPrUrl.ifBlank { store.browserUrl }
        IgCookies.apply(store, acct)
        setPilotStatus("Instagram : " + pilotIgType + " en cours sur @$acct...")
        logEngine("Pilote : action $pilotIgType sur @$acct -> $url")
        webView.loadUrl(url)
    }

    private fun pilotBackToPr(reason: String) {
        if (pilotPhase != "onIg") return
        pilotPhase = "idle"
        setPilotStatus("Pilote : $reason")
        logEngine("Pilote : $reason")
        val target = pilotReturnUrl.ifBlank { pilotLastPrUrl.ifBlank { store.browserUrl } }
        handler.postDelayed({
            if (!isFinishing) {
                try { webView.loadUrl(target) } catch (e: Exception) { }
            }
        }, 700L)
    }

    private fun onPilotIgNotFound() {
        if (pilotPhase != "onIg") return
        if (pilotIgRetries < 1) {
            pilotIgRetries++
            setPilotStatus("Pilote : bouton Instagram introuvable, nouvel essai...")
            handler.postDelayed({
                if (pilotPhase == "onIg" && !isFinishing) injectPilotIgClick(webView, pilotIgType)
            }, 4000L)
        } else {
            pilotBackToPr("bouton Instagram introuvable malgre l'essai, retour PR.SOCIAL")
        }
    }

    private fun onPilotIgBlocked(kind: String) {
        if (pilotPhase != "onIg") return
        val acct = store.missionPilotAccount
        val now = System.currentTimeMillis()
        when (kind) {
            "checkpoint" -> {
                if (acct.isNotBlank()) {
                    val until = now + store.checkpointRestHours * 3_600_000L
                    try {
                        store.setWaitUntil(acct, until)
                        store.setHealth(acct, "checkpoint", "Instagram limite ce compte (pilote missions)", until)
                    } catch (e: Exception) { }
                }
                pilotPausedUntil = now + 15 * 60_000L
                pilotBackToPr("Instagram limite le compte (checkpoint) : pilote en pause 15 min")
            }
            "session" -> {
                if (acct.isNotBlank()) {
                    try { store.setHealth(acct, "session_expired", "Session expiree : reconnecte ce compte", now + 3_600_000L) } catch (e: Exception) { }
                }
                pilotPausedUntil = now + 15 * 60_000L
                pilotBackToPr("session Instagram expiree : reconnecte le compte du pilote")
            }
            else -> pilotBackToPr("lien Instagram indisponible, retour PR.SOCIAL")
        }
    }

    private fun onPilotStats(csv: String) {
        try {
            val parts = csv.split(",")
            if (parts.size < 5) return
            val todayUsd = parts[0].trim().toDoubleOrNull()
            val todayN = parts[1].trim().toIntOrNull()
            val ver = parts[2].trim().toIntOrNull()
            val rej = parts[3].trim().toIntOrNull()
            val paid = parts[4].trim().toDoubleOrNull()
            if (todayUsd != null) store.siteTodayUsd = todayUsd
            if (todayN != null) store.siteTodayCount = todayN
            if (ver != null) store.siteVerifying = ver
            if (rej != null) store.siteRejected = rej
            if (paid != null) store.sitePaidUsd = paid
            if (todayUsd != null || ver != null || rej != null || paid != null) {
                store.siteStatsAtMs = System.currentTimeMillis()
                var line = "Site PR.SOCIAL :"
                if (todayUsd != null) line += " aujourd'hui " + String.format(java.util.Locale.US, "$%.2f", todayUsd) +
                    if (todayN != null) " ($todayN)" else ""
                if (ver != null) line += " · vérif. $ver"
                if (rej != null) line += " · rejetées $rej"
                if (paid != null) line += " · versé " + String.format(java.util.Locale.US, "$%.2f", paid)
                setPilotStatus(line)
            }
        } catch (e: Exception) { }
    }

    private fun detectPilotBlocked(view: WebView?) {
        if (view == null) return
        val js = """
            (function(){
              try {
                var u = location.href.toLowerCase();
                var t = ((document.body ? document.body.innerText : '') + '').toLowerCase().split('’').join("'");
                var broken = ["this page isn't available","this page is not available","the link may be broken","page not found","cette page n'est malheureusement pas disponible","cette page n'est pas disponible","cette page n'existe plus"];
                for (var b=0;b<broken.length;b++){ if(t.indexOf(broken[b])>=0){ window.PilotBridge.igBlocked('broken'); return; } }
                var phrases = ['try again later','we limit how often','temporarily blocked','action blocked','challenge required','we restrict certain activity','reessayer plus tard','réessayer plus tard','nous limitons la fréquence','action bloquée','veuillez réessayer plus tard'];
                for (var i=0;i<phrases.length;i++){ if(t.indexOf(phrases[i])>=0){ window.PilotBridge.igBlocked('checkpoint'); return; } }
                if (u.indexOf('/challenge')>=0){ window.PilotBridge.igBlocked('checkpoint'); return; }
                if (u.indexOf('/accounts/login')>=0){ window.PilotBridge.igBlocked('session'); return; }
              } catch(e) {}
            })();
        """.trimIndent()
        try { view.evaluateJavascript(js, null) } catch (e: Exception) { }
    }

    private fun injectPilotIgClick(view: WebView?, type: String) {
        if (view == null) return
        val js = """
            (function(){
              function plog(m){ try{ window.PilotBridge.pilotLog('IG : '+m); }catch(e){} }
              function confirmed(){
                setTimeout(function(){ try{ window.PilotBridge.igConfirmed(); }catch(e){} }, 2000);
              }
              try {
                var unlikeSvg = document.querySelector('svg[aria-label="Unlike"]');
                if (unlikeSvg) { plog('deja like'); try{ window.PilotBridge.igAlready(); }catch(e){} return; }
                var likeSvg = document.querySelector('svg[aria-label="Like"]');
                if (!likeSvg) {
                  var all = document.querySelectorAll('svg[aria-label]');
                  for (var i=0;i<all.length;i++){
                    var lab = all[i].getAttribute('aria-label') || '';
                    if (lab === 'Like' || lab === "J\u2019aime" || lab === "J'aime" || lab === 'Aimer') { likeSvg = all[i]; break; }
                  }
                }
                if (likeSvg) {
                  var b1 = likeSvg.closest('button') || likeSvg.parentElement;
                  if (b1) { b1.click(); plog('coeur clique'); confirmed(); return; }
                }
                var btns = document.querySelectorAll('button');
                for (var r=0;r<btns.length;r++){
                  var rt = (btns[r].innerText || '').trim();
                  if (rt === 'Requested' || rt === 'Demandé' || rt === 'Demandée') {
                    plog('compte prive : demande envoyee'); try{ window.PilotBridge.igRequested(); }catch(e){}
                    return;
                  }
                }
                for (var k=0;k<btns.length;k++){
                  var tt = (btns[k].innerText || '').trim();
                  if (tt === 'Following' || tt === 'Followed' || tt === 'Abonné' || tt === 'Abonnée' || tt === 'Suivi' || tt === 'Suivie') {
                    plog('deja suivi'); try{ window.PilotBridge.igAlready(); }catch(e){}
                    return;
                  }
                }
                for (var j=0;j<btns.length;j++){
                  var t2 = (btns[j].innerText || '').trim();
                  if (t2 === 'Follow' || t2 === 'Suivre') {
                    btns[j].click(); plog('suivre clique'); confirmed(); return;
                  }
                }
                plog('bouton introuvable');
                try{ window.PilotBridge.igNotFound(); }catch(e){}
              } catch(e) { plog('erreur IG : '+e); try{ window.PilotBridge.igNotFound(); }catch(x){} }
            })();
        """.trimIndent()
        try { view.evaluateJavascript(js, null) } catch (e: Exception) { }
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
        handler.removeCallbacksAndMessages(null)
        try { CookieManager.getInstance().flush() } catch (e: Exception) { }
        try {
            webView.stopLoading()
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (e: Exception) { }
        super.onDestroy()
    }

    companion object {
        /**
         * Agent de missions du site PR.SOCIAL (code maison, different de la reference).
         * Boucle toutes les 1,4 s : stats, detection des places prises (tache suivante
         * immediat), classification de la fiche, refus des types non souhaites
         * (commentaire, autre reseau, like hors phase), Commencer + extraction du lien
         * Instagram, puis Verification et lecture du resultat.
         * window.__mpAllowLike / window.__mpStarted sont fournis par Kotlin avant injection.
         */
        private val PILOT_AGENT_JS = """
(function(){
  if (window.__mp) return;
  var B = window.PilotBridge;
  function blog(m){ try{ B.pilotLog(m); }catch(e){} }
  function norm(s){ return String(s||'').toLowerCase().replace(/\u2019/g,"'").replace(/\s+/g,' ').trim(); }
  function txt(el){ return norm(el ? (el.innerText||el.textContent||'') : ''); }
  function visible(el){ try{ var r=el.getBoundingClientRect(); return r.width>0 && r.height>0; }catch(e){ return false; } }
  function allBtns(){ return Array.prototype.slice.call(document.querySelectorAll('button, a, [role="button"]')).filter(visible); }
  function findExact(labels){ var bs=allBtns(); for(var i=0;i<bs.length;i++){ var t=txt(bs[i]); for(var j=0;j<labels.length;j++){ if(t===labels[j]) return bs[i]; } } return null; }
  function findContains(sub){ var bs=allBtns(); for(var i=0;i<bs.length;i++){ if(txt(bs[i]).indexOf(sub)>=0) return bs[i]; } return null; }
  function bodyTxt(){ return txt(document.body); }
  var reserved={'explore':1,'reels':1,'reel':1,'direct':1,'accounts':1,'p':1,'stories':1,'developer':1,'legal':1,'about':1,'emails':1,'session':1,'instagram':1,'signup':1,'login':1,'help':1,'blog':1,'terms':1,'privacy':1,'watch':1,'music':1};
  function igKind(href){
    try{
      var u=new URL(href, location.href);
      if(u.hostname.indexOf('instagram.com')<0) return null;
      var seg=u.pathname.split('/').filter(Boolean).map(function(s){return s.toLowerCase();});
      if(!seg.length) return null;
      if(seg[0]==='p' || seg[0]==='reel') return 'post';
      if(reserved[seg[0]]) return null;
      if(/^[a-z0-9._]{2,30}$/.test(seg[0])) return 'profile';
      return null;
    }catch(e){ return null; }
  }
  function extractLink(panel, type){
    var anchors=panel.querySelectorAll('a[href*="instagram.com"]');
    var prof=[], post=[];
    var i;
    for(i=0;i<anchors.length;i++){
      var h=anchors[i].href||'';
      var k=igKind(h);
      if(k==='post' && post.indexOf(h)<0) post.push(h);
      if(k==='profile' && prof.indexOf(h)<0) prof.push(h);
    }
    if(type==='like' && post.length) return post[0];
    if(type==='follow' && prof.length) return prof[0];
    if(prof.length===1) return prof[0];
    if(post.length===1) return post[0];
    if(type==='follow'){
      var m=txt(panel).match(/@([a-z0-9._]{2,30})/);
      if(m && !reserved[m[1]] && m[1].indexOf('prsocial')<0) return 'https://www.instagram.com/'+m[1]+'/';
    }
    return null;
  }
  function panelOf(){
    var c=findExact(['fermer']);
    if(!c) return null;
    var el=c;
    for(var d=0;d<9 && el.parentElement;d++){ el=el.parentElement; if(txt(el).length>60) break; }
    return el;
  }
  function cl(v){ return v ? String(v).replace(/,/g,'.') : ''; }
  function moneyAfter(t, idx, len){
    var m=t.slice(idx, idx+len).match(/\$\s*([0-9][0-9.,]*)/);
    return m ? cl(m[1]) : null;
  }
  function intAfter(t, idx, len){
    var m=t.slice(idx, idx+len).match(/([0-9][0-9\s]*)/);
    return m ? m[1].replace(/\s/g,'') : null;
  }
  var lastStats=0;
  function scrapeStats(){
    var now=Date.now(); if(now-lastStats<20000) return; lastStats=now;
    try{
      var t=bodyTxt();
      var iT=t.indexOf("aujourd'hui"); if(iT<0) iT=t.indexOf('aujourdhui');
      var iV=t.indexOf('en vérification'); if(iV<0) iV=t.indexOf('en verification');
      var iR=t.indexOf('rejetée'); if(iR<0) iR=t.indexOf('rejetée(s)'); if(iR<0) iR=t.indexOf('rejetee');
      var iP=t.indexOf('versé'); if(iP<0) iP=t.indexOf('verse');
      if(iT<0 && iV<0 && iR<0 && iP<0) return;
      var todayUsd=iT>=0 ? moneyAfter(t,iT,80) : null;
      var todayN=null;
      if(iT>=0 && todayUsd){ var at=t.slice(iT,iT+80).indexOf(todayUsd.replace('.',',')); if(at<0) at=t.slice(iT,iT+80).indexOf(todayUsd); todayN=intAfter(t, iT+(at>=0?at:10)+todayUsd.length, 60); }
      else if(iT>=0){ todayN=intAfter(t,iT+12,60); }
      var ver=iV>=0 ? intAfter(t,iV,50) : null;
      var rej=iR>=0 ? intAfter(t,iR,50) : null;
      var paid=iP>=0 ? moneyAfter(t,iP,80) : null;
      try{ B.pilotStats([todayUsd||'',todayN||'',ver||'',rej||'',paid||''].join(',')); }catch(e){}
    }catch(e){}
  }
  var successPhrases=['tâche validée','tache validée','vérification réussie','verification réussie','validation en cours','tâche en cours de vérification','en cours de vérification','abonnement confirmé'];
  var errorPhrases=["abonnement non détecté","pas encore abonné","pas encore abonnée","j'aime non détecté","pas encore aimé","échec de la vérification","echec de la vérification","n'a pas été détecté","vérification échouée"];
  var pendingPhrases=['veuillez patienter','vérification en cours','verification en cours','traitement en cours'];
  function readState(t){
    var i;
    for(i=0;i<successPhrases.length;i++){ if(t.indexOf(successPhrases[i])>=0) return 'success'; }
    for(i=0;i<errorPhrases.length;i++){ if(t.indexOf(errorPhrases[i])>=0) return 'failed'; }
    for(i=0;i<pendingPhrases.length;i++){ if(t.indexOf(pendingPhrases[i])>=0) return 'pending'; }
    return '';
  }
  var S={tried:{}, started:!!window.__mpStarted, verifyClicked:false, lastClick:0, triOpen:false, triTries:0, sorted:false};
  window.__mp=S;
  function busy(ms){ var n=Date.now(); if(n-S.lastClick<ms) return true; S.lastClick=n; return false; }
  function tick(){
    try{
      var t=bodyTxt();
      var confirmBtn=findExact(['oui, l\'annuler','oui l\'annuler','oui, annuler','oui']);
      if(confirmBtn && t.indexOf('annuler')>=0 && t.indexOf('tâche')>=0){ if(!busy(1500)) confirmBtn.click(); return; }
      if(t.indexOf('toutes les places sont prises')>=0){
        var nx=findExact(['tâche suivante','tache suivante']) || findContains('tâche suivante') || findContains('tache suivante');
        if(nx && !busy(2500)){ nx.click(); S.started=false; S.verifyClicked=false; blog('places prises : tache suivante'); }
        return;
      }
      scrapeStats();
      var panel=panelOf();
      if(panel){
        var pt=txt(panel);
        var state=readState(pt);
        if(!state) state=readState(t);
        if(S.verifyClicked && state==='success'){
          S.started=false; S.verifyClicked=false;
          blog('tache validee par PR.SOCIAL');
          try{ B.pilotVerifyResult('success'); }catch(e){}
          var f1=findExact(['fermer']); if(f1) f1.click();
          return;
        }
        if(S.verifyClicked && state==='failed'){
          S.started=false; S.verifyClicked=false;
          blog('verification refusee : on passe a la suivante');
          try{ B.pilotVerifyResult('failed'); }catch(e){}
          var c1=findContains('annuler la tâche') || findContains('annuler la tache') || findExact(['fermer']);
          if(c1) c1.click();
          return;
        }
        if(S.verifyClicked && state==='pending'){ return; }
        var isFollow=pt.indexOf('abonnement sur instagram')>=0;
        var isLike=pt.indexOf("j'aime sur instagram")>=0 || pt.indexOf('like sur instagram')>=0;
        var otherNet=/tiktok|youtube|twitch|discord|telegram|twitter|facebook|soundcloud/.test(pt);
        var type=isFollow ? 'follow' : (isLike ? 'like' : 'other');
        if(otherNet) type='other';
        var allowed=(type==='follow') || (type==='like' && window.__mpAllowLike);
        if(type==='other' || !allowed){
          var c2=findContains('annuler la tâche') || findContains('annuler la tache');
          if(c2 && !busy(2000)){ c2.click(); blog('tache non souhaitee ('+type+') : annulation'); }
          else{ var f2=findExact(['fermer']); if(f2 && !busy(2000)){ f2.click(); blog('fiche fermee (type non souhaite)'); } }
          S.started=false; S.verifyClicked=false;
          return;
        }
        if(S.started && !S.verifyClicked){
          var v=findContains('vérifier') || findContains('verifier');
          if(v && !busy(2000)){ v.click(); S.verifyClicked=true; blog('verification demandee'); }
          return;
        }
        if(S.started){ return; }
        var link=extractLink(panel, type);
        if(link){
          var st=findExact(['commencer']) || findContains('commencer');
          if(st && !busy(1500)) st.click();
          S.started=true; S.verifyClicked=false;
          blog('cible '+(type==='like' ? 'like' : 'follow')+' : '+link);
          try{ B.pilotLink(link, type); }catch(e){}
        }else{
          try{ panel.scrollTop=panel.scrollTop+300; }catch(e){}
        }
        return;
      }
      var cont=findExact(['continuer']);
      if(cont && !busy(2000)){ cont.click(); blog('tache en cours reprise'); return; }
      if(!S.sorted){
        var tri=null;
        var bs=allBtns();
        for(var bi=0;bi<bs.length;bi++){
          var tt=txt(bs[bi]);
          if(tt.length<=40 && (tt.indexOf('tri')===0 || tt==='trier' || tt.indexOf('trier')>=0 || tt.indexOf('tri :')>=0)){ tri=bs[bi]; break; }
        }
        if(tri){
          if(!S.triOpen){
            if(!busy(2000)){ tri.click(); S.triOpen=true; blog('tri : choix des meilleures offres'); }
            return;
          }
          var opt=findContains('mieux payées') || findContains('mieux payee');
          if(opt && opt!==tri){ opt.click(); S.sorted=true; S.triOpen=false; S.lastClick=Date.now(); blog('tri applique : les mieux payées'); return; }
          if(Date.now()-S.lastClick>5000){ S.triOpen=false; S.triTries++; if(S.triTries>=2) S.sorted=true; }
          return;
        }
        S.sorted=true;
      }
      var best=null;
      var els=document.querySelectorAll('div, li, a, button, [role="button"]');
      for(var i=0;i<els.length;i++){
        var el=els[i];
        if(!visible(el)) continue;
        var et=txt(el);
        if(et.length<15 || et.length>500) continue;
        if(et.indexOf('$')<0) continue;
        if(et.indexOf('payée')>=0 || et.indexOf('rejetée')>=0) continue;
        if(et.indexOf('suivante')>=0) continue;
        var m=et.match(/\$\s*([0-9]+(?:[.,][0-9]+)?)/g);
        if(!m || !m.length) continue;
        var rew=parseFloat(m[m.length-1].replace('$','').replace(',','.'));
        var pm=et.match(/([0-9]+)\s*(?:places?|restantes?)/);
        var places=pm ? parseInt(pm[1],10) : 999;
        var key=rew+'|'+places+'|'+et.slice(0,48);
        if(S.tried[key]) continue;
        var score=(places===0 ? 1000000+places : places)*1000000 - rew;
        if(!best || score<best.score) best={el:el, score:score, rew:rew, places:places, key:key};
      }
      if(best){
        S.tried[best.key]=1;
        blog('ouverture fiche (places '+best.places+', $'+best.rew+')');
        try{ best.el.scrollIntoView({block:'center'}); }catch(e){}
        try{ best.el.click(); }catch(e){}
      }
    }catch(e){ try{ B.pilotLog('agent erreur : '+e); }catch(x){} }
  }
  var timer=setInterval(tick,1400);
  window.__mpStop=function(){ clearInterval(timer); window.__mp=null; };
  tick();
})();
        """.trimIndent()
    }
}
