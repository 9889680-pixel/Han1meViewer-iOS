package com.yenaly.han1meviewer.shared.auth

import com.yenaly.han1meviewer.shared.auth.LoginSessionMarker.hasConfirmedLogin
import com.yenaly.han1meviewer.shared.model.DomainError
import com.yenaly.han1meviewer.shared.model.DomainException
import com.yenaly.han1meviewer.shared.model.SessionCookie
import com.yenaly.han1meviewer.shared.repository.HomeRepository
import com.yenaly.han1meviewer.shared.session.SessionStore
import com.yenaly.han1meviewer.shared.session.matchesDomain
import com.yenaly.han1meviewer.shared.util.currentEpochMillis
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class WebLoginFeature(
    private val sessionStore: SessionStore,
    private val homeRepository: HomeRepository,
    private val onSessionCleared: () -> Unit = {},
    private val siteDomain: String = "hanime1.me",
    private val captureUserIdToken: () -> Any = { Unit },
    private val onUserIdResolved: (String, Any) -> Unit = { _, _ -> },
    // Sites whose home page carries no user id cannot verify a session the
    // Hanime1 way; for them a web-login the user confirmed (done button or
    // detected logout/account UI) is trusted as-is.
    private val verifyViaHomeUserId: Boolean = true,
    // Extra hosts whose cookies belong to this site's login (e.g. a
    // mobile login host while the API base is the www host). Import and
    // logout cover these in addition to [siteDomain].
    private val additionalLoginDomains: List<String> = emptyList(),
) {
    @Throws(Exception::class)
    suspend fun importCookieHeader(cookieHeader: String, domain: String): AuthSnapshot {
        val cookies = parseCookieHeader(cookieHeader, domain)
        sessionStore.saveCookies(cookies)

        val snapshot = try {
            verifyCurrentSession()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            // Do not clear session on transient parse failures.
            throw error
        }
        if (!snapshot.isLoggedIn) {
            throw DomainException(DomainError.Auth("Imported cookies did not produce a valid session."))
        }
        return snapshot
    }

    @Throws(Exception::class)
    suspend fun importConfirmedLoginCookieHeader(cookieHeader: String, domain: String): AuthSnapshot {
        return importConfirmedLoginCookies(parseCookieHeader(cookieHeader, domain))
    }

    @Throws(Exception::class)
    suspend fun importConfirmedLoginCookiesJson(
        cookieJson: String,
        fallbackDomain: String,
        trustConfirmation: Boolean = false,
    ): AuthSnapshot {
        val cookies = Json.decodeFromString<List<WebCookiePayload>>(cookieJson)
            .mapNotNull { it.toSessionCookie(fallbackDomain) }
        return importConfirmedLoginCookies(cookies, trustConfirmation)
    }

    private suspend fun importConfirmedLoginCookies(cookies: List<SessionCookie>, trustConfirmation: Boolean = false): AuthSnapshot {
        val now = currentEpochMillis()
        val matching = cookies.filter { cookie ->
            cookie.matchesDomain(siteDomain) ||
                additionalLoginDomains.any { cookie.matchesDomain(it) }
        }
        val freshClearance = matching
            .filter {
                it.name == "cf_clearance" &&
                    it.value.isNotBlank() &&
                    (it.expiresAtEpochMillis == null || it.expiresAtEpochMillis > now)
            }
            .lastOrNull()
        val normalizedCookies = buildList {
            matching.forEach { cookie ->
                if (cookie.name != "cf_clearance") {
                    add(cookie)
                }
            }
            if (freshClearance != null) {
                add(freshClearance.copy(domain = siteDomain))
            }
        }
        sessionStore.clearLoginCookies(siteDomain)
        for (domain in additionalLoginDomains) {
            sessionStore.clearLoginCookies(domain)
        }
        if (freshClearance != null) {
            sessionStore.clearCookiesByName(siteDomain, "cf_clearance")
        }
        sessionStore.saveCookies(normalizedCookies)
        val snapshot = try {
            verifyCurrentSession()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error.shouldClearSession()) {
                clearSession()
            }
            throw error
        }
        if (!snapshot.isLoggedIn) {
            if (!verifyViaHomeUserId && trustConfirmation && normalizedCookies.isNotEmpty()) {
                sessionStore.saveCookies(listOf(LoginSessionMarker.cookie(siteDomain)))
                return AuthSnapshot(
                    isLoggedIn = true,
                    message = "Web login confirmed",
                    username = snapshot.username,
                    avatarUrl = snapshot.avatarUrl,
                )
            }
            if (!verifyViaHomeUserId) {
                // Unconfirmed auto-import attempt on a site that cannot be
                // verified via home user id: keep the cookies, just report
                // not-logged-in yet instead of wiping the session.
                return snapshot
            }
            clearSession()
            return snapshot
        }
        sessionStore.saveCookies(
            listOf(LoginSessionMarker.cookie(siteDomain))
        )

        return AuthSnapshot(
            isLoggedIn = true,
            message = "Web login confirmed",
            username = snapshot.username,
            avatarUrl = snapshot.avatarUrl,
        )
    }

    @Throws(Exception::class)
    suspend fun currentSessionSnapshot(): AuthSnapshot {
        if (!sessionStore.loadCookies().hasLoginSession()) {
            return AuthSnapshot(
                isLoggedIn = false,
                message = "No login session found",
                username = null,
            )
        }

        if (!verifyViaHomeUserId) {
            return AuthSnapshot(
                isLoggedIn = true,
                message = "Web login confirmed",
                username = null,
            )
        }
        return try {
            val snapshot = verifyCurrentSession()
            if (!snapshot.isLoggedIn) {
                clearSession()
            }
            snapshot
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error.shouldClearSession()) {
                clearSession()
                return AuthSnapshot(
                    isLoggedIn = false,
                    message = error.message ?: "Login session expired",
                    username = null,
                )
            }
            // Rethrow transient / Cloudflare / IP-block errors so callers can
            // trigger challenge recovery or preserve cached account UI.
            throw error
        }
    }

    @Throws(Exception::class)
    suspend fun logout(): AuthSnapshot {
        clearSession()
        return AuthSnapshot(
            isLoggedIn = false,
            message = "Logged out",
            username = null,
        )
    }

    private fun List<SessionCookie>.hasLoginSession(): Boolean {
        return hasConfirmedLogin(siteDomain)
    }

    private suspend fun verifyCurrentSession(): AuthSnapshot {
        val userIdToken = captureUserIdToken()
        val homePage = homeRepository.getHomePage(requireSession = true)
        val userId = homePage.userId?.takeIf { it.isNotBlank() }
        val isLoggedIn = userId != null
        if (userId != null) {
            onUserIdResolved(userId, userIdToken)
        }
        return AuthSnapshot(
            isLoggedIn = isLoggedIn,
            message = if (isLoggedIn) {
                "Login session verified"
            } else {
                "Login session expired"
            },
            username = homePage.username,
            avatarUrl = homePage.avatarUrl,
        )
    }

    private suspend fun clearSession() {
        sessionStore.clearLoginCookies(siteDomain)
        for (domain in additionalLoginDomains) {
            sessionStore.clearLoginCookies(domain)
        }
        onSessionCleared()
    }

    private fun Exception.shouldClearSession(): Boolean {
        val domainError = (this as? DomainException)?.error ?: return false
        return when (domainError) {
            is DomainError.Auth -> true
            is DomainError.Network -> domainError.statusCode == 401
            is DomainError.CloudflareBlocked,
            is DomainError.IpBlocked,
            is DomainError.Parse,
            is DomainError.Unknown -> false
        }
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

}

@Serializable
internal data class WebCookiePayload(
    val name: String,
    val value: String,
    val domain: String? = null,
    val path: String? = null,
    val expiresAtEpochMillis: Long? = null,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
) {
    fun toSessionCookie(fallbackDomain: String): SessionCookie? {
        val trimmedName = name.trim()
        val trimmedValue = value.trim()
        if (trimmedName.isBlank() || trimmedValue.isBlank()) {
            return null
        }
        return SessionCookie(
            name = trimmedName,
            value = trimmedValue,
            domain = domain?.takeIf { it.isNotBlank() } ?: fallbackDomain,
            path = path?.takeIf { it.isNotBlank() } ?: "/",
            expiresAtEpochMillis = expiresAtEpochMillis,
            secure = secure,
            httpOnly = httpOnly,
        )
    }
}

@Serializable
data class AuthSnapshot(
    val isLoggedIn: Boolean,
    val message: String,
    val username: String?,
    val avatarUrl: String? = null,
)
