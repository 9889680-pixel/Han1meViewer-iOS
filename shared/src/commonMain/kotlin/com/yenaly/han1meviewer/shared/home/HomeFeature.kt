package com.yenaly.han1meviewer.shared.home

import com.yenaly.han1meviewer.shared.auth.LoginSessionMarker.hasConfirmedLogin
import com.yenaly.han1meviewer.shared.model.DomainError
import com.yenaly.han1meviewer.shared.model.DomainException
import com.yenaly.han1meviewer.shared.model.HomeBanner
import com.yenaly.han1meviewer.shared.model.HomeSection
import com.yenaly.han1meviewer.shared.model.SearchParams
import com.yenaly.han1meviewer.shared.repository.HomeRepository
import com.yenaly.han1meviewer.shared.repository.SearchRepository
import com.yenaly.han1meviewer.shared.session.SessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

class HomeFeature(
    private val repository: HomeRepository,
    private val sessionStore: SessionStore? = null,
    private val onSessionCleared: () -> Unit = {},
    private val siteDomain: String = "hanime1.me",
    private val searchRepository: SearchRepository? = null,
    private val captureUserIdToken: () -> Any = { Unit },
    private val onUserIdResolved: (String, Any) -> Unit = { _, _ -> },
    // Only Hanime1's home page carries the signed-in user id/username, so
    // only there does a confirmed login marker plus a user-less home page
    // prove the session expired. Other sites' home pages never carry a
    // user, and treating that as expiry would clear their login cookies
    // and throw Auth on every home load.
    private val verifyLoginExpiryViaHomeUserId: Boolean = true,
) {
    @Throws(Exception::class)
    suspend fun loadHome(): HomeFeedSnapshot {
        val userIdToken = captureUserIdToken()
        val confirmed = sessionStore?.loadCookies()?.hasConfirmedLogin(siteDomain) == true
        val homePage = repository.getHomePage(requireSession = confirmed)
        if (verifyLoginExpiryViaHomeUserId &&
            confirmed &&
            homePage.userId.isNullOrBlank() &&
            homePage.username.isNullOrBlank()
        ) {
            sessionStore.clearLoginCookies(siteDomain)
            onSessionCleared()
            throw DomainException(DomainError.Auth("Login session expired. Please sign in again."))
        }
        homePage.userId?.takeIf { it.isNotBlank() }?.let { userId ->
            onUserIdResolved(userId, userIdToken)
        }
        val sections = homePage.sections.mapNotNull { it.toSnapshot() }
        // Hero carousel: site banners first, then fill from the first
        // sections' leading items so every site swipes through several
        // cards instead of one fixed card.
        val banners = buildList {
            addAll(homePage.banners)
            val seen = mapNotNull { it.videoCode }.toMutableSet()
            for (section in homePage.sections) {
                for (item in section.items) {
                    if (size >= MAX_BANNERS) break
                    val cover = item.coverUrl?.takeIf { it.isNotBlank() } ?: continue
                    if (!seen.add(item.videoCode)) continue
                    add(
                        HomeBanner(
                            title = item.title,
                            description = listOfNotNull(item.currentArtist, item.views)
                                .joinToString(" · ").ifBlank { null },
                            imageUrl = cover,
                            videoCode = item.videoCode,
                        ),
                    )
                }
                if (size >= MAX_BANNERS) break
            }
        }.take(MAX_BANNERS)
        return HomeFeedSnapshot(
            username = homePage.username,
            avatarUrl = homePage.avatarUrl,
            bannerTitle = banners.firstOrNull()?.title,
            bannerDescription = banners.firstOrNull()?.description,
            bannerImageUrl = banners.firstOrNull()?.imageUrl,
            bannerVideoCode = banners.firstOrNull()?.videoCode,
            banners = banners.map {
                HomeBannerSnapshot(it.title, it.description, it.imageUrl, it.videoCode)
            },
            sectionCount = sections.size,
            itemCount = sections.sumOf { section -> section.videoCount() },
            capturedAtEpochMillis = homePage.capturedAtEpochMillis,
            sections = sections,
        )
    }

    /** Best-effort second phase; a slow or unavailable search does not delay the primary feed. */
    @Throws(Exception::class)
    suspend fun loadTrailers(): HomeSectionSnapshot? {
        val repository = searchRepository ?: return null
        // The website moved trailers out of the homepage HTML. Use the same
        // search category as the More screen rather than guessing by row index.
        val items = try {
            withTimeoutOrNull(TRAILER_LOAD_TIMEOUT_MILLIS) {
                repository.search(SearchParams(keyword = "", genre = TRAILER_GENRE), page = 1)
                    .items.distinctBy { it.videoCode }
            } ?: return null
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A missing/unavailable trailer feed must not take down the homepage.
            return null
        }
        return HomeSection(TRAILER_SECTION, TRAILER_SECTION, items).toSnapshot()
    }

    private fun HomeSection.toSnapshot(): HomeSectionSnapshot? {
        // Multi-site category entries are empty sections keyed
        // "<title>|<genre>"; they must survive so the home category grid
        // can link every category, not just the fetched rails. A plain
        // empty section (Hanime1 rail with no items) is still dropped.
        if (items.isEmpty() && !key.contains('|')) return null
        return HomeSectionSnapshot(
            key = key,
            title = title.ifBlank { key },
            videos = items.take(MAX_SECTION_VIDEOS).map { item ->
                HomeVideoSnapshot(
                    videoCode = item.videoCode,
                    title = item.title,
                    coverUrl = item.coverUrl,
                    duration = item.duration,
                    views = item.views,
                    uploadTime = item.uploadTime,
                    artist = item.currentArtist,
                    reviews = item.reviews,
                )
            },
        )
    }

    private companion object {
        const val MAX_SECTION_VIDEOS = 12
        const val MAX_BANNERS = 5
        const val TRAILER_SECTION = "newAnimeTrailer"
        const val TRAILER_GENRE = "新番預告"
        const val TRAILER_LOAD_TIMEOUT_MILLIS = 5_000L
    }
}

@Serializable
data class HomeFeedSnapshot(
    val username: String?,
    val avatarUrl: String?,
    val bannerTitle: String?,
    val bannerDescription: String?,
    val bannerImageUrl: String?,
    val bannerVideoCode: String?,
    val sectionCount: Int,
    val itemCount: Int,
    val capturedAtEpochMillis: Long = 0L,
    private val banners: List<HomeBannerSnapshot> = emptyList(),
    private val sections: List<HomeSectionSnapshot>,
) {
    fun bannerCount(): Int = banners.size

    fun bannerAt(index: Int): HomeBannerSnapshot? = banners.getOrNull(index)

    fun homeSectionCount(): Int = sections.size

    fun homeSectionAt(index: Int): HomeSectionSnapshot? = sections.getOrNull(index)
}

@Serializable
data class HomeBannerSnapshot(
    val title: String,
    // Not named `description`: on the Swift side that collides with
    // NSObject.description and the banner subtitle rendered as the
    // Kotlin object's debug string on device.
    val subtitle: String?,
    val imageUrl: String?,
    val videoCode: String?,
)

@Serializable
data class HomeSectionSnapshot(
    val key: String,
    val title: String,
    private val videos: List<HomeVideoSnapshot>,
) {
    fun videoCount(): Int = videos.size

    fun videoAt(index: Int): HomeVideoSnapshot? = videos.getOrNull(index)
}

@Serializable
data class HomeVideoSnapshot(
    val videoCode: String,
    val title: String,
    val coverUrl: String?,
    val duration: String?,
    val views: String?,
    val uploadTime: String?,
    val artist: String?,
    val reviews: String?,
)
