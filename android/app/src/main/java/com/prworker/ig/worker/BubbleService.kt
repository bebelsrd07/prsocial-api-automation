package com.prworker.ig.worker

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.prworker.ig.AppCore
import com.prworker.ig.MainActivity
import com.prworker.ig.R

/**
 * Bulle flottante PR Worker : petit rond « PR » par-dessus les autres applications.
 * - Glisser pour déplacer, toucher pour ouvrir/fermer le panneau de détails
 *   (état du travail, ordre en cours, comptes prêts, démarrer/arrêter, ouvrir l'app).
 * - Activable/désactivable dans Plus > Apparence. Nécessite l'autorisation
 *   Android « Affichage par-dessus les autres applications ».
 * Service foreground discret (canal d'état existant) pour rester en vie écran éteint.
 */
class BubbleService : Service() {

    companion object {
        private const val NOTIF_BUBBLE = 3001
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var root: LinearLayout? = null
    private var bubble: TextView? = null
    private var panel: LinearLayout? = null
    private var tvState: TextView? = null
    private var tvDetail: TextView? = null
    private var tvReady: TextView? = null
    private var btnToggle: Button? = null
    private var params: WindowManager.LayoutParams? = null
    @Volatile private var lastRefreshMs = 0L
    private var serviceStarted = false

    private val engineCallback = object : WorkerEngine.Callback {
        override fun onStateChanged(state: String, detail: String) {
            refreshSoon(force = true)
        }

        override fun onLog(line: String) {
            refreshSoon(force = false)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (panel?.visibility == View.VISIBLE) refreshSoon(force = false)
            handler.postDelayed(this, 4000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppCore.init(this)
        if (!Settings.canDrawOverlays(this)) {
            // Autorisation révoquée entre-temps : on ne force rien, on s'arrête.
            stopSelf()
            return START_NOT_STICKY
        }
        try { WorkerService.createChannels(this) } catch (e: Exception) { }
        startForegroundCompat()
        if (!serviceStarted) {
            serviceStarted = true
            try {
                AppCore.engine.addCallback(engineCallback)
            } catch (e: Exception) { }
            setupOverlay()
            handler.post(ticker)
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = Notification.Builder(this, WorkerService.CHANNEL_STATUS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Bulle PR Worker active")
            .setContentText("Touche la bulle ronde pour voir les détails du travail.")
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_BUBBLE, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_BUBBLE, notif)
            }
        } catch (e: Exception) {
            try { startForeground(NOTIF_BUBBLE, notif) } catch (e2: Exception) { }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun bubbleBackground(): GradientDrawable {
        val g = GradientDrawable()
        g.shape = GradientDrawable.OVAL
        g.setColor(Color.parseColor("#1565C0"))
        g.setStroke(dp(2), Color.WHITE)
        return g
    }

    private fun panelBackground(): GradientDrawable {
        val g = GradientDrawable()
        g.shape = GradientDrawable.RECTANGLE
        g.cornerRadius = dp(16).toFloat()
        try {
            g.setColor(resources.getColor(R.color.card, theme))
            g.setStroke(dp(1), resources.getColor(R.color.card_stroke, theme))
        } catch (e: Exception) {
            g.setColor(Color.WHITE)
        }
        return g
    }

    private fun panelText(size: Float, bold: Boolean): TextView {
        val t = TextView(this)
        t.textSize = size
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        try {
            t.setTextColor(resources.getColor(R.color.text_primary, theme))
        } catch (e: Exception) {
            t.setTextColor(Color.BLACK)
        }
        return t
    }

    private fun smallButton(text: String, primary: Boolean): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.textSize = 13f
        b.setTypeface(b.typeface, Typeface.BOLD)
        if (primary) {
            b.setTextColor(Color.WHITE)
            b.background = resources.getDrawable(R.drawable.bg_btn_primary, theme)
        } else {
            try {
                b.setTextColor(resources.getColor(R.color.text_primary, theme))
            } catch (e: Exception) {
                b.setTextColor(Color.BLACK)
            }
            b.background = resources.getDrawable(R.drawable.bg_btn_dark, theme)
        }
        val p = LinearLayout.LayoutParams(0, dp(44), 1f)
        p.marginEnd = dp(6)
        b.layoutParams = p
        return b
    }

    private fun setupOverlay() {
        wm = getSystemService(Context.WINDOW_MANAGER_SERVICE) as WindowManager
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL

        // ---- La bulle ronde tactile ----
        val b = TextView(this)
        b.text = "PR"
        b.textSize = 17f
        b.setTypeface(b.typeface, Typeface.BOLD)
        b.setTextColor(Color.WHITE)
        b.gravity = Gravity.CENTER
        b.background = bubbleBackground()
        b.contentDescription = "Bulle PR Worker — toucher pour les détails, glisser pour déplacer"
        val bs = dp(56)
        b.layoutParams = LinearLayout.LayoutParams(bs, bs).apply {
            gravity = Gravity.END
        }
        installDrag(b)
        bubble = b
        box.addView(b)

        // ---- Le panneau de détails (petit carré) ----
        val p = LinearLayout(this)
        p.orientation = LinearLayout.VERTICAL
        p.background = panelBackground()
        val pad = dp(12)
        p.setPadding(pad, pad, pad, pad)
        val pp = LinearLayout.LayoutParams(dp(248), ViewGroup.LayoutParams.WRAP_CONTENT)
        pp.topMargin = dp(8)
        p.layoutParams = pp

        val title = panelText(14f, true)
        title.text = "PR Worker IG"
        p.addView(title)

        tvState = panelText(13f, true).also { p.addView(it) }
        tvDetail = panelText(12f, false).also { p.addView(it) }
        tvReady = panelText(12f, false).also {
            val m = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            m.bottomMargin = dp(8)
            it.layoutParams = m
            p.addView(it)
        }

        val rowBtns = LinearLayout(this)
        rowBtns.orientation = LinearLayout.HORIZONTAL
        btnToggle = smallButton("Démarrer", true)
        btnToggle?.setOnClickListener { toggleWork() }
        rowBtns.addView(btnToggle)
        val btnOpen = smallButton("Ouvrir l'app", false)
        btnOpen.setOnClickListener {
            try {
                val i = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                startActivity(i)
            } catch (e: Exception) {
                Toast.makeText(this, "Ouverture impossible : ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        rowBtns.addView(btnOpen)
        p.addView(rowBtns)

        val btnHide = smallButton("Masquer la bulle (désactiver)", false)
        btnHide.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(6) }
        btnHide.setOnClickListener {
            try { AppCore.store.bubbleEnabled = false } catch (e: Exception) { }
            Toast.makeText(this, "Bulle masquée — réactive-la dans Plus > Apparence", Toast.LENGTH_LONG).show()
            stopSelf()
        }
        p.addView(btnHide)

        p.visibility = View.GONE
        panel = p
        box.addView(p)

        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = dp(10)
        lp.y = dp(150)
        params = lp
        try {
            wm.addView(box, lp)
            root = box
        } catch (e: Exception) {
            Toast.makeText(this, "Bulle impossible : ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun installDrag(v: TextView) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        v.setOnTouchListener { view, ev ->
            val lp = params ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!moved && (kotlin.math.abs(dx) > dp(8) || kotlin.math.abs(dy) > dp(8))) moved = true
                    if (moved) {
                        val metrics = resources.displayMetrics
                        val bubbleW = dp(56)
                        lp.x = (startX + dx).toInt().coerceIn(0, (metrics.widthPixels - bubbleW).coerceAtLeast(0))
                        lp.y = (startY + dy).toInt().coerceIn(0, (metrics.heightPixels - bubbleW).coerceAtLeast(0))
                        val r = root
                        if (r != null) {
                            try { wm.updateViewLayout(r, lp) } catch (e: Exception) { }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) togglePanel()
                    view.performClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun togglePanel() {
        val p = panel ?: return
        p.visibility = if (p.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (p.visibility == View.VISIBLE) refreshSoon(force = true)
    }

    private fun toggleWork() {
        try {
            if (AppCore.engine.isRunning()) {
                AppCore.engine.stop()
                WorkerService.stop(this)
                Toast.makeText(this, "Travail arrêté", Toast.LENGTH_SHORT).show()
            } else {
                WorkerService.start(this)
                AppCore.engine.start()
                Toast.makeText(this, "Travail démarré", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Action impossible : ${e.message}", Toast.LENGTH_LONG).show()
        }
        refreshSoon(force = true)
    }

    private fun refreshSoon(force: Boolean) {
        handler.post {
            if (panel?.visibility != View.VISIBLE) return@post
            val now = System.currentTimeMillis()
            if (!force && now - lastRefreshMs < 3000L) return@post
            lastRefreshMs = now
            updateViews()
        }
    }

    private fun updateViews() {
        try {
            val engine = AppCore.engine
            tvState?.text = when (engine.state) {
                WorkerEngine.STATE_WORKING -> "🟢 Travail actif"
                WorkerEngine.STATE_PACING -> "🟠 Pacing (pause programmée)"
                WorkerEngine.STATE_SLEEPING -> "🌙 Sommeil (nuit)"
                WorkerEngine.STATE_PAUSED -> "⏸ Travail en pause"
                WorkerEngine.STATE_WAITING -> "⏳ En attente d'ordres"
                else -> "⚪ Travail désactivé"
            }
            val order = engine.currentOrder
            tvDetail?.text = engine.detail + "\n" + if (order != null) {
                "Ordre : ${order.action} sur @${order.account}"
            } else {
                "Aucun ordre en cours"
            }
            val now = System.currentTimeMillis()
            val ready = try {
                AppCore.store.allAccounts().count { it.ready(now) }
            } catch (e: Exception) {
                0
            }
            tvReady?.text = "$ready compte(s) prêt(s)"
            btnToggle?.text = if (engine.isRunning()) "⏸ Arrêter" else "▶ Démarrer"
        } catch (e: Exception) {
            tvState?.text = "État indisponible"
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { AppCore.engine.removeCallback(engineCallback) } catch (e: Exception) { }
        try {
            root?.let { wm.removeView(it) }
        } catch (e: Exception) { }
        root = null
        try { stopForeground(true) } catch (e: Exception) { }
        super.onDestroy()
    }
}
