package com.prworker.ig.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import com.prworker.ig.AppCore
import com.prworker.ig.ExecutorActivity
import com.prworker.ig.MainActivity
import com.prworker.ig.R
import com.prworker.ig.data.Store
import com.prworker.ig.data.WorkOrder
import com.prworker.ig.data.formatUsd

/**
 * Service foreground : fait tourner le worker en arriere-plan, ecran eteint compris.
 * - Notification permanente d'etat (START_STICKY : relance par le systeme si tue).
 * - WakeLock partiel renouve tant que le worker tourne (API/requetes toujours terminees).
 * - Quand un ordre est pris et que l'ecran/app est au repos : notification haute priorite
 *   « Ordre pret » + tentative d'ouverture de l'Executor (ou headless si active).
 *
 * Limite Android honnete : en mode semi-auto, l'action Instagram elle-meme demande
 * l'ecran (l'utilisateur touche le coeur). Le mode headless experimental vise le sans-ecran.
 */
class WorkerService : Service(), WorkerEngine.Callback {

    companion object {
        const val CHANNEL_STATUS = "prworker_status"
        const val CHANNEL_ORDER = "prworker_order"
        private const val NOTIF_STATUS = 1001
        private const val NOTIF_ORDER = 2002

        fun start(context: Context) {
            try {
                val intent = Intent(context, WorkerService::class.java)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                else context.startService(intent)
            } catch (e: Exception) {
                Toast.makeText(context, "Demarrage service impossible : ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        fun stop(context: Context) {
            try { context.stopService(Intent(context, WorkerService::class.java)) } catch (e: Exception) { }
        }

        fun createChannels(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_STATUS, "Etat du worker", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ORDER, "Ordres Instagram", NotificationManager.IMPORTANCE_HIGH)
            )
        }

        fun buildExecutorIntent(context: Context, order: WorkOrder): Intent {
            val intent = Intent(context, ExecutorActivity::class.java)
            intent.putExtra("account", order.account)
            intent.putExtra("url", order.url)
            intent.putExtra("order_id", order.orderId)
            intent.putExtra("reward", order.reward)
            intent.putExtra("action", order.action)
            intent.putExtra("deadline_ms", order.deadlineMs)
            intent.putExtra("confirm_only", order.confirmOnly)
            intent.putExtra("allow_auto", true)
            intent.putExtra("local_confirm", false)
            intent.putExtra("browse_only", false)
            return intent
        }

        private fun acquireWakeLockBrief(context: Context, timeoutMs: Long) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PRWorkerIG::dispatch")
                wl.acquire(timeoutMs)
            } catch (e: Exception) { }
        }

        fun dispatchFromBackground(context: Context, order: WorkOrder, store: Store) {
            acquireWakeLockBrief(context, 120_000L)
            createChannels(context)
            if (store.executionHeadless) {
                AppCore.engine.log("Mode headless : execution sans ecran pour @${order.account}")
                HeadlessExecutor.start(context, order, store) { result ->
                    AppCore.engine.completeCurrent(result)
                }
                return
            }
            val intent = buildExecutorIntent(context, order)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                AppCore.engine.log("Ouverture auto de l'Executor impossible (arriere-plan) : touche la notification")
            }
            // Notification haute priorite (toujours : filet de securite si l'activite n'a pas pu s'ouvrir).
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val tap = PendingIntent.getActivity(
                    context, 77, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = if (Build.VERSION.SDK_INT >= 26) {
                    Notification.Builder(context, CHANNEL_ORDER)
                } else {
                    @Suppress("DEPRECATION") Notification.Builder(context)
                }
                notif.setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("Ordre pret : @${order.account}")
                    .setContentText("${order.action} - ${formatUsd(order.reward)} - fais l'action puis reviens (600s)!")
                    .setStyle(Notification.BigTextStyle().bigText("${order.action} pour @${order.account} : ${order.url}"))
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                nm.notify(NOTIF_ORDER, notif.build())
            } catch (e: Exception) { }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    private val wakeTicker = object : Runnable {
        override fun run() {
            refreshWakeLock()
            handler.postDelayed(this, 45_000L)
        }
    }

    private fun refreshWakeLock() {
        try {
            val wl = wakeLock ?: return
            val running = AppCore.engine.isRunning() && AppCore.engine.state != WorkerEngine.STATE_SLEEPING
            if (running) {
                if (!wl.isHeld) wl.acquire(90_000L)
            } else if (wl.isHeld) {
                wl.release()
            }
        } catch (e: Exception) { }
    }

    override fun onCreate() {
        super.onCreate()
        AppCore.init(this)
        createChannels(this)
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PRWorkerIG::service")
        } catch (e: Exception) { }
        AppCore.engine.addCallback(this)
        startForeground(NOTIF_STATUS, buildStatusNotification())
        handler.post(wakeTicker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { startForeground(NOTIF_STATUS, buildStatusNotification()) } catch (e: Exception) { }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { AppCore.engine.removeCallback(this) } catch (e: Exception) { }
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (e: Exception) { }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(state: String, detail: String) {
        handler.post {
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_STATUS, buildStatusNotification())
            } catch (e: Exception) { }
            refreshWakeLock()
            if (state == WorkerEngine.STATE_OFF) stopSelf()
        }
    }

    override fun onLog(line: String) {
        // Le journal est lu par MainActivity via engine.logsSnapshot() ; rien a faire ici.
    }

    private fun buildStatusNotification(): Notification {
        val engine = AppCore.engine
        val store = AppCore.store
        val title = when (engine.state) {
            WorkerEngine.STATE_WORKING -> "PR Worker IG - travaille"
            WorkerEngine.STATE_PACING -> "PR Worker IG - pacing"
            WorkerEngine.STATE_SLEEPING -> "PR Worker IG - dort"
            WorkerEngine.STATE_PAUSED -> "PR Worker IG - en pause"
            WorkerEngine.STATE_WAITING -> "PR Worker IG - attend des ordres"
            else -> "PR Worker IG - eteint"
        }
        val now = System.currentTimeMillis()
        val ready = try { store.allAccounts().count { it.ready(now) } } catch (e: Exception) { 0 }
        val text = "${engine.detail} - $ready compte(s) pret(s)"
        val openIntent = Intent(this, MainActivity::class.java)
        openIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(
            this, 78, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_STATUS)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        builder.setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        return builder.build()
    }
}
