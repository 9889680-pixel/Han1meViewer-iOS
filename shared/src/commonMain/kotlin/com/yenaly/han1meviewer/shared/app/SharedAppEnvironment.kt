package com.yenaly.han1meviewer.shared.app

import com.yenaly.han1meviewer.shared.auth.CloudflareFeature
import com.yenaly.han1meviewer.shared.auth.LoginSessionMarker.hasConfirmedLogin
import com.yenaly.han1meviewer.shared.auth.WebLoginFeature
import com.yenaly.han1meviewer.shared.comment.CommentFeature
import com.yenaly.han1meviewer.shared.db.DatabaseDriverFactory
import com.yenaly.han1meviewer.shared.db.createDatabase
import com.yenaly.han1meviewer.shared.following.FollowingFeature
import com.yenaly.han1meviewer.shared.history.WatchHistoryFeature
import com.yenaly.han1meviewer.shared.history.WatchHistoryStore
import com.yenaly.han1meviewer.shared.history.OnlineWatchHistoryFeature
import com.yenaly.han1meviewer.shared.download.DownloadStore
import com.yenaly.han1meviewer.shared.home.HomeFeature
import com.yenaly.han1meviewer.shared.network.createHan1meHttpClient
import com.yenaly.han1meviewer.shared.parser.KsoupHtmlParser
import com.yenaly.han1meviewer.shared.repository.HanimeNetworkDefaults
import com.yenaly.han1meviewer.shared.session.CookieHeaderProvider
import com.yenaly.han1meviewer.shared.session.KtorCookieBridge
import com.yenaly.han1meviewer.shared.repository.KtorFollowingRepository
import com.yenaly.han1meviewer.shared.repository.KtorCommentRepository
import com.yenaly.han1meviewer.shared.repository.KtorHomeRepository
import com.yenaly.han1meviewer.shared.repository.KtorOnlineWatchHistoryRepository
import com.yenaly.han1meviewer.shared.repository.KtorSearchRepository
import com.yenaly.han1meviewer.shared.repository.KtorUserPlaylistRepository
import com.yenaly.han1meviewer.shared.repository.KtorUserVideoListRepository
import com.yenaly.han1meviewer.shared.repository.KtorVideoRepository
import com.yenaly.han1meviewer.shared.search.SearchFeature
import com.yenaly.han1meviewer.shared.search.SearchHistoryStore
import com.yenaly.han1meviewer.shared.session.SessionStore
import com.yenaly.han1meviewer.shared.session.SqlDelightSessionStore
import com.yenaly.han1meviewer.shared.model.UserVideoListType
import com.yenaly.han1meviewer.shared.preferences.PreferencesStorage
import com.yenaly.han1meviewer.shared.preferences.PreferencesStore
import com.yenaly.han1meviewer.shared.playlist.UserPlaylistFeature
import com.yenaly.han1meviewer.shared.userlist.PlaylistVideoListFeature
import com.yenaly.han1meviewer.shared.userlist.UserVideoListFeature
import com.yenaly.han1meviewer.shared.video.VideoFeature
import com.yenaly.han1meviewer.shared.site.SiteId
import com.yenaly.han1meviewer.shared.site.SiteRepositories
import com.yenaly.han1meviewer.shared.site.pornhub.PornhubSiteRepository
import com.yenaly.han1meviewer.shared.site.tangxin.TangxinSiteRepository
import com.yenaly.han1meviewer.shared.site.porn91.Porn91SiteRepository
import com.yenaly.han1meviewer.shared.site.avtoday.AvTodaySiteRepository
import com.yenaly.han1meviewer.shared.site.jable.JableSiteRepository
import com.yenaly.han1meviewer.shared.site.tangtoutiao.TangtoutiaoSiteRepository
import com.yenaly.han1meviewer.shared.site.missav.MissAvSiteRepository
import com.yenaly.han1meviewer.shared.site.tangxin2.Tangxin2SiteRepository
import com.yenaly.han1meviewer.shared.site.asmrhoney.AsmrHoneySiteRepository
import com.yenaly.han1meviewer.shared.repository.CommentRepository
import com.yenaly.han1meviewer.shared.repository.FollowingRepository
import com.yenaly.han1meviewer.shared.repository.HomeRepository
import com.yenaly.han1meviewer.shared.repository.OnlineWatchHistoryRepository
import com.yenaly.han1meviewer.shared.repository.SearchRepository
import com.yenaly.han1meviewer.shared.repository.UserPlaylistRepository
import com.yenaly.han1meviewer.shared.repository.UserVideoListRepository
import com.yenaly.han1meviewer.shared.repository.VideoRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.ktor.http.Url
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalAtomicApi::class)
class SharedAppEnvironment(
    driverFactory: DatabaseDriverFactory,
    preferencesStorage: PreferencesStorage,
    baseUrl: String = "https://hanime1.me",
    homeUrl: String = baseUrl,
    siteIdRawValue: String = SiteId.Hanime1.rawValue,
) {
    val siteId: SiteId = SiteId.fromRawValue(siteIdRawValue)
    private val siteDomain = Url(baseUrl).host
    private val database = createDatabase(driverFactory)
    val preferencesStore = PreferencesStore(preferencesStorage)
    private val sessionStore: SessionStore = SqlDelightSessionStore(database)
    private val watchHistoryStore = WatchHistoryStore(database, siteId.rawValue)
    private val downloadStore = DownloadStore(database, siteId.rawValue)
    private val searchHistoryStore = SearchHistoryStore(database, siteId.rawValue)

    private val videoLanguageProvider: () -> String = { preferencesStore.videoLanguage.get() }
    private val sharedCookieBridge = KtorCookieBridge(sessionStore, videoLanguageProvider)
    private val httpClient = createHan1meHttpClient(
        saveCookies = sharedCookieBridge::saveResponseCookies,
    )
    private val siteParser = KsoupHtmlParser(baseUrl, preferencesStore.useBackupMediaCdn::get)
    private val homeParser = if (homeUrl == baseUrl) siteParser else {
        KsoupHtmlParser(homeUrl, preferencesStore.useBackupMediaCdn::get)
    }

    // Non-Hanime1 sites share one content repository adapted to the same
    // repository interfaces, so every feature screen works unchanged.
    // Cookies are stored per domain and local stores are namespaced per
    // site, so logins and history never mix across sites.
    private val isHanimeFamily: Boolean = siteId == SiteId.Hanime1

    private val siteRepositories: SiteRepositories? = when (siteId) {
        SiteId.Hanime1 -> null
        SiteId.Pornhub -> SiteRepositories(PornhubSiteRepository(sessionStore, baseUrl, httpClient))
        SiteId.Tangxin -> SiteRepositories(
            TangxinSiteRepository(sessionStore, baseUrl, httpClient, preferencesStore = preferencesStore)
        )
        SiteId.TangxinVlog -> SiteRepositories(
            TangxinSiteRepository(
                sessionStore, baseUrl, httpClient,
                vlogOnly = true, preferencesStore = preferencesStore,
            )
        )
        SiteId.Porn91 -> SiteRepositories(Porn91SiteRepository(sessionStore, baseUrl, httpClient))
        SiteId.AvToday -> SiteRepositories(AvTodaySiteRepository(sessionStore, baseUrl, httpClient))
        SiteId.Jable -> SiteRepositories(JableSiteRepository(sessionStore, baseUrl, httpClient))
        SiteId.Tangtoutiao -> SiteRepositories(TangtoutiaoSiteRepository(sessionStore, baseUrl, httpClient))
        SiteId.MissAv -> SiteRepositories(MissAvSiteRepository(sessionStore, baseUrl, httpClient))
        SiteId.Tangxin2 -> SiteRepositories(Tangxin2SiteRepository(sessionStore, baseUrl, httpClient))
        SiteId.AsmrHoney -> SiteRepositories(AsmrHoneySiteRepository(sessionStore, baseUrl, httpClient))
    }

    private val homeRepository: HomeRepository = siteRepositories ?: KtorHomeRepository(
        sessionStore, baseUrl = homeUrl, client = httpClient,
        parser = homeParser, videoLanguageProvider = videoLanguageProvider,
    )
    private val followingRepository: FollowingRepository = siteRepositories ?: KtorFollowingRepository(
        sessionStore, baseUrl = baseUrl, client = httpClient,
        parser = siteParser, videoLanguageProvider = videoLanguageProvider,
    )
    private val searchRepository: SearchRepository = siteRepositories ?: KtorSearchRepository(
        sessionStore, baseUrl = baseUrl, client = httpClient,
        parser = siteParser, videoLanguageProvider = videoLanguageProvider,
    )
    private val videoRepository: VideoRepository = siteRepositories ?: KtorVideoRepository(
        sessionStore, baseUrl = baseUrl, client = httpClient,
        parser = siteParser, videoLanguageProvider = videoLanguageProvider,
    )
    private val commentRepository: CommentRepository = siteRepositories ?: KtorCommentRepository(
        sessionStore, baseUrl = baseUrl, client = httpClient,
        parser = siteParser, videoLanguageProvider = videoLanguageProvider,
    )
    private val userVideoListRepository: UserVideoListRepository = siteRepositories ?: KtorUserVideoListRepository(
        sessionStore, baseUrl = baseUrl, client = httpClient,
        parser = siteParser, videoLanguageProvider = videoLanguageProvider,
    )
    private val userPlaylistRepository: UserPlaylistRepository = siteRepositories ?: KtorUserPlaylistRepository(
        sessionStore, baseUrl = baseUrl, client = httpClient,
        parser = siteParser, videoLanguageProvider = videoLanguageProvider,
    )
    private val onlineWatchHistoryRepository: OnlineWatchHistoryRepository = siteRepositories ?: KtorOnlineWatchHistoryRepository(
        sessionStore, baseUrl = baseUrl, client = httpClient,
        parser = siteParser, videoLanguageProvider = videoLanguageProvider,
    )
    private val cachedCurrentUserId = AtomicReference<CachedCurrentUserId?>(null)
    private val currentUserIdCacheToken = AtomicReference(Any())
    private val currentUserIdLock = Mutex()

    private val cachedWebLoginFeature by lazy {
        WebLoginFeature(
            sessionStore = sessionStore,
            homeRepository = homeRepository,
            onSessionCleared = ::clearCachedCurrentUserId,
            siteDomain = siteDomain,
            captureUserIdToken = ::currentUserIdCacheTokenSnapshot,
            onUserIdResolved = ::cacheCurrentUserId,
            verifyViaHomeUserId = isHanimeFamily,
            additionalLoginDomains = emptyList(),
        )
    }

    private val cachedCloudflareFeature by lazy {
        CloudflareFeature(sessionStore)
    }

    private val cachedHomeFeature by lazy {
        HomeFeature(
            repository = homeRepository,
            sessionStore = sessionStore,
            onSessionCleared = ::clearCachedCurrentUserId,
            siteDomain = siteDomain,
            searchRepository = searchRepository,
            captureUserIdToken = ::currentUserIdCacheTokenSnapshot,
            onUserIdResolved = ::cacheCurrentUserId,
            verifyLoginExpiryViaHomeUserId = isHanimeFamily,
        )
    }

    private val cachedFollowingFeature by lazy {
        FollowingFeature(followingRepository)
    }

    private val cachedSearchFeature by lazy {
        SearchFeature(
            repository = searchRepository,
            historyStore = searchHistoryStore,
            catalogProvider = siteRepositories?.let { repositories ->
                { repositories.catalog().toSnapshot() }
            },
        )
    }

    private val cachedVideoFeature by lazy {
        VideoFeature(
            repository = videoRepository,
            watchHistoryStore = watchHistoryStore,
            qualityPreferenceProvider = { preferencesStore.defaultVideoQuality.get() },
        )
    }

    private val cachedCommentFeature by lazy {
        CommentFeature(commentRepository)
    }

    private val cachedWatchHistoryFeature by lazy {
        WatchHistoryFeature(watchHistoryStore)
    }

    private val cachedOnlineWatchHistoryFeature by lazy {
        OnlineWatchHistoryFeature(
            currentUserIdProvider = ::resolveCurrentUserId,
            historyRepository = onlineWatchHistoryRepository,
        )
    }

    private val cachedWatchLaterFeature by lazy {
        UserVideoListFeature(
            type = UserVideoListType.WatchLater,
            currentUserIdProvider = ::resolveCurrentUserId,
            listRepository = userVideoListRepository,
        )
    }

    private val cachedFavoriteVideoFeature by lazy {
        UserVideoListFeature(
            type = UserVideoListType.Favorites,
            currentUserIdProvider = ::resolveCurrentUserId,
            listRepository = userVideoListRepository,
        )
    }

    private val cachedUserPlaylistFeature by lazy {
        UserPlaylistFeature(
            currentUserIdProvider = ::resolveCurrentUserId,
            playlistRepository = userPlaylistRepository,
        )
    }

    fun webLoginFeature(): WebLoginFeature = cachedWebLoginFeature

    fun cloudflareFeature(): CloudflareFeature = cachedCloudflareFeature

    fun homeFeature(): HomeFeature = cachedHomeFeature

    fun followingFeature(): FollowingFeature = cachedFollowingFeature

    fun searchFeature(): SearchFeature = cachedSearchFeature

    fun videoFeature(): VideoFeature = cachedVideoFeature

    fun commentFeature(): CommentFeature = cachedCommentFeature

    fun watchHistoryFeature(): WatchHistoryFeature = cachedWatchHistoryFeature

    /// Direct access to the download metadata store. The iOS layer owns
    /// the actual byte transfer (foreground URLSession) and uses this
    /// store only to persist the task list / progress / state.
    fun downloadStore(): DownloadStore = downloadStore

    /**
     * Cookie header for a download request to [domain], or null when no
     * stored cookie matches that domain. Domain matching inside the
     * provider keeps site cookies (login, cf_clearance) from leaking to
     * unrelated CDN hosts; CDNs that need no cookie simply get none.
     */
    suspend fun cookieHeaderForDownload(domain: String): String? =
        CookieHeaderProvider(sessionStore).buildCookieHeader(
            domain = domain,
            videoLanguage = preferencesStore.videoLanguage.get(),
        )

    fun onlineWatchHistoryFeature(): OnlineWatchHistoryFeature = cachedOnlineWatchHistoryFeature

    fun watchLaterFeature(): UserVideoListFeature = cachedWatchLaterFeature

    fun favoriteVideoFeature(): UserVideoListFeature = cachedFavoriteVideoFeature

    fun userPlaylistFeature(): UserPlaylistFeature = cachedUserPlaylistFeature

    fun playlistVideoListFeature(listCode: String): PlaylistVideoListFeature {
        return PlaylistVideoListFeature(
            listCode = listCode,
            listRepository = userVideoListRepository,
        )
    }

    fun preferences(): PreferencesStore = preferencesStore

    fun clearCachedCurrentUserId() {
        currentUserIdCacheToken.store(Any())
        cachedCurrentUserId.store(null)
    }

    private fun currentUserIdCacheTokenSnapshot(): Any = currentUserIdCacheToken.load()

    private fun cacheCurrentUserId(userId: String, token: Any) {
        if (userId.isBlank() || token !== currentUserIdCacheToken.load()) return
        cachedCurrentUserId.store(CachedCurrentUserId(userId, token))
    }

    private suspend fun resolveCurrentUserId(): String? {
        if (!isHanimeFamily) {
            // Non-Hanime1 home pages carry no user id, so resolving through
            // the home page always returned null and the playlist / online
            // history / user-list features reported "not logged in" forever.
            // Those endpoints authenticate with the stored session cookies
            // and ignore the id, and they still report Auth/authRequired
            // themselves when the session is really gone, so a confirmed
            // login marker is enough to hand them a placeholder id. The
            // marker is re-read on every call (not cached) so logout takes
            // effect immediately.
            return if (sessionStore.loadCookies().hasConfirmedLogin(siteDomain)) {
                "site-session:${siteId.rawValue}"
            } else {
                null
            }
        }
        cachedCurrentUserId.load()?.let { cache ->
            if (cache.token === currentUserIdCacheToken.load()) {
                return cache.userId
            }
        }
        val token = currentUserIdCacheToken.load()
        return currentUserIdLock.withLock {
            cachedCurrentUserId.load()?.let { cache ->
                if (cache.token === currentUserIdCacheToken.load()) {
                    return@withLock cache.userId
                }
            }
            homeRepository.getHomePage(requireSession = true).userId?.takeIf { token === currentUserIdCacheToken.load() }?.also { userId ->
                cachedCurrentUserId.store(CachedCurrentUserId(userId, token))
            }
        }
    }

    private data class CachedCurrentUserId(
        val userId: String,
        val token: Any,
    )
}
