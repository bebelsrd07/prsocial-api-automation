package com.prworker.ig

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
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
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Ecran principal type "PR Worker" (inspire du bot Telegram officiel et des Mini Apps worker) :
 * Accueil (statut + gains du jour) / Taches / Comptes (500 max) / Gains / Reglages.
 * Listes paginees : sur un Moto Z3 Play, on ne dessine jamais 500 cartes d'un coup.
 */
class MainActivity : Activity(), WorkerEngine.Callback {

    companion object {
        private const val REQ_EXECUTOR = 77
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

    private fun col(hex: String): Int = Color.parseColor(hex)
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------------------ cycle de vie

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = Store(this)
        api = PrSocialApi { store.getToken() }
        engine = WorkerEngine(store, api)
        engine.callback = this

        findViewById<Button>(R.id.navHome).setOnClickListener { selectTab("home") }
        findViewById<Button>(R.id.navTasks).setOnClickListener { selectTab("tasks") }
        findViewById<Button>(R.id.navAccounts).setOnClickListener { selectTab("accounts") }
        findViewById<Button>(R.id.navGains).setOnClickListener { selectTab("gains") }
        findViewById<Button>(R.id.navSettings).setOnClickListener { selectTab("settings") }

        buildAccountsTop()
        buildSettingsOnce()
        selectTab("home")
        if (store.getToken().isNotBlank()) refreshServices()
    }

    override fun onResume() {
        super.onResume()
        renderAllLight()
    }

    override fun onDestroy() {
        try { engine.stop() } catch (e: Exception) { }
        bgExecutor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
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
        }
        renderAllLight()
    }

    // ------------------------------------------------------------ callbacks moteur (threads -> UI)

    override fun onStateChanged(state: String, detail: String) {
        handler.post {
            updateApiStatus()
            if (currentTab == "home") renderHome()
            if (currentTab == "tasks") renderTasks()
        }
    }

    override fun onLog(line: String) {
        handler.post {
            if (currentTab == "home") renderHome()
        }
    }

    override fun onDispatch(order: WorkOrder) {
        handler.post {
            if (!isFinishing) openExecutor(order, allowAuto = true, localConfirm = false, browseOnly = false)
        }
    }

    // ------------------------------------------------------------ navigation

    private fun selectTab(tab: String) {
        currentTab = tab
        val pages = mapOf(
            "home" to findViewById<ScrollView>(R.id.pageHome),
            "tasks" to findViewById<ScrollView>(R.id.pageTasks),
            "accounts" to findViewById<ScrollView>(R.id.pageAccounts),
            "gains" to findViewById<ScrollView>(R.id.pageGains),
            "settings" to findViewById<ScrollView>(R.id.pageSettings)
        )
        for ((name, page) in pages) page.visibility = if (name == tab) View.VISIBLE else View.GONE
        val btns = mapOf(
            "home" to findViewById<Button>(R.id.navHome),
            "tasks" to findViewById<Button>(R.id.navTasks),
            "accounts" to findViewById<Button>(R.id.navAccounts),
            "gains" to findViewById<Button>(R.id.navGains),
            "settings" to findViewById<Button>(R.id.navSettings)
        )
        for ((name, btn) in btns) {
            btn.setTextColor(col(if (name == tab) "#F1F5F9" else "#94A3B8"))
        }
        renderAllLight()
    }

    private fun renderAllLight() {
        if (!::store.isInitialized) return
        updateApiStatus()
        when (currentTab) {
            "home" -> renderHome()
            "tasks" -> renderTasks()
            "accounts" -> renderAccountsList()
            "gains" -> renderGains()
            "settings" -> { /* vues statiques : on ne detruit pas la saisie */ }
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
        text: String, sizeSp: Float = 14f, color: String = "#F1F5F9", bold: Boolean = false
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
        b.setTextColor(col("#F1F5F9"))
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
        e.setTextColor(col("#F1F5F9"))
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
        val tv = label(text, 14f, "#F1F5F9")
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
        c.addView(label(value, 20f, "#F1F5F9", true))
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

    private fun stateFr(state: String): Pair<String, String> = when (state) {
        WorkerEngine.STATE_WORKING -> Pair("🟢 Éveillé · travaille", "#2ECC71")
        WorkerEngine.STATE_PACING -> Pair("⏳ Pacing", "#F5B041")
        WorkerEngine.STATE_SLEEPING -> Pair("🌙 Dort", "#94A3B8")
        WorkerEngine.STATE_PAUSED -> Pair("⏸ En pause", "#F5B041")
        WorkerEngine.STATE_WAITING -> Pair("🟡 Attend des ordres", "#F5B041")
        else -> Pair("⚫ Éteint", "#94A3B8")
    }

    private fun renderHome() {
        val parent = findViewById<LinearLayout>(R.id.contentHome) ?: return
        parent.removeAllViews()

        val (title, _) = stateFr(engine.state)
        val statusCard = card()
        val statusRow = LinearLayout(this)
        statusRow.orientation = LinearLayout.HORIZONTAL
        statusRow.gravity = Gravity.CENTER_VERTICAL
        val iconTv = label(
            when (engine.state) {
                WorkerEngine.STATE_WORKING -> "🟢"
                WorkerEngine.STATE_PACING -> "⏳"
                WorkerEngine.STATE_SLEEPING -> "🌙"
                WorkerEngine.STATE_PAUSED -> "⏸"
                WorkerEngine.STATE_WAITING -> "🟡"
                else -> "⚫"
            }, 26f
        )
        statusRow.addView(iconTv)
        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL
        val pad = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        pad.marginStart = dp(10)
        texts.layoutParams = pad
        texts.addView(label(title, 18f, "#F1F5F9", true))
        texts.addView(label(engine.detail, 13f, "#94A3B8"))
        statusRow.addView(texts)
        statusCard.addView(statusRow)
        statusCard.addView(spacerView(10))
        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        btnRow.addView(primaryButtonInRow(if (engine.isRunning()) "▶ Reprendre" else "▶ Démarrer le worker") {
            engine.start()
            renderHome()
        })
        btnRow.addView(darkButton("Pause") { engine.pause(); renderHome() })
        btnRow.addView(darkButton("Stop") { engine.stop(); renderHome() })
        statusCard.addView(btnRow)
        parent.addView(statusCard)

        // Metriques
        val (gainToday, tasksToday) = store.earningsToday()
        val (gainAll, _) = store.earningsAll()
        val accounts = store.allAccounts()
        val now = System.currentTimeMillis()
        val ready = accounts.count { it.ready(now) }
        val row1 = LinearLayout(this)
        row1.orientation = LinearLayout.HORIZONTAL
        row1.addView(metricCard("AUJOURD'HUI", formatUsd(gainToday), "$tasksToday tâches"))
        row1.addView(metricCard("TOTAL LOCAL", formatUsd(gainAll), "depuis le début"))
        parent.addView(row1)
        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        row2.addView(metricCard("COMPTES PRÊTS", "$ready", "${accounts.size} / 500 liés"))
        row2.addView(metricCard("EN VÉRIFICATION", "${store.pendingOnCheckCount()}", "on_check Instagram"))
        parent.addView(row2)

        // Ordre en cours
        val current = engine.currentOrder
        if (current != null) {
            val c = card()
            c.addView(label("ORDRE EN COURS", 11f, "#FA7E1E", true))
            c.addView(label("@${current.account} · ${current.action} · ${formatUsd(current.reward)}", 16f, "#F1F5F9", true))
            c.addView(label(current.url, 12f, "#94A3B8"))
            val left = current.deadlineMs - System.currentTimeMillis()
            c.addView(label("Temps restant : ${formatCountdown(left)} (l'app libérera à 520s)", 12f, "#F5B041"))
            c.addView(primaryButton("Ouvrir Instagram et faire l'action") {
                openExecutor(current, allowAuto = true, localConfirm = false, browseOnly = false)
            })
            parent.addView(c)
        } else {
            val c = card()
            c.addView(label("Aucun ordre en cours", 15f, "#F1F5F9", true))
            c.addView(label("Démarre le worker : il prend un ordre pour un compte prêt, ouvre Instagram, tu fais le like/follow, tu reviens toucher « J'ai fait l'action ».", 13f, "#94A3B8"))
            parent.addView(c)
        }

        // Services Instagram en une ligne
        val svcCard = card()
        svcCard.addView(label("Services Instagram disponibles", 15f, "#F1F5F9", true))
        val ig = servicesCache.filter { it.platform.equals("instagram", true) }
            .sortedByDescending { it.available }
        if (ig.isEmpty()) {
            svcCard.addView(label("Pas encore synchronisés. Ajoute ta clé dans Réglages puis touche Rafraîchir.", 13f, "#94A3B8"))
        } else {
            for (s in ig.take(3)) {
                svcCard.addView(label("${s.name} · ${formatUsd(s.reward)}/action · ${s.available} libres", 13f, "#CBD5E1"))
            }
        }
        svcCard.addView(fullWidthDarkButton("↻ Rafraîchir les services") { refreshServices() })
        parent.addView(svcCard)

        // Journal
        val logCard = card()
        logCard.addView(label("Journal du worker", 15f, "#F1F5F9", true))
        val logs = engine.logsSnapshot()
        if (logs.isEmpty()) {
            logCard.addView(label("Le journal apparaîtra ici (pacing, retry_after, ordres...).", 12f, "#94A3B8"))
        } else {
            for (line in logs.take(8)) logCard.addView(label(line, 11f, "#94A3B8"))
        }
        parent.addView(logCard)

        val help = card()
        help.addView(label("Comment ça marche", 15f, "#F1F5F9", true))
        help.addView(label("1. Clé prsa_ dans Réglages (demandée au Support PR.SOCIAL, sujet « API key »).\n2. Lie tes comptes dans Comptes (publics, pas liés au site).\n3. Démarre : l'API assigne l'ordre à UN compte pour 600s.\n4. Fais l'action dans Instagram, reviens, touche « J'ai fait l'action ».\n5. PR.SOCIAL vérifie sur Instagram (like = minutes, follow = heures) puis paie.", 13f, "#CBD5E1"))
        parent.addView(help)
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

    private fun renderTasks() {
        val parent = findViewById<LinearLayout>(R.id.contentTasks) ?: return
        parent.removeAllViews()
        parent.addView(label("Tâches Instagram", 20f, "#F1F5F9", true))
        parent.addView(label("Prends un ordre pour un compte prêt. Tu as 600 secondes une fois l'ordre assigné.", 13f, "#94A3B8"))
        parent.addView(spacerView(6))

        val current = engine.currentOrder
        if (current != null) {
            val c = card()
            c.addView(label("En cours : #${current.orderId} · @${current.account}", 15f, "#F1F5F9", true))
            c.addView(label("${current.action} · ${formatUsd(current.reward)} · ${current.url}", 12f, "#94A3B8"))
            c.addView(primaryButton("Ouvrir l'exécution") {
                openExecutor(current, allowAuto = true, localConfirm = false, browseOnly = false)
            })
            parent.addView(c)
        }

        val ig = servicesCache.filter { it.platform.equals("instagram", true) }
            .filter { it.action.equals("like", true) || it.action.equals("follow", true) }
            .sortedWith(compareByDescending<IgService> { it.available }.thenByDescending { it.reward })
        if (ig.isEmpty()) {
            val c = card()
            c.addView(label("Services pas encore chargés", 15f, "#F1F5F9", true))
            c.addView(label("Touche Rafraîchir (clé API requise). Seuls les likes/follows Instagram sont exécutables par logiciel.", 13f, "#94A3B8"))
            parent.addView(c)
        } else {
            for (s in ig) {
                val c = card()
                val head = LinearLayout(this)
                head.orientation = LinearLayout.HORIZONTAL
                head.gravity = Gravity.CENTER_VERTICAL
                val nameTv = label(s.name, 15f, "#F1F5F9", true)
                nameTv.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                head.addView(nameTv)
                head.addView(chip(if (s.action.equals("like", true)) "♥ LIKE" else "＋ FOLLOW", "#D62976"))
                c.addView(head)
                c.addView(label("${formatUsd(s.reward)} / action · ${s.available} ordres libres · pause conseillée ${s.delay}s · service #${s.serviceId}", 12f, "#94A3B8"))
                c.addView(primaryButton("Prendre un ordre") { engine.takeOne(s) })
                parent.addView(c)
            }
        }
        parent.addView(fullWidthDarkButton("↻ Rafraîchir les services") { refreshServices() })

        parent.addView(label("Historique local", 17f, "#F1F5F9", true))
        parent.addView(spacerView(4))
        val hist = store.history(30)
        if (hist.isEmpty()) {
            parent.addView(label("Aucune tâche pour le moment.", 13f, "#94A3B8"))
        } else {
            for (h in hist) {
                val c = card()
                val statusColor = when (h.status) {
                    "ok" -> "#1E8449"
                    "on_check" -> "#B7950B"
                    "error" -> "#C0392B"
                    "ignored" -> "#5D6D7E"
                    "cancelled" -> "#7D3C98"
                    else -> "#2E86C1"
                }
                c.addView(chipsRow(listOf(
                    chip(h.status.uppercase(), statusColor),
                    chip("@${h.account}", "#1E2D4D"),
                    chip(formatUsd(h.reward), "#1E8449")
                )))
                c.addView(label("#${h.orderId} · ${h.action} · service ${h.serviceId}", 12f, "#CBD5E1"))
                if (h.error.isNotBlank()) c.addView(label("Erreur : ${h.error}", 12f, "#E74C3C"))
                parent.addView(c)
            }
        }
    }

    // ------------------------------------------------------------ COMPTES

    private fun buildAccountsTop() {
        val parent = findViewById<LinearLayout>(R.id.accountsTop) ?: return
        parent.addView(label("Comptes Instagram", 20f, "#F1F5F9", true))
        parent.addView(label("Jusqu'à 500 comptes actifs par clé (défaut PR.SOCIAL). Publics uniquement : un compte lié à ton profil sur le site ne peut pas être lié à une clé (on_site).", 13f, "#94A3B8"))
        parent.addView(spacerView(6))

        val addCard = card()
        addCard.addView(label("Lier des comptes à ma clé", 16f, "#F1F5F9", true))
        addCard.addView(label("Un par ligne. Formes acceptées : pseudo, @pseudo ou URL de profil.", 12f, "#94A3B8"))
        addUsernamesEt = inputField("pseudo1\n@pseudo2\nhttps://www.instagram.com/pseudo3", multiline = true)
        addCard.addView(addUsernamesEt)
        addCountryEt = inputField("Pays du compte (2 lettres, ex MG) — laisser vide = aucun")
        addCountryEt.setText(store.defaultCountry)
        addCard.addView(addCountryEt)
        addCard.addView(primaryButton("Lier ces comptes (API /accounts/add)") { addAccountsFlow() })
        addCard.addView(fullWidthDarkButton("↻ Synchroniser comptes + limites + confirmation") { syncAllFromApi() })
        accountsInfoTv = label("", 12f, "#94A3B8")
        addCard.addView(accountsInfoTv)
        parent.addView(addCard)

        val searchCard = card()
        searchCard.addView(label("Rechercher", 14f, "#F1F5F9", true))
        val searchEt = inputField("Tape un pseudo...")
        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                accountSearch = s?.toString().orEmpty().trim().lowercase()
                accountsRenderLimit = PAGE_SIZE
                renderAccountsList()
            }
        })
        searchCard.addView(searchEt)
        parent.addView(searchCard)
    }

    private fun renderAccountsList() {
        val parent = findViewById<LinearLayout>(R.id.accountsList) ?: return
        parent.removeAllViews()
        if (!::store.isInitialized) return
        val all = store.allAccounts()
        val now = System.currentTimeMillis()
        val ready = all.count { it.ready(now) }
        val confirmed = all.count { it.confirmState == "confirmed" }

        val sum = card()
        sum.addView(label("Résumé local", 15f, "#F1F5F9", true))
        sum.addView(label("${all.size} compte(s) en local · $ready prêt(s) · $confirmed confirmé(s) · plafond API : 500/clé", 13f, "#CBD5E1"))
        sum.addView(label("Si la liste est vide : Sync après liaison, ou lie des pseudos ci-dessus.", 12f, "#94A3B8"))
        parent.addView(sum)

        val filtered = if (accountSearch.isEmpty()) all else all.filter { it.username.contains(accountSearch) }
        if (filtered.isEmpty()) {
            parent.addView(label("Aucun compte ne correspond.", 13f, "#94A3B8"))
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
        val c = card()
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val nameTv = label("@${a.username}", 16f, "#F1F5F9", true)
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
            c.addView(label("Like aujourd'hui : ${a.likeDayUsed}/${a.likeDayCap} · Follow : ${a.followDayUsed}/${a.followDayCap}", 12f, "#CBD5E1"))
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

    private fun renderGains() {
        val parent = findViewById<LinearLayout>(R.id.contentGains) ?: return
        parent.removeAllViews()
        parent.addView(label("Gains", 20f, "#F1F5F9", true))
        parent.addView(label("L'API PR.SOCIAL n'a pas d'endpoint /balance : ces totaux viennent des réponses /check et /report, ici en local. Le solde retirable se voit sur pr.social.", 13f, "#94A3B8"))
        parent.addView(spacerView(6))

        val (todayUsd, todayN) = store.earningsToday()
        val (allUsd, allN) = store.earningsAll()
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(metricCard("AUJOURD'HUI", formatUsd(todayUsd), "$todayN tâches payées/on_check"))
        row.addView(metricCard("TOTAL", formatUsd(allUsd), "$allN tâches"))
        parent.addView(row)

        val info = card()
        info.addView(label("À savoir", 15f, "#F1F5F9", true))
        info.addView(label("Instagram : payé quand PR.SOCIAL voit le like (minutes) ou le follow (quelques heures) — statut on_check. Ne retire jamais le like/follow. Gains IG gelés 24–48h avant retrait.", 13f, "#CBD5E1"))
        info.addView(label("En vérification Instagram : ${store.pendingOnCheckCount()}", 13f, "#F5B041"))
        parent.addView(info)

        parent.addView(label("Par compte", 17f, "#F1F5F9", true))
        parent.addView(spacerView(4))
        val per = store.earningsPerAccount()
        if (per.isEmpty()) {
            parent.addView(label("Aucun gain local pour le moment.", 13f, "#94A3B8"))
        } else {
            for ((user, sum) in per.take(50)) {
                val c = card()
                val r = LinearLayout(this)
                r.orientation = LinearLayout.HORIZONTAL
                val left = label("@$user", 14f, "#F1F5F9", true)
                left.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                r.addView(left)
                r.addView(label(formatUsd(sum), 14f, "#2ECC71", true))
                c.addView(r)
                parent.addView(c)
            }
        }
    }

    // ------------------------------------------------------------ REGLAGES

    private fun buildSettingsOnce() {
        val parent = findViewById<LinearLayout>(R.id.contentSettings) ?: return
        parent.addView(label("Réglages", 20f, "#F1F5F9", true))
        parent.addView(label("Clé API chiffrée (Android Keystore). Ne la partage jamais, ne la colle dans aucun site sauf ici.", 13f, "#94A3B8"))
        parent.addView(spacerView(6))

        val keyCard = card()
        keyCard.addView(label("Clé API PR.SOCIAL", 16f, "#F1F5F9", true))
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
        workerCard.addView(label("Worker", 16f, "#F1F5F9", true))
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
        paceCard.addView(label("Rythme (protection des comptes)", 16f, "#F1F5F9", true))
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

        val about = card()
        about.addView(label("À propos & sécurité", 16f, "#F1F5F9", true))
        about.addView(label("• API officielle : https://api.pr.social/docs/worker\n• L'API donne les ordres et paie si Instagram voit l'action ; elle ne like/follow pas à ta place.\n• Nouvelle compte IG : le 1er like confirme le compte.\n• Jamais ton compte principal, jamais ton mot de passe Instagram dans une app.\n• Respecte retry_after : insister = flood.\n• Commentaires Instagram : non fournis aux logiciels (service_not_for_software).", 13f, "#CBD5E1"))
        parent.addView(about)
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
            if (currentTab == "tasks") renderTasks()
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
