package com.prworker.ig.api

import com.prworker.ig.data.IgAccount
import com.prworker.ig.data.IgService
import com.prworker.ig.data.WorkOrder
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** Erreur metier PR.SOCIAL. L'API renvoie HTTP 200 + {"error": "..."} : il faut lire le champ error. */
class ApiException(
    val code: String,
    val retryAfterSec: Int = 0,
    val raw: String = ""
) : Exception("[$code] retry_after=${retryAfterSec}s $raw")

data class BatchResult(
    val orders: List<WorkOrder>,
    val skipped: JSONArray?,
    val raw: JSONObject
)

/**
 * Client officiel PR.SOCIAL Worker API v1.
 * Base : https://api.pr.social/api/v1 - tous les appels (sauf /health) portent api_token en query.
 * Aucune dependance externe : HttpURLConnection + org.json du framework.
 */
class PrSocialApi(private val tokenProvider: () -> String) {

    companion object {
        const val BASE = "https://api.pr.social/api/v1"
        const val USER_AGENT = "PR-Worker-IG-Android/1.0.0 (Android 9; Moto Z3 Play)"
    }

    private fun request(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        auth: Boolean = true
    ): JSONObject {
        val params = ArrayList<Pair<String, String>>()
        if (auth) {
            val token = tokenProvider().trim()
            if (token.isEmpty()) throw ApiException("api_token_missing", 0, "Ajoute ta cle prsa_ dans Reglages.")
            params.add(Pair("api_token", token))
        }
        for ((k, v) in query) params.add(Pair(k, v))

        val qs = params.joinToString("&") {
            URLEncoder.encode(it.first, "UTF-8") + "=" + URLEncoder.encode(it.second, "UTF-8")
        }
        val urlObj = URL(if (qs.isEmpty()) "$BASE$path" else "$BASE$path?$qs")
        val conn = urlObj.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream == null) "" else BufferedReader(
                InputStreamReader(stream, StandardCharsets.UTF_8)
            ).use { it.readText() }

            val json: JSONObject = try {
                if (text.isBlank()) JSONObject() else JSONObject(text)
            } catch (e: Exception) {
                throw ApiException("server_error", 30, "Reponse non-JSON ($code) : ${text.take(200)}")
            }
            if (json.has("error") && !json.isNull("error")) {
                val errCode = json.optString("error", "unknown")
                val retry = json.optInt("retry_after", 0)
                throw ApiException(errCode, retry, text.take(300))
            }
            if (code == 429) {
                val retry = conn.getHeaderField("Retry-After")?.toIntOrNull() ?: 60
                throw ApiException("flood", retry, text.take(300))
            }
            if (code !in 200..299) {
                throw ApiException("server_error", 30, "HTTP $code : ${text.take(200)}")
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------------ sante / services

    fun health(): JSONObject = request("GET", "/health", auth = false)

    fun services(): List<IgService> {
        val json = request("GET", "/services")
        val arr = json.optJSONArray("services") ?: return emptyList()
        val out = ArrayList<IgService>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                IgService(
                    serviceId = o.optInt("service_id", 0),
                    name = o.optString("name", "Service " + o.optInt("service_id", 0)),
                    platform = o.optString("platform", ""),
                    action = o.optString("action", ""),
                    reward = o.optDouble("reward", 0.0),
                    available = o.optInt("available", 0),
                    delay = o.optInt("delay", 15)
                )
            )
        }
        return out
    }

    fun instagramServices(): List<IgService> =
        services().filter { it.platform.equals("instagram", ignoreCase = true) }

    // ------------------------------------------------------------------ comptes

    /** POST /accounts/add : lie jusqu'a 1000 usernames par appel (plafond actif : 500 par defaut). */
    fun addAccounts(usernames: List<String>, country: String): JSONObject {
        val arr = JSONArray()
        for (u in usernames) {
            if (country.isBlank()) {
                arr.put(u)
            } else {
                val o = JSONObject()
                o.put("username", u)
                o.put("country", country.uppercase())
                arr.put(o)
            }
        }
        val body = JSONObject()
        body.put("platform", "instagram")
        body.put("usernames", arr)
        return request("POST", "/accounts/add", body = body)
    }

    fun unlinkAccounts(usernames: List<String>): JSONObject {
        val arr = JSONArray()
        for (u in usernames) arr.put(u)
        val body = JSONObject()
        body.put("platform", "instagram")
        body.put("usernames", arr)
        return request("POST", "/accounts/unlink", body = body)
    }

    /** GET /accounts : page de 1..500. Renvoie (total, comptes actifs). */
    fun listAccounts(page: Int, limit: Int): Pair<Int, List<IgAccount>> {
        val json = request(
            "GET", "/accounts",
            mapOf("platform" to "instagram", "page" to page.toString(), "limit" to limit.toString())
        )
        val total = json.optInt("total", 0)
        val arr = json.optJSONArray("accounts") ?: return Pair(total, emptyList())
        val out = ArrayList<IgAccount>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!o.optString("status", "active").equals("active", ignoreCase = true)) continue
            val a = IgAccount(username = o.optString("username", ""))
            if (a.username.isBlank()) continue
            a.checkStatus = o.optString("check_status", "")
            a.checkReason = if (o.isNull("check_reason")) "" else o.optString("check_reason", "")
            a.followers = if (o.isNull("followers")) -1 else o.optInt("followers", -1)
            a.posts = if (o.isNull("posts")) -1 else o.optInt("posts", -1)
            a.tasksCompleted = o.optInt("tasks_completed", 0)
            a.lastTaskAt = o.optString("last_task_at", "")
            a.linkedAt = o.optString("linked_at", "")
            out.add(a)
        }
        return Pair(total, out)
    }

    /** GET /accounts/confirm : etat de confirmation. post=1 demande un post PR.SOCIAL a liker. */
    fun confirm(usernames: List<String>, post: Boolean, fresh: Boolean = false): JSONObject {
        val q = mutableMapOf<String, String>()
        if (usernames.isNotEmpty()) q["usernames"] = usernames.joinToString(",")
        if (post) q["post"] = "1"
        if (fresh) q["fresh"] = "1"
        return request("GET", "/accounts/confirm", q)
    }

    /** GET /accounts/limits : rythme like/follow par compte (heure, jour, attente). */
    fun limits(usernames: List<String>, page: Int): List<IgAccount> {
        val q = mutableMapOf<String, String>()
        if (usernames.isNotEmpty()) q["usernames"] = usernames.joinToString(",") else q["page"] = page.toString()
        val json = request("GET", "/accounts/limits", q)
        val arr = json.optJSONArray("accounts") ?: return emptyList()
        val out = ArrayList<IgAccount>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val a = IgAccount(username = o.optString("username", ""))
            if (a.username.isBlank()) continue
            parsePace(o.optJSONObject("like"), a, true)
            parsePace(o.optJSONObject("follow"), a, false)
            out.add(a)
        }
        return out
    }

    private fun parsePace(pace: JSONObject?, a: IgAccount, isLike: Boolean) {
        if (pace == null) return
        val hour = pace.optJSONObject("hour")
        val day = pace.optJSONObject("day")
        val waitSec = pace.optInt("wait", 0)
        if (isLike) {
            a.likeHourUsed = hour?.optInt("used", 0) ?: 0
            a.likeHourCap = hour?.optInt("cap", 0) ?: 0
            a.likeDayUsed = day?.optInt("used", 0) ?: 0
            a.likeDayCap = day?.optInt("cap", 0) ?: 0
        } else {
            a.followHourUsed = hour?.optInt("used", 0) ?: 0
            a.followHourCap = hour?.optInt("cap", 0) ?: 0
            a.followDayUsed = day?.optInt("used", 0) ?: 0
            a.followDayCap = day?.optInt("cap", 0) ?: 0
        }
        if (waitSec > 0) {
            val until = System.currentTimeMillis() + waitSec * 1000L
            if (until > a.waitUntil) a.waitUntil = until
        }
    }

    // ------------------------------------------------------------------ ordres (single)

    fun getOrder(serviceId: Int, account: String): WorkOrder {
        val json = request(
            "GET", "/getOrder",
            mapOf("service_id" to serviceId.toString(), "account_identity" to account)
        )
        val r = json.optJSONObject("response") ?: throw ApiException("server_error", 0, json.toString())
        return WorkOrder(
            orderId = r.optLong("id", 0L),
            url = r.optString("url", ""),
            account = account,
            reward = r.optDouble("reward", 0.0),
            serviceId = serviceId,
            action = r.optString("action", ""),
            deadlineMs = System.currentTimeMillis() + 600_000L
        )
    }

    fun check(orderId: Long, account: String): JSONObject = request(
        "GET", "/check",
        mapOf("order_id" to orderId.toString(), "account_identity" to account)
    )

    fun ignore(orderId: Long, account: String): JSONObject = request(
        "GET", "/ignore",
        mapOf("order_id" to orderId.toString(), "account_identity" to account)
    )

    fun cancel(orderId: Long, account: String): JSONObject = request(
        "GET", "/cancel",
        mapOf("order_id" to orderId.toString(), "account_identity" to account)
    )

    // ------------------------------------------------------------------ ordres (batch)

    /** POST /getOrders : jusqu'a 200 ordres par appel, un par compte libre. */
    fun getOrders(serviceId: Int, count: Int): BatchResult {
        val body = JSONObject()
        body.put("service_id", serviceId)
        body.put("count", count.coerceIn(1, 200))
        val json = request("POST", "/getOrders", body = body)
        val arr = json.optJSONArray("orders") ?: JSONArray()
        val out = ArrayList<WorkOrder>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                WorkOrder(
                    orderId = o.optLong("order_id", 0L),
                    url = o.optString("url", ""),
                    account = o.optString("account", ""),
                    reward = o.optDouble("reward", 0.0),
                    serviceId = serviceId,
                    action = o.optString("action", json.optString("action", "")),
                    deadlineMs = System.currentTimeMillis() + 600_000L
                )
            )
        }
        val skipped = if (json.has("skipped") && !json.isNull("skipped")) json.optJSONArray("skipped") else null
        return BatchResult(out, skipped, json)
    }

    /** POST /report : jusqu'a 500 confirmations par appel. Items : {order_id, account}. */
    fun report(pairs: List<Pair<Long, String>>): JSONObject {
        val arr = JSONArray()
        for (p in pairs) {
            val o = JSONObject()
            o.put("order_id", p.first)
            o.put("account", p.second)
            arr.put(o)
        }
        val body = JSONObject()
        body.put("reports", arr)
        return request("POST", "/report", body = body)
    }
}

fun ApiException.friendly(): String {
    val wait = if (retryAfterSec > 0) " (attends ${retryAfterSec}s)" else ""
    val explique = when (code) {
        "api_token_invalid", "api_token_missing" -> "Cle API invalide ou absente : verifie ta cle prsa_ dans Reglages."
        "empty" -> "Aucun ordre libre pour ce service maintenant."
        "flood" -> "Trop rapide (limite API) : respecte retry_after, ne reessaie pas tout de suite."
        "account_limit" -> "Ce compte a depasse son rythme (pace/heure/jour)."
        "account_paused" -> "Ce compte se repose apres plusieurs actions non vues."
        "account_not_confirmed" -> "Compte pas encore confirme : son 1er like est l'examen."
        "account_check_pending" -> "Verification qualite du profil en cours."
        "account_check_failed" -> "Profil refuse par le controle qualite (public, avatar, posts, abonnes...)."
        "account_not_linked" -> "Compte non lie a ta cle : lie-le dans l'onglet Comptes."
        "order_not_taken" -> "Assignation expiree (600s) ou deja terminee/liberee."
        "service_unavailable" -> "API en maintenance : reessaie plus tard, les ordres sont en securite."
        "platform_not_allowed" -> "Ta cle n'est pas ouverte a Instagram : demande a PR.SOCIAL via Support (ticket API key)."
        else -> ""
    }
    return "$code$wait" + (if (explique.isNotEmpty()) "\n$explique" else "")
}
