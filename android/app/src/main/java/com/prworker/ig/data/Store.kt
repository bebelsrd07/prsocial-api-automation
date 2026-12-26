package com.prworker.ig.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Chiffrement au repos pour la cle API PR.SOCIAL et les sessionid Instagram.
 * Cle AES-256-GCM dans l'Android Keystore (API 23+), jamais exportee.
 */
object Crypto {
    private const val ALIAS = "prworker_ig_key_v1"
    private const val IV_LEN = 12

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        val existing = ks.getKey(ALIAS, null)
        if (existing is SecretKey) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val joined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, joined, 0, iv.size)
        System.arraycopy(ct, 0, joined, iv.size, ct.size)
        return Base64.encodeToString(joined, Base64.NO_WRAP)
    }

    fun decrypt(enc: String): String {
        if (enc.isEmpty()) return ""
        return try {
            val joined = Base64.decode(enc, Base64.NO_WRAP)
            if (joined.size <= IV_LEN) return ""
            val iv = joined.copyOfRange(0, IV_LEN)
            val ct = joined.copyOfRange(IV_LEN, joined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }
}

/**
 * Stockage local : SQLite (comptes + historique) et SharedPreferences (reglages).
 * Rendu pagine dans l'UI : 500 comptes ne doivent jamais etre dessines d'un coup sur le Z3 Play.
 */
class Store(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("prworkerig", Context.MODE_PRIVATE)
    private val db = DbHelper(appContext)

    // ------------------------------------------------------------ reglage generiques

    fun getToken(): String = Crypto.decrypt(prefs.getString("api_token_enc", "") ?: "")

    fun setToken(token: String) {
        val t = token.trim()
        if (t.isEmpty()) prefs.edit().remove("api_token_enc").apply()
        else prefs.edit().putString("api_token_enc", Crypto.encrypt(t)).apply()
    }

    fun tokenHint(): String {
        val t = getToken()
        return if (t.length >= 8) "cle masquee : ...${t.takeLast(4)}" else "aucune cle enregistree"
    }

    var likeOn: Boolean
        get() = prefs.getBoolean("like_on", true)
        set(v) = prefs.edit().putBoolean("like_on", v).apply()

    var followOn: Boolean
        get() = prefs.getBoolean("follow_on", true)
        set(v) = prefs.edit().putBoolean("follow_on", v).apply()

    var autoClickOn: Boolean
        get() = prefs.getBoolean("auto_click", false)
        set(v) = prefs.edit().putBoolean("auto_click", v).apply()

    var batchMode: Boolean
        get() = prefs.getBoolean("batch_mode", false)
        set(v) = prefs.edit().putBoolean("batch_mode", v).apply()

    var batchCount: Int
        get() = prefs.getInt("batch_count", 5)
        set(v) = prefs.edit().putInt("batch_count", v.coerceIn(1, 200)).apply()

    var minDelaySec: Int
        get() = prefs.getInt("min_delay_sec", 15)
        set(v) = prefs.edit().putInt("min_delay_sec", v.coerceIn(0, 600)).apply()

    var jitterSec: Int
        get() = prefs.getInt("jitter_sec", 10)
        set(v) = prefs.edit().putInt("jitter_sec", v.coerceIn(0, 300)).apply()

    /** Plafond personnel par compte et par jour (0 = illimite, on suit alors /accounts/limits). */
    var dailyCapPerAccount: Int
        get() = prefs.getInt("daily_cap", 0)
        set(v) = prefs.edit().putInt("daily_cap", v.coerceAtLeast(0)).apply()

    var sleepEnabled: Boolean
        get() = prefs.getBoolean("sleep_on", false)
        set(v) = prefs.edit().putBoolean("sleep_on", v).apply()

    var sleepStartHour: Int
        get() = prefs.getInt("sleep_start", 23)
        set(v) = prefs.edit().putInt("sleep_start", v.coerceIn(0, 23)).apply()

    var sleepWakeHour: Int
        get() = prefs.getInt("sleep_wake", 7)
        set(v) = prefs.edit().putInt("sleep_wake", v.coerceIn(0, 23)).apply()

    var defaultCountry: String
        get() = prefs.getString("country", "MG") ?: "MG"
        set(v) = prefs.edit().putString("country", v.trim().uppercase()).apply()

    /** Repos anti-ban : tous les N accomplissements, pause de R minutes (0 = desactive). */
    var restEveryActions: Int
        get() = prefs.getInt("rest_every", 10)
        set(v) = prefs.edit().putInt("rest_every", v.coerceIn(0, 1000)).apply()

    var restMinutes: Int
        get() = prefs.getInt("rest_minutes", 15)
        set(v) = prefs.edit().putInt("rest_minutes", v.coerceIn(1, 1440)).apply()

    /** Duree de pause apres un checkpoint Instagram detecte, en heures. */
    var checkpointRestHours: Int
        get() = prefs.getInt("checkpoint_rest_h", 24)
        set(v) = prefs.edit().putInt("checkpoint_rest_h", v.coerceIn(1, 168)).apply()

    var interfollDelaySec: Int
        get() = prefs.getInt("interfoll_delay", 60)
        set(v) = prefs.edit().putInt("interfoll_delay", v.coerceIn(5, 3600)).apply()

    var interfollDailyCap: Int
        get() = prefs.getInt("interfoll_cap", 5)
        set(v) = prefs.edit().putInt("interfoll_cap", v.coerceIn(0, 500)).apply()

    var phasesEnabled: Boolean
        get() = prefs.getBoolean("phases_on", false)
        set(v) = prefs.edit().putBoolean("phases_on", v).apply()

    /** Phases horaires : lignes "HH:MM-HH:MM:like,follow" (voir WorkerEngine). */
    var phasesText: String
        get() = prefs.getString("phases_text", "") ?: ""
        set(v) = prefs.edit().putString("phases_text", v).apply()

    /** true = execution headless en arriere-plan (experimental), false = ecran Executor. */
    var executionHeadless: Boolean
        get() = prefs.getBoolean("exec_headless", false)
        set(v) = prefs.edit().putBoolean("exec_headless", v).apply()

    /** true = ne pas charger les photos/videos Instagram dans l'Executor (economie de donnees). */
    var blockImages: Boolean
        get() = prefs.getBoolean("block_images", true)
        set(v) = prefs.edit().putBoolean("block_images", v).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("autostart_boot", false)
        set(v) = prefs.edit().putBoolean("autostart_boot", v).apply()

    /** Theme : "light" | "dark" | "system" (defaut system). */
    var themeMode: String
        get() = prefs.getString("theme_mode", "system") ?: "system"
        set(v) = prefs.edit().putString("theme_mode", v).apply()

    /** Lien d'entree du navigateur PR.SOCIAL (modifiable : parrainage, inscription, paiement...). */
    var browserUrl: String
        get() = prefs.getString("browser_url", "https://pr.social/") ?: "https://pr.social/"
        set(v) {
            val u = v.trim().ifBlank { "https://pr.social/" }
            prefs.edit().putString("browser_url", u).apply()
        }

    /** Bulle flottante par-dessus les autres applications (activable/desactivable dans Plus). */
    var bubbleEnabled: Boolean
        get() = prefs.getBoolean("bubble_on", false)
        set(v) = prefs.edit().putBoolean("bubble_on", v).apply()

    /** Pilote de missions du site PR.SOCIAL (navigateur integre) : tri meilleures offres,
     *  ouverture de fiche, Commencer, action Instagram, Verifier, tache suivante. */
    var missionPilotOn: Boolean
        get() = prefs.getBoolean("pilot_on", false)
        set(v) = prefs.edit().putBoolean("pilot_on", v).apply()

    /** Compte Instagram utilise par le pilote de missions (session importee requise). */
    var missionPilotAccount: String
        get() = prefs.getString("pilot_account", "") ?: ""
        set(v) = prefs.edit().putString("pilot_account", v).apply()

    /** true = le pilote accepte aussi les likes ; false = abonnements uniquement. */
    var missionPilotAllowLike: Boolean
        get() = prefs.getBoolean("pilot_allow_like", false)
        set(v) = prefs.edit().putBoolean("pilot_allow_like", v).apply()

    /** Mode "profil unique" facon reference mais SANS serveur : le worker API ne prend
     *  des ordres (un par un) que pour ce seul compte, en direct avec la cle officielle. */
    var profileModeOn: Boolean
        get() = prefs.getBoolean("single_profile_on", false)
        set(v) = prefs.edit().putBoolean("single_profile_on", v).apply()

    var profileModeAccount: String
        get() = prefs.getString("single_profile_account", "") ?: ""
        set(v) = prefs.edit().putString("single_profile_account", v).apply()

    /** Statistiques lues sur le tableau de bord du site PR.SOCIAL (cache du navigateur). */
    var siteTodayUsd: Double
        get() = prefs.getFloat("site_today_usd", 0f).toDouble()
        set(v) = prefs.edit().putFloat("site_today_usd", v.toFloat()).apply()
    var siteTodayCount: Int
        get() = prefs.getInt("site_today_count", 0)
        set(v) = prefs.edit().putInt("site_today_count", v).apply()
    var siteVerifying: Int
        get() = prefs.getInt("site_verifying", 0)
        set(v) = prefs.edit().putInt("site_verifying", v).apply()
    var siteRejected: Int
        get() = prefs.getInt("site_rejected", 0)
        set(v) = prefs.edit().putInt("site_rejected", v).apply()
    var sitePaidUsd: Double
        get() = prefs.getFloat("site_paid_usd", 0f).toDouble()
        set(v) = prefs.edit().putFloat("site_paid_usd", v.toFloat()).apply()
    var siteStatsAtMs: Long
        get() = prefs.getLong("site_stats_at", 0L)
        set(v) = prefs.edit().putLong("site_stats_at", v).apply()

    /** UA par compte (stable) pour l'executor headless : cle "ua_<username>". */
    fun uaFor(username: String, options: List<String>): String {
        val key = "ua_" + username.lowercase()
        val saved = prefs.getString(key, "") ?: ""
        if (saved.isNotEmpty()) return saved
        val idx = Math.floorMod(username.lowercase().hashCode(), options.size)
        val ua = options[idx]
        prefs.edit().putString(key, ua).apply()
        return ua
    }

    fun clearAllSecrets() {
        setToken("")
        val w = db.writableDatabase
        val cv = ContentValues()
        cv.putNull("sessionid_enc")
        cv.putNull("cookies_enc")
        w.update("accounts", cv, null, null)
    }

    // ------------------------------------------------------------ comptes

    fun upsertAccount(a: IgAccount) {
        // On ne ecrase jamais sessionid/enabled locaux avec une synchro distante vide.
        val existing = getAccount(a.username)
        if (existing != null) {
            if (a.sessionIdEnc.isEmpty()) a.sessionIdEnc = existing.sessionIdEnc
            if (a.cookiesEnc.isEmpty()) a.cookiesEnc = existing.cookiesEnc
            a.enabled = existing.enabled
            if (a.waitUntil < existing.waitUntil) a.waitUntil = existing.waitUntil
            if (a.confirmState.isEmpty()) a.confirmState = existing.confirmState
            if (a.healthStatus.isEmpty()) {
                a.healthStatus = existing.healthStatus
                a.healthDetail = existing.healthDetail
                a.healthUntil = existing.healthUntil
            }
            if (a.proxyUrl.isEmpty()) a.proxyUrl = existing.proxyUrl
            if (a.delayOverrideSec == 0) a.delayOverrideSec = existing.delayOverrideSec
            if (a.hourCapOverride == 0) a.hourCapOverride = existing.hourCapOverride
            if (a.dayCapOverride == 0) a.dayCapOverride = existing.dayCapOverride
            if (a.activeStartHour < 0) a.activeStartHour = existing.activeStartHour
            if (a.activeEndHour < 0) a.activeEndHour = existing.activeEndHour
        }
        if (a.updatedAt == 0L) a.updatedAt = System.currentTimeMillis()
        val cv = toValues(a)
        db.writableDatabase.insertWithOnConflict("accounts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun mergeLimits(a: IgAccount) {
        val existing = getAccount(a.username) ?: IgAccount(a.username)
        existing.likeHourUsed = a.likeHourUsed
        existing.likeHourCap = a.likeHourCap
        existing.likeDayUsed = a.likeDayUsed
        existing.likeDayCap = a.likeDayCap
        existing.followHourUsed = a.followHourUsed
        existing.followHourCap = a.followHourCap
        existing.followDayUsed = a.followDayUsed
        existing.followDayCap = a.followDayCap
        if (a.waitUntil > existing.waitUntil) existing.waitUntil = a.waitUntil
        existing.updatedAt = System.currentTimeMillis()
        db.writableDatabase.insertWithOnConflict(
            "accounts", null, toValues(existing), SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun getAccount(username: String): IgAccount? {
        val c = db.readableDatabase.query(
            "accounts", null, "username=?", arrayOf(username), null, null, null, "1"
        )
        return c.use { if (it.moveToFirst()) fromCursor(it) else null }
    }

    fun allAccounts(): List<IgAccount> {
        val out = ArrayList<IgAccount>()
        val c = db.readableDatabase.query("accounts", null, null, null, null, null, "username ASC")
        c.use {
            while (it.moveToNext()) out.add(fromCursor(it))
        }
        return out
    }

    fun setEnabled(username: String, enabled: Boolean) {
        val cv = ContentValues()
        cv.put("enabled", if (enabled) 1 else 0)
        db.writableDatabase.update("accounts", cv, "username=?", arrayOf(username))
    }

    fun setSession(username: String, plainSessionId: String) {
        val cv = ContentValues()
        cv.put("sessionid_enc", Crypto.encrypt(plainSessionId.trim()))
        db.writableDatabase.update("accounts", cv, "username=?", arrayOf(username))
    }

    fun getSessionPlain(username: String): String {
        val a = getAccount(username) ?: return ""
        return Crypto.decrypt(a.sessionIdEnc)
    }

    /** Cookie Instagram complet (sessionid, csrftoken, ds_user_id...) capture apres une connexion validee. */
    fun setCookies(username: String, plainCookieHeader: String) {
        val cv = ContentValues()
        cv.put("cookies_enc", Crypto.encrypt(plainCookieHeader.trim()))
        db.writableDatabase.update("accounts", cv, "username=?", arrayOf(username))
    }

    fun getCookiesPlain(username: String): String {
        val a = getAccount(username) ?: return ""
        return Crypto.decrypt(a.cookiesEnc)
    }

    fun setWaitUntil(username: String, untilMs: Long) {
        val cv = ContentValues()
        cv.put("wait_until", untilMs)
        db.writableDatabase.update("accounts", cv, "username=?", arrayOf(username))
    }

    fun setConfirmState(username: String, state: String) {
        val cv = ContentValues()
        cv.put("confirm_state", state)
        db.writableDatabase.update("accounts", cv, "username=?", arrayOf(username))
    }

    fun setHealth(username: String, status: String, detail: String = "", untilMs: Long = 0L) {
        val cv = ContentValues()
        cv.put("health_status", status)
        cv.put("health_detail", detail)
        cv.put("health_until", untilMs)
        db.writableDatabase.update("accounts", cv, "username=?", arrayOf(username))
    }

    fun clearHealth(username: String) = setHealth(username, "", "", 0L)

    fun setProxy(username: String, proxyUrl: String) {
        val cv = ContentValues()
        cv.put("proxy_url", proxyUrl.trim())
        db.writableDatabase.update("accounts", cv, "username=?", arrayOf(username))
    }

    fun setAccountTimers(
        username: String, delaySec: Int, hourCap: Int, dayCap: Int, startHour: Int, endHour: Int
    ) {
        val cv = ContentValues()
        cv.put("delay_override", delaySec)
        cv.put("hour_cap_override", hourCap)
        cv.put("day_cap_override", dayCap)
        cv.put("active_start_hour", startHour)
        cv.put("active_end_hour", endHour)
        db.writableDatabase.update("accounts", cv, "username=?", arrayOf(username))
    }

    fun deleteAccount(username: String) {
        db.writableDatabase.delete("accounts", "username=?", arrayOf(username))
    }

    fun accountCompletedOne(username: String, reward: Double) {
        val a = getAccount(username) ?: return
        a.tasksCompleted += 1
        a.earnedUsd += reward
        a.lastTaskAt = ""
        a.updatedAt = System.currentTimeMillis()
        db.writableDatabase.insertWithOnConflict(
            "accounts", null, toValues(a), SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    // ------------------------------------------------------------ historique / gains

    fun addHistory(o: WorkOrder, status: String, error: String = ""): Long {
        val cv = ContentValues()
        cv.put("order_id", o.orderId)
        cv.put("account", o.account)
        cv.put("service_id", o.serviceId)
        cv.put("action", o.action)
        cv.put("url", o.url)
        cv.put("reward", o.reward)
        cv.put("status", status)
        cv.put("error", error)
        cv.put("created_at", System.currentTimeMillis())
        return db.writableDatabase.insert("history", null, cv)
    }

    fun updateHistoryStatus(id: Long, status: String, error: String = "") {
        val cv = ContentValues()
        cv.put("status", status)
        cv.put("error", error)
        db.writableDatabase.update("history", cv, "id=?", arrayOf(id.toString()))
    }

    fun history(limit: Int = 40): List<HistoryEntry> {
        val out = ArrayList<HistoryEntry>()
        val c = db.readableDatabase.query(
            "history", null, null, null, null, null, "id DESC", limit.toString()
        )
        c.use {
            while (it.moveToNext()) {
                out.add(
                    HistoryEntry(
                        id = it.getLong(it.getColumnIndexOrThrow("id")),
                        orderId = it.getLong(it.getColumnIndexOrThrow("order_id")),
                        account = it.getString(it.getColumnIndexOrThrow("account")) ?: "",
                        serviceId = it.getInt(it.getColumnIndexOrThrow("service_id")),
                        action = it.getString(it.getColumnIndexOrThrow("action")) ?: "",
                        url = it.getString(it.getColumnIndexOrThrow("url")) ?: "",
                        reward = it.getDouble(it.getColumnIndexOrThrow("reward")),
                        status = it.getString(it.getColumnIndexOrThrow("status")) ?: "",
                        error = it.getString(it.getColumnIndexOrThrow("error")) ?: "",
                        createdAtMs = it.getLong(it.getColumnIndexOrThrow("created_at"))
                    )
                )
            }
        }
        return out
    }

    private fun startOfTodayMs(): Long {
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** Gains reels : statuts ok / on_check / reported sont payes ou en verification chez PR.SOCIAL. */
    fun earnings(sinceMs: Long): Pair<Double, Int> {
        val c = db.readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(reward),0), COUNT(*) FROM history " +
                "WHERE status IN ('ok','on_check','reported') AND created_at>=?",
            arrayOf(sinceMs.toString())
        )
        return c.use {
            if (it.moveToFirst()) Pair(it.getDouble(0), it.getInt(1)) else Pair(0.0, 0)
        }
    }

    fun earningsToday(): Pair<Double, Int> = earnings(startOfTodayMs())
    fun earningsAll(): Pair<Double, Int> = earnings(0L)

    fun pendingOnCheckCount(): Int {
        val c = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM history WHERE status='on_check'", null
        )
        return c.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun tasksTodayFor(account: String): Int {
        val c = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM history WHERE account=? AND created_at>=? " +
                "AND status IN ('ok','on_check','reported','taken')",
            arrayOf(account, startOfTodayMs().toString())
        )
        return c.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun tasksLastHourFor(account: String, action: String?): Int {
        val since = System.currentTimeMillis() - 3_600_000L
        val sql = "SELECT COUNT(*) FROM history WHERE account=? AND created_at>=? " +
            "AND status IN ('ok','on_check','reported')" +
            (if (action != null) " AND action=?" else "")
        val args = if (action != null) arrayOf(account, since.toString(), action)
        else arrayOf(account, since.toString())
        val c = db.readableDatabase.rawQuery(sql, args)
        return c.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    /** Compte les accomplissements d'un type d'action aujourd'hui (ex inter-follow). */
    fun countTodayAction(account: String, action: String, status: String): Int {
        val c = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM history WHERE account=? AND action=? AND status=? AND created_at>=?",
            arrayOf(account, action, status, startOfTodayMs().toString())
        )
        return c.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    /** Gains "devrais-je pouvoir retirer" : accomplis il y a plus de 48h (gel IG 24-48h). */
    fun earningsMature48h(): Double {
        val since = System.currentTimeMillis() - 48L * 3_600_000L
        val c = db.readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(reward),0) FROM history " +
                "WHERE status IN ('ok','on_check','reported') AND created_at<=?",
            arrayOf(since.toString())
        )
        return c.use { if (it.moveToFirst()) it.getDouble(0) else 0.0 }
    }

    /** Nombre de taches du jour par action (like/follow...) pour la carte d'accueil. */
    fun countsTodayByAction(): Map<String, Int> {
        val out = HashMap<String, Int>()
        val c = db.readableDatabase.rawQuery(
            "SELECT action, COUNT(*) FROM history WHERE created_at>=? " +
                "AND status IN ('ok','on_check','reported','interfollow_done') GROUP BY action",
            arrayOf(startOfTodayMs().toString())
        )
        c.use {
            while (it.moveToNext()) {
                out[it.getString(0) ?: ""] = it.getInt(1)
            }
        }
        return out
    }

    fun lastActivityFor(account: String): Long {
        val c = db.readableDatabase.rawQuery(
            "SELECT created_at FROM history WHERE account=? ORDER BY id DESC LIMIT 1",
            arrayOf(account)
        )
        return c.use { if (it.moveToFirst()) it.getLong(0) else 0L }
    }

    fun earningsPerAccount(): List<Pair<String, Double>> {
        val out = ArrayList<Pair<String, Double>>()
        val c = db.readableDatabase.rawQuery(
            "SELECT account, COALESCE(SUM(reward),0) s FROM history " +
                "WHERE status IN ('ok','on_check','reported') GROUP BY account ORDER BY s DESC",
            null
        )
        c.use {
            while (it.moveToNext()) {
                out.add(Pair(it.getString(0) ?: "", it.getDouble(1)))
            }
        }
        return out
    }

    // ------------------------------------------------------------ mapping

    private fun toValues(a: IgAccount): ContentValues {
        val cv = ContentValues()
        cv.put("username", a.username)
        cv.put("country", a.country)
        cv.put("sessionid_enc", a.sessionIdEnc)
        cv.put("cookies_enc", a.cookiesEnc)
        cv.put("enabled", if (a.enabled) 1 else 0)
        cv.put("check_status", a.checkStatus)
        cv.put("check_reason", a.checkReason)
        cv.put("confirm_state", a.confirmState)
        cv.put("followers", a.followers)
        cv.put("posts", a.posts)
        cv.put("tasks_completed", a.tasksCompleted)
        cv.put("earned_usd", a.earnedUsd)
        cv.put("last_task_at", a.lastTaskAt)
        cv.put("linked_at", a.linkedAt)
        cv.put("like_hour_used", a.likeHourUsed)
        cv.put("like_hour_cap", a.likeHourCap)
        cv.put("like_day_used", a.likeDayUsed)
        cv.put("like_day_cap", a.likeDayCap)
        cv.put("follow_hour_used", a.followHourUsed)
        cv.put("follow_hour_cap", a.followHourCap)
        cv.put("follow_day_used", a.followDayUsed)
        cv.put("follow_day_cap", a.followDayCap)
        cv.put("wait_until", a.waitUntil)
        cv.put("updated_at", a.updatedAt)
        cv.put("health_status", a.healthStatus)
        cv.put("health_detail", a.healthDetail)
        cv.put("health_until", a.healthUntil)
        cv.put("proxy_url", a.proxyUrl)
        cv.put("delay_override", a.delayOverrideSec)
        cv.put("hour_cap_override", a.hourCapOverride)
        cv.put("day_cap_override", a.dayCapOverride)
        cv.put("active_start_hour", a.activeStartHour)
        cv.put("active_end_hour", a.activeEndHour)
        return cv
    }

    private fun fromCursor(c: android.database.Cursor): IgAccount {
        fun s(col: String) = c.getString(c.getColumnIndexOrThrow(col)) ?: ""
        fun i(col: String) = c.getInt(c.getColumnIndexOrThrow(col))
        fun d(col: String) = c.getDouble(c.getColumnIndexOrThrow(col))
        fun l(col: String) = c.getLong(c.getColumnIndexOrThrow(col))
        return IgAccount(
            username = s("username"),
            country = s("country"),
            sessionIdEnc = s("sessionid_enc"),
            cookiesEnc = s("cookies_enc"),
            enabled = i("enabled") == 1,
            checkStatus = s("check_status"),
            checkReason = s("check_reason"),
            confirmState = s("confirm_state"),
            followers = i("followers"),
            posts = i("posts"),
            tasksCompleted = i("tasks_completed"),
            earnedUsd = d("earned_usd"),
            lastTaskAt = s("last_task_at"),
            linkedAt = s("linked_at"),
            likeHourUsed = i("like_hour_used"),
            likeHourCap = i("like_hour_cap"),
            likeDayUsed = i("like_day_used"),
            likeDayCap = i("like_day_cap"),
            followHourUsed = i("follow_hour_used"),
            followHourCap = i("follow_hour_cap"),
            followDayUsed = i("follow_day_used"),
            followDayCap = i("follow_day_cap"),
            waitUntil = l("wait_until"),
            updatedAt = l("updated_at"),
            healthStatus = s("health_status"),
            healthDetail = s("health_detail"),
            healthUntil = l("health_until"),
            proxyUrl = s("proxy_url"),
            delayOverrideSec = i("delay_override"),
            hourCapOverride = i("hour_cap_override"),
            dayCapOverride = i("day_cap_override"),
            activeStartHour = i("active_start_hour"),
            activeEndHour = i("active_end_hour")
        )
    }

    private class DbHelper(context: Context) :
        SQLiteOpenHelper(context, "prworkerig.db", null, 3) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE accounts (" +
                    "username TEXT PRIMARY KEY, country TEXT, sessionid_enc TEXT, enabled INTEGER, " +
                    "check_status TEXT, check_reason TEXT, confirm_state TEXT, " +
                    "followers INTEGER, posts INTEGER, tasks_completed INTEGER, earned_usd REAL, " +
                    "last_task_at TEXT, linked_at TEXT, " +
                    "like_hour_used INTEGER, like_hour_cap INTEGER, like_day_used INTEGER, like_day_cap INTEGER, " +
                    "follow_hour_used INTEGER, follow_hour_cap INTEGER, follow_day_used INTEGER, follow_day_cap INTEGER, " +
                    "wait_until INTEGER, updated_at INTEGER, " +
                    "health_status TEXT, health_detail TEXT, health_until INTEGER, proxy_url TEXT, " +
                    "delay_override INTEGER, hour_cap_override INTEGER, day_cap_override INTEGER, " +
                    "active_start_hour INTEGER, active_end_hour INTEGER, cookies_enc TEXT)"
            )
            db.execSQL(
                "CREATE TABLE history (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, order_id INTEGER, account TEXT, " +
                    "service_id INTEGER, action TEXT, url TEXT, reward REAL, status TEXT, error TEXT, created_at INTEGER)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 3) {
            // v2 -> v3 : cookies Instagram complets par compte (aucune donnee perdue).
            try { db.execSQL("ALTER TABLE accounts ADD COLUMN cookies_enc TEXT") } catch (e: Exception) { }
            if (oldVersion < 2) {
                // v1 -> v2 : ajout de colonnes, aucune donnee perdue.
                val cols = listOf(
                    "health_status TEXT", "health_detail TEXT", "health_until INTEGER",
                    "proxy_url TEXT", "delay_override INTEGER", "hour_cap_override INTEGER",
                    "day_cap_override INTEGER", "active_start_hour INTEGER", "active_end_hour INTEGER"
                )
                for (c in cols) {
                    try { db.execSQL("ALTER TABLE accounts ADD COLUMN $c") } catch (e: Exception) { }
                }
            }
            } else {
                db.execSQL("DROP TABLE IF EXISTS accounts")
                db.execSQL("DROP TABLE IF EXISTS history")
                onCreate(db)
            }
        }
    }
}
