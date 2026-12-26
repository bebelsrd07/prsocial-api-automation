package com.prworker.ig.worker

import com.prworker.ig.api.ApiException
import com.prworker.ig.api.PrSocialApi
import com.prworker.ig.api.friendly
import com.prworker.ig.data.IgAccount
import com.prworker.ig.data.IgService
import com.prworker.ig.data.Store
import com.prworker.ig.data.UsernameNorm
import com.prworker.ig.data.WorkOrder
import com.prworker.ig.data.formatUsd
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Moteur worker, dans le meme esprit que les statuts du PR Worker Telegram / Mini App :
 * OFF, WORKING (eveille, en train de travailler), PACING (compte a rebours),
 * SLEEPING (dort jusqu'a HH:00), PAUSED (en pause), WAITING (aucun ordre).
 *
 * Regles PR.SOCIAL appliquees strictement :
 * - assignation 600s : on libere a 520s si rien n'a ete fait (/ignore)
 * - retry_after respecte sur empty/flood/account_limit : jamais de boucle agressive
 * - un compte = une seule assignation a la fois
 * - aucun /check ou /report sans action reelle faite dans Instagram
 */
class WorkerEngine(
    private val store: Store,
    private val api: PrSocialApi
) {
    interface Callback {
        fun onStateChanged(state: String, detail: String)
        fun onLog(line: String)
    }

    companion object {
        const val STATE_OFF = "off"
        const val STATE_WORKING = "working"
        const val STATE_PACING = "pacing"
        const val STATE_SLEEPING = "sleeping"
        const val STATE_PAUSED = "paused"
        const val STATE_WAITING = "waiting"

        const val RESULT_DONE = "done"
        const val RESULT_IGNORE = "ignore"
        const val RESULT_CANCEL = "cancel"
        const val RESULT_CHECKPOINT = "checkpoint"
        const val RESULT_SESSION = "session_expired"
        const val RESULT_REQUESTED = "requested"
    }

    private val callbacks = ArrayList<Callback>()

    /** Handler d'execution unique (activite si visible, sinon service arriere-plan). */
    @Volatile var onDispatchRequest: ((WorkOrder) -> Unit)? = null

    fun addCallback(cb: Callback) {
        synchronized(callbacks) { if (!callbacks.contains(cb)) callbacks.add(cb) }
    }

    fun removeCallback(cb: Callback) {
        synchronized(callbacks) { callbacks.remove(cb) }
    }

    private fun notifyCallbacks(block: (Callback) -> Unit) {
        val copy = synchronized(callbacks) { ArrayList(callbacks) }
        for (cb in copy) {
            try { block(cb) } catch (e: Exception) { }
        }
    }

    @Volatile var state: String = STATE_OFF
        private set
    @Volatile var detail: String = "Worker eteint"
        private set
    @Volatile var currentOrder: WorkOrder? = null
        private set

    @Volatile private var running = false
    @Volatile private var acceptingResults = false
    @Volatile private var paused = false
    @Volatile private var nextAtMs: Long = 0L

    private val busy = AtomicBoolean(false)
    private val interfollRunning = AtomicBoolean(false)
    @Volatile private var interfollStop = false
    private val lock = Object()
    private var pendingResult: String? = null

    private val logs = ArrayList<String>()
    private var serviceCursor = 0

    fun logsSnapshot(): List<String> = synchronized(logs) { ArrayList(logs) }

    fun log(msg: String) {
        val stamp = "%02d:%02d:%02d".format(
            Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
            Calendar.getInstance().get(Calendar.MINUTE),
            Calendar.getInstance().get(Calendar.SECOND)
        )
        val line = "[$stamp] $msg"
        synchronized(logs) {
            logs.add(0, line)
            while (logs.size > 100) logs.removeAt(logs.size - 1)
        }
        notifyCallbacks { it.onLog(line) }
    }

    fun isRunning(): Boolean = running

    private fun setState(newState: String, newDetail: String) {
        val changed = state != newState || detail != newDetail
        state = newState
        detail = newDetail
        if (changed) notifyCallbacks { it.onStateChanged(newState, newDetail) }
    }

    fun start() {
        if (running) {
            paused = false
            setState(STATE_WORKING, "Worker eveille")
            return
        }
        running = true
        paused = false
        nextAtMs = 0L
        val t = Thread({ loop() }, "prworker-engine")
        t.isDaemon = true
        t.start()
        log("Worker demarre")
    }

    fun pause() {
        paused = true
        setState(STATE_PAUSED, "En pause (reprendre avec Demarrer)")
        log("Worker en pause")
        synchronized(lock) { lock.notifyAll() }
    }

    fun stop() {
        running = false
        acceptingResults = false
        paused = false
        synchronized(lock) { lock.notifyAll() }
        setState(STATE_OFF, "Worker eteint")
        log("Worker arretee")
    }

    /** Appele par l'activite Executor quand l'utilisateur a fini dans Instagram. */
    fun completeCurrent(result: String) {
        synchronized(lock) {
            pendingResult = result
            lock.notifyAll()
        }
    }

    private fun sleepInterruptible(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (running && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(minOf(500L, (end - System.currentTimeMillis()).coerceAtLeast(1L)))
            } catch (e: InterruptedException) {
                return
            }
            if (pendingResult != null) return
        }
    }

    private fun inSleepWindow(): Boolean {
        if (!store.sleepEnabled) return false
        val start = store.sleepStartHour
        val wake = store.sleepWakeHour
        if (start == wake) return false
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (start < wake) (h >= start && h < wake) else (h >= start || h < wake)
    }

    private fun loop() {
        while (running) {
            try {
                if (paused) {
                    setState(STATE_PAUSED, "En pause")
                    sleepInterruptible(700L)
                    continue
                }
                if (inSleepWindow()) {
                    setState(STATE_SLEEPING, "Sleeping - reveil a %02d:00".format(store.sleepWakeHour))
                    sleepInterruptible(1000L)
                    continue
                }
                val now = System.currentTimeMillis()
                if (now < nextAtMs) {
                    val left = nextAtMs - now
                    setState(STATE_PACING, "Pacing - prochaine action dans ${left / 1000}s")
                    sleepInterruptible(minOf(700L, left.coerceAtLeast(1L)))
                    continue
                }
                cycleOnce()
            } catch (e: ApiException) {
                handleApiError(e)
            } catch (e: Exception) {
                log("Erreur inattendue : ${e.message}")
                nextAtMs = System.currentTimeMillis() + 5000L
            }
        }
        setState(STATE_OFF, "Worker eteint")
    }

    private fun allowedServices(): List<IgService> {
        val all = api.instagramServices()
        val phaseActs = activePhaseActions()
        val filtered = all.filter {
            it.available > 0 &&
                (phaseActs == null || phaseActs.contains(it.action.lowercase())) && (
                (it.action.equals("like", true) && store.likeOn) ||
                    (it.action.equals("follow", true) && store.followOn)
                )
        }
        // Tri : plus grosse recompense d'abord, mais on tourne pour ne pas epuiser un seul service.
        val sorted = filtered.sortedByDescending { it.reward }
        return sorted
    }

    private fun cycleOnce() {
        // 0) Phases horaires personnalisees : hors phase, on attend sans rien prendre.
        val phaseActs = activePhaseActions()
        if (phaseActs != null && phaseActs.isEmpty()) {
            setState(STATE_WAITING, "Hors des phases horaires configurees")
            nextAtMs = System.currentTimeMillis() + 60_000L
            return
        }
        // 1) Comptes en attente de confirmation : verifier, puis liker le post donne si besoin.
        if (handleOneWaitingConfirmation()) return

        setState(STATE_WORKING, "Cherche un ordre Instagram...")
        val services = allowedServices()
        if (services.isEmpty()) {
            log("Aucun service Instagram like/follow avec des ordres libres")
            setState(STATE_WAITING, "Aucun ordre libre - reessaie dans 60s")
            nextAtMs = System.currentTimeMillis() + 60_000L
            return
        }
        val service = services[serviceCursor % services.size]
        serviceCursor++

        if (store.batchMode) {
            executeBatch(service)
        } else {
            executeSingle(service, null)
        }
    }

    private fun pacingDelayMs(service: IgService, account: IgAccount? = null): Long {
        val base = if (account != null && account.delayOverrideSec > 0) {
            account.delayOverrideSec
        } else {
            maxOf(service.delay, store.minDelaySec)
        }
        val jitterMax = store.jitterSec.coerceAtLeast(0)
        val jitter = if (jitterMax > 0) Random.nextInt(jitterMax + 1) else 0
        return (base + jitter) * 1000L
    }

    /** Repos anti-ban : tous les N accomplissements du compte, pause de R minutes. */
    private fun applyAntiBanRest(username: String) {
        val every = store.restEveryActions
        if (every <= 0) return
        val doneToday = store.tasksTodayFor(username)
        if (doneToday > 0 && doneToday % every == 0) {
            val until = System.currentTimeMillis() + store.restMinutes * 60_000L
            store.setWaitUntil(username, until)
            store.setHealth(username, "resting", "Repos anti-ban apres $doneToday taches", until)
            log("@$username : repos anti-ban de ${store.restMinutes} min (pause prevue)")
        }
    }

    private fun inActiveWindow(a: IgAccount, hour: Int): Boolean {
        if (a.activeStartHour < 0 || a.activeEndHour < 0) return true
        val s = a.activeStartHour; val e = a.activeEndHour
        if (s == e) return true
        return if (s < e) (hour >= s && hour < e) else (hour >= s || hour < e)
    }

    // ---- Phases horaires : lignes "HH:MM-HH:MM:like,follow" ----
    private data class Phase(val startMin: Int, val endMin: Int, val actions: Set<String>)

    private fun parsePhases(): List<Phase> {
        val out = ArrayList<Phase>()
        for (rawLine in store.phasesText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.isEmpty()) continue
            val range = parts[0].split("-")
            if (range.size != 2) continue
            fun mins(s: String): Int? {
                val hp = s.trim().split(":")
                if (hp.size != 2) return null
                val h = hp[0].toIntOrNull() ?: return null
                val m = hp[1].toIntOrNull() ?: return null
                if (h !in 0..23 || m !in 0..59) return null
                return h * 60 + m
            }
            val start = mins(range[0]) ?: continue
            val end = mins(range[1]) ?: continue
            val acts = if (parts.size >= 2) parts[1].split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            else setOf("like", "follow")
            out.add(Phase(start, end, acts))
        }
        return out
    }

    /** null = pas de phases actives configurees ; sinon actions autorisees maintenant (vide = hors phase). */
    private fun activePhaseActions(): Set<String>? {
        if (!store.phasesEnabled) return null
        val phases = parsePhases()
        if (phases.isEmpty()) return null
        val cal = Calendar.getInstance()
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val allowed = HashSet<String>()
        for (ph in phases) {
            val inside = if (ph.startMin <= ph.endMin) {
                nowMin >= ph.startMin && nowMin < ph.endMin
            } else {
                nowMin >= ph.startMin || nowMin < ph.endMin
            }
            if (inside) allowed.addAll(ph.actions)
        }
        return allowed
    }

    private fun pickAccount(service: IgService, exclude: Set<String> = emptySet()): IgAccount? {
        val now = System.currentTimeMillis()
        val cap = store.dailyCapPerAccount
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val isLike = service.action.equals("like", true)
        // Etape 1 (pas chere, memoire seule) : eligibilite de base pour les 500 comptes.
        // Les controles de plafonds demandent des requetes SQL : ils se font a l'etape 3,
        // uniquement sur les comptes tries, jusqu'au premier qui passe (important sur
        // Moto Z3 Play quand la liste compte des centaines de comptes).
        val candidates = store.allAccounts().filter { a ->
            // Sante : banni/absent/checkpoint en cours = jamais pris
            val blockedHealth = (a.healthStatus == "banned" || a.healthStatus == "gone" ||
                a.healthStatus == "checkpoint" || a.healthStatus == "quality_failed") &&
                a.healthUntil > now
            a.enabled && !exclude.contains(a.username) && a.waitUntil <= now && !blockedHealth &&
                // Profil unique (sans serveur) : seul le compte choisi recoit des ordres.
                (!store.profileModeOn || store.profileModeAccount.isBlank() || a.username.equals(store.profileModeAccount, true)) &&
                // Sans ecran : un compte sans sessionid importe ne peut rien faire, on le saute.
                !(store.executionHeadless && a.sessionIdEnc.isBlank()) &&
                inActiveWindow(a, hour) &&
                !(service.action.equals("follow", true) && a.confirmState == "none") &&
                !(service.action.equals("follow", true) && a.confirmState == "waiting") &&
                !(service.action.equals("follow", true) && a.confirmState == "failed")
        }
        // Etape 2 : le moins recemment utilise d'abord, d'apres l'historique local.
        val lastDoneByAccount = HashMap<String, Long>()
        for (h in store.history(300)) {
            if ((h.status == "ok" || h.status == "on_check" || h.status == "reported") &&
                !lastDoneByAccount.containsKey(h.account)
            ) {
                // history() est trie id DESC : la premiere occurrence est la plus recente.
                lastDoneByAccount[h.account] = h.createdAtMs
            }
        }
        // Etape 3 : plafonds (requetes SQL) seulement jusqu'au premier compte libre.
        return candidates.sortedBy { a -> lastDoneByAccount[a.username] ?: 0L }.firstOrNull { a ->
            // Caps effectifs : override compte > limites API > plafond perso global
            val hourCapEff = if (a.hourCapOverride > 0) a.hourCapOverride else if (isLike) a.likeHourCap else a.followHourCap
            val dayCapEff = if (a.dayCapOverride > 0) a.dayCapOverride else if (isLike) a.likeDayCap else a.followDayCap
            val hourUsed = if (isLike) maxOf(a.likeHourUsed, store.tasksLastHourFor(a.username, "like"))
                else maxOf(a.followHourUsed, store.tasksLastHourFor(a.username, "follow"))
            val dayUsed = if (isLike) a.likeDayUsed else a.followDayUsed
            val overHour = hourCapEff > 0 && hourUsed >= hourCapEff
            val overDay = dayCapEff > 0 && dayUsed >= dayCapEff
            !overHour && !overDay && (cap <= 0 || store.tasksTodayFor(a.username) < cap)
        }
    }

    /** Prise d'un ordre manuel depuis l'onglet Taches. */
    fun takeOne(service: IgService, forcedAccount: String? = null) {
        if (busy.get()) {
            log("Un ordre est deja en cours pour un compte")
            return
        }
        val t = Thread({
            try {
                if (store.batchMode) executeBatch(service) else executeSingle(service, forcedAccount)
            } catch (e: ApiException) {
                handleApiError(e)
            } catch (e: Exception) {
                log("Erreur prise d'ordre : ${e.message}")
            }
            if (!running) setState(STATE_OFF, "Worker eteint")
        }, "prworker-takeone")
        t.isDaemon = true
        t.start()
    }

    private fun executeSingle(service: IgService, forcedAccount: String?): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        try {
            val account = if (forcedAccount != null) {
                store.getAccount(forcedAccount)
            } else {
                pickAccount(service)
            }
            if (account == null) {
                log("Aucun compte pret (attente, plafond perso ou confirmation) pour ${service.name}")
                nextAtMs = System.currentTimeMillis() + 30_000L
                return false
            }
            if (store.getSessionPlain(account.username).isEmpty()) {
                log("Astuce : importe le sessionid de @${account.username} (onglet Comptes) ou connecte-le dans Instagram.")
            }
            setState(STATE_WORKING, "Prise d'un ordre ${service.action} pour @${account.username}...")
            val order = try {
                api.getOrder(service.serviceId, account.username)
            } catch (e: ApiException) {
                // Erreurs liees a CE compte : on le met en attente localement et on passe au suivant.
                when (e.code) {
                    "account_limit", "account_paused" -> {
                        val wait = if (e.retryAfterSec > 0) e.retryAfterSec else 900
                        val until = System.currentTimeMillis() + wait * 1000L
                        store.setWaitUntil(account.username, until)
                        val lim = try { JSONObject(e.raw).optString("limit", "") } catch (ex: Exception) { "" }
                        val detail = if (e.code == "account_paused") "Pause PR.SOCIAL (actions non vues)"
                            else "Limite rythme" + if (lim.isNotEmpty()) " $lim" else ""
                        store.setHealth(account.username, if (e.code == "account_paused") "resting" else "limited", detail, until)
                        log("@${account.username} en limite/pause ${wait}s : ${e.friendly()}")
                        return false
                    }
                    "account_not_confirmed" -> {
                        store.setConfirmState(account.username, "none")
                        log("@${account.username} pas encore confirme : premier like = examen")
                        return false
                    }
                    "account_check_pending" -> {
                        store.setWaitUntil(account.username, System.currentTimeMillis() + 600_000L)
                        store.setHealth(account.username, "limited", "Verification qualite en attente", System.currentTimeMillis() + 600_000L)
                        log("@${account.username} verification en attente : ${e.friendly()}")
                        return false
                    }
                    "account_check_failed" -> {
                        val until = System.currentTimeMillis() + 24L * 3_600_000L
                        store.setWaitUntil(account.username, System.currentTimeMillis() + 3_600_000L)
                        store.setHealth(account.username, "quality_failed", "Profil refuse par le controle qualite PR.SOCIAL", until)
                        log("@${account.username} profil refuse (qualite) : ${e.friendly()}")
                        return false
                    }
                    "account_not_linked" -> {
                        val until = System.currentTimeMillis() + 600_000L
                        store.setWaitUntil(account.username, until)
                        store.setHealth(account.username, "gone", "Non lie a ta cle (delie ou banni cote API ?)", until)
                        log("@${account.username} non lie : ${e.friendly()}")
                        return false
                    }
                    else -> throw e // empty/flood/token... : gere par la boucle
                }
            }
            val full = WorkOrder(
                orderId = order.orderId,
                url = order.url,
                account = account.username,
                reward = order.reward,
                serviceId = service.serviceId,
                action = if (order.action.isNotBlank()) order.action else service.action,
                deadlineMs = System.currentTimeMillis() + 600_000L
            )
            val histId = store.addHistory(full, "taken")
            val result = dispatchAndWait(full)
            finishSingle(full, histId, result, service)
            return true
        } finally {
            busy.set(false)
        }
    }

    private fun executeBatch(service: IgService) {
        if (!busy.compareAndSet(false, true)) return
        try {
            val count = store.batchCount.coerceIn(1, 200)
            setState(STATE_WORKING, "Batch : demande de $count ordres ${service.action}...")
            val batch = api.getOrders(service.serviceId, count)
            if (batch.orders.isEmpty()) {
                log("Batch vide pour ${service.name}")
                nextAtMs = System.currentTimeMillis() + 60_000L
                return
            }
            if (batch.skipped != null && batch.skipped.length() > 0) {
                log("${batch.skipped.length()} compte(s) sautes pour rythme (skipped)")
            }
            if (batch.orders.size > 5) {
                log("Attention : ${batch.orders.size} ordres en mode semi-auto = fais-les vite, chacun expire dans 600s.")
            }
            val donePairs = ArrayList<Pair<Long, String>>()
            val histIds = HashMap<String, Long>()
            val orderByPair = HashMap<String, WorkOrder>()
            for (o in batch.orders) {
                val full = WorkOrder(
                    orderId = o.orderId, url = o.url, account = o.account,
                    reward = o.reward, serviceId = service.serviceId,
                    action = if (o.action.isNotBlank()) o.action else service.action,
                    deadlineMs = o.deadlineMs
                )
                val hid = store.addHistory(full, "taken")
                histIds[full.account + "#" + full.orderId] = hid
                orderByPair[full.account + "#" + full.orderId] = full
                val freshAcc = store.getAccount(full.account)
                if (freshAcc != null && (freshAcc.healthStatus == "checkpoint" || freshAcc.healthStatus == "banned" || freshAcc.healthStatus == "gone")) {
                    try { api.ignore(full.orderId, full.account) } catch (e: ApiException) { }
                    store.updateHistoryStatus(hid, "ignored", "compte en sante checkpoint/banni")
                    continue
                }
                setState(STATE_WORKING, "Ordre ${full.orderId} pour @${full.account} (${formatUsd(full.reward)})")
                val result = dispatchAndWait(full)
                when (result) {
                    RESULT_DONE -> donePairs.add(Pair(full.orderId, full.account))
                    RESULT_CANCEL -> {
                        try { api.cancel(full.orderId, full.account) } catch (e: ApiException) { log("cancel: ${e.friendly()}") }
                        store.updateHistoryStatus(hid, "cancelled")
                    }
                    RESULT_CHECKPOINT -> {
                        try { api.ignore(full.orderId, full.account) } catch (e: ApiException) { }
                        store.updateHistoryStatus(hid, "checkpoint", "Instagram checkpoint detecte")
                        val until = System.currentTimeMillis() + store.checkpointRestHours * 3_600_000L
                        store.setWaitUntil(full.account, until)
                        store.setHealth(full.account, "checkpoint", "Instagram limite ce compte (checkpoint)", until)
                        log("@${full.account} CHECKPOINT (batch) : pause ${store.checkpointRestHours}h")
                    }
                    RESULT_SESSION -> {
                        try { api.ignore(full.orderId, full.account) } catch (e: ApiException) { }
                        store.updateHistoryStatus(hid, "session_expired", "Session expiree")
                        store.setHealth(full.account, "session_expired", "Session expiree : reconnecte ce compte", System.currentTimeMillis() + 3_600_000L)
                        log("@${full.account} session expiree (batch)")
                    }
                    RESULT_REQUESTED -> {
                        // Compte prive cible : "Demande" n'est pas un abonnement paye. On libere vite.
                        try { api.ignore(full.orderId, full.account) } catch (e: ApiException) { }
                        store.updateHistoryStatus(hid, "requested", "Compte prive : demande envoyee, pas un suivi")
                        log("@${full.account} : compte prive (demande pas suivi) sur l'ordre ${full.orderId}, libere sans rapport")
                    }
                    else -> {
                        try { api.ignore(full.orderId, full.account) } catch (e: ApiException) { log("ignore: ${e.friendly()}") }
                        store.updateHistoryStatus(hid, "ignored")
                    }
                }
            }
            if (donePairs.isNotEmpty()) {
                var idx = 0
                while (idx < donePairs.size) {
                    val chunk = donePairs.subList(idx, minOf(idx + 500, donePairs.size))
                    val resp = api.report(chunk)
                    val results = resp.optJSONArray("results")
                    val settled = resp.optInt("settled", 0)
                    log("Report batch : $settled paye(s)/en verification sur ${chunk.size}")
                    if (results != null) {
                        for (i in 0 until results.length()) {
                            val r = results.optJSONObject(i) ?: continue
                            val oid = r.optLong("order_id", 0L)
                            val acc = r.optString("account", "")
                            val key = acc + "#" + oid
                            val ord = orderByPair[key]
                            val hid = histIds[key]
                            val err = if (r.has("error") && !r.isNull("error")) r.optString("error", "") else ""
                            if (err.isNotEmpty()) {
                                if (hid != null) store.updateHistoryStatus(hid, "error", err)
                            } else {
                                val status = r.optString("status", "")
                                val reward = if (r.has("reward")) r.optDouble("reward", ord?.reward ?: 0.0) else (ord?.reward ?: 0.0)
                                if (ord != null) {
                                    if (hid != null) store.updateHistoryStatus(hid, if (status == "on_check") "on_check" else "ok")
                                    store.accountCompletedOne(acc, reward)
                                    applyAntiBanRest(acc)
                                }
                            }
                        }
                    }
                    idx += 500
                }
            }
            nextAtMs = System.currentTimeMillis() + pacingDelayMs(service)
        } finally {
            busy.set(false)
        }
    }

    private fun finishSingle(order: WorkOrder, histId: Long, result: String, service: IgService) {
        when (result) {
            RESULT_DONE -> {
                try {
                    val resp = api.check(order.orderId, order.account)
                    val status = resp.optString("status", "")
                    val reward = if (resp.has("reward")) resp.optDouble("reward", order.reward) else order.reward
                    if (status == "on_check") {
                        store.updateHistoryStatus(histId, "on_check")
                        log("Ordre ${order.orderId} signale : en verification chez Instagram (on_check), ${formatUsd(reward)}")
                    } else {
                        store.updateHistoryStatus(histId, "ok")
                        log("Ordre ${order.orderId} confirme : +${formatUsd(reward)}")
                    }
                    store.accountCompletedOne(order.account, reward)
                    applyAntiBanRest(order.account)
                } catch (e: ApiException) {
                    store.updateHistoryStatus(histId, "error", e.code)
                    log("Check refuse pour ${order.orderId} : ${e.friendly()}")
                    if (e.code == "order_not_taken") {
                        log("Assignation expiree (>600s) : aucun paiement, l'ordre retourne au pool.")
                    }
                }
                nextAtMs = System.currentTimeMillis() + pacingDelayMs(service, store.getAccount(order.account))
            }
            RESULT_CHECKPOINT -> {
                // Instagram a bloque/limite : on ne rapporte RIEN, on libere l'ordre et on met le compte au repos long.
                try { api.ignore(order.orderId, order.account) } catch (e: ApiException) { }
                store.updateHistoryStatus(histId, "checkpoint", "Instagram checkpoint/limite detecte dans la page")
                val until = System.currentTimeMillis() + store.checkpointRestHours * 3_600_000L
                store.setWaitUntil(order.account, until)
                store.setHealth(order.account, "checkpoint", "Instagram limite ce compte (checkpoint)", until)
                log("@${order.account} CHECKPOINT Instagram : pause de ${store.checkpointRestHours}h, ordre libere sans rapport")
                nextAtMs = System.currentTimeMillis() + pacingDelayMs(service, store.getAccount(order.account))
            }
            RESULT_SESSION -> {
                try { api.ignore(order.orderId, order.account) } catch (e: ApiException) { }
                store.updateHistoryStatus(histId, "session_expired", "Session Instagram expiree/absente")
                val until = System.currentTimeMillis() + 3_600_000L
                store.setHealth(order.account, "session_expired", "Session expiree : reconnecte ce compte", until)
                log("@${order.account} session expiree : reconnecte-le depuis Comptes (menu > Reconnecter)")
                nextAtMs = System.currentTimeMillis() + 5000L
            }
            RESULT_REQUESTED -> {
                // Instagram affiche "Demande/Requested" pour un compte prive : ce n'est PAS
                // un abonnement, PR.SOCIAL ne le paierait pas. Liberation rapide, tache suivante.
                try { api.ignore(order.orderId, order.account) } catch (e: ApiException) { }
                store.updateHistoryStatus(histId, "requested", "Compte prive : demande envoyee, pas un suivi")
                log("Ordre ${order.orderId} : cible privee (demande, pas suivi) pour @${order.account}, libere sans rapport")
                nextAtMs = System.currentTimeMillis() + pacingDelayMs(service, store.getAccount(order.account))
            }
            RESULT_CANCEL -> {
                try { api.cancel(order.orderId, order.account) } catch (e: ApiException) { log("cancel: ${e.friendly()}") }
                store.updateHistoryStatus(histId, "cancelled")
                log("Lien signale casse pour ${order.orderId}")
                nextAtMs = System.currentTimeMillis() + pacingDelayMs(service)
            }
            else -> { // ignore ou timeout
                try { api.ignore(order.orderId, order.account) } catch (e: ApiException) {
                    if (e.code != "order_not_taken") log("ignore: ${e.friendly()}")
                }
                store.updateHistoryStatus(histId, "ignored")
                log("Ordre ${order.orderId} libere (/ignore)")
                nextAtMs = System.currentTimeMillis() + 2000L
            }
        }
    }

    private fun dispatchAndWait(order: WorkOrder): String {
        currentOrder = order
        acceptingResults = true
        synchronized(lock) { pendingResult = null }
        val handler = onDispatchRequest
        if (handler != null) handler(order)
        else log("Aucun handler d'execution : demarre depuis l'app ou le service")
        // TTL 600s, marge de securite : on libere a deadline-80s (520s) si l'utilisateur n'a rien fait.
        val safetyDeadline = order.deadlineMs - 80_000L
        synchronized(lock) {
            while (pendingResult == null) {
                val left = safetyDeadline - System.currentTimeMillis()
                if (left <= 0) break
                try {
                    lock.wait(minOf(700L, left))
                } catch (e: InterruptedException) {
                    break
                }
                // Stop explicite pendant l'attente : on libere l'ordre plus bas via /ignore.
                // (En prise manuelle worker eteint, acceptingResults reste vrai jusqu'au resultat.)
                if (!acceptingResults && pendingResult == null) break
            }
        }
        acceptingResults = false
        val res = synchronized(lock) { pendingResult ?: RESULT_IGNORE }
        currentOrder = null
        return res
    }

    // ---- Inter-follow interne : TES comptes suivent TON compte cible (hors PR.SOCIAL, rien a reporter) ----
    fun stopInterfollow() {
        interfollStop = true
        log("Arret demande de la file inter-follow")
    }

    fun startInterfollow(targetRaw: String, maxSources: Int) {
        val target = UsernameNorm.normalize(targetRaw)
        if (target == null) {
            log("Inter-follow : pseudo cible invalide ($targetRaw)")
            return
        }
        if (!interfollRunning.compareAndSet(false, true)) {
            log("Inter-follow deja en cours")
            return
        }
        interfollStop = false
        val t = Thread({
            try {
                runInterfollow(target, maxSources.coerceIn(1, 500))
            } catch (e: Exception) {
                log("Inter-follow erreur : ${e.message}")
            } finally {
                interfollRunning.set(false)
            }
        }, "prworker-interfollow")
        t.isDaemon = true
        t.start()
    }

    private fun runInterfollow(target: String, maxSources: Int) {
        val sources = store.allAccounts().filter {
            it.enabled && it.username != target &&
                it.healthStatus != "banned" && it.healthStatus != "gone" && it.healthStatus != "checkpoint"
        }
        if (sources.isEmpty()) {
            log("Inter-follow : aucun compte source actif")
            return
        }
        val planned = sources.take(maxSources)
        log("Inter-follow interne vers @$target : ${planned.size} source(s) prevue(s), confirmation requise par compte")
        log("Rappel : faire suivre 500 comptes a un seul d'un coup = motif de spam classique. Petit nombre, delai ${store.interfollDelaySec}s min.")
        var done = 0
        for (src in planned) {
            if (interfollStop) {
                log("Inter-follow arrete par l'utilisateur")
                break
            }
            val now0 = System.currentTimeMillis()
            if (src.waitUntil > now0) {
                log("Inter-follow : @${src.username} en pause, passe au suivant")
                continue
            }
            val cap = store.interfollDailyCap
            if (cap > 0 && store.countTodayAction(src.username, "interfollow", "interfollow_done") >= cap) {
                log("Inter-follow : @${src.username} a atteint son plafond du jour ($cap)")
                continue
            }
            val order = WorkOrder(
                orderId = 0L,
                url = "https://www.instagram.com/$target/",
                account = src.username,
                reward = 0.0,
                serviceId = 0,
                action = "interfollow",
                deadlineMs = System.currentTimeMillis() + 600_000L,
                confirmOnly = true
            )
            val hid = store.addHistory(order, "taken")
            setState(STATE_WORKING, "Inter-follow @${src.username} -> @$target")
            val result = dispatchAndWait(order)
            when (result) {
                RESULT_DONE -> {
                    store.updateHistoryStatus(hid, "interfollow_done")
                    done++
                    val waitMs = store.interfollDelaySec * 1000L + Random.nextLong(30_001L)
                    val until = System.currentTimeMillis() + waitMs
                    store.setWaitUntil(src.username, until)
                    store.setHealth(src.username, "resting", "Pause inter-follow", until)
                    log("Inter-follow fait : @${src.username} -> @$target (pause ${waitMs / 1000}s pour ce compte)")
                }
                RESULT_CHECKPOINT -> {
                    store.updateHistoryStatus(hid, "checkpoint", "Instagram checkpoint pendant inter-follow")
                    val until = System.currentTimeMillis() + store.checkpointRestHours * 3_600_000L
                    store.setWaitUntil(src.username, until)
                    store.setHealth(src.username, "checkpoint", "Instagram limite ce compte (checkpoint)", until)
                    log("@${src.username} CHECKPOINT pendant l'inter-follow : arret de la rafale")
                    break
                }
                RESULT_SESSION -> {
                    store.updateHistoryStatus(hid, "session_expired", "Session expiree")
                    store.setHealth(src.username, "session_expired", "Session expiree : reconnecte ce compte", System.currentTimeMillis() + 3_600_000L)
                    log("@${src.username} session expiree pour l'inter-follow : reconnecte-le")
                }
                RESULT_REQUESTED -> {
                    store.updateHistoryStatus(hid, "requested", "Cible privee : demande envoyee")
                    log("@${src.username} -> @$target : compte prive, demande envoyee (pas compte comme suivi)")
                }
                else -> {
                    store.updateHistoryStatus(hid, "ignored")
                    log("Inter-follow ignore pour @${src.username}")
                }
            }
        }
        log("Inter-follow termine : $done suivi(s) fait(s) vers @$target")
    }

    /** Confirmation IG : etats none/waiting/checking/failed/confirmed via /accounts/confirm. */
    fun handleOneWaitingConfirmation(): Boolean {
        val acc = store.allAccounts().firstOrNull {
            it.enabled && (it.confirmState == "waiting" || it.confirmState == "checking")
        } ?: return false
        if (acc.waitUntil > System.currentTimeMillis()) return false
        try {
            val resp = api.confirm(listOf(acc.username), false)
            val parsed = parseConfirmFirst(resp)
            if (parsed != null) {
                applyConfirm(acc.username, parsed)
                val st = parsed.state
                if (st == "waiting") {
                    val postUrl = parsed.postUrl
                    if (postUrl.isNotBlank()) {
                        log("Confirmation @${acc.username} : like ce post avant ${parsed.until}")
                        val pseudo = WorkOrder(
                            orderId = 0L, url = postUrl, account = acc.username,
                            reward = 0.0, serviceId = 0, action = "like",
                            deadlineMs = System.currentTimeMillis() + 600_000L,
                            confirmOnly = true
                        )
                        val res = dispatchAndWait(pseudo)
                        if (res == RESULT_DONE) {
                            store.setConfirmState(acc.username, "checking")
                            store.setWaitUntil(acc.username, System.currentTimeMillis() + 60_000L)
                            log("@${acc.username} : like de confirmation fait, verification en cours (checking)")
                        }
                        return true
                    }
                }
                if (st == "checking") {
                    store.setWaitUntil(acc.username, System.currentTimeMillis() + 60_000L)
                }
            }
        } catch (e: ApiException) {
            log("Confirm @${acc.username} : ${e.friendly()}")
        }
        return false
    }

    fun confirmAccountNow(username: String, askPost: Boolean) {
        val t = Thread({
            try {
                val resp = api.confirm(listOf(username), askPost)
                val parsed = parseConfirmFirst(resp)
                if (parsed == null) {
                    log("Confirm @$username : reponse vide")
                    return@Thread
                }
                applyConfirm(username, parsed)
                when (parsed.state) {
                    "waiting" -> {
                        if (parsed.postUrl.isNotBlank()) {
                            log("Confirm @$username : ouvre le post donne et like-le")
                            val pseudo = WorkOrder(
                                orderId = 0L, url = parsed.postUrl, account = username,
                                reward = 0.0, serviceId = 0, action = "like",
                                deadlineMs = System.currentTimeMillis() + 600_000L,
                                confirmOnly = true
                            )
                            val res = dispatchAndWait(pseudo)
                            if (res == RESULT_DONE) {
                                store.setConfirmState(username, "checking")
                                store.setWaitUntil(username, System.currentTimeMillis() + 60_000L)
                            }
                        } else log("Confirm @$username : en attente, aucun post donne (like task d'abord)")
                    }
                    "checking" -> {
                        store.setWaitUntil(username, System.currentTimeMillis() + 60_000L)
                        log("Confirm @$username : checking, reessaie apres retry_after")
                    }
                    "confirmed" -> log("@$username confirme : il peut travailler like + follow")
                    "failed" -> log("@$username : like pas vu, nouvel examen plus tard (retry_after ${parsed.retryAfter})")
                    else -> log("Confirm @$username : etat=${parsed.state} how=${parsed.how} (prend une tache like)")
                }
            } catch (e: ApiException) {
                log("Confirm @$username : ${e.friendly()}")
            }
        }, "prworker-confirm")
        t.isDaemon = true
        t.start()
    }

    data class ConfirmInfo(
        val username: String,
        val state: String,
        val how: String,
        val retryAfter: Int,
        val postUrl: String,
        val until: String
    )

    fun parseConfirmFirst(resp: JSONObject): ConfirmInfo? {
        val arr = resp.optJSONArray("accounts") ?: return null
        if (arr.length() == 0) return null
        val o = arr.optJSONObject(0) ?: return null
        return ConfirmInfo(
            username = o.optString("username", ""),
            state = o.optString("state", ""),
            how = o.optString("how", ""),
            retryAfter = o.optInt("retry_after", 0),
            postUrl = o.optString("post_url", ""),
            until = o.optString("until", "")
        )
    }

    private fun applyConfirm(username: String, info: ConfirmInfo) {
        if (info.state.isNotBlank()) store.setConfirmState(username, info.state)
        if (info.retryAfter > 0 && info.state != "confirmed") {
            store.setWaitUntil(username, System.currentTimeMillis() + info.retryAfter * 1000L)
        }
    }

    private fun handleApiError(e: ApiException) {
        when (e.code) {
            "empty" -> {
                val wait = if (e.retryAfterSec > 0) e.retryAfterSec else 60
                log("Aucun ordre (empty) : pause ${wait}s sur ce service")
                setState(STATE_WAITING, "Aucun ordre - reessaie dans ${wait}s")
                nextAtMs = System.currentTimeMillis() + wait * 1000L
            }
            "flood" -> {
                val wait = if (e.retryAfterSec > 0) e.retryAfterSec else 60
                log("Flood / cooldown : pause ${wait}s")
                setState(STATE_PACING, "Pacing (flood) - ${wait}s")
                nextAtMs = System.currentTimeMillis() + wait * 1000L
            }
            "api_token_invalid", "api_token_missing" -> {
                log("Cle API invalide : arretee. ${e.friendly()}")
                running = false
                setState(STATE_OFF, "Cle API invalide - verifie Reglages")
            }
            "platform_not_allowed" -> {
                log("Instagram pas ouvert pour cette cle. ${e.friendly()}")
                running = false
                setState(STATE_OFF, "Cle non ouverte a Instagram")
            }
            "account_limit", "account_paused" -> {
                val wait = if (e.retryAfterSec > 0) e.retryAfterSec else 900
                log("Compte en limite/pause : ${e.friendly()} (pause ${wait}s pour ce compte si pris en single)")
                nextAtMs = System.currentTimeMillis() + 5000L
            }
            "account_not_confirmed" -> {
                log("Compte pas confirme : son premier like (tache like ou post de confirmation) le confirme.")
                nextAtMs = System.currentTimeMillis() + 5000L
            }
            "service_unavailable", "server_error" -> {
                log("API temporairement indisponible, retry dans 30s")
                setState(STATE_WAITING, "API en maintenance - retry 30s")
                nextAtMs = System.currentTimeMillis() + 30_000L
            }
            else -> {
                log("Erreur API : ${e.friendly()}")
                nextAtMs = System.currentTimeMillis() + 5000L
            }
        }
    }
}
