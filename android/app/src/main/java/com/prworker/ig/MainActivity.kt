package com.prworker.ig

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.prworker.ig.api.ApiException
import com.prworker.ig.api.PrSocialApi
import com.prworker.ig.api.friendly
import com.prworker.ig.data.IgAccount
import com.prworker.ig.data.IgService
import com.prworker.ig.data.Store
import com.prworker.ig.data.UsernameNorm
import com.prworker.ig.data.WorkOrder
import com.prworker.ig.data.formatCountdown
import com.prworker.ig.data.formatUsd
import com.prworker.ig.worker.WorkerEngine
import com.prworker.ig.worker.BubbleService
import com.prworker.ig.worker.WorkerService
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Ecran principal type "PR Worker" (inspire du bot Telegram officiel et des Mini Apps worker) :
 * Accueil (statut + gains du jour) / Taches / Comptes (500 max) / Gains / Reglages.
 * Listes paginees : sur un Moto Z3 Play, on ne dessine jamais 500 cartes d'un coup.
 */
class MainActivity : Activity(), WorkerEngine.Callback {

    companion object {
        private const val REQ_EXECUTOR = 77
        private const val REQ_OVERLAY = 9102
        private const val REQ_EXPORT_DOC = 9103
        private const val PAGE_SIZE = 50
    }

    private lateinit var store: Store
    private lateinit var api: PrSocialApi
    private lateinit var engine: WorkerEngine

    private val handler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private var currentTab = "home"
    private var servicesCache: List<IgService> = emptyList()
    private var accountsRenderLimit = PAGE_SIZE
    private var accountSearch = ""

    // Vues construites une seule fois
    private lateinit var accountsInfoTv: TextView
    private lateinit var addUsernamesEt: EditText
    private lateinit var addCountryEt: EditText
    private lateinit var tokenEt: EditText
    private lateinit var tokenHintTv: TextView
    private lateinit var minDelayEt: EditText
    private lateinit var jitterEt: EditText
    private lateinit var dailyCapEt: EditText
    private lateinit var batchCountEt: EditText
    private lateinit var sleepStartEt: EditText
    private lateinit var sleepWakeEt: EditText
    private lateinit var restEveryEt: EditText
    private lateinit var restMinutesEt: EditText
    private lateinit var checkpointRestEt: EditText
    private lateinit var interfollDelayEt: EditText
    private lateinit var interfollCapEt: EditText
    private lateinit var phasesEt: EditText
    private lateinit var interfollTargetEt: EditText
    private lateinit var interfollMaxEt: EditText
    private lateinit var gainsPlusTv: TextView
    private lateinit var gainsContainer: LinearLayout
    private lateinit var accountsSubtitleTv: TextView
    private lateinit var accountsSearchEt: EditText
    @Volatile private var activityResumed = false
    private var sortMode = 0 // 0 nom, 1 recents, 2 prets d'abord
    private var pendingExportText: String? = null

    private fun col(hex: String): Int {
        // Couleurs semantiques : resolues via les ressources pour suivre le mode clair/sombre.
        // Les couleurs d'accent (statuts, degardes Instagram...) restent telles quelles.
        return when (hex.uppercase()) {
            "#111827", "#334155" -> resources.getColor(R.color.text_primary, theme)
            "#475569", "#64748B" -> resources.getColor(R.color.text_secondary, theme)
            "#94A3B8" -> resources.getColor(R.color.text_muted, theme)
            "#1565C0" -> resources.getColor(R.color.pr_blue, theme)
            "#EFF3F8" -> resources.getColor(R.color.bg, theme)
            "#E2E8F0" -> resources.getColor(R.color.card_stroke, theme)
            else -> Color.parseColor(hex)
        }
    }
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------------------ cycle de vie

    override fun attachBaseContext(newBase: Context) {
        // Mode clair/sombre manuel : on force l'uiMode avant l'application du theme
        // pour que les valeurs "night" (palette sombre douce) s'appliquent proprement.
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
        setContentView(R.layout.activity_main)

        AppCore.init(this)
        store = AppCore.store
        api = AppCore.api
        engine = AppCore.engine
        engine.addCallback(this)
        // Execution : mode sans ecran (headless) toujours passe par le service,
        // meme si l'app est ouverte ; sinon ecran visible -> ExecutorActivity,
        // arriere-plan -> service (notification).
        engine.onDispatchRequest = { order ->
            handler.post {
                if (store.executionHeadless) {
                    WorkerService.dispatchFromBackground(applicationContext, order, store)
                } else if (activityResumed && !isFinishing) {
                    openExecutor(order, allowAuto = true, localConfirm = false, browseOnly = false)
                } else {
                    WorkerService.dispatchFromBackground(applicationContext, order, store)
                }
            }
        }

        findViewById<Button>(R.id.navHome).setOnClickListener { selectTab("home") }
        findViewById<Button>(R.id.navJournal).setOnClickListener { selectTab("journal") }
        findViewById<Button>(R.id.navAccounts).setOnClickListener { selectTab("accounts") }
        findViewById<Button>(R.id.navSettings).setOnClickListener { selectTab("settings") }
        findViewById<Button>(R.id.btnAddFab).setOnClickListener {
            try {
                findViewById<ScrollView>(R.id.pageAccountsScroll).smoothScrollTo(0, 0)
                addUsernamesEt.requestFocus()
            } catch (e: Exception) { }
        }

        buildAccountsTop()
        buildSettingsOnce()
        try {
            findViewById<LinearLayout>(R.id.contentSettings)?.let { attachHelp(it) }
        } catch (e: Exception) { }
        selectTab("home")
        if (store.getToken().isNotBlank()) refreshServices()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        renderAllLight()
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    override fun onDestroy() {
        try { engine.removeCallback(this) } catch (e: Exception) { }
        // Le moteur continue dans WorkerService : on rend le handler d'execution au service.
        engine.onDispatchRequest = { order ->
            WorkerService.dispatchFromBackground(applicationContext, order, store)
        }
        bgExecutor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_OVERLAY) {
            if (Settings.canDrawOverlays(this) && store.bubbleEnabled) {
                startBubble()
            } else if (!Settings.canDrawOverlays(this)) {
                store.bubbleEnabled = false
                showMessage("Bulle flottante", "Autorisation « affichage par-dessus d'autres applications » non accordée : la bulle ne peut pas s'afficher.\n\nSi tu changes d'avis : active l'autorisation dans les réglages Android, puis rallume l'interrupteur « Bulle flottante » dans Plus > Apparence.")
            }
            return
        }
        if (requestCode == REQ_EXPORT_DOC) {
            val uri = data?.data
            if (resultCode == Activity.RESULT_OK && uri != null) {
                val text = pendingExportText.orEmpty()
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    Toast.makeText(this, "Journal exporté (" + text.length + " caractères). Envoie-moi ce fichier en cas de bug.", Toast.LENGTH_LONG).show()
                    engine.log("Journal exporte en fichier .txt")
                } catch (e: Exception) {
                    showMessage("Export du journal", "Écriture du fichier impossible : ${e.message}")
                }
            }
            pendingExportText = null
            return
        }
        if (requestCode != REQ_EXECUTOR || resultCode != Activity.RESULT_OK || data == null) return
        val action = data.getStringExtra("result_action") ?: WorkerEngine.RESULT_IGNORE
        val confirmOnly = data.getBooleanExtra("confirm_only", false)
        val localConfirm = data.getBooleanExtra("local_confirm", false)
        val account = data.getStringExtra("account").orEmpty()
        if (engine.currentOrder != null) {
            engine.completeCurrent(action)
        } else if (confirmOnly && localConfirm && action == WorkerEngine.RESULT_DONE) {
            store.setConfirmState(account, "checking")
            store.setWaitUntil(account, System.currentTimeMillis() + 60_000L)
            engine.log("@$account : like de confirmation fait, l'API verifiera (checking, ~60s)")
        } else if (data.getBooleanExtra("browse_only", false) && action == WorkerEngine.RESULT_DONE && account.isNotBlank()) {
            // Ouverture manuelle depuis le menu compte : l'utilisateur a pu se reconnecter dans Instagram.
            val detected = data.getStringExtra("detected_account").orEmpty().ifBlank { account }
            store.clearHealth(account)
            store.setWaitUntil(account, 0L)
            engine.log("@$account : reconnexion manuelle confirmee (compte Instagram valide : @$detected), etat efface")
        }
        renderAllLight()
    }

    // ------------------------------------------------------------ callbacks moteur (threads -> UI)

    override fun onStateChanged(state: String, detail: String) {
        handler.post {
            updateApiStatus()
            if (currentTab == "home") renderHome()
            if (currentTab == "home") renderHome()
        }
    }

    override fun onLog(line: String) {
        handler.post {
            if (currentTab == "home") renderHome()
        }
    }


    // ------------------------------------------------------------ navigation

    private fun selectTab(tab: String) {
        currentTab = tab
        findViewById<View>(R.id.appHeader).visibility = if (tab == "home") View.VISIBLE else View.GONE
        val pages = mapOf(
            "home" to findViewById<ScrollView>(R.id.pageHome),
            "accounts" to findViewById<View>(R.id.pageAccounts),
            "journal" to findViewById<ScrollView>(R.id.pageJournal),
            "settings" to findViewById<ScrollView>(R.id.pageSettings)
        )
        for ((name, page) in pages) page.visibility = if (name == tab) View.VISIBLE else View.GONE
        val btns = mapOf(
            "home" to findViewById<Button>(R.id.navHome),
            "accounts" to findViewById<Button>(R.id.navAccounts),
            "journal" to findViewById<Button>(R.id.navJournal),
            "settings" to findViewById<Button>(R.id.navSettings)
        )
        for ((name, btn) in btns) {
            val active = name == tab
            btn.setTextColor(col(if (active) "#1565C0" else "#94A3B8"))
            btn.background = resources.getDrawable(
                if (active) R.drawable.bg_nav_selected else R.drawable.bg_nav, theme
            )
        }
        renderAllLight()
    }

    private fun renderAllLight() {
        if (!::store.isInitialized) return
        updateApiStatus()
        when (currentTab) {
            "home" -> renderHome()
            "accounts" -> renderAccountsList()
            "journal" -> renderJournal()
            "settings" -> {
                // vues statiques : on ne detruit pas la saisie, seule la carte gains est rafraichie
                try {
                    val (gt, nt) = store.earningsToday()
                    val (ga, _) = store.earningsAll()
                    gainsPlusTv.text = "Aujourd'hui : ${formatUsd(gt)} ($nt taches) - Total local : ${formatUsd(ga)} - Libere (>48h, estimation) : ${formatUsd(store.earningsMature48h())} - En verification : ${store.pendingOnCheckCount()}"
                    renderGainsInto(gainsContainer)
                } catch (e: Exception) { }
            }
        }
        try { tokenHintTv.text = store.tokenHint() } catch (e: Exception) { }
    }

    private fun updateApiStatus() {
        val tv = findViewById<TextView>(R.id.apiStatus) ?: return
        if (store.getToken().isBlank()) {
            tv.text = "● API : clé ?"
            tv.setTextColor(col("#F5B041"))
        } else if (servicesCache.isNotEmpty()) {
            tv.text = "● API OK"
            tv.setTextColor(col("#2ECC71"))
        } else {
            tv.text = "● API"
            tv.setTextColor(col("#94A3B8"))
        }
    }

    // ------------------------------------------------------------ fabriques de vues

    private fun lp(marginBottomDp: Int = 12): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        p.bottomMargin = dp(marginBottomDp)
        return p
    }

    private fun card(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        l.background = resources.getDrawable(R.drawable.bg_card, theme)
        val pad = dp(14)
        l.setPadding(pad, pad, pad, pad)
        l.layoutParams = lp()
        return l
    }

    private fun label(
        text: String, sizeSp: Float = 14f, color: String = "#111827", bold: Boolean = false
    ): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = sizeSp
        t.setTextColor(col(color))
        if (bold) t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
        return t
    }

    private fun spacer(hDp: Int = 8) {
        val v = View(this)
        v.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(hDp)
        )
    }

    private fun primaryButton(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.textSize = 15f
        b.setTextColor(Color.WHITE)
        b.setTypeface(b.typeface, android.graphics.Typeface.BOLD)
        b.background = resources.getDrawable(R.drawable.bg_btn_primary, theme)
        b.setOnClickListener { onClick() }
        val p = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52)
        )
        p.bottomMargin = dp(8)
        b.layoutParams = p
        return b
    }

    private fun darkButton(text: String, weight: Float = 1f, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.textSize = 13f
        b.setTextColor(col("#111827"))
        b.background = resources.getDrawable(R.drawable.bg_btn_dark, theme)
        b.setOnClickListener { onClick() }
        val p = LinearLayout.LayoutParams(0, dp(48), weight)
        p.marginEnd = dp(6)
        b.layoutParams = p
        return b
    }

    /** Bouton sombre pour un parent vertical (darkButton en width=0 est reserve aux lignes horizontales). */
    private fun fullWidthDarkButton(text: String, onClick: () -> Unit): Button {
        val b = darkButton(text, 0f, onClick)
        val p = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        p.bottomMargin = dp(8)
        b.layoutParams = p
        return b
    }

    private fun chip(text: String, bg: String, fg: String = "#FFFFFF"): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = 11f
        t.setTextColor(col(fg))
        t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
        val g = GradientDrawable()
        g.shape = GradientDrawable.RECTANGLE
        g.cornerRadius = dp(20).toFloat()
        g.setColor(col(bg))
        t.background = g
        t.setPadding(dp(9), dp(4), dp(9), dp(4))
        val p = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        p.marginEnd = dp(6)
        p.bottomMargin = dp(4)
        t.layoutParams = p
        return t
    }

    private fun chipsRow(chips: List<TextView>): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        for (c in chips) r.addView(c)
        return r
    }

    private fun inputField(hint: String, multiline: Boolean = false, password: Boolean = false): EditText {
        val e = EditText(this)
        e.hint = hint
        e.textSize = 14f
        e.setTextColor(col("#111827"))
        e.setHintTextColor(col("#64748B"))
        e.background = resources.getDrawable(R.drawable.bg_card, theme)
        val pad = dp(12)
        e.setPadding(pad, pad, pad, pad)
        if (password) e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        if (multiline) {
            e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            e.minLines = 4
            e.gravity = Gravity.TOP
        }
        val p = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        p.bottomMargin = dp(10)
        e.layoutParams = p
        return e
    }

    private fun numberField(hint: String, value: Int): EditText {
        val e = inputField(hint)
        e.inputType = InputType.TYPE_CLASS_NUMBER
        e.setText(value.toString())
        return e
    }

    private fun switchRow(
        text: String, checked: Boolean, onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val tv = label(text, 14f, "#111827")
        tv.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        val sw = Switch(this)
        sw.isChecked = checked
        sw.setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        row.addView(tv)
        row.addView(sw)
        val p = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        p.bottomMargin = dp(10)
        row.layoutParams = p
        return row
    }

    private fun metricCard(title: String, value: String, sub: String): LinearLayout {
        val c = card()
        c.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
            bottomMargin = dp(12)
        }
        c.addView(label(title, 11f, "#94A3B8", true))
        c.addView(label(value, 20f, "#111827", true))
        c.addView(label(sub, 11f, "#94A3B8"))
        return c
    }

    private fun showMessage(title: String, msg: String) {
        if (isFinishing) return
        val b = AlertDialog.Builder(this)
        b.setTitle(title)
        b.setMessage(msg)
        b.setPositiveButton("OK") { d, _ -> d.dismiss() }
        b.show()
    }

    // ------------------------------------------------------------ aides "?" sur les parametres
    // Chaque texte de label (interrupteur/titre) ou de hint (champ) present dans
    // cette carte recoit un petit "?" qui ouvre une explication simple, fermable.

    private val helpTexts: Map<String, Pair<String, String>> = mapOf(
        "Clé API PR.SOCIAL" to ("Clé API PR.SOCIAL" to """C'est le code secret qui prouve à PR.SOCIAL que c'est bien ton compte worker.

Où le trouver : ouvre le navigateur intégré (Plus > Paiements & compte PR.SOCIAL), connecte-toi à PR.SOCIAL puis va sur la page de la clé API. Copie la clé complète (elle commence par prsa_) et colle-la ici, puis Enregistrer.

Ne la partage jamais et ne la colle sur aucun autre site : celui qui possède la clé peut utiliser tes comptes. Elle est chiffrée sur le téléphone. Si tu la régénères sur le site, colle la nouvelle ici."""),
        "prsa_xxxxxxxxxxxxxxxx" to ("Clé API PR.SOCIAL" to """Colle ici ta clé complète commençant par prsa_, obtenue sur pr.social (page clé API, via le navigateur intégré ci-dessous).

Ensuite touche « Enregistrer la clé ». Elle reste chiffrée sur cet appareil uniquement."""),
        "Worker" to ("Worker" to """Ici, tu choisis quels types d'ordres l'app accepte.

Likes / Follows : coupe un type entier si tu veux par exemple ne faire que des likes.

Mode batch : l'app prend plusieurs ordres d'un coup puis les rapporte ensemble. Plus rapide, mais chaque ordre expire en 10 minutes : en semi-auto (tu cliques toi-même), garde de petits nombres.

Auto-clic : l'app clique le cœur ou Suivre toute seule. Pratique, mais Instagram peut le détecter : comptes secondaires uniquement."""),
        "Likes Instagram" to ("Likes Instagram" to """Si activé, le worker peut prendre des ordres « like ».

PR.SOCIAL ne paie que si Instagram voit vraiment le like. Désactive si tu veux uniquement des follows (ou l'inverse). Cela ne change pas les pauses de protection."""),
        "Follows Instagram" to ("Follows Instagram" to """Si activé, le worker peut prendre des ordres « follow ».

Un follow est plus risqué qu'un like pour Instagram, surtout sur les comptes récents. Pour les comptes fragiles, laisse-le désactivé et active-le seulement par phases (Plus > Phases horaires) ou sur les comptes confirmés et aguerris."""),
        "Mode batch (/getOrders + /report)" to ("Mode batch" to """Deux façons de prendre des ordres :

• Mode simple (par défaut) : un ordre à la fois. Tu fais l'action dans Instagram, l'app vérifie, puis elle prend le suivant. Idéal en semi-auto.

• Mode batch : l'app prend N ordres d'un coup, tu les fais les uns après les autres, puis tout est rapporté ensemble à PR.SOCIAL.

Attention : en batch, chaque ordre expire après 600 secondes (10 minutes). Si tu es lent, ils retombent sans payer. Garde 3 à 5 en semi-auto."""),
        "Batch : ordres par appel (1-200, 5 conseillés en semi-auto)" to ("Nombre d'ordres en batch" to """Combien d'ordres l'app prend à chaque appel en mode batch.

Petit (3 à 5) si tu cliques toi-même : tu dois tous les terminer en 10 minutes. Plus grand seulement si tu es rapide, ou en mode sans écran.

Valeur conseillée : 5."""),
        "Auto-clic expérimental dans Instagram" to ("Auto-clic expérimental" to """L'app clique toute seule le cœur (like) ou le bouton Suivre dès que la page Instagram est chargée.

⚠️ Instagram peut détecter ce comportement : checkpoint (« confirmez votre identité »), limitation d'actions, voire bannissement du compte. À n'utiliser que sur des comptes secondaires, jamais ton compte principal.

Désactivé par défaut : en semi-auto, tu cliques toi-même — c'est le plus sûr."""),
        "Rythme (protection des comptes)" to ("Rythme — protection des comptes" to """C'est le cœur de l'anti-ban. Instagram et PR.SOCIAL limitent chaque compte par heure et par jour : les dépasser provoque erreurs, pauses forcées et checkpoints.

Règle d'or : rester toujours SOUS les limites officielles (l'onglet Comptes > Synchroniser montre tes compteurs), ajouter des pauses aléatoires, et ne jamais insister quand l'app affiche « limite atteinte »."""),
        "Pause mini entre actions (secondes, défaut API 15)" to ("Pause minimum entre actions" to """Pause minimum entre deux actions du même compte, en secondes.

L'API PR.SOCIAL impose déjà 15 s par compte : l'app ne descendra jamais en dessous pour les ordres officiels, même avec 0 ici. Augmente (30 à 60 s) pour les comptes fragiles ou récents : plus lent, mais beaucoup plus sûr."""),
        "Aléa ajouté en secondes (0-300)" to ("Aléa ajouté" to """Temps aléatoire ajouté en plus de la pause minimum, entre 0 et la valeur choisie.

Exemple : pause mini 15 s + aléa 10 s = une pause entre 15 et 25 s, jamais exactement pareille. Un rythme parfaitement régulier ressemble à un robot ; l'aléa aide à rester discret.

10 à 20 s est un bon réglage pour la plupart des comptes."""),
        "Plafond perso / compte / jour (0 = suivre /accounts/limits)" to ("Plafond personnel par jour" to """Ton plafond personnel : nombre maximum d'actions par compte et par jour dans cette app.

0 = suivre uniquement les limites officielles PR.SOCIAL. Mets un petit nombre (ex. 20-30) pour les comptes récents ou fragiles : l'app s'arrêtera avant la limite officielle.

Ce plafond s'ajoute aux limites heure/jour de l'API : l'app prendra toujours le plus strict des deux."""),
        "Dormir la nuit (état Sleeping)" to ("Dormir la nuit" to """Si activé, le worker se met en pause pendant la nuit (heures ci-dessous) et reprend le matin.

Utile pour : laisser reposer les comptes, ne pas risquer de prendre des ordres pendant que tu dors (en semi-auto, il faut ton écran pour cliquer), et garder un rythme jour/nuit humain.

Pendant le sommeil, aucun ordre n'est pris : rien n'expire."""),
        "Heure de début de sommeil (0-23)" to ("Heure de début de sommeil" to """Heure à partir de laquelle le worker dort (0 à 23). Exemple : 23 = arrêt à 23 h.

Avec l'heure de réveil, elle définit la plage de repos. Si les phases horaires sont activées, une heure hors phase reste aussi une pause."""),
        "Heure de réveil (0-23)" to ("Heure de réveil" to """Heure à laquelle le worker se réveille et reprend les ordres (0 à 23). Exemple : 7 = reprise à 7 h du matin.

Si tu fais les actions toi-même, mets un réveil un peu après ton propre réveil, pour être présent quand les premiers ordres arrivent."""),
        "Repos anti-ban tous les N accomplissements (0 = off)" to ("Repos anti-ban programmé" to """Tous les N accomplissements, tous les comptes se reposent pendant la durée réglée ci-dessous.

Exemple : N = 10 → après 10 actions réussies, pause, puis reprise automatique.

C'est une sécurité en plus des limites officielles : les longs blocs de travail sans aucun repos sont un motif classique de détection. Mets 0 pour désactiver."""),
        "Durée du repos anti-ban (minutes)" to ("Durée du repos anti-ban" to """Durée du repos programmé, en minutes. Exemple : 15 = un quart d'heure de pause toutes les N actions.

Pendant ce repos, le worker ne prend pas d'ordre : rien n'expire, tout reprend proprement ensuite."""),
        "Pause après checkpoint Instagram (heures)" to ("Pause après checkpoint" to """Si Instagram affiche un checkpoint (« confirmez votre identité », action bloquée...) ou si PR.SOCIAL signale un compte en échec, le compte est mis en pause pour ce nombre d'heures.

Forcer avant la fin = risque de bannissement. Mieux vaut attendre, ou reconnecter le compte à la main (Comptes > ⋮ > Reconnecter) puis reprendre doucement.

24 h par défaut est un bon compromis."""),
        "Paiements & compte PR.SOCIAL" to ("Paiements & compte PR.SOCIAL" to """L'API du worker ne donne ni le solde ni les retraits : tout cela se fait sur le site, dans le navigateur intégré à l'app.

Les deux boutons ouvrent : Compte (connexion et profil) et Paiement / clé API (retraits et ta clé prsa_...).

Tu peux aussi coller TON lien personnalisé (lien de parrainage pour inviter quelqu'un à créer un compte, page précise...) dans le champ prévu : le navigateur l'ouvrira directement. Le parrainage se fait sur le site : grâce à ton lien, la nouvelle inscription te sera attribuée comme parrain selon les règles PR.SOCIAL."""),
        "Colle ici ton lien PR.SOCIAL (parrainage, inscription, paiement...)" to ("Lien du navigateur PR.SOCIAL" to """Colle ici le lien que le navigateur intégré doit ouvrir.

• Lien de parrainage : colle ton lien d'invitation complet pour que la personne crée son nouveau compte PR.SOCIAL avec ton code de parrainage.
• Page précise : par exemple https://pr.social/worker/key pour la clé API.

Le lien doit commencer par http(s)://pr.social/... Bouton « Ouvrir avec ce lien » pour l'essayer, « Lien par défaut » pour revenir à https://pr.social/.

Ce lien ne change rien à la clé API utilisée par le worker."""),
        "Anti-ban, arrière-plan & écran éteint" to ("Anti-ban, arrière-plan & écran éteint" to """Pourquoi l'app peut continuer écran éteint : le worker tourne dans un service Android toujours actif, avec une notification permanente. Il continue les pauses, les timers et la prise d'ordres même téléphone verrouillé.

En semi-auto, cliquer dans Instagram demande l'écran : une notification « Ordre prêt » te prévient. Le mode sans écran (headless, ci-dessous) vise le 100 % automatique mais reste expérimental.

Bouton Batterie : autorise l'app à travailler en arrière-plan sans limite. Sans ça, Android peut tuer le worker pour économiser la batterie."""),
        "Exécution sans écran (headless expérimental)" to ("Exécution sans écran (headless)" to """Mode expérimental : Instagram est ouvert dans un WebView caché du service, l'app clique toute seule, écran éteint.

⚠️ Instagram peut détecter ce mode : checkpoint, page qui ne se charge pas, action non vue (donc non payée). Dans ce cas, l'app libère l'ordre au lieu de le rapporter à tort.

Désactivé par défaut. Le mode écran semi-auto reste le plus fiable : tu vois tout et tu cliques toi-même. Comptes secondaires uniquement en headless."""),
        "Mode 100% automatique (sans écran)" to ("Mode 100% automatique (sans écran)" to """C'est le raccourci tout-en-un du worker : un seul interrupteur active le mode sans écran, l'auto-clic et la coupe des photos Instagram.

Concrètement, quand il est activé :
• les tâches sont exécutées en arrière-plan, écran éteint ou app ouverte, sans que tu aies à cliquer dans Instagram ;
• les photos et vidéos Instagram ne sont pas chargées (beaucoup moins de données consommées) ;
• les liens cassés sont annulés automatiquement, les « déjà fait » sont libérés sans rapport, les checkpoints et sessions expirées mettent le compte en pause.

Conditions indispensables : chaque compte utilisé doit avoir sa session Instagram importée ou connectée, et le Travail doit être activé ci-dessus.

Éteins cet interrupteur pour revenir au mode semi-auto avec écran, où tu cliques toi-même dans Instagram."""),
        "Ne pas charger les photos/vidéos Instagram (économie de données)" to ("Photos/vidéos Instagram coupées" to """Empêche l'écran de tâche et le mode sans écran de charger les photos et vidéos des publications Instagram.

Résultat : les pages se chargent plus vite et consomment beaucoup moins de données mobiles. Les boutons Cœur et Suivre restent détectés dans la structure de la page, même sans les images.

Exception rare : si une page a absolument besoin d'une image pour afficher son bouton, désactive ce réglage le temps de tester cette tâche.

Le navigateur PR.SOCIAL intégré n'est pas concerné : seules les pages Instagram de l'Executor sont allégées."""),
        "Pilote de missions du site PR.SOCIAL" to ("Pilote de missions du site" to """Fait travailler le navigateur PR.SOCIAL intégré comme un petit pilote automatique, dans l'esprit de l'application de référence décomposée pour cette version :
- il choisit le tri « Les mieux payées » sur la page des tâches,
- il ouvre la fiche la plus intéressante (le moins de places restantes, puis la meilleure récompense),
- il lit le type de la tâche : les commentaires, les autres réseaux et les likes (si tu ne les acceptes pas) sont annulés tout de suite,
- quand toutes les places sont prises, il clique immédiatement « Tâche suivante » au lieu d'attendre,
- il clique « Commencer », récupère le lien Instagram de la fiche, fait l'abonnement (ou le like) avec le compte choisi et sa session conservée,
- puis il revient sur PR.SOCIAL, clique « Vérifier » et passe à la tâche suivante.

Utilisation : active le pilote, ouvre le navigateur PR.SOCIAL (bouton dans l'accueil), connecte-toi au site si besoin, va sur la page des tâches et touche ▶ Pilote en haut. Choisis le compte Instagram qui agira : il doit avoir sa session importée ou validée. Garde cet écran ouvert pendant qu'il travaille (il peut tourner pendant que tu dors, mais l'écran du navigateur doit rester ouvert).

Limites honnêtes : le site peut changer ses boutons ou ses textes ; le pilote suivra alors moins bien. Si Instagram montre « Demandé » (compte privé), ce n'est pas un suivi valide : le pilote passe à la tâche suivante. Si Instagram limite le compte, le pilote met une longue pause et prévient dans le journal."""),
        "Pilote : accepter aussi les likes" to ("Pilote : accepter aussi les likes" to """Par défaut, le pilote de missions ne fait que les abonnements Instagram. Active ce réglage pour qu'il accepte aussi les tâches « J'aime sur Instagram » des fiches du site.

Les commentaires, les autres réseaux (TikTok, YouTube...) et les types hors réglage sont toujours annulés immédiatement par le pilote."""),
        "Profil unique sans serveur (un compte à la fois)" to ("Profil unique, sans serveur" to """Le mode simple, comme les profils de l'application de référence — mais en direct : aucun serveur intermédiaire, aucune licence, aucune inscription ailleurs. Ton app appelle directement l'API officielle PR.SOCIAL avec ta clé.

Quand il est activé :
- le worker ne prend des ordres que pour UN seul compte (celui choisi avec « Choisir le profil »), un par un,
- la session Instagram complète de ce compte est restaurée avant chaque tâche,
- ce compte devient aussi celui du pilote de missions du site.

C'est le mode le plus simple pour « dormir tranquille » avec un compte : rien d'autre tourne en parallèle. Désactive-le pour revenir à la rotation automatique entre tous tes comptes prêts."""),
        "Redémarrer le travail après reboot du téléphone" to ("Redémarrage après reboot" to """Si activé et si ta clé API est enregistrée, le worker redémarre tout seul après un redémarrage du téléphone.

Pratique si le téléphone s'éteint ou redémarre : pas besoin de rouvrir l'app.

Rappel : les sessions Instagram peuvent expirer après un reboot. Reconnecte les comptes concernés via Comptes > ⋮ > Reconnecter si besoin."""),
        "Phases horaires automatiques" to ("Phases horaires automatiques" to """Programme AUTOMATIQUEMENT quelles actions sont autorisées selon l'heure.

Exemple de logique humaine : le matin que des likes, l'après-midi likes et follows, la nuit rien du tout. Hors phase, le worker attend sans prendre d'ordre : rien n'expire.

Format : une ligne par phase « HH:MM-HH:MM actions », actions séparées par une virgule (like et/ou follow). Les boutons presets remplissent le champ : ajuste puis Enregistrer.

Attention : si les phases sont activées mais qu'aucune ligne ne couvre l'heure actuelle, le worker ne prendra rien. Le réglage « Dormir la nuit » peut aussi tout mettre en pause.

Les timers par compte (Comptes > ⋮ > Timers) restent prioritaires pour chaque compte."""),
        "Activer les phases horaires" to ("Activer les phases horaires" to """Interrupteur général des phases.

Activé : seules les actions écrites dans la phase de l'heure actuelle sont prises.

Désactivé : toutes les actions autorisées par les interrupteurs Likes/Follows sont prises toute la journée (hors sommeil de nuit).

Commence désactivé, puis active quand ton programme est prêt."""),
        "07:00-12:00 like\n12:00-23:00 like,follow" to ("Programme des phases" to """Écris une phase par ligne, exactement comme ceci :

07:00-12:00 like
12:00-23:00 like,follow

• Heure de début, un tiret, heure de fin, un espace, puis les actions séparées par des virgules : like et/ou follow.
• Heures au format 24 h avec deux chiffres (07:00, pas 7h).
• Ligne mal écrite ou vide = ignorée.

Pour tourner 24 h sur 24 : 00:00-23:59 like,follow"""),
        "Inter-follow entre tes comptes" to ("Inter-follow entre tes comptes" to """Outil 100 % interne, hors PR.SOCIAL : TES comptes suivent TON compte cible.

Rien n'est envoyé ni rapporté à PR.SOCIAL, aucun paiement : ce sont de vrais follows entre tes propres comptes.

Sécurité intégrée : un compte à la fois, pause obligatoire entre chaque follow (plus un aléa), plafond par compte et par jour, arrêt immédiat si Instagram affiche un checkpoint.

Commence petit (3 à 5 comptes sources, pauses longues) : des centaines de follows vers un seul profil d'un coup, c'est le profil de spam classique — Instagram peut limiter tous les comptes."""),
        "Pseudo du compte cible (le tien)" to ("Compte cible de l'inter-follow" to """Le pseudo Instagram du compte qui doit RECEVOIR les follows — en général le tien.

Écris juste le pseudo, avec ou sans @ : par exemple moncompte.

Ce compte n'a pas besoin d'être lié à PR.SOCIAL pour l'inter-follow : il faut juste qu'il existe et soit public."""),
        "Nombre max de comptes sources" to ("Nombre de comptes sources" to """Combien de tes comptes (au maximum) suivront la cible pendant cette session d'inter-follow.

La file prend tes comptes activés, jamais la cible elle-même, jamais les comptes en pause, limités ou bannis.

Commence par 3 à 5, puis augmente doucement les jours suivants."""),
        "Pause après chaque follow (secondes)" to ("Pause entre les follows" to """Pause obligatoire après chaque follow de l'inter-follow, en secondes.

Entre chaque compte, l'app attend ce temps PLUS un petit aléa de 0 à 30 secondes, pour ne pas ressembler à une rafale automatique.

60 secondes par défaut. Pour des comptes fragiles, mets 180 secondes ou plus."""),
        "Plafond inter-follow / compte / jour" to ("Plafond inter-follow par jour" to """Nombre maximum de follows inter-follow par compte source et par jour.

Exemple : 1 = chaque compte fait au maximum un follow inter-follow par jour. C'est le réglage le plus sûr.

0 = pas de plafond local dans l'app — mais reste prudent, Instagram a ses propres limites."""),
        "Apparence" to ("Apparence" to """Choisis l'ambiance qui te convient : Clair, Sombre doux, ou Système (l'app suit le mode clair/sombre réglé dans Android).

Le mode sombre est volontairement « pas très sombre » : fond bleu-gris, cartes un peu plus claires, texte bien lisible. Il repose les yeux la nuit sans perdre en contraste.

Le changement s'applique immédiatement et reste enregistré."""),
        "Thème de l'app" to ("Thème de l'app" to """Clair : fond clair, texte foncé (le rendu par défaut).

Sombre doux : fond bleu-gris pas très noir, texte clair — pensé pour la nuit, sans être agressif.

Système : l'app suit le mode clair ou sombre réglé dans les paramètres Android du téléphone.

Le choix est enregistré et appliqué tout de suite."""),
        "Bulle flottante (par-dessus les autres applications)" to ("Bulle flottante" to """Affiche un petit rond « PR » flottant par-dessus TOUTES les applications et l'écran d'accueil.

• Glisse le rond pour le déplacer où tu veux.
• Touche-le : un petit panneau s'ouvre avec l'état du travail, l'ordre en cours, le nombre de comptes prêts, et des boutons Démarrer/Arrêter et Ouvrir l'app.
• Dans le panneau, « Masquer la bulle » la désactive définitivement.

Android demande une autorisation spéciale « Affichage par-dessus d'autres applications » : l'app t'enverra dans les réglages pour l'accorder. Si tu la refuses, la bulle ne s'affichera pas.

Éteins cet interrupteur à tout moment pour ne plus jamais voir la bulle."""),
        "Masquer la bulle (désactiver)" to ("Masquer la bulle" to """Ce bouton du panneau éteint la bulle définitivement (même réglage que l'interrupteur dans Plus > Apparence).

Tu pourras la réactiver ici dans les réglages quand tu veux."""),
        "Journal & dépannage" to ("Journal & dépannage" to """Le journal regroupe tout ce qui s'est passé dans l'app : ordres pris, actions faites, erreurs, pauses, checkpoints, changements de statut des comptes.

• « Exporter le journal en fichier .txt » : enregistre un fichier texte. Tu peux me l'envoyer en cas de bug : je verrai exactement ce qui s'est passé, dans l'ordre.
• « Copier le journal » : copie le même texte dans le presse-papiers pour le coller directement dans un message.

Sécurité : ta clé API et tes sessionid Instagram ne sont JAMAIS écrits dans le journal exporté."""),
        "Pause mini ce compte (s) — 0 = global" to ("Pause propre à ce compte" to """Pause minimum entre deux actions pour CE compte seulement, en secondes.

0 = utiliser le réglage global (Plus > Rythme). Celui-ci ne descend jamais sous les 15 s officiels.

Augmente pour un compte fragile (60 à 120 s) sans ralentir tous les autres comptes."""),
        "Plafond likes+follows / heure — 0 = limites API" to ("Plafond horaire propre au compte" to """Plafond par heure propre à ce compte (likes + follows additionnés).

0 = suivre la limite officielle PR.SOCIAL pour ce compte.

Mets un nombre PLUS PETIT que la limite officielle pour ralentir ce compte précis. L'app prend toujours le plus strict des deux."""),
        "Plafond / jour ce compte — 0 = limites API" to ("Plafond journalier propre au compte" to """Plafond par jour propre à ce compte.

0 = suivre les limites officielles. Un petit plafond (ex. 15 par jour) est idéal pour un compte récent : il travaillera moins, mais restera loin des zones de risque Instagram."""),
        "Heure de début autorisée (0-23, vide = toujours)" to ("Heure de début du compte" to """Heure à partir de laquelle CE compte peut travailler (0 à 23).

Vide = aucune restriction. Exemple : début à 8 → ce compte ne prend pas d'ordre avant 8 h.

Avec l'heure de fin, tu donnes à chaque compte ses propres horaires — pratique pour répartir beaucoup de comptes sur la journée."""),
        "Heure de fin autorisée (0-23, vide = toujours)" to ("Heure de fin du compte" to """Heure jusqu'à laquelle CE compte peut travailler (0 à 23).

Vide = aucune restriction. Exemple : fin à 22 → le compte s'arrête à 22 h, même si le reste du worker continue.

Si un seul des deux champs est rempli, seule cette borne compte."""),
        "Proxy du compte (optionnel) http://user:pass@host:port" to ("Proxy propre au compte" to """Proxy propre à ce compte (optionnel), au format http://utilisateur:motdepasse@hôte:port.

⚠️ Honnêteté importante : Android ne permet pas à une app classique d'appliquer un proxy différent par compte dans le navigateur intégré. Ce champ CONSERVE ton proxy pour le compte, mais pour changer vraiment l'adresse IP vue par Instagram, il faut une application VPN ou proxy en mode « par application » sur le téléphone.

La vraie protection anti-ban reste le rythme : pause, plafonds, repos.""")
    )

    private fun chooseProfileAccount() {
        val accounts = store.allAccounts()
        if (accounts.isEmpty()) {
            showMessage("Profil", "Ajoute d'abord un compte dans l'onglet Comptes, puis reviens choisir le profil.")
            return
        }
        val items = accounts.map { a ->
            val ready = store.getSessionPlain(a.username).isNotBlank()
            "@" + a.username + if (ready) "" else " (session manquante)"
        }.toTypedArray()
        var sel = accounts.indexOfFirst { it.username.equals(store.profileModeAccount, true) }
        if (sel < 0) sel = accounts.indexOfFirst { it.username.equals(store.missionPilotAccount, true) }
        if (sel < 0) sel = 0
        val b = AlertDialog.Builder(this)
        b.setTitle("Profil unique (sans serveur)")
        b.setMessage("Ce compte sera le seul a recevoir des ordres API (un par un, avec sa session Instagram conservee). Il devient aussi le compte du pilote de missions du site.")
        b.setSingleChoiceItems(items, sel) { _, which -> sel = which }
        b.setPositiveButton("Valider") { _, _ ->
            val chosen = accounts[sel].username
            store.profileModeAccount = chosen
            store.missionPilotAccount = chosen
            store.profileModeOn = true
            store.batchMode = false
            engine.log("Profil unique actif : @$chosen (API officielle directe, sans serveur)")
            Toast.makeText(this, "Profil unique : @$chosen", Toast.LENGTH_SHORT).show()
            renderHome()
        }
        b.setNegativeButton("Annuler") { d, _ -> d.dismiss() }
        b.show()
    }

    private fun showHelp(title: String, body: String) {
        if (isFinishing) return
        val tv = TextView(this)
        val pad = dp(16)
        tv.setPadding(pad, pad, pad, pad)
        tv.text = body
        tv.textSize = 14f
        tv.setTextColor(col("#111827"))
        tv.setLineSpacing(0f, 1.18f)
        val scroll = ScrollView(this)
        scroll.addView(tv)
        val b = AlertDialog.Builder(this)
        b.setTitle("?  $title")
        b.setView(scroll)
        b.setPositiveButton("Compris") { d, _ -> d.dismiss() }
        b.show()
    }

    private fun helpBadge(title: String, body: String): TextView {
        val t = TextView(this)
        t.text = "?"
        t.textSize = 13f
        t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
        t.setTextColor(Color.WHITE)
        t.gravity = Gravity.CENTER
        val g = GradientDrawable()
        g.shape = GradientDrawable.OVAL
        g.setColor(col("#1565C0"))
        t.background = g
        val s = dp(24)
        t.layoutParams = LinearLayout.LayoutParams(s, s)
        t.setPadding(dp(2), dp(2), dp(2), dp(2))
        t.contentDescription = "Aide : $title"
        t.setOnClickListener { showHelp(title, body) }
        return t
    }

    /**
     * Ajoute les points d'aide "?" sur tous les paramètres connus d'un écran :
     * - labels d'interrupteurs/titres : le texte existant reçoit " ?" et devient cliquable ;
     * - champs de saisie : un titre + badge "?" est inséré juste au-dessus du champ.
     */
    private fun attachHelp(root: View) {
        val edits = ArrayList<EditText>()
        val labels = ArrayList<TextView>()
        fun walk(v: View) {
            when (v) {
                is EditText -> edits.add(v)
                is TextView -> labels.add(v)
                is ViewGroup -> for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        for (tv in labels) {
            val key = tv.text?.toString()?.trim().orEmpty()
            val h = helpTexts[key] ?: continue
            tv.text = "$key  ?"
            tv.setOnClickListener { showHelp(h.first, h.second) }
        }
        for (et in edits) {
            val hint = et.hint?.toString().orEmpty()
            val h = helpTexts[hint] ?: continue
            val parent = et.parent as? ViewGroup ?: continue
            val idx = parent.indexOfChild(et)
            val lp = et.layoutParams
            parent.removeView(et)
            val box = LinearLayout(this)
            box.orientation = LinearLayout.VERTICAL
            box.layoutParams = lp
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            val titleTv = label(h.first, 13f, "#111827", true)
            titleTv.layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            row.addView(titleTv)
            row.addView(helpBadge(h.first, h.second))
            box.addView(row)
            et.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            box.addView(et)
            parent.addView(box, idx)
        }
    }

    private fun runInBg(work: () -> String, done: (String) -> Unit) {
        bgExecutor.execute {
            val msg: String = try {
                work()
            } catch (e: ApiException) {
                e.friendly()
            } catch (e: Exception) {
                "Erreur : ${e.message}"
            }
            handler.post {
                done(msg)
                renderAllLight()
            }
        }
    }

    // ------------------------------------------------------------ ACCUEIL

    private fun fmtTimeOfDay(ms: Long): String {
        if (ms <= 0L) return "--:--"
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = ms
        return "%02d:%02d".format(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    }

    private fun dayStartMs(offsetDays: Int): Long {
        val cal = java.util.Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -offsetDays)
        cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun startWork() {
        WorkerService.start(this)
        engine.start()
        renderAllLight()
    }

    private fun stopWork() {
        engine.stop()
        WorkerService.stop(this)
        renderAllLight()
    }

    private fun stateFr(state: String): Pair<String, String> = when (state) {
        WorkerEngine.STATE_WORKING -> Pair("Travail actif", "#1565C0")
        WorkerEngine.STATE_PACING -> Pair("Pacing (pause programmée)", "#B7791F")
        WorkerEngine.STATE_SLEEPING -> Pair("Travail en pause (nuit)", "#64748B")
        WorkerEngine.STATE_PAUSED -> Pair("Travail en pause", "#B7791F")
        WorkerEngine.STATE_WAITING -> Pair("Travail en attente d'ordres", "#B7791F")
        else -> Pair("Travail désactivé", "#111827")
    }

    private fun initialsOf(u: String): String {
        val clean = u.filter { it.isLetterOrDigit() }
        return clean.take(2).uppercase().ifEmpty { "?" }
    }

    private fun ovalBg(fill: Int, strokeColor: Int = fill, strokeDp: Int = 0, gradientTo: Int = fill): GradientDrawable {
        val g = GradientDrawable()
        g.shape = GradientDrawable.OVAL
        if (gradientTo != fill) {
            g.colors = intArrayOf(fill, gradientTo)
            g.orientation = GradientDrawable.Orientation.TL_BR
        } else {
            g.setColor(fill)
        }
        if (strokeDp > 0) g.setStroke(dp(strokeDp), strokeColor)
        return g
    }

    fun statusColorHex(a: IgAccount, now: Long): String = when {
        !a.enabled -> "#94A3B8"
        a.healthStatus == "checkpoint" || a.healthStatus == "banned" || a.healthStatus == "gone" ||
            a.healthStatus == "session_expired" || a.healthStatus == "quality_failed" -> "#E74C3C"
        a.healthStatus == "limited" || a.healthStatus == "resting" || a.waitUntil > now -> "#D97706"
        a.confirmState == "waiting" || a.confirmState == "checking" -> "#2E86C1"
        else -> "#27AE60"
    }

    fun accountStatusLine(a: IgAccount, now: Long): Pair<String, String> {
        if (!a.enabled) return Pair("Désactivé", "#94A3B8")
        when (a.healthStatus) {
            "checkpoint" -> return Pair("Instagram limite ce compte — pause jusqu'à ${fmtTimeOfDay(a.healthUntil)}", "#B91C1C")
            "banned" -> return Pair("Compte banni côté API", "#B91C1C")
            "gone" -> return Pair("Absent de ta clé (délié/banni ?)", "#B91C1C")
            "session_expired" -> return Pair("Session expirée — reconnecte ce compte", "#B91C1C")
            "quality_failed" -> return Pair("Profil refusé (qualité PR.SOCIAL)", "#B91C1C")
            "limited" -> return Pair("Limite atteinte${if (a.healthDetail.isNotBlank()) " — ${a.healthDetail}" else ""} — reprise ${fmtTimeOfDay(a.healthUntil)}", "#B45309")
            "resting" -> return Pair("${if (a.healthDetail.isNotBlank()) a.healthDetail else "En pause"} — jusqu'à ${fmtTimeOfDay(a.healthUntil)}", "#B45309")
        }
        if (a.waitUntil > now) return Pair("Pause jusqu'à ${fmtTimeOfDay(a.waitUntil)}", "#B45309")
        when (a.confirmState) {
            "waiting" -> return Pair("À confirmer : like le post donné (menu ⋮ > Confirmer)", "#0369A1")
            "checking" -> return Pair("Confirmation en vérification…", "#0369A1")
            "none" -> return Pair("À confirmer : le 1er like valide le compte", "#64748B")
            "failed" -> return Pair("Confirmation échouée : nouvel examen plus tard", "#B45309")
        }
        if (a.checkStatus == "failed") return Pair("Profil refusé (qualité)", "#B91C1C")
        if (a.checkStatus == "pending") return Pair("Vérification qualité en attente…", "#64748B")
        return Pair("Prêt", "#15803D")
    }

    private fun avatarView(a: IgAccount, now: Long, sizeDp: Int = 54): FrameLayout {
        val frame = FrameLayout(this)
        val sz = dp(sizeDp)
        frame.layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = dp(4) }
        frame.background = ovalBg(Color.TRANSPARENT, col(statusColorHex(a, now)), 3)
        val inner = TextView(this)
        inner.text = initialsOf(a.username)
        inner.gravity = Gravity.CENTER
        inner.textSize = (sizeDp * 0.34f)
        inner.setTextColor(Color.WHITE)
        inner.setTypeface(inner.typeface, android.graphics.Typeface.BOLD)
        inner.background = ovalBg(col("#FA7E1E"), col("#FA7E1E"), 0, col("#962FBF"))
        val innerSz = sz - dp(7)
        val ip = FrameLayout.LayoutParams(innerSz, innerSz)
        ip.gravity = Gravity.CENTER
        inner.layoutParams = ip
        frame.addView(inner)
        val dot = TextView(this)
        dot.text = "●"
        dot.textSize = 13f
        dot.setTextColor(col(statusColorHex(a, now)))
        val dp2 = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dp2.gravity = Gravity.BOTTOM or Gravity.END
        dot.layoutParams = dp2
        frame.addView(dot)
        return frame
    }

    private fun bluePill(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 13f
        tv.setTextColor(Color.WHITE)
        tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
        val g = GradientDrawable()
        g.shape = GradientDrawable.RECTANGLE
        g.cornerRadius = dp(20).toFloat()
        g.setColor(Color.argb(55, 255, 255, 255))
        tv.background = g
        tv.setPadding(dp(11), dp(5), dp(11), dp(5))
        val p = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        p.marginEnd = dp(7)
        tv.layoutParams = p
        return tv
    }

    private fun renderHome() {
        val parent = findViewById<LinearLayout>(R.id.contentHome) ?: return
        parent.removeAllViews()
        val now = System.currentTimeMillis()
        val accounts = store.allAccounts()
        val ready = accounts.count { it.ready(now) && accountStatusLine(it, now).first == "Prêt" || (it.enabled && it.waitUntil <= now && it.healthStatus != "checkpoint" && it.healthStatus != "banned" && it.healthStatus != "gone") }
        val readySimple = accounts.count { it.enabled && it.waitUntil <= now && it.healthStatus !in listOf("checkpoint", "banned", "gone") }

        // --- Carte bleue "Gagné aujourd'hui" (comme la capture officielle) ---
        val earned = LinearLayout(this)
        earned.orientation = LinearLayout.VERTICAL
        val grad = GradientDrawable()
        grad.shape = GradientDrawable.RECTANGLE
        grad.cornerRadius = dp(20).toFloat()
        grad.colors = intArrayOf(col("#1E88E5"), col("#1565C0"))
        grad.orientation = GradientDrawable.Orientation.TL_BR
        earned.background = grad
        val padE = dp(18)
        earned.setPadding(padE, padE, padE, padE)
        earned.layoutParams = lp()

        val (gainToday, tasksTodayObj) = store.earningsToday()
        val counts = store.countsTodayByAction()
        val tasksToday = counts.values.sum()
        val topRow = LinearLayout(this)
        topRow.orientation = LinearLayout.HORIZONTAL
        topRow.gravity = Gravity.CENTER_VERTICAL
        val leftCol = LinearLayout(this)
        leftCol.orientation = LinearLayout.VERTICAL
        leftCol.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        leftCol.addView(label("Gagné aujourd'hui", 15f, "#FFFFFF"))
        leftCol.addView(label(formatUsd(gainToday).removeSuffix("00").trimEnd('.'), 36f, "#FFFFFF", true))
        leftCol.addView(label("$tasksToday tâche(s) comptée(s)", 13f, "#DBEAFE"))
        topRow.addView(leftCol)
        // Mini graphique 7 jours
        val chart = LinearLayout(this)
        chart.orientation = LinearLayout.HORIZONTAL
        chart.gravity = Gravity.BOTTOM
        val hist = store.history(800)
        val sums = DoubleArray(7)
        for (d in 0..6) {
            val start = dayStartMs(d)
            sums[d] = hist.filter { it.createdAtMs >= start && it.createdAtMs < start + 86_400_000L && (it.status == "ok" || it.status == "on_check" || it.status == "reported") }.sumOf { it.reward }
        }
        val maxSum = sums.maxOrNull() ?: 0.0
        val fallbackHeights = intArrayOf(8, 13, 22, 15, 26, 34, 46)
        for (d in 6 downTo 0) {
            val hDp = if (maxSum > 0) maxOf(7, (44.0 * sums[d] / maxSum).toInt()) else fallbackHeights[6 - d]
            val bar = View(this)
            val bg = GradientDrawable()
            bg.shape = GradientDrawable.RECTANGLE
            bg.cornerRadius = dp(3).toFloat()
            bg.setColor(if (d == 0 && maxSum > 0) Color.WHITE else Color.argb(130, 255, 255, 255))
            bar.background = bg
            val bp = LinearLayout.LayoutParams(dp(7), dp(hDp))
            bp.marginStart = dp(3)
            bar.layoutParams = bp
            chart.addView(bar)
        }
        topRow.addView(chart)
        earned.addView(topRow)
        val pills = LinearLayout(this)
        pills.orientation = LinearLayout.HORIZONTAL
        val topPad = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        topPad.topMargin = dp(12)
        pills.layoutParams = topPad
        pills.addView(bluePill("👁 0"))
        pills.addView(bluePill("♥ ${counts["like"] ?: 0}"))
        pills.addView(bluePill("👤+ ${counts["follow"] ?: 0}"))
        pills.addView(bluePill("💬 0"))
        earned.addView(pills)
        parent.addView(earned)

        // --- Rangée de comptes (scroll horizontal, comme la capture) ---
        val accTitleRow = LinearLayout(this)
        accTitleRow.orientation = LinearLayout.HORIZONTAL
        accTitleRow.gravity = Gravity.CENTER_VERTICAL
        val at = label("Mes comptes", 17f, "#111827", true)
        at.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        accTitleRow.addView(at)
        val readyLink = label("$readySimple prêts  ›", 14f, "#1565C0", true)
        readyLink.setOnClickListener { selectTab("accounts") }
        accTitleRow.addView(readyLink)
        parent.addView(accTitleRow)
        parent.addView(spacerView(6))

        val scroll = HorizontalScrollView(this)
        scroll.isHorizontalScrollBarEnabled = false
        scroll.layoutParams = lp(16)
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        for (a in accounts.take(60)) {
            val item = LinearLayout(this)
            item.orientation = LinearLayout.VERTICAL
            item.gravity = Gravity.CENTER_HORIZONTAL
            item.setPadding(dp(6), dp(4), dp(6), dp(4))
            val av = avatarView(a, now)
            av.setOnClickListener {
                accountSearch = a.username.lowercase()
                accountsRenderLimit = PAGE_SIZE
                selectTab("accounts")
            }
            item.addView(av)
            val nm = label(a.username, 11f, "#111827")
            nm.maxLines = 1
            nm.ellipsize = android.text.TextUtils.TruncateAt.END
            nm.gravity = Gravity.CENTER
            val np = LinearLayout.LayoutParams(dp(74), ViewGroup.LayoutParams.WRAP_CONTENT)
            nm.layoutParams = np
            item.addView(nm)
            row.addView(item)
        }
        // + Ajouter
        val addItem = LinearLayout(this)
        addItem.orientation = LinearLayout.VERTICAL
        addItem.gravity = Gravity.CENTER_HORIZONTAL
        addItem.setPadding(dp(6), dp(4), dp(6), dp(4))
        val plusCircle = TextView(this)
        plusCircle.text = "+"
        plusCircle.gravity = Gravity.CENTER
        plusCircle.textSize = 28f
        plusCircle.setTextColor(col("#1565C0"))
        plusCircle.background = ovalBg(Color.TRANSPARENT, col("#94A3B8"), 2)
        val pcs = dp(54)
        plusCircle.layoutParams = LinearLayout.LayoutParams(pcs, pcs)
        plusCircle.setOnClickListener { selectTab("accounts") }
        addItem.addView(plusCircle)
        val addLbl = label("Ajouter", 12f, "#1565C0", true)
        addItem.addView(addLbl)
        row.addView(addItem)
        if (accounts.isEmpty()) {
            val hint = label("Ajoute ton premier compte dans l'onglet Comptes.", 12f, "#64748B")
            row.addView(hint)
        }
        scroll.addView(row)
        parent.addView(scroll)

        // --- Carte Travail active/desactivee avec interrupteur ---
        val (stateTitle, _) = stateFr(engine.state)
        val workCard = card()
        val wRow = LinearLayout(this)
        wRow.orientation = LinearLayout.HORIZONTAL
        wRow.gravity = Gravity.CENTER_VERTICAL
        val iconBox = TextView(this)
        iconBox.text = "⚡"
        iconBox.gravity = Gravity.CENTER
        iconBox.textSize = 22f
        iconBox.setTextColor(col(if (engine.isRunning()) "#1565C0" else "#94A3B8"))
        val ib = GradientDrawable()
        ib.shape = GradientDrawable.RECTANGLE
        ib.cornerRadius = dp(12).toFloat()
        ib.setColor(col("#EFF3F8"))
        iconBox.background = ib
        val ibs = dp(48)
        iconBox.layoutParams = LinearLayout.LayoutParams(ibs, ibs).apply { marginEnd = dp(12) }
        wRow.addView(iconBox)
        val wTexts = LinearLayout(this)
        wTexts.orientation = LinearLayout.VERTICAL
        wTexts.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        wTexts.addView(label(stateTitle, 17f, "#111827", true))
        val wSub = label("$readySimple comptes prêts  ›", 13f, "#64748B")
        wSub.setOnClickListener { selectTab("accounts") }
        wTexts.addView(wSub)
        wTexts.addView(label(engine.detail, 11f, "#94A3B8"))
        wRow.addView(wTexts)
        val workSwitch = Switch(this)
        workSwitch.isChecked = engine.isRunning() && engine.state != WorkerEngine.STATE_PAUSED
        workSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) startWork() else stopWork()
        }
        wRow.addView(workSwitch)
        workCard.addView(wRow)
        val autoRow = switchRow(
            "Mode 100% automatique (sans écran)",
            store.executionHeadless && store.autoClickOn && store.blockImages
        ) { on ->
            if (on) {
                store.executionHeadless = true
                store.autoClickOn = true
                store.blockImages = true
                engine.log("Mode 100% automatique active : taches sans ecran, images coupees")
                Toast.makeText(this, "Mode automatique : les tâches partent sans écran (session requise par compte).", Toast.LENGTH_LONG).show()
            } else {
                store.executionHeadless = false
                store.autoClickOn = false
                engine.log("Mode 100% automatique desactive : retour semi-auto avec ecran")
            }
            renderHome()
        }
        (autoRow.getChildAt(0) as? TextView)?.apply {
            text = text.toString() + "  ?"
            setOnClickListener {
                helpTexts["Mode 100% automatique (sans écran)"]?.let { showHelp(it.first, it.second) }
            }
        }
        workCard.addView(autoRow)
        workCard.addView(label(
            if (store.executionHeadless) "Sans écran : rien à cliquer, les tâches partent toutes seules."
            else "Semi-auto : tu cliques dans Instagram via l'écran de tâche.",
            12f, "#64748B"
        ))
        val profileRow = switchRow(
            "Profil unique sans serveur (un compte à la fois)",
            store.profileModeOn
        ) { on ->
            if (on) {
                store.batchMode = false
                if (store.profileModeAccount.isBlank()) store.profileModeAccount = store.missionPilotAccount
                if (store.profileModeAccount.isBlank()) {
                    store.profileModeOn = false
                    chooseProfileAccount()
                } else {
                    store.profileModeOn = true
                    engine.log("Profil unique actif : @${store.profileModeAccount} (API officielle directe, sans serveur, ordres un par un)")
                    renderHome()
                }
            } else {
                store.profileModeOn = false
                engine.log("Profil unique desactive : retour a la rotation de tous les comptes")
                renderHome()
            }
        }
        (profileRow.getChildAt(0) as? TextView)?.apply {
            text = text.toString() + "  ?"
            setOnClickListener {
                helpTexts["Profil unique sans serveur (un compte à la fois)"]?.let { showHelp(it.first, it.second) }
            }
        }
        workCard.addView(profileRow)
        workCard.addView(label(
            if (store.profileModeOn) "Profil actif : @${store.profileModeAccount} — ordres API un par un pour ce compte, session Instagram complète restaurée à chaque tâche."
            else "Simple comme la référence, sans son serveur : le worker ne prend des ordres que pour le profil choisi, en direct avec ta clé.",
            12f, "#64748B"
        ))
        workCard.addView(primaryButton("Choisir le profil") { chooseProfileAccount() })
        workCard.addView(label(
            if (store.profileModeOn) "Mode multi-comptes coupé : un seul profil travaille (voir l'interrupteur ci-dessus)."
            else "Mode multi-comptes : jusqu'à 500 comptes par clé (plafond officiel PR.SOCIAL), rotation automatique du compte le moins récemment utilisé.",
            12f, "#64748B"
        ))
        parent.addView(workCard)

        // --- Ordre en cours ---
        val current = engine.currentOrder
        if (current != null) {
            val c = card()
            c.addView(label("ORDRE EN COURS", 11f, "#D97706", true))
            c.addView(label("@${current.account} · ${current.action} · ${formatUsd(current.reward)}", 16f, "#111827", true))
            c.addView(label(current.url, 12f, "#64748B"))
            val leftMs = current.deadlineMs - System.currentTimeMillis()
            c.addView(label("Temps restant : ${formatCountdown(leftMs)} (libération auto à 520s)", 12f, "#B45309"))
            if (store.executionHeadless) {
                c.addView(label("En cours sans écran, en arrière-plan : rien à cliquer. Si la session expire, reconnecte le compte (Comptes > ⋮).", 12f, "#64748B"))
            } else {
                c.addView(primaryButton("Ouvrir Instagram et faire l'action") {
                    openExecutor(current, allowAuto = true, localConfirm = false, browseOnly = false)
                })
            }
            parent.addView(c)
        }

        // --- Services Instagram (prise d'ordre rapide) ---
        val svcCard = card()
        svcCard.addView(label("Services Instagram", 16f, "#111827", true))
        val ig = servicesCache.filter { it.platform.equals("instagram", true) && (it.action.equals("like", true) || it.action.equals("follow", true)) }
            .sortedByDescending { it.available }
        if (ig.isEmpty()) {
            svcCard.addView(label("Pas encore synchronisés : ajoute ta clé dans Plus puis Rafraîchir.", 13f, "#64748B"))
        } else {
            for (s in ig.take(3)) {
                val r = LinearLayout(this)
                r.orientation = LinearLayout.HORIZONTAL
                r.gravity = Gravity.CENTER_VERTICAL
                val texts = LinearLayout(this)
                texts.orientation = LinearLayout.VERTICAL
                texts.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                texts.addView(label("${if (s.action.equals("like", true)) "♥" else "👤+"} ${s.name}", 14f, "#111827", true))
                texts.addView(label("${formatUsd(s.reward)}/action · ${s.available} libres · #${s.serviceId}", 12f, "#64748B"))
                r.addView(texts)
                val takeBtn = primaryButton("Prendre") { engine.takeOne(s) }
                takeBtn.layoutParams = LinearLayout.LayoutParams(dp(104), dp(46))
                r.addView(takeBtn)
                svcCard.addView(r)
                svcCard.addView(spacerView(4))
            }
        }
        svcCard.addView(fullWidthDarkButton("↻ Rafraîchir les services") { refreshServices() })
        parent.addView(svcCard)

        // --- Apercu journal ---
        val logCard = card()
        val logHead = LinearLayout(this)
        logHead.orientation = LinearLayout.HORIZONTAL
        val lt = label("Journal", 16f, "#111827", true)
        lt.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        logHead.addView(lt)
        val seeAll = label("Tout voir ›", 13f, "#1565C0", true)
        seeAll.setOnClickListener { selectTab("journal") }
        logHead.addView(seeAll)
        logCard.addView(logHead)
        val logs = engine.logsSnapshot()
        if (logs.isEmpty()) {
            logCard.addView(label("Active le travail : pacing, limites et erreurs apparaîtront ici.", 12f, "#64748B"))
        } else {
            for (line in logs.take(3)) logCard.addView(label(line, 11f, "#64748B"))
        }
        parent.addView(logCard)
        val _unusedReady = ready
    }

    private fun spacerView(hDp: Int): View {
        val v = View(this)
        v.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(hDp)
        )
        return v
    }

    private fun primaryButtonInRow(text: String, onClick: () -> Unit): Button {
        val b = primaryButton(text, onClick)
        val p = LinearLayout.LayoutParams(0, dp(52), 1.6f)
        p.marginEnd = dp(6)
        b.layoutParams = p
        return b
    }

    // ------------------------------------------------------------ TÂCHES

    private fun renderJournal() {
        val parent = findViewById<LinearLayout>(R.id.contentJournal) ?: return
        parent.removeAllViews()
        parent.addView(label("Journal", 24f, "#111827", true))
        parent.addView(label("Logs du worker, pacing, limites Instagram et erreurs — tout ce qui s'est passé, dans l'ordre.", 13f, "#64748B"))
        parent.addView(spacerView(8))

        val logCard = card()
        logCard.addView(label("Journal du worker", 16f, "#111827", true))
        val logs = engine.logsSnapshot()
        if (logs.isEmpty()) {
            logCard.addView(label("Aucun log pour le moment. Démarre le travail dans l'onglet Travail.", 13f, "#64748B"))
        } else {
            for (line in logs.take(80)) logCard.addView(label(line, 11.5f, "#64748B"))
        }
        parent.addView(logCard)

        parent.addView(label("Historique des tâches", 17f, "#111827", true))
        parent.addView(spacerView(4))
        val hist = store.history(50)
        if (hist.isEmpty()) {
            parent.addView(label("Aucune tâche pour le moment.", 13f, "#64748B"))
        } else {
            for (h in hist) {
                val c = card()
                val statusColor = when (h.status) {
                    "ok", "reported" -> "#1E8449"
                    "on_check" -> "#B7950B"
                    "error", "checkpoint" -> "#C0392B"
                    "session_expired" -> "#C0392B"
                    "interfollow_done" -> "#1565C0"
                    "ignored" -> "#5D6D7E"
                    "cancelled" -> "#7D3C98"
                    else -> "#2E86C1"
                }
                c.addView(chipsRow(listOf(
                    chip(h.status.uppercase(), statusColor),
                    chip("@${h.account}", "#334155"),
                    chip(formatUsd(h.reward), "#1E8449")
                )))
                c.addView(label("#${h.orderId} · ${h.action} · service ${h.serviceId}", 12f, "#475569"))
                c.addView(label(java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(h.createdAtMs)), 11f, "#94A3B8"))
                if (h.error.isNotBlank()) c.addView(label("Erreur : ${h.error}", 12f, "#C0392B"))
                parent.addView(c)
            }
        }
    }

    // ------------------------------------------------------------ COMPTES

    private fun buildAccountsTop() {
        val parent = findViewById<LinearLayout>(R.id.accountsTop) ?: return
        val headRow = LinearLayout(this)
        headRow.orientation = LinearLayout.HORIZONTAL
        headRow.gravity = Gravity.CENTER_VERTICAL
        val headTexts = LinearLayout(this)
        headTexts.orientation = LinearLayout.VERTICAL
        headTexts.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        headTexts.addView(label("Comptes", 24f, "#111827", true))
        accountsSubtitleTv = label("0 sur 500 sur ce téléphone", 13f, "#64748B")
        headTexts.addView(accountsSubtitleTv)
        headRow.addView(headTexts)
        val sortTv = label("⇅", 22f, "#1565C0", true)
        sortTv.setPadding(dp(10), dp(6), dp(10), dp(6))
        sortTv.setOnClickListener {
            sortMode = (sortMode + 1) % 3
            engine.log("Tri des comptes : ${when (sortMode) { 0 -> "nom"; 1 -> "actifs récents"; else -> "prêts d'abord" }}")
            renderAccountsList()
        }
        headRow.addView(sortTv)
        val syncTv = label("↻", 24f, "#1565C0", true)
        syncTv.setPadding(dp(10), dp(6), dp(6), dp(6))
        syncTv.setOnClickListener { syncAllFromApi() }
        headRow.addView(syncTv)
        parent.addView(headRow)
        parent.addView(label("Jusqu'à 500 comptes actifs par clé PR.SOCIAL. Publics uniquement : un compte lié à ton profil sur le site ne peut pas être lié à une clé (on_site).", 12f, "#64748B"))
        parent.addView(spacerView(8))

        accountsSearchEt = inputField("Rechercher un pseudo...")
        accountsSearchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                accountSearch = s?.toString().orEmpty().trim().lowercase()
                accountsRenderLimit = PAGE_SIZE
                renderAccountsList()
            }
        })
        parent.addView(accountsSearchEt)

        val addCard = card()
        addCard.addView(label("Ajouter des comptes Instagram", 16f, "#111827", true))
        addCard.addView(label("Un par ligne : pseudo, @pseudo ou URL de profil. Plafond API : 500 comptes actifs/clé.", 12f, "#64748B"))
        addUsernamesEt = inputField("pseudo1\n@pseudo2\nhttps://www.instagram.com/pseudo3", multiline = true)
        addCard.addView(addUsernamesEt)
        addCountryEt = inputField("Pays du compte (2 lettres, ex MG) — laisser vide = aucun")
        addCountryEt.setText(store.defaultCountry)
        addCard.addView(addCountryEt)
        addCard.addView(primaryButton("Lier ces comptes (API /accounts/add)") { addAccountsFlow() })
        addCard.addView(fullWidthDarkButton("↻ Synchroniser comptes + limites + confirmation") { syncAllFromApi() })
        accountsInfoTv = label("", 12f, "#64748B")
        addCard.addView(accountsInfoTv)
        parent.addView(addCard)
    }

    private fun renderAccountsList() {
        val parent = findViewById<LinearLayout>(R.id.accountsList) ?: return
        parent.removeAllViews()
        if (!::store.isInitialized) return
        val now = System.currentTimeMillis()
        val allRaw = store.allAccounts()
        val readyCount = allRaw.count { it.enabled && it.waitUntil <= now && it.healthStatus !in listOf("checkpoint", "banned", "gone") }
        try {
            accountsSubtitleTv.text = "${allRaw.size} sur 500 sur ce téléphone · $readyCount prêt(s) · ${allRaw.size} liés à la clé"
        } catch (e: Exception) { }
        val sorted = when (sortMode) {
            1 -> {
                val lastBy = HashMap<String, Long>()
                for (h in store.history(500)) {
                    if (!lastBy.containsKey(h.account)) lastBy[h.account] = h.createdAtMs
                }
                allRaw.sortedByDescending { lastBy[it.username] ?: 0L }
            }
            2 -> allRaw.sortedWith(compareByDescending<IgAccount> { it.enabled && it.waitUntil <= now && it.healthStatus !in listOf("checkpoint", "banned", "gone") }.thenBy { it.username })
            else -> allRaw
        }
        val filtered = if (accountSearch.isEmpty()) sorted else sorted.filter { it.username.contains(accountSearch) }
        if (filtered.isEmpty()) {
            parent.addView(label("Aucun compte ne correspond. Ajoute des pseudos ci-dessus, ou synchronise.", 13f, "#64748B"))
            return
        }
        for (a in filtered.take(accountsRenderLimit)) {
            parent.addView(accountCard(a, now))
        }
        if (filtered.size > accountsRenderLimit) {
            parent.addView(primaryButton("Afficher plus (${filtered.size - accountsRenderLimit} restants)") {
                accountsRenderLimit += PAGE_SIZE
                renderAccountsList()
            })
        }
    }

    private fun confirmChipColor(state: String): String = when (state) {
        "confirmed" -> "#1E8449"
        "waiting" -> "#B7950B"
        "checking" -> "#2E86C1"
        "failed" -> "#C0392B"
        else -> "#5D6D7E"
    }

    private fun accountCard(a: IgAccount, now: Long): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.background = resources.getDrawable(R.drawable.bg_card, theme)
        val pad = dp(12)
        row.setPadding(pad, dp(10), pad, dp(10))
        row.layoutParams = lp(10)

        val av = avatarView(a, now, 52)
        av.setOnClickListener { showAccountDetail(a) }
        row.addView(av)

        val mid = LinearLayout(this)
        mid.orientation = LinearLayout.VERTICAL
        mid.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) }
        val nm = label("@${a.username}", 16f, "#111827", true)
        nm.maxLines = 1
        nm.ellipsize = android.text.TextUtils.TruncateAt.END
        mid.addView(nm)
        val (statusText, statusColor) = accountStatusLine(a, now)
        val st = label(statusText, 12f, statusColor)
        st.maxLines = 2
        mid.addView(st)
        mid.setOnClickListener { showAccountDetail(a) }
        row.addView(mid)

        val right = LinearLayout(this)
        right.orientation = LinearLayout.VERTICAL
        right.gravity = Gravity.END
        val lastMs = store.lastActivityFor(a.username)
        val timeText = when {
            lastMs > 0L -> fmtTimeOfDay(lastMs)
            a.lastTaskAt.contains(" ") -> a.lastTaskAt.substringAfter(" ").take(5)
            else -> "--:--"
        }
        val timeTv = label(timeText, 12f, "#64748B")
        timeTv.gravity = Gravity.END
        right.addView(timeTv)
        val counter = TextView(this)
        counter.text = store.tasksTodayFor(a.username).toString()
        counter.gravity = Gravity.CENTER
        counter.textSize = 13f
        counter.setTextColor(col("#334155"))
        counter.setTypeface(counter.typeface, android.graphics.Typeface.BOLD)
        counter.background = ovalBg(col("#E2E8F0"), col("#E2E8F0"))
        val cs = dp(34)
        val cp = LinearLayout.LayoutParams(cs, cs)
        cp.topMargin = dp(5)
        cp.gravity = Gravity.END
        counter.layoutParams = cp
        right.addView(counter)
        row.addView(right)

        val kebab = label("⋮", 24f, "#64748B", true)
        kebab.gravity = Gravity.CENTER
        kebab.setPadding(dp(8), dp(6), dp(4), dp(6))
        kebab.setOnClickListener { showAccountMenu(a) }
        row.addView(kebab)
        return row
    }

    private fun showAccountDetail(a: IgAccount) {
        val scroll = ScrollView(this)
        val detailCard = accountDetailCard(a, System.currentTimeMillis())
        detailCard.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        scroll.addView(detailCard)
        val b = AlertDialog.Builder(this)
        b.setTitle("@${a.username}")
        b.setView(scroll)
        b.setPositiveButton("Fermer") { d, _ -> d.dismiss() }
        b.show()
    }

    private fun showAccountMenu(a: IgAccount) {
        val options = arrayOf(
            "Détails du compte",
            "Reconnecter (ouvrir Instagram)",
            "Importer / changer la session",
            "Confirmer le compte (1er like)",
            if (a.enabled) "Éteindre ce compte (interrupteur)" else "Allumer ce compte (interrupteur)",
            "Timers, limites et proxy",
            "Délier de ma clé API"
        )
        val b = AlertDialog.Builder(this)
        b.setTitle("@${a.username}")
        b.setItems(options) { _, which ->
            when (which) {
                0 -> showAccountDetail(a)
                1 -> openProfile(a.username)
                2 -> showSessionDialog(a.username)
                3 -> engine.confirmAccountNow(a.username, true)
                4 -> {
                    store.setEnabled(a.username, !a.enabled)
                    engine.log("@${a.username} ${if (a.enabled) "éteint (interrupteur)" else "allumé (interrupteur)"}")
                    renderAccountsList()
                }
                5 -> showAccountTimersDialog(a)
                6 -> showUnlinkDialog(a.username)
            }
        }
        b.setNegativeButton("Annuler") { d, _ -> d.dismiss() }
        b.show()
    }

    private fun showAccountTimersDialog(a: IgAccount) {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        val pad = dp(16)
        box.setPadding(pad, pad, pad, pad)
        val delayEt = numberField("Pause mini ce compte (s) — 0 = global", a.delayOverrideSec)
        val hourEt = numberField("Plafond likes+follows / heure — 0 = limites API", a.hourCapOverride)
        val dayEt = numberField("Plafond / jour ce compte — 0 = limites API", a.dayCapOverride)
        val startEt = inputField("Heure de début autorisée (0-23, vide = toujours)")
        if (a.activeStartHour >= 0) startEt.setText(a.activeStartHour.toString())
        startEt.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        val endEt = inputField("Heure de fin autorisée (0-23, vide = toujours)")
        if (a.activeEndHour >= 0) endEt.setText(a.activeEndHour.toString())
        endEt.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        val proxyEt = inputField("Proxy du compte (optionnel) http://user:pass@host:port")
        if (a.proxyUrl.isNotBlank()) proxyEt.setText(a.proxyUrl)
        box.addView(delayEt); box.addView(hourEt); box.addView(dayEt)
        box.addView(startEt); box.addView(endEt); box.addView(proxyEt)
        box.addView(label("Le proxy est conservé par compte. Android ne permet pas un proxy WebView par compte sans appli VPN/proxy par-application : pour changer l'IP réelle d'Instagram, utilise une appli VPN en mode par-app. Le pacing ci-dessus reste ta vraie protection anti-ban.", 12f, "#64748B"))
        val b = AlertDialog.Builder(this)
        b.setTitle("Timers @${a.username}")
        b.setMessage("Pause, plafonds heure/jour et plage horaire propres à ce compte (vide/0 = réglages globaux ou limites officielles PR.SOCIAL).")
        b.setView(box)
        b.setPositiveButton("Enregistrer") { _, _ ->
            store.setAccountTimers(
                a.username,
                parseInt(delayEt, 0).coerceIn(0, 3600),
                parseInt(hourEt, 0).coerceIn(0, 10000),
                parseInt(dayEt, 0).coerceIn(0, 10000),
                parseInt(startEt, -1).coerceIn(-1, 23),
                parseInt(endEt, -1).coerceIn(-1, 23)
            )
            store.setProxy(a.username, proxyEt.text?.toString().orEmpty())
            engine.log("Timers/proxy mis à jour pour @${a.username}")
            renderAccountsList()
        }
        b.setNeutralButton("Effacer pause + état") { _, _ ->
            store.clearHealth(a.username)
            store.setWaitUntil(a.username, 0L)
            engine.log("@${a.username} : pause et état de santé effacés (reprise possible)")
            renderAccountsList()
        }
        b.setNegativeButton("Annuler") { d, _ -> d.dismiss() }
        try { attachHelp(box) } catch (e: Exception) { }
        b.show()
    }

    private fun accountDetailCard(a: IgAccount, now: Long): LinearLayout {
        val c = card()
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val nameTv = label("@${a.username}", 16f, "#111827", true)
        nameTv.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        head.addView(nameTv)
        val sw = Switch(this)
        sw.isChecked = a.enabled
        sw.setOnCheckedChangeListener { _, checked ->
            store.setEnabled(a.username, checked)
            renderAccountsList()
        }
        head.addView(sw)
        c.addView(head)

        val confirmLabel = if (a.confirmState.isBlank()) "CONFIRM ?" else "CONFIRM: ${a.confirmState.uppercase()}"
        val checkLabel = if (a.checkStatus.isBlank()) "CHECK ?" else "CHECK: ${a.checkStatus.uppercase()}"
        c.addView(chipsRow(listOf(
            chip(confirmLabel, confirmChipColor(a.confirmState)),
            chip(checkLabel, "#2C3E6B"),
            chip("${a.tasksCompleted} tâches", "#1E2D4D"),
            chip(formatUsd(a.earnedUsd), "#1E8449")
        )))

        val profil = if (a.followers >= 0 || a.posts >= 0) {
            "Profil : ${if (a.followers >= 0) a.followers else "?"} abonnés · ${if (a.posts >= 0) a.posts else "?"} posts" +
                if (a.checkReason.isNotBlank()) " · ${a.checkReason}" else ""
        } else "Profil pas encore vérifié par PR.SOCIAL (pending...)"
        c.addView(label(profil, 12f, "#94A3B8"))

        if (a.likeDayCap > 0 || a.followDayCap > 0) {
            c.addView(label("Like aujourd'hui : ${a.likeDayUsed}/${a.likeDayCap} · Follow : ${a.followDayUsed}/${a.followDayCap}", 12f, "#475569"))
        } else {
            c.addView(label("Rythme : fais « Synchroniser » pour charger les limites heure/jour de ce compte.", 12f, "#64748B"))
        }
        if (a.waitUntil > now) {
            c.addView(label("⏳ Libre dans ${formatCountdown(a.waitUntil - now)}", 12f, "#F5B041"))
        }
        val hasSession = a.sessionIdEnc.isNotBlank()
        c.addView(label(if (hasSession) "Sessionid importé (chiffré) : l'Executor se connectera tout seul" else "Pas de sessionid : connexion manuelle dans l'Executor (ne donne jamais ton mot de passe à une app tierce)", 12f, "#94A3B8"))
        if (a.country.isNotBlank()) c.addView(label("Pays déclaré : ${a.country}", 12f, "#64748B"))
        c.addView(spacerView(2))

        val row1 = LinearLayout(this)
        row1.orientation = LinearLayout.HORIZONTAL
        row1.addView(darkButton("Session") { showSessionDialog(a.username) })
        row1.addView(darkButton("Confirmer") { engine.confirmAccountNow(a.username, true) })
        c.addView(row1)
        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        row2.addView(darkButton("Ouvrir IG") { openProfile(a.username) })
        row2.addView(darkButton("Délier") { showUnlinkDialog(a.username) })
        c.addView(row2)
        return c
    }

    private fun showSessionDialog(username: String) {
        val et = EditText(this)
        et.hint = "Colle le cookie sessionid (valeur seule ou « sessionid=...; »)"
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        val pad = dp(12)
        et.setPadding(pad, pad, pad, pad)
        val has = store.getSessionPlain(username).isNotBlank()
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Session Instagram @$username")
        builder.setMessage(if (has) "Un sessionid est déjà importé (chiffré). Colle-en un nouveau pour le remplacer. C'est comme un mot de passe : ne le partage jamais." else "Importe le sessionid de CE compte (depuis instagram.com dans un navigateur, cookie sessionid), ou laisse vide et connecte-toi à la main dans l'Executor. Ne colle jamais ton mot de passe Instagram ici.")
        builder.setView(et)
        builder.setPositiveButton("Importer") { _, _ ->
            val raw = et.text?.toString().orEmpty()
            val sid = UsernameNorm.extractSessionId(raw)
            if (sid.isBlank()) {
                showMessage("Session", "Sessionid vide : rien importé.")
                return@setPositiveButton
            }
            store.setSession(username, sid)
            engine.log("Sessionid importé pour @$username (chiffré, jamais affiché)")
            renderAccountsList()
        }
        builder.setNegativeButton("Annuler") { d, _ -> d.dismiss() }
        if (has) {
            builder.setNeutralButton("Supprimer la session") { _, _ ->
                store.setSession(username, "")
                renderAccountsList()
            }
        }
        builder.show()
    }

    private fun showUnlinkDialog(username: String) {
        val b = AlertDialog.Builder(this)
        b.setTitle("Délier @$username ?")
        b.setMessage("L'app envoie /accounts/unlink. Le compte ne recevra plus d'ordres de ta clé. (Un compte disparu peut demander un « return » sur le site, l'API te le dira.)")
        b.setPositiveButton("Délier") { _, _ ->
            runInBg({
                val resp = api.unlinkAccounts(listOf(username))
                buildAccountsResultMessage(resp, expectedUnlinked = 1)
            }) { msg ->
                accountsInfoTv.text = msg
                // Retrait local seulement si l'API confirme, sinon on resynchronise l'état réel.
                syncAllFromApi()
            }
        }
        b.setNegativeButton("Annuler") { d, _ -> d.dismiss() }
        b.show()
    }

    private fun jsonStringList(json: JSONObject, key: String): List<String> {
        val arr = json.optJSONArray(key) ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val v = arr.opt(i)
            out.add(v?.toString().orEmpty())
        }
        return out
    }

    private fun buildAccountsResultMessage(resp: JSONObject, expectedUnlinked: Int = 0): String {
        val sb = StringBuilder()
        fun num(key: String) {
            if (resp.has(key)) sb.append("$key=").append(resp.opt(key).toString()).append("  ")
        }
        if (expectedUnlinked > 0) {
            num("unlinked")
        } else {
            for (k in listOf("added", "reactivated", "already_yours", "check_queued", "total_active", "max_accounts")) num(k)
        }
        sb.append("\n")
        for (k in listOf("taken", "on_site", "invalid", "limit_reached", "not_found", "checking", "return_needed")) {
            val list = jsonStringList(resp, k)
            if (list.isNotEmpty()) sb.append("$k: ${list.joinToString(", ")}\n")
        }
        val confirmArr = resp.optJSONArray("confirm")
        if (confirmArr != null && confirmArr.length() > 0) {
            sb.append("confirm: ")
            for (i in 0 until confirmArr.length()) {
                val o = confirmArr.optJSONObject(i)
                if (o != null) sb.append("${o.optString("username", "?")}(${o.optString("state", "?")}/${o.optString("how", "?")}) ")
                else sb.append("${confirmArr.optString(i, "?")} ")
            }
            sb.append("\n")
        }
        if (sb.toString().isBlank()) sb.append(resp.toString().take(400))
        return sb.toString().trim()
    }

    private fun addAccountsFlow() {
        val text = addUsernamesEt.text?.toString().orEmpty()
        val (valid, invalid) = UsernameNorm.normalizeLines(text)
        if (valid.isEmpty()) {
            showMessage("Comptes", "Aucun pseudo valide trouvé.\nInvalides : ${invalid.joinToString(", ")}")
            return
        }
        val countryRaw = addCountryEt.text?.toString()?.trim()?.uppercase().orEmpty()
        val country = if (countryRaw.matches(Regex("^[A-Z]{2}$"))) countryRaw else ""
        if (countryRaw.isNotEmpty() && country.isEmpty()) {
            showMessage("Pays", "Le code pays doit faire 2 lettres (ex MG, FR) ou être vide.")
            return
        }
        store.defaultCountry = if (country.isNotEmpty()) country else store.defaultCountry
        val b = AlertDialog.Builder(this)
        b.setTitle("Lier ${valid.size} compte(s) ?")
        b.setMessage("Envoie /accounts/add (plateforme instagram) avec ta clé.\nValides : ${valid.take(20).joinToString(", ")}${if (valid.size > 20) "…" else ""}\nInvalides ignorés : ${invalid.take(10).joinToString(", ")}")
        b.setPositiveButton("Lier") { _, _ ->
            runInBg({
                val sb = StringBuilder()
                var idx = 0
                while (idx < valid.size) {
                    val chunk = valid.subList(idx, minOf(idx + 200, valid.size))
                    val resp = api.addAccounts(chunk, country)
                    sb.append(buildAccountsResultMessage(resp)).append("\n")
                    idx += 200
                }
                sb.toString().trim()
            }) { msg ->
                accountsInfoTv.text = msg
                showMessage("Résultat /accounts/add", msg)
                syncAllFromApi()
            }
        }
        b.setNegativeButton("Annuler") { d, _ -> d.dismiss() }
        b.show()
    }

    private fun syncAllFromApi() {
        runInBg({
            val sb = StringBuilder()
            var total = 0
            var page = 1
            var fetched = 0
            do {
                val (t, list) = api.listAccounts(page, 500)
                total = t
                for (a in list) {
                    store.upsertAccount(a)
                    fetched++
                }
                page++
            } while (total > 0 && (page - 1) * 500 < total)
            sb.append("Comptes synchronisés : $fetched (total API $total)\n")
            // Limites (500/page)
            var lpage = 1
            var lcount = 0
            while (true) {
                val limits = api.limits(emptyList(), lpage)
                if (limits.isEmpty()) break
                for (a in limits) store.mergeLimits(a)
                lcount += limits.size
                if (limits.size < 500) break
                lpage++
                if (lpage > 10) break
            }
            sb.append("Limites : $lcount compte(s)\n")
            // Confirmations
            try {
                val resp = api.confirm(emptyList(), false)
                val arr = resp.optJSONArray("accounts")
                var ccount = 0
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val u = o.optString("username", "")
                        val st = o.optString("state", "")
                        if (u.isNotBlank() && st.isNotBlank()) {
                            store.setConfirmState(u, st)
                            val ra = o.optInt("retry_after", 0)
                            if (ra > 0 && st != "confirmed") store.setWaitUntil(u, System.currentTimeMillis() + ra * 1000L)
                            ccount++
                        }
                    }
                }
                sb.append("Confirmations : $ccount")
            } catch (e: ApiException) {
                sb.append("Confirmations : ${e.code}")
            }
            sb.toString()
        }) { msg ->
            try { accountsInfoTv.text = msg } catch (e: Exception) { }
            engine.log("Synchro comptes terminée")
            renderAccountsList()
        }
    }

    fun openBrowser(url: String, title: String) {
        val intent = Intent(this, BrowserActivity::class.java)
        intent.putExtra("url", url)
        intent.putExtra("title", title)
        startActivity(intent)
    }

    private fun openProfile(username: String) {
        val order = WorkOrder(
            orderId = 0L,
            url = "https://www.instagram.com/$username/",
            account = username,
            reward = 0.0,
            serviceId = 0,
            action = "browse",
            deadlineMs = 0L,
            confirmOnly = true
        )
        openExecutor(order, allowAuto = false, localConfirm = false, browseOnly = true)
    }

    private fun openExecutor(order: WorkOrder, allowAuto: Boolean, localConfirm: Boolean, browseOnly: Boolean) {
        val intent = Intent(this, ExecutorActivity::class.java)
        intent.putExtra("account", order.account)
        intent.putExtra("url", order.url)
        intent.putExtra("order_id", order.orderId)
        intent.putExtra("reward", order.reward)
        intent.putExtra("action", order.action)
        intent.putExtra("deadline_ms", order.deadlineMs)
        intent.putExtra("confirm_only", order.confirmOnly || browseOnly)
        intent.putExtra("allow_auto", allowAuto && !browseOnly)
        intent.putExtra("local_confirm", localConfirm)
        intent.putExtra("browse_only", browseOnly)
        startActivityForResult(intent, REQ_EXECUTOR)
    }

    // ------------------------------------------------------------ GAINS

    private fun renderGainsInto(parent: LinearLayout) {
        parent.removeAllViews()
        val todayCard = card()
        val (gt, nt) = store.earningsToday()
        val (ga, na) = store.earningsAll()
        todayCard.addView(label("Aujourd'hui : ${formatUsd(gt)} ($nt tâches)", 15f, "#15803D", true))
        todayCard.addView(label("Total local : ${formatUsd(ga)} ($na tâches)", 13f, "#111827"))
        todayCard.addView(label("Estimé retirable (>48h, gel IG 24-48h) : ${formatUsd(store.earningsMature48h())}", 13f, "#475569"))
        todayCard.addView(label("En vérification Instagram (on_check) : ${store.pendingOnCheckCount()}", 13f, "#B45309"))
        todayCard.addView(label("Le solde retirable/payout se gère sur pr.social (bouton « Compte PR.SOCIAL » ci-dessus) : l'API n'a pas d'endpoint de paiement.", 12f, "#64748B"))
        parent.addView(todayCard)
        parent.addView(label("Par compte", 16f, "#111827", true))
        parent.addView(spacerView(4))
        val per = store.earningsPerAccount()
        if (per.isEmpty()) {
            parent.addView(label("Aucun gain local pour le moment.", 13f, "#64748B"))
        } else {
            for ((user, sum) in per.take(50)) {
                val c = card()
                val r = LinearLayout(this)
                r.orientation = LinearLayout.HORIZONTAL
                val left = label("@$user", 14f, "#111827", true)
                left.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                r.addView(left)
                r.addView(label(formatUsd(sum), 14f, "#15803D", true))
                c.addView(r)
                parent.addView(c)
            }
        }
    }

    // ------------------------------------------------------------ REGLAGES

    private fun buildSettingsOnce() {
        val parent = findViewById<LinearLayout>(R.id.contentSettings) ?: return
        parent.addView(label("Plus", 24f, "#111827", true))
        parent.addView(label("Clé API chiffrée (Android Keystore). Ne la partage jamais, ne la colle dans aucun site sauf ici.", 13f, "#94A3B8"))
        parent.addView(spacerView(6))

        val keyCard = card()
        keyCard.addView(label("Clé API PR.SOCIAL", 16f, "#111827", true))
        tokenHintTv = label(store.tokenHint(), 12f, "#94A3B8")
        keyCard.addView(tokenHintTv)
        tokenEt = inputField("prsa_xxxxxxxxxxxxxxxx", password = true)
        keyCard.addView(tokenEt)
        keyCard.addView(primaryButton("Enregistrer la clé") {
            val t = tokenEt.text?.toString().orEmpty().trim()
            if (t.isEmpty()) {
                showMessage("Clé API", "Colle d'abord ta clé prsa_...")
                return@primaryButton
            }
            if (!t.startsWith("prsa_")) {
                showMessage("Clé API", "Attention : une clé PR.SOCIAL commence par « prsa_ ». Vérifie que tu n'as pas collé autre chose.")
                return@primaryButton
            }
            store.setToken(t)
            tokenEt.setText("")
            tokenHintTv.text = store.tokenHint()
            engine.log("Clé API enregistrée")
            showMessage("Clé API", "Clé enregistrée (chiffrée sur l'appareil).\nTester maintenant les services...")
            refreshServices()
        })
        val keyRow = LinearLayout(this)
        keyRow.orientation = LinearLayout.HORIZONTAL
        keyRow.addView(darkButton("Tester l'API") { testApi() })
        keyRow.addView(darkButton("Effacer clé + sessions") { showClearSecretsDialog() })
        keyCard.addView(keyRow)
        parent.addView(keyCard)

        val workerCard = card()
        workerCard.addView(label("Worker", 16f, "#111827", true))
        workerCard.addView(switchRow("Likes Instagram", store.likeOn) { store.likeOn = it })
        workerCard.addView(switchRow("Follows Instagram", store.followOn) { store.followOn = it })
        workerCard.addView(switchRow("Mode batch (/getOrders + /report)", store.batchMode) { store.batchMode = it })
        batchCountEt = numberField("Batch : ordres par appel (1-200, 5 conseillés en semi-auto)", store.batchCount)
        workerCard.addView(batchCountEt)
        workerCard.addView(switchRow("Auto-clic expérimental dans Instagram", store.autoClickOn) { on ->
            store.autoClickOn = on
            if (on) showMessage("Auto-clic", "Activé : l'Executor cliquera le cœur / Suivre tout seul après chargement.\n\nRisque : Instagram peut mettre un checkpoint, limiter le compte ou le bannir. Comptes secondaires uniquement, et vérifie toujours avant de signaler.")
        })
        workerCard.addView(label("Semi-auto (défaut) = tu cliques toi-même dans Instagram, l'app signale. Batch semi-auto : chaque ordre expire dans 600s, donc petit nombre.", 12f, "#94A3B8"))
        parent.addView(workerCard)

        val paceCard = card()
        paceCard.addView(label("Rythme (protection des comptes)", 16f, "#111827", true))
        minDelayEt = numberField("Pause mini entre actions (secondes, défaut API 15)", store.minDelaySec)
        paceCard.addView(minDelayEt)
        jitterEt = numberField("Aléa ajouté en secondes (0-300)", store.jitterSec)
        paceCard.addView(jitterEt)
        dailyCapEt = numberField("Plafond perso / compte / jour (0 = suivre /accounts/limits)", store.dailyCapPerAccount)
        paceCard.addView(dailyCapEt)
        paceCard.addView(switchRow("Dormir la nuit (état Sleeping)", store.sleepEnabled) { store.sleepEnabled = it })
        sleepStartEt = numberField("Heure de début de sommeil (0-23)", store.sleepStartHour)
        paceCard.addView(sleepStartEt)
        sleepWakeEt = numberField("Heure de réveil (0-23)", store.sleepWakeHour)
        paceCard.addView(sleepWakeEt)
        paceCard.addView(primaryButton("Enregistrer le rythme") {
            store.minDelaySec = parseInt(minDelayEt, 15)
            store.jitterSec = parseInt(jitterEt, 10)
            store.dailyCapPerAccount = parseInt(dailyCapEt, 0)
            store.batchCount = parseInt(batchCountEt, 5)
            store.sleepStartHour = parseInt(sleepStartEt, 23)
            store.sleepWakeHour = parseInt(sleepWakeEt, 7)
            showMessage("Réglages", "Rythme enregistré.")
        })
        parent.addView(paceCard)

        // ---- Paiements / compte PR.SOCIAL (navigateur integre) ----
        val gainsCard = card()
        gainsCard.addView(label("Paiements & compte PR.SOCIAL", 16f, "#111827", true))
        gainsPlusTv = label("", 13f, "#475569")
        gainsCard.addView(gainsPlusTv)
        gainsContainer = LinearLayout(this)
        gainsContainer.orientation = LinearLayout.VERTICAL
        gainsCard.addView(gainsContainer)
        val prRow = LinearLayout(this)
        prRow.orientation = LinearLayout.HORIZONTAL
        prRow.addView(darkButton("Compte PR.SOCIAL") { openBrowser("https://pr.social/", "PR.SOCIAL") })
        prRow.addView(darkButton("Paiement / clé API") { openBrowser("https://pr.social/worker/key", "PR.SOCIAL — clé API") })
        gainsCard.addView(prRow)
        gainsCard.addView(label("Solde, retraits et clé API se gèrent sur le site PR.SOCIAL (l'API worker n'a pas de /balance). Ce navigateur ne sert qu'à ça, séparément des comptes Instagram.", 12f, "#64748B"))
        parent.addView(gainsCard)
        try { renderGainsInto(gainsContainer) } catch (e: Exception) { }

        // Lien du navigateur PR.SOCIAL (parrainage / page precise, modifiable par l'utilisateur)
        val browserUrlEt = inputField("Colle ici ton lien PR.SOCIAL (parrainage, inscription, paiement...)")
        browserUrlEt.setText(store.browserUrl)
        gainsCard.addView(browserUrlEt)
        val browserRow = LinearLayout(this)
        browserRow.orientation = LinearLayout.HORIZONTAL
        browserRow.addView(darkButton("Ouvrir avec ce lien") {
            val raw = browserUrlEt.text?.toString().orEmpty().trim()
            val normalized = when {
                raw.isBlank() -> "https://pr.social/"
                raw.startsWith("http://") || raw.startsWith("https://") -> raw
                else -> "https://$raw"
            }
            store.browserUrl = normalized
            browserUrlEt.setText(normalized)
            engine.log("Lien du navigateur PR.SOCIAL enregistre")
            openBrowser(normalized, "PR.SOCIAL")
        })
        browserRow.addView(darkButton("Lien par defaut") {
            browserUrlEt.setText("https://pr.social/")
            store.browserUrl = "https://pr.social/"
            showMessage("Navigateur PR.SOCIAL", "Lien remis a https://pr.social/")
        })
        gainsCard.addView(browserRow)
        if (store.siteStatsAtMs > 0L) {
            val siteLine = "Relevé du site PR.SOCIAL (navigateur) : aujourd'hui " +
                String.format(java.util.Locale.US, "$%.2f", store.siteTodayUsd) + " (" + store.siteTodayCount +
                " tâches) · en vérification : " + store.siteVerifying + " · rejetées : " + store.siteRejected +
                " · versé au total : " + String.format(java.util.Locale.US, "$%.2f", store.sitePaidUsd) +
                ". Mis à jour en rouvrant le tableau de bord dans le navigateur PR.SOCIAL."
            gainsCard.addView(label(siteLine, 12f, "#64748B"))
        }
        gainsCard.addView(label("Lien de parrainage : colle ton lien d'invitation complet pour inviter quelqu'un a creer un nouveau compte PR.SOCIAL avec ton code. Le champ sert aussi pour une page precise (paiement, cle API...).", 12f, "#64748B"))

        // ---- Anti-ban / arriere-plan ----
        val bgCard = card()
        bgCard.addView(label("Anti-ban, arrière-plan & écran éteint", 16f, "#111827", true))
        bgCard.addView(label("Le worker tourne dans un service foreground (notification permanente) : il continue écran éteint pour les pauses, les timers et la prise d'ordres. En semi-auto, toucher le cœur demande l'écran ; le mode headless ci-dessous vise le sans-écran.", 12f, "#64748B"))
        bgCard.addView(switchRow("Exécution sans écran (headless expérimental)", store.executionHeadless) { on ->
            store.executionHeadless = on
            if (on) showMessage("Headless", "Mode expérimental : un WebView de service clique tout seul, écran éteint.\n\nInstagram peut le détecter ou bloquer le chargement. Reste le mode par défaut = écran Executor, vérifiable à l'œil. Comptes secondaires uniquement.")
        })
        bgCard.addView(switchRow("Ne pas charger les photos/vidéos Instagram (économie de données)", store.blockImages) { store.blockImages = it })
        bgCard.addView(switchRow("Pilote de missions du site PR.SOCIAL", store.missionPilotOn) { store.missionPilotOn = it })
        bgCard.addView(label("Alternative au mode API : ouvre le navigateur PR.SOCIAL puis touche ▶ Pilote en haut. Il trie les meilleures offres, fait l'action Instagram avec le compte choisi, vérifie et enchaîne. Garde l'écran du navigateur ouvert pendant qu'il travaille.", 12f, "#64748B"))
        bgCard.addView(switchRow("Pilote : accepter aussi les likes", store.missionPilotAllowLike) { store.missionPilotAllowLike = it })
        bgCard.addView(switchRow("Redémarrer le travail après reboot du téléphone", store.autoStartOnBoot) { store.autoStartOnBoot = it })
        restEveryEt = numberField("Repos anti-ban tous les N accomplissements (0 = off)", store.restEveryActions)
        bgCard.addView(restEveryEt)
        restMinutesEt = numberField("Durée du repos anti-ban (minutes)", store.restMinutes)
        bgCard.addView(restMinutesEt)
        checkpointRestEt = numberField("Pause après checkpoint Instagram (heures)", store.checkpointRestHours)
        bgCard.addView(checkpointRestEt)
        bgCard.addView(primaryButton("Enregistrer anti-ban") {
            store.restEveryActions = parseInt(restEveryEt, 10)
            store.restMinutes = parseInt(restMinutesEt, 15)
            store.checkpointRestHours = parseInt(checkpointRestEt, 24)
            showMessage("Anti-ban", "Réglages enregistrés.")
        })
        bgCard.addView(fullWidthDarkButton("Batterie : autoriser l'arrière-plan sans limite") {
            try {
                val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                intent.data = Uri.parse("package:" + packageName)
                startActivity(intent)
            } catch (e: Exception) {
                showMessage("Batterie", "Ouvre les réglages Android > Batterie > PR Worker IG > Sans limite.")
            }
        })
        bgCard.addView(label("Aucun système n'est infaillible contre le ban : la protection réelle = pacing officiel + limites PR.SOCIAL + repos + checkpoint détecté mis en pause longue. Évite de concentrer des centaines de comptes sur une seule IP/empreinte sans changer de réseau.", 12f, "#B45309"))
        parent.addView(bgCard)

        // ---- Phases horaires ----
        val phasesCard = card()
        phasesCard.addView(label("Phases horaires automatiques", 16f, "#111827", true))
        phasesCard.addView(switchRow("Activer les phases horaires", store.phasesEnabled) { store.phasesEnabled = it })
        phasesEt = inputField("07:00-12:00 like\n12:00-23:00 like,follow", multiline = true)
        phasesEt.setText(store.phasesText.ifBlank { "07:00-12:00 like\n12:00-23:00 like,follow" })
        phasesCard.addView(phasesEt)
        val presetRow = LinearLayout(this)
        presetRow.orientation = LinearLayout.HORIZONTAL
        presetRow.addView(darkButton("Non-stop") { phasesEt.setText("00:00-23:59 like,follow") })
        presetRow.addView(darkButton("Matin likes") { phasesEt.setText("07:00-12:00 like\n18:00-23:00 like,follow") })
        presetRow.addView(darkButton("Soir follows") { phasesEt.setText("07:00-14:00 like\n14:00-23:00 follow") })
        phasesCard.addView(presetRow)
        phasesCard.addView(primaryButton("Enregistrer les phases") {
            store.phasesText = phasesEt.text?.toString().orEmpty()
            showMessage("Phases", "Phases enregistrées. Hors phase, le worker attend sans prendre d'ordre.")
        })
        phasesCard.addView(label("Format : une ligne par phase « HH:MM-HH:MM actions » (actions séparées par virgule). Les timers par compte sont dans Comptes > menu ⋮ > Timers.", 12f, "#64748B"))
        parent.addView(phasesCard)

        // ---- Inter-follow interne ----
        val interfollCard = card()
        interfollCard.addView(label("Inter-follow entre tes comptes", 16f, "#111827", true))
        interfollCard.addView(label("Tes comptes suivent TON compte cible (hors PR.SOCIAL : rien n'est reporté à l'API). À utiliser par petits nombres avec de longues pauses : 500 follows vers un seul compte d'un coup = profil de spam classique.", 12f, "#B45309"))
        interfollTargetEt = inputField("Pseudo du compte cible (le tien)")
        interfollCard.addView(interfollTargetEt)
        interfollMaxEt = numberField("Nombre max de comptes sources", 5)
        interfollCard.addView(interfollMaxEt)
        interfollDelayEt = numberField("Pause après chaque follow (secondes)", store.interfollDelaySec)
        interfollCard.addView(interfollDelayEt)
        interfollCapEt = numberField("Plafond inter-follow / compte / jour", store.interfollDailyCap)
        interfollCard.addView(interfollCapEt)
        interfollCard.addView(primaryButton("Lancer l'inter-follow") {
            store.interfollDelaySec = parseInt(interfollDelayEt, 60)
            store.interfollDailyCap = parseInt(interfollCapEt, 5)
            engine.startInterfollow(interfollTargetEt.text?.toString().orEmpty(), parseInt(interfollMaxEt, 5))
        })
        interfollCard.addView(fullWidthDarkButton("Arrêter la file inter-follow") { engine.stopInterfollow() })
        parent.addView(interfollCard)

        // ---- Apparence (theme clair/sombre) + bulle flottante ----
        val lookCard = card()
        lookCard.addView(label("Apparence", 16f, "#111827", true))
        lookCard.addView(label("Thème de l'app", 14f, "#111827", true))
        val themeRow = LinearLayout(this)
        themeRow.orientation = LinearLayout.HORIZONTAL
        fun themeButton(text: String, mode: String): Button {
            val current = store.themeMode == mode
            return darkButton(if (current) "✓ $text" else text) {
                if (store.themeMode != mode) {
                    store.themeMode = mode
                    recreate()
                }
            }
        }
        themeRow.addView(themeButton("Clair", "light"))
        themeRow.addView(themeButton("Système", "system"))
        themeRow.addView(themeButton("Sombre", "dark"))
        lookCard.addView(themeRow)
        lookCard.addView(label("Mode sombre doux (bleu-gris, pas très noir), clair, ou automatique selon Android.", 12f, "#64748B"))
        lookCard.addView(switchRow("Bulle flottante (par-dessus les autres applications)", store.bubbleEnabled) { on -> onBubbleToggle(on) })
        lookCard.addView(label("Petit rond PR flottant : glisse-le pour le déplacer, touche-le pour les détails du travail. Désactive cet interrupteur pour ne plus jamais l'afficher.", 12f, "#64748B"))
        parent.addView(lookCard)

        // ---- Journal & dépannage (export pour les bugs) ----
        val exportCard = card()
        exportCard.addView(label("Journal & dépannage", 16f, "#111827", true))
        exportCard.addView(label("Toutes les actions de l'app (ordres, erreurs, pauses, statuts) dans un fichier texte à m'envoyer en cas de bug. La clé API et les sessions Instagram ne sont jamais incluses.", 12f, "#64748B"))
        exportCard.addView(fullWidthDarkButton("Exporter le journal en fichier .txt") { exportJournalToFile() })
        exportCard.addView(fullWidthDarkButton("Copier le journal (à coller en cas de bug)") { copyJournalToClipboard() })
        parent.addView(exportCard)

        val about = card()
        about.addView(label("À propos & sécurité", 16f, "#111827", true))
        about.addView(label("• API officielle : https://api.pr.social/docs/worker\n• L'API donne les ordres et paie si Instagram voit l'action ; elle ne like/follow pas à ta place.\n• Nouvelle compte IG : le 1er like confirme le compte.\n• Jamais ton compte principal, jamais ton mot de passe Instagram dans une app.\n• Respecte retry_after : insister = flood.\n• Commentaires Instagram : non fournis aux logiciels (service_not_for_software).", 13f, "#475569"))
        parent.addView(about)
    }

    // ------------------------------------------------------------ bulle flottante

    private fun onBubbleToggle(on: Boolean) {
        store.bubbleEnabled = on
        if (!on) {
            try { stopService(Intent(this, BubbleService::class.java)) } catch (e: Exception) { }
            engine.log("Bulle flottante desactivee")
            return
        }
        if (Settings.canDrawOverlays(this)) {
            startBubble()
            return
        }
        Toast.makeText(
            this,
            "Active « Autoriser l'affichage par-dessus d'autres applications » pour PR Worker IG, puis reviens : la bulle démarrera automatiquement.",
            Toast.LENGTH_LONG
        ).show()
        val pkg = Uri.parse("package:" + packageName)
        val attempts = listOf(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        )
        for (attempt in attempts) {
            try {
                startActivityForResult(attempt, REQ_OVERLAY)
                return
            } catch (e: Exception) { }
        }
        showMessage("Bulle flottante", "Impossible d'ouvrir les réglages automatiquement. Ouvre manuellement : Android > Applications > PR Worker IG > Autres autorisations > Affichage par-dessus d'autres applications, puis rallume l'interrupteur ici.")
    }

    private fun startBubble() {
        try {
            val intent = Intent(this, BubbleService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            engine.log("Bulle flottante activee")
            Toast.makeText(this, "Bulle activée : touche le rond PR pour les détails.", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            showMessage("Bulle flottante", "Démarrage impossible : ${e.message}")
        }
    }

    // ------------------------------------------------------------ export du journal

    private fun buildJournalExport(): String {
        val sb = StringBuilder()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        sb.appendLine("PR Worker IG — journal exporte le " + fmt.format(Date()))
        try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            sb.appendLine("Version app : " + pi.versionName + " (code " + pi.longVersionCode + ")")
        } catch (e: Exception) { }
        sb.appendLine("Android : " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") · Appareil : " + Build.MODEL)
        sb.appendLine()
        sb.appendLine("== ETAT ==")
        sb.appendLine("Etat worker : " + stateFr(engine.state).first + " — " + engine.detail)
        val cur = engine.currentOrder
        sb.appendLine("Ordre en cours : " + if (cur != null) "#" + cur.orderId + " " + cur.action + " @" + cur.account + " " + cur.url else "aucun")
        val accounts = try { store.allAccounts() } catch (e: Exception) { emptyList() }
        val now = System.currentTimeMillis()
        sb.appendLine("Comptes : " + accounts.size + " · prets : " + accounts.count { it.ready(now) })
        sb.appendLine("Cle API : " + if (store.getToken().isNotBlank()) "enregistree (valeur jamais exportee)" else "absente")
        sb.appendLine()
        sb.appendLine("== REGLAGES (sans secrets) ==")
        sb.appendLine("Likes/Follows : " + store.likeOn + "/" + store.followOn + " · Batch : " + store.batchMode + " x" + store.batchCount + " · Auto-clic : " + store.autoClickOn)
        sb.appendLine("Pause mini : " + store.minDelaySec + "s · Alea : +" + store.jitterSec + "s · Plafond/jour/compte : " + store.dailyCapPerAccount)
        sb.appendLine("Sommeil : " + store.sleepEnabled + " " + store.sleepStartHour + "h-" + store.sleepWakeHour + "h · Repos anti-ban : tous les " + store.restEveryActions + " (" + store.restMinutes + " min) · Pause checkpoint : " + store.checkpointRestHours + "h")
        sb.appendLine("Headless : " + store.executionHeadless + " · Reboot auto : " + store.autoStartOnBoot + " · Theme : " + store.themeMode + " · Bulle : " + store.bubbleEnabled + " · Images IG bloquees : " + store.blockImages + " · Pilote : " + store.missionPilotOn + " (@" + store.missionPilotAccount + ", likes " + store.missionPilotAllowLike + ")")
        sb.appendLine("Phases horaires : " + store.phasesEnabled + " :: " + store.phasesText.replace("\n", " | "))
        sb.appendLine("Inter-follow : delai " + store.interfollDelaySec + "s · plafond/jour " + store.interfollDailyCap)
        sb.appendLine("Lien navigateur PR.SOCIAL : " + store.browserUrl)
        sb.appendLine()
        sb.appendLine("== COMPTES ==")
        for (a in accounts) {
            sb.appendLine(
                "@" + a.username +
                    " · " + if (a.enabled) "active" else "eteint" +
                    " · sante=" + a.healthStatus.ifBlank { "ok" } + " " + a.healthDetail +
                    " · confirm=" + a.confirmState + " check=" + a.checkStatus + " " + a.checkReason +
                    " · taches=" + a.tasksCompleted + " · gagne=" + formatUsd(a.earnedUsd) +
                    " · like jour " + a.likeDayUsed + "/" + a.likeDayCap +
                    " · follow jour " + a.followDayUsed + "/" + a.followDayCap +
                    " · attente=" + a.waitUntil +
                    " · session=" + if (a.sessionIdEnc.isNotBlank()) "oui (chiffree, jamais exportee)" else "non" +
                    " · derniere tache : " + a.lastTaskAt
            )
        }
        sb.appendLine()
        sb.appendLine("== JOURNAL WORKER (dernieres lignes, plus recent en premier) ==")
        for (line in engine.logsSnapshot()) sb.appendLine(line)
        sb.appendLine()
        sb.appendLine("== HISTORIQUE DES ACTIONS (500 dernieres) ==")
        val hist = try { store.history(500) } catch (e: Exception) { emptyList() }
        for (h in hist) {
            sb.appendLine(
                fmt.format(Date(h.createdAtMs)) + " · @" + h.account + " · " + h.action +
                    " · " + h.status + " · " + formatUsd(h.reward) + " · ordre #" + h.orderId +
                    " · erreur : " + h.error + " · " + h.url
            )
        }
        return sb.toString()
    }

    private fun copyJournalToClipboard() {
        val text = buildJournalExport()
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Journal PR Worker IG", text))
            Toast.makeText(this, "Journal copié (" + text.length + " caractères) : colle-le ici en cas de bug.", Toast.LENGTH_LONG).show()
            engine.log("Journal copie dans le presse-papiers")
        } catch (e: Exception) {
            showMessage("Journal", "Copie impossible : ${e.message}")
        }
    }

    private fun exportJournalToFile() {
        pendingExportText = buildJournalExport()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "prworker-journal-" + stamp + ".txt")
        }
        try {
            startActivityForResult(intent, REQ_EXPORT_DOC)
        } catch (e: Exception) {
            showMessage("Export du journal", "Aucune application disponible pour créer un fichier : ${e.message}\n\nUtilise plutôt le bouton « Copier le journal ».")
        }
    }

    private fun parseInt(et: EditText, def: Int): Int =
        et.text?.toString()?.trim()?.toIntOrNull() ?: def

    private fun showClearSecretsDialog() {
        val b = AlertDialog.Builder(this)
        b.setTitle("Tout effacer ?")
        b.setMessage("Supprime la clé API et tous les sessionid importés sur cet appareil. Les comptes liés chez PR.SOCIAL restent liés (délie-les dans Comptes si besoin).")
        b.setPositiveButton("Effacer") { _, _ ->
            store.clearAllSecrets()
            tokenHintTv.text = store.tokenHint()
            servicesCache = emptyList()
            engine.log("Clé API et sessions effacées localement")
            renderAllLight()
        }
        b.setNegativeButton("Annuler") { d, _ -> d.dismiss() }
        b.show()
    }

    private fun testApi() {
        runInBg({
            val h = api.health()
            val sb = StringBuilder()
            sb.append("Health : ok=${h.optBoolean("ok", false)} version=${h.optString("version", "?")} redis=${h.optBoolean("redis", false)}\n")
            if (store.getToken().isNotBlank()) {
                val services = api.services()
                val ig = services.filter { it.platform.equals("instagram", true) }
                sb.append("Services : ${services.size} au total, ${ig.size} Instagram (like/follow avec ordres : ${ig.count { (it.action == "like" || it.action == "follow") && it.available > 0 }})\n")
                servicesCache = ig
                for (s in ig.filter { it.available > 0 }.take(5)) {
                    sb.append("• ${s.name} #${s.serviceId} ${formatUsd(s.reward)} x${s.available}\n")
                }
            } else {
                sb.append("Aucune clé : ajoute ta clé prsa_ pour voir les services.")
            }
            sb.toString()
        }) { msg -> showMessage("Test API PR.SOCIAL", msg) }
    }

    private fun refreshServices() {
        runInBg({
            val ig = api.instagramServices()
            servicesCache = ig
            "Services Instagram : ${ig.size} (avec ordres : ${ig.count { it.available > 0 }})"
        }) { msg ->
            engine.log(msg)
            if (currentTab == "home") renderHome()
            if (currentTab == "home") renderHome()
        }
    }

    // ------------------------------------------------------------ divers

    private fun firstConfirmObject(resp: JSONObject): JSONObject? {
        val arr = resp.optJSONArray("accounts") ?: return null
        if (arr.length() == 0) return null
        return arr.optJSONObject(0)
    }
}
