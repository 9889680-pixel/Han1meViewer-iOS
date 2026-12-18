package com.yenaly.han1meviewer.shared.site

import com.yenaly.han1meviewer.shared.model.HanimeInfo
import com.yenaly.han1meviewer.shared.model.HanimeVideo
import com.yenaly.han1meviewer.shared.model.HomePage
import com.yenaly.han1meviewer.shared.model.MySubscriptions
import com.yenaly.han1meviewer.shared.model.PageResult
import com.yenaly.han1meviewer.shared.model.SearchParams
import com.yenaly.han1meviewer.shared.model.UserPlaylistPage
import com.yenaly.han1meviewer.shared.model.UserVideoListPage
import com.yenaly.han1meviewer.shared.model.UserVideoListType
import com.yenaly.han1meviewer.shared.model.VideoComments

/** Stable identifiers for the built-in sites. The raw value is persisted. */
enum class SiteId(val rawValue: String, val displayName: String) {
    Hanime1("hanime1", "Hanime1"),
    Pornhub("pornhub", "Pornhub"),
    Tangxin("tangxin", "糖心Vlog"),
    TangxinVlog("tangxinvlog", "糖心VLOG"),
    Porn91("91porn", "91Porn"),
    AvToday("avtoday", "AVToday"),
    Jable("jable", "Jable"),
    Tangtoutiao("tangtoutiao", "汤头条"),
    MissAv("missav", "MissAV"),
    Tangxin2("tangxin2", "集合站"),
    AsmrHoney("asmrhoney", "ASMRHoney");

    companion object {
        fun fromRawValue(rawValue: String?): SiteId =
            entries.firstOrNull { it.rawValue == rawValue } ?: Hanime1
    }
}

data class SiteDomainOption(
    val url: String,
    val label: String,
) {
    val host: String get() = url.removePrefix("https://").removePrefix("http://").trimEnd('/')
}

/**
 * Per-site content provider. Implementations return the shared UI models so
 * every site reuses the same home / search / detail / comment screens.
 *
 * Conventions:
 * - [HanimeInfo.videoCode] is an opaque site-local id (path or slug). It is
 *   only ever handed back to the same site's [video] / [comments].
 * - Category browsing rides on [SearchParams.genre]: home sections use the
 *   section key as the genre value when a section is opened as a list.
 * - Cover URLs must be directly loadable; sites whose covers need a Referer
 *   rewrite the URL through their own image proxy path or return a CDN URL
 *   that does not hotlink-protect.
 */
interface SiteContentRepository {
    val siteId: SiteId
    val baseUrl: String

    suspend fun home(requireSession: Boolean = false): HomePage

    /**
     * Search-filter dimensions and home-section list for this site, from
     * the same tables [search] and [home] use. Suspend because a site may
     * derive its categories from a fetched index (Tangxin tags/bloggers).
     */
    suspend fun catalog(): SiteCatalog = SiteCatalog()

    suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo>

    suspend fun video(videoCode: String): HanimeVideo

    /** Guest-readable comments where the site allows it; empty otherwise. */
    suspend fun comments(videoCode: String): VideoComments =
        VideoComments(comments = emptyList())

    suspend fun commentReplies(commentId: String): VideoComments =
        VideoComments(comments = emptyList())

    suspend fun subscriptions(page: Int): MySubscriptions =
        MySubscriptions(subscriptions = emptyList(), subscriptionVideos = emptyList(), page = page, authRequired = true)

    suspend fun userVideoList(userId: String, type: UserVideoListType, page: Int): UserVideoListPage =
        UserVideoListPage(items = emptyList(), listDescription = null, csrfToken = null, page = page, hasNext = false)

    suspend fun playlists(userId: String, page: Int): UserPlaylistPage =
        UserPlaylistPage(playlists = emptyList(), csrfToken = null, page = page, hasNext = false)

    suspend fun playlistVideos(listCode: String, page: Int): UserVideoListPage =
        UserVideoListPage(items = emptyList(), listDescription = null, csrfToken = null, page = page, hasNext = false)

    suspend fun onlineHistory(userId: String, page: Int): UserVideoListPage =
        UserVideoListPage(items = emptyList(), listDescription = null, csrfToken = null, page = page, hasNext = false)
}
