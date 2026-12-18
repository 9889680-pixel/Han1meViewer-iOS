package com.yenaly.han1meviewer.shared.auth

import com.yenaly.han1meviewer.shared.model.SessionCookie
import com.yenaly.han1meviewer.shared.session.SessionStore
import com.yenaly.han1meviewer.shared.session.matchesDomain
import com.yenaly.han1meviewer.shared.util.currentEpochMillis
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class CloudflareFeature(
    private val sessionStore: SessionStore,
) {
    @Throws(Exception::class)
    suspend fun importChallengeCookieHeader(cookieHeader: String, domain: String): CloudflareChallengeSnapshot {
        val normalizedDomain = domain.normalizedHost()
        val siteCookies = parseCookieHeader(cookieHeader, normalizedDomain)
            .let { selectSiteCookies(it, normalizedDomain) }
        return persistSiteCookies(siteCookies, normalizedDomain)
    }

    @Throws(Exception::class)
    suspend fun importChallengeCookiesJson(cookieJson: String, fallbackDomain: String): CloudflareChallengeSnapshot {
        val normalizedDomain = fallbackDomain.normalizedHost()
        val siteCookies = Json.decodeFromString<List<WebCookiePayload>>(cookieJson)
            .mapNotNull { it.toSessionCookie(normalizedDomain) }
            .let { selectSiteCookies(it, normalizedDomain) }
        return persistSiteCookies(siteCookies, normalizedDomain)
    }

    private suspend fun persistSiteCookies(
        siteCookies: List<SessionCookie>,
        normalizedDomain: String,
    ): CloudflareChallengeSnapshot {
        if (normalizedDomain.isEmpty() || siteCookies.isEmpty()) {
            return CloudflareChallengeSnapshot(
                hasClearance = false,
                importedCookieCount = 0,
            )
        }
        // cf_clearance is not required: completion is decided by the
        // WebView reaching real content, and several sites never
        // issue a clearance cookie on the verified path (AVToday,
        // MissAV, 91Porn, Pornhub, Tangxin, Tangtoutiao). Whatever
        // site cookies exist are synced; hasClearance reports that
        // a usable cookie set was imported.
        val clearance = siteCookies.firstOrNull { it.name == CLOUDFLARE_CLEARANCE_COOKIE }
        if (clearance != null) {
            // Clear any prior cf_clearance for this host (whether
            // stored as ".host" or "host") so an older host-only
            // cookie cannot shadow the freshly imported one.
            sessionStore.clearCookiesByName(normalizedDomain, CLOUDFLARE_CLEARANCE_COOKIE)
        }
        // Save every site cookie the WebView holds (Cloudflare bot
        // management cookies and any site gate cookie travel with the
        // clearance; clearance alone can be re-challenged natively),
        // but never overwrite an existing non-Cloudflare cookie, so
        // the app's login/CSRF session survives verification.
        val existingKeys = sessionStore.loadCookies()
            .map { it.name to it.domain.removePrefix(".").lowercase() }
            .toSet()
        val toSave = siteCookies.filter { cookie ->
            cookie.name == CLOUDFLARE_CLEARANCE_COOKIE ||
                cookie.name.startsWith("cf_") ||
                cookie.name.startsWith("__cf") ||
                cookie.name.startsWith("_cf") ||
                (cookie.name to cookie.domain.removePrefix(".").lowercase()) !in existingKeys
        }
        sessionStore.saveCookies(toSave)

        return CloudflareChallengeSnapshot(
            hasClearance = toSave.isNotEmpty(),
            importedCookieCount = toSave.size,
        )
    }

    /**
     * All unexpired cookies for the challenged site, counting the
     * root host and its www sibling as one site. The clearance
     * cookie is normalized onto the challenged host (newest wins);
     * other cookies keep their own domain/path.
     */
    private fun selectSiteCookies(
        cookies: List<SessionCookie>,
        normalizedDomain: String,
    ): List<SessionCookie> {
        if (normalizedDomain.isEmpty()) return emptyList()
        val now = currentEpochMillis()
        val siteCookies = cookies.filter { cookie ->
            cookie.value.isNotBlank() &&
                cookie.name != LoginSessionMarker.cookieName &&
                cookie.isSiteCookie(normalizedDomain) &&
                (cookie.expiresAtEpochMillis == null || cookie.expiresAtEpochMillis > now)
        }
        val clearance = siteCookies
            .filter { it.name == CLOUDFLARE_CLEARANCE_COOKIE }
            .maxByOrNull { it.expiresAtEpochMillis ?: Long.MAX_VALUE }
        val others = siteCookies
            .filter { it.name != CLOUDFLARE_CLEARANCE_COOKIE }
            .groupBy { Triple(it.name, it.domain.removePrefix(".").lowercase(), it.path) }
            .values
            .map { group -> group.maxByOrNull { it.expiresAtEpochMillis ?: Long.MAX_VALUE }!! }
        // No clearance cookie is fine (see persistSiteCookies).
        return listOfNotNull(
            clearance?.copy(
                domain = normalizedDomain,
                path = clearance.path.ifBlank { "/" },
            )
        ) + others
    }

    private fun SessionCookie.isSiteCookie(normalizedDomain: String): Boolean {
        if (matchesDomain(normalizedDomain)) return true
        val cookieHost = domain.removePrefix(".").lowercase()
        fun stripWww(host: String) = host.removePrefix("www.")
        return stripWww(cookieHost) == stripWww(normalizedDomain)
    }

    private fun parseCookieHeader(cookieHeader: String, domain: String): List<SessionCookie> {
        return cookieHeader.split(";")
            .mapNotNull { rawCookie ->
                val parts = rawCookie.trim().split("=", limit = 2)
                val name = parts.getOrNull(0)?.trim().orEmpty()
                val value = parts.getOrNull(1)?.trim().orEmpty()
                if (name.isBlank() || value.isBlank()) {
                    null
                } else {
                    SessionCookie(
                        name = name,
                        value = value,
                        domain = domain,
                        secure = true,
                    )
                }
            }
    }

    private fun String.normalizedHost(): String = trim().removePrefix(".").lowercase()

    private companion object {
        const val CLOUDFLARE_CLEARANCE_COOKIE = "cf_clearance"
    }
}

@Serializable
data class CloudflareChallengeSnapshot(
    val hasClearance: Boolean,
    val importedCookieCount: Int,
)
