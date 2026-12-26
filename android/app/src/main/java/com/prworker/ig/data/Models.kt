package com.prworker.ig.data

/** Service Instagram récupéré via GET /services. */
data class IgService(
    val serviceId: Int,
    val name: String,
    val platform: String,
    val action: String, // like, follow, view...
    val reward: Double,
    val available: Int,
    val delay: Int
)

/** Compte Instagram lié (ou à lier) à la clé API. Base locale : SQLite. */
data class IgAccount(
    val username: String,
    var country: String = "",
    var sessionIdEnc: String = "",
    var cookiesEnc: String = "", // cookie Instagram complet (chiffre), capture apres connexion validee
    var enabled: Boolean = true,
    var checkStatus: String = "",      // none|pending|passed|failed|skipped
    var checkReason: String = "",
    var confirmState: String = "",     // none|waiting|checking|failed|confirmed
    var followers: Int = -1,
    var posts: Int = -1,
    var tasksCompleted: Int = 0,
    var earnedUsd: Double = 0.0,
    var lastTaskAt: String = "",
    var linkedAt: String = "",
    // Limites de rythme renvoyées par GET /accounts/limits
    var likeHourUsed: Int = 0,
    var likeHourCap: Int = 0,
    var likeDayUsed: Int = 0,
    var likeDayCap: Int = 0,
    var followHourUsed: Int = 0,
    var followHourCap: Int = 0,
    var followDayUsed: Int = 0,
    var followDayCap: Int = 0,
    var waitUntil: Long = 0L, // epoch ms : ne pas redemander avant
    var updatedAt: Long = 0L,
    // Sante detectee localement (classification d'erreurs, jamais inventee)
    var healthStatus: String = "",   // ok|limited|resting|checkpoint|banned|gone|session_expired|quality_failed
    var healthDetail: String = "",
    var healthUntil: Long = 0L,
    // Anti-ban par compte (vide/0/-1 = defauts globaux)
    var proxyUrl: String = "",
    var delayOverrideSec: Int = 0,
    var hourCapOverride: Int = 0,
    var dayCapOverride: Int = 0,
    var activeStartHour: Int = -1,
    var activeEndHour: Int = -1
) {
    fun ready(nowMs: Long): Boolean =
        enabled && username.isNotBlank() && waitUntil <= nowMs
}

/** Un ordre assigné par l'API (600 secondes pour l'exécuter). */
data class WorkOrder(
    val orderId: Long,
    val url: String,
    val account: String,
    val reward: Double,
    val serviceId: Int = 0,
    val action: String = "",
    val deadlineMs: Long = 0L,
    val confirmOnly: Boolean = false // like du post de confirmation, rien à reporter
)

/** Ligne d'historique locale (gains, échecs, on_check...). */
data class HistoryEntry(
    val id: Long,
    val orderId: Long,
    val account: String,
    val serviceId: Int,
    val action: String,
    val url: String,
    val reward: Double,
    val status: String, // taken|ok|on_check|ignored|cancelled|error
    val error: String,
    val createdAtMs: Long
)

/**
 * Normalisation officielle PR.SOCIAL :
 * minuscules, @ retiré, URL de profil -&gt; dernier segment.
 * Instagram : a-z 0-9 . _ , 30 caractères max.
 */
object UsernameNorm {
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (s.contains("/")) {
            val parts = s.trimEnd('/').split("/").filter { it.isNotBlank() }
            if (parts.isNotEmpty()) s = parts.last()
        }
        if (s.startsWith("@")) s = s.substring(1)
        s = s.lowercase()
        if (s.length !in 1..30) return null
        if (!s.matches(Regex("^[a-z0-9][a-z0-9._]*$"))) return null
        if (s.endsWith(".") || s.contains("..")) return null
        return s
    }

    fun normalizeLines(text: String): Pair<List<String>, List<String>> {
        val ok = LinkedHashSet<String>()
        val bad = ArrayList<String>()
        for (line in text.lines()) {
            val t = line.trim().trim(',').trim()
            if (t.isEmpty()) continue
            // Accepte aussi "user:pays" ou "user;FR" pour un collage CSV simple.
            val userPart = t.split(":", ";", ",").firstOrNull()?.trim().orEmpty()
            val n = normalize(userPart)
            if (n != null) ok.add(n) else bad.add(t)
        }
        return Pair(ok.toList(), bad)
    }

    /** Extrait un sessionid si l'utilisateur colle le cookie complet ou la seule valeur. */
    fun extractSessionId(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val t = raw.trim()
        val m = Regex("sessionid=([^;\\s]+)").find(t)
        if (m != null) return m.groupValues[1].trim()
        return t.lines().firstOrNull()?.trim().orEmpty()
    }
}

fun formatUsd(v: Double): String = String.format(java.util.Locale.US, "$%.4f", v)

fun formatCountdown(msLeft: Long): String {
    val s = (msLeft / 1000L).coerceAtLeast(0L)
    val m = s / 60L
    val sec = s % 60L
    return if (m > 0) "%d:%02d".format(m, sec) else "%ds".format(sec)
}
