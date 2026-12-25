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

    fun clearAllSecrets() {
        setToken("")
        val w = db.writableDatabase
        val cv = ContentValues()
        cv.putNull("sessionid_enc")
        w.update("accounts", cv, null, null)
    }

    // ------------------------------------------------------------ comptes

    fun upsertAccount(a: IgAccount) {
        // On ne ecrase jamais sessionid/enabled locaux avec une synchro distante vide.
        val existing = getAccount(a.username)
        if (existing != null) {
            if (a.sessionIdEnc.isEmpty()) a.sessionIdEnc = existing.sessionIdEnc
            a.enabled = existing.enabled
            if (a.waitUntil < existing.waitUntil) a.waitUntil = existing.waitUntil
            if (a.confirmState.isEmpty()) a.confirmState = existing.confirmState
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
            updatedAt = l("updated_at")
        )
    }

    private class DbHelper(context: Context) :
        SQLiteOpenHelper(context, "prworkerig.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE accounts (" +
                    "username TEXT PRIMARY KEY, country TEXT, sessionid_enc TEXT, enabled INTEGER, " +
                    "check_status TEXT, check_reason TEXT, confirm_state TEXT, " +
                    "followers INTEGER, posts INTEGER, tasks_completed INTEGER, earned_usd REAL, " +
                    "last_task_at TEXT, linked_at TEXT, " +
                    "like_hour_used INTEGER, like_hour_cap INTEGER, like_day_used INTEGER, like_day_cap INTEGER, " +
                    "follow_hour_used INTEGER, follow_hour_cap INTEGER, follow_day_used INTEGER, follow_day_cap INTEGER, " +
                    "wait_until INTEGER, updated_at INTEGER)"
            )
            db.execSQL(
                "CREATE TABLE history (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, order_id INTEGER, account TEXT, " +
                    "service_id INTEGER, action TEXT, url TEXT, reward REAL, status TEXT, error TEXT, created_at INTEGER)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS accounts")
            db.execSQL("DROP TABLE IF EXISTS history")
            onCreate(db)
        }
    }
}
