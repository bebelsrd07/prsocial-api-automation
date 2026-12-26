package com.prworker.ig.worker

import android.webkit.CookieManager
import com.prworker.ig.data.Store

/**
 * Cookies Instagram par compte.
 *
 * Inspire du fonctionnement de la reference ("SocialBot") : chaque profil garde
 * sa propre session Instagram complete, pas seulement le sessionid. Notre moteur
 * API reste l'API officielle PR.SOCIAL avec la cle de l'utilisateur ; seule la
 * session Instagram est conservee integralement (sessionid, csrftoken,
 * ds_user_id...) puis restauree avant chaque tache du compte.
 *
 * Limite honnete : le CookieManager Android est partage par toute l'app, donc
 * la restauration ecrase les cookies instagram.com du compte courant. Les
 * cookies PR.SOCIAL ne sont jamais touches.
 */
object IgCookies {

    private const val IG = "https://www.instagram.com"

    /**
     * Ecrit la session complete du compte dans le CookieManager.
     * Repli propre sur sessionid seul si aucun cookie complet n'a ete capture.
     */
    fun apply(store: Store, username: String) {
        try {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            val full = store.getCookiesPlain(username)
            if (full.isNotBlank()) {
                for (part in full.split(";")) {
                    val p = part.trim()
                    if (p.contains("=")) {
                        cm.setCookie(IG, "$p; path=/; domain=.instagram.com")
                    }
                }
                // S'assurer que le sessionid capture correspond bien a ce compte.
                val sid = store.getSessionPlain(username)
                if (sid.isNotBlank()) {
                    cm.setCookie(IG, "sessionid=$sid; path=/; domain=.instagram.com")
                }
                cm.flush()
                return
            }
            val sessionId = store.getSessionPlain(username)
            if (sessionId.isNotBlank()) {
                cm.setCookie(IG, "sessionid=$sessionId; path=/; domain=.instagram.com")
                val dsUser = sessionId.substringBefore("%3A").substringBefore(":")
                if (dsUser.length in 5..20 && dsUser.all { it.isDigit() }) {
                    cm.setCookie(IG, "ds_user_id=$dsUser; path=/; domain=.instagram.com")
                }
                cm.flush()
            }
        } catch (e: Exception) { }
    }

    /**
     * Capture le cookie Instagram courant pour ce compte (appele apres une page
     * Instagram chargee avec la bonne session). Ne fait rien si le cookie ne
     * contient pas de sessionid.
     */
    fun capture(store: Store, username: String): Boolean {
        return try {
            val cookie = CookieManager.getInstance().getCookie(IG) ?: ""
            if (cookie.contains("sessionid=")) {
                store.setCookies(username, cookie)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            false
        }
    }
}
