package com.yenaly.han1meviewer.shared.site.tangtoutiao

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.yenaly.han1meviewer.shared.model.DomainError
import com.yenaly.han1meviewer.shared.model.DomainException
import com.yenaly.han1meviewer.shared.model.HanimeInfo
import com.yenaly.han1meviewer.shared.model.HanimeVideo
import com.yenaly.han1meviewer.shared.model.HomePage
import com.yenaly.han1meviewer.shared.model.HomeSection
import com.yenaly.han1meviewer.shared.model.PageResult
import com.yenaly.han1meviewer.shared.model.PlaybackSource
import com.yenaly.han1meviewer.shared.model.SearchParams
import com.yenaly.han1meviewer.shared.model.VideoComments
import com.yenaly.han1meviewer.shared.network.createHan1meHttpClient
import com.yenaly.han1meviewer.shared.network.hasCloudflareIpBlockBody
import com.yenaly.han1meviewer.shared.repository.HanimeNetworkDefaults
import com.yenaly.han1meviewer.shared.session.KtorCookieBridge
import com.yenaly.han1meviewer.shared.session.SessionStore
import com.yenaly.han1meviewer.shared.site.SiteCatalog
import com.yenaly.han1meviewer.shared.site.SiteCatalogOption
import com.yenaly.han1meviewer.shared.site.SiteContentRepository
import com.yenaly.han1meviewer.shared.site.SiteDomainOption
import com.yenaly.han1meviewer.shared.site.SiteId
import com.yenaly.han1meviewer.shared.site.entryHomeSections
import com.yenaly.han1meviewer.shared.util.currentEpochMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 汤头条 (tangttiao.cc; m.tangttiao.cc 301-redirects to the apex)
 * provider. Structure follows the site's own pages, cross-checked
 * against the previously shipped 汤头条 source rules and verified from
 * the cloud (2026-12-18, guest, no Cloudflare challenge):
 *
 * - Home `/` carries a 推荐视频 card rail plus the full category nav
 *   (`/category/cate<N>/`, ~150 entries mixing creators, studios and
 *   themes, in the site's own order); `/page/<n>/` paginates home.
 * - Category lists `/category/cate<N>/` and `/category/cate<N>/<n>/`;
 *   search `/search/<keyword>/` and `/search/<keyword>/<n>/`; tags
 *   `/tag/<name>/`. Pagination links live in `#wr-page`.
 * - Cards are `li.stui-vodlist__item` with an
 *   `a.stui-vodlist__thumb[href=/video/<id>/]` anchor (title attribute),
 *   a lazy cover (`data-original`, CDN answers bare, no Referer
 *   needed) and a `<strong>` views label. Ad cards link off-site and
 *   are filtered out by the `/video/` href requirement.
 * - Detail `/video/<id>/`: `span.title`, `span.people` views,
 *   `.video-tags a` tag anchors, 热门推荐 related cards, and the
 *   player element `#article-videos` carrying `data-url` (m3u8 path)
 *   plus `data-cdnline` (CDN origin; older pages may omit it, the
 *   shipped source's fallback origin is kept). The m3u8 answers bare
 *   from the cloud; the source still carries the site Referer.
 * - No account system and no comment thread on the site, and detail
 *   pages name no author/actress, so there is no author card; the
 *   account card reads 本站无需登录 and no 评论 segment is shown.
 */
class TangtoutiaoSiteRepository(
    sessionStore: SessionStore,
    baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
) : SiteContentRepository {

    override val siteId: SiteId = SiteId.Tangtoutiao

    override val baseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    override suspend fun home(requireSession: Boolean): HomePage {
        // Category nav scrape first (bounded): it decides both the
        // home rails and the entry grid order. The home page itself
        // doubles as the 最新 rail, so its cards are reused instead of
        // refetching. Rails then load concurrently, each bounded; a
        // failed rail is dropped, all failing rethrows the first
        // error so home lands on its error state instead of spinning.
        val homeHtml = runCatching {
            withTimeoutOrNull(HOME_SECTION_TIMEOUT_MILLIS) {
                fetch("/", requireSession = requireSession)
            }
        }
        val categories = homeHtml.getOrNull()?.let { html ->
            withContext(Dispatchers.Default) { parseCategoryNav(html) }
                .takeIf { it.size >= 2 }
                ?.also { cacheCategories(it) }
        } ?: cachedCategories ?: FALLBACK_CATEGORIES
        val rails = homeRails(categories)
        val results = supervisorScope {
            rails.map { rail ->
                async {
                    runCatching {
                        val section = withTimeoutOrNull(HOME_SECTION_TIMEOUT_MILLIS) {
                            val html = if (rail.id == LATEST_ID) {
                                homeHtml.getOrNull() ?: fetch("/", requireSession = requireSession)
                            } else {
                                fetch(rail.path, requireSession = requireSession)
                            }
                            val items = withContext(Dispatchers.Default) {
                                parseCards(Ksoup.parse(html, baseUrl), genre = rail.id)
                            }
                            HomeSection(
                                key = "${rail.title}|${rail.id}",
                                title = rail.title,
                                items = items.take(MAX_SECTION_ITEMS),
                            )
                        }
                        section ?: throw DomainException(
                            DomainError.Network("汤头条 home section timed out.")
                        )
                    }
                }
            }.map { it.await() }
        }
        val sections = results.mapNotNull { it.getOrNull() }
            .filter { it.items.isNotEmpty() }
        if (sections.isEmpty()) {
            val failure = homeHtml.exceptionOrNull()
                ?: results.firstNotNullOfOrNull { it.exceptionOrNull() }
            if (failure is CancellationException) throw failure
            if (failure != null) throw failure
            throw DomainException(DomainError.Parse("汤头条 home page returned no videos."))
        }
        return HomePage(
            csrfToken = null,
            avatarUrl = null,
            username = null,
            banners = emptyList(),
            sections = sections + entryHomeSections(
                sections.map { it.key }.toSet(),
                homeSectionOptions(categories),
            ),
            userId = null,
        )
    }

    override suspend fun catalog(): SiteCatalog {
        val categories = scrapedCategories()
        return SiteCatalog(
            categories = (listOf(LATEST) + categories)
                .map { SiteCatalogOption(it.title, it.id) },
            homeSections = homeSectionOptions(categories),
        )
    }

    private fun homeSectionOptions(categories: List<TangtoutiaoCategory>): List<SiteCatalogOption> {
        val rails = homeRails(categories)
        val railIds = rails.map { it.id }.toSet()
        return (rails + categories.filter { it.id !in railIds })
            .map { SiteCatalogOption(it.title, "${it.title}|${it.id}") }
    }

    /** 最新 first, then preferred studio/theme rails in nav order. */
    private fun homeRails(categories: List<TangtoutiaoCategory>): List<TangtoutiaoCategory> {
        val preferred = categories.filter { it.title in PREFERRED_RAIL_TITLES }
        val rails = if (preferred.size >= 3) {
            preferred.take(MAX_HOME_RAILS - 1)
        } else {
            categories.take(MAX_HOME_RAILS - 1)
        }
        return listOf(LATEST) + rails
    }

    private var cachedCategories: List<TangtoutiaoCategory>? = null
    private var cachedCategoriesAt: Long = 0L

    private fun cacheCategories(categories: List<TangtoutiaoCategory>) {
        cachedCategories = categories
        cachedCategoriesAt = currentEpochMillis()
    }

    /**
     * Category table scraped from the site home nav, in the site's own
     * order. Falls back to a small built-in table when the scrape
     * fails; ids are the site's `cate<N>` slugs.
     */
    private suspend fun scrapedCategories(): List<TangtoutiaoCategory> {
        val now = currentEpochMillis()
        cachedCategories?.let { cached ->
            if (now - cachedCategoriesAt < CATEGORY_ORDER_TTL_MILLIS) return cached
        }
        val scraped = runCatching {
            withTimeoutOrNull(CATEGORY_ORDER_TIMEOUT_MILLIS) {
                val html = fetch("/")
                withContext(Dispatchers.Default) { parseCategoryNav(html) }
            }
        }.getOrNull().orEmpty()
        val result = if (scraped.size >= 2) scraped else FALLBACK_CATEGORIES
        cacheCategories(result)
        return result
    }

    private fun parseCategoryNav(html: String): List<TangtoutiaoCategory> {
        val seen = HashSet<String>()
        return Ksoup.parse(html, baseUrl)
            .select("a[href*=/category/]")
            .mapNotNull { anchor ->
                val href = anchor.attr("href").trim()
                val id = CATEGORY_HREF_REGEX.find(href)?.groupValues?.getOrNull(1)
                    ?: return@mapNotNull null
                if (!seen.add(id)) return@mapNotNull null
                val title = anchor.text().trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                TangtoutiaoCategory(id, title, "/category/$id/")
            }
    }

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val requestedPage = page.coerceAtLeast(1)
        val genre = params.genre?.trim()?.substringAfterLast('|')?.trim().orEmpty()
        val keyword = params.keyword.trim()
        val path = when {
            // Tag route from the detail page.
            genre.startsWith("/tag/") -> {
                val base = genre.substringBefore('?').trimEnd('/')
                if (requestedPage > 1) "$base/$requestedPage/" else "$base/"
            }
            keyword.isNotEmpty() -> {
                val encoded = encodePathSegment(keyword)
                if (requestedPage > 1) {
                    "/search/$encoded/$requestedPage/"
                } else {
                    "/search/$encoded/"
                }
            }
            genre == LATEST_ID || genre.isEmpty() ->
                if (requestedPage > 1) "/page/$requestedPage/" else "/"
            else -> {
                val id = genre.removePrefix("/category/").trim('/')
                if (requestedPage > 1) {
                    "/category/$id/$requestedPage/"
                } else {
                    "/category/$id/"
                }
            }
        }
        val html = fetch(path)
        return withContext(Dispatchers.Default) {
            val items = parseCards(Ksoup.parse(html, baseUrl), genre = genre.ifBlank { null })
            val maxPage = maxPage(html)
            PageResult(
                items = items,
                page = requestedPage,
                hasNext = items.isNotEmpty() &&
                    (if (maxPage > 0) requestedPage < maxPage else items.size >= MIN_FULL_PAGE),
            )
        }
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val code = VIDEO_HREF_REGEX.find(videoCode)?.groupValues?.getOrNull(1)
            ?: videoCode.trim().trim('/').takeIf { it.all { c -> c.isDigit() } }
            ?: throw DomainException(DomainError.Parse("汤头条 video code is empty."))
        val html = fetch("/video/$code/")
        if (html.contains("404 页面不存在")) {
            throw DomainException(DomainError.Parse("汤头条 video not found."))
        }
        return withContext(Dispatchers.Default) { parseVideo(html, code) }
    }

    /** No comment thread on this site. */
    override suspend fun comments(videoCode: String): VideoComments =
        VideoComments(comments = emptyList())

    // ------------------------------------------------------------- network

    private suspend fun fetch(
        path: String,
        requireSession: Boolean = false,
    ): String {
        val response = client.get(baseUrl + encodePath(path)) {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9")
            header(HttpHeaders.Referrer, "$baseUrl/")
            cookieBridge.applyStoredCookies(this, requireSession)
        }
        cookieBridge.saveUnobservedCookies(response)
        val body = response.bodyAsText()
        if (body.hasCloudflareIpBlockBody()) {
            throw DomainException(
                DomainError.IpBlocked(
                    "Cloudflare has blocked this network address. Change networks or use another site domain."
                )
            )
        }
        if (response.status.value !in 200..299) {
            throw DomainException(
                DomainError.Network("汤头条 request failed.", response.status.value)
            )
        }
        if (body.isBlank()) {
            throw DomainException(DomainError.Parse("汤头条 returned an empty page: $path"))
        }
        return body
    }

    // ------------------------------------------------------------- parsing

    private fun parseCards(doc: Document, genre: String?): List<HanimeInfo> {
        val seen = HashSet<String>()
        return doc.select("li.stui-vodlist__item").mapNotNull { card ->
            val anchor = card.selectFirst("a.stui-vodlist__thumb[href*=/video/]")
                ?: card.selectFirst("a[href*=/video/]")
                ?: return@mapNotNull null
            val id = VIDEO_HREF_REGEX.find(anchor.attr("href"))
                ?.groupValues?.getOrNull(1) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = anchor.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: card.selectFirst(".stui-vodlist__title a")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val cover = card.selectFirst("img")?.let { img ->
                img.attr("data-original").trim()
                    .takeIf { it.isNotEmpty() && !it.contains("loading.jpg") }
                    ?: img.attr("src").trim()
                        .takeIf { it.isNotEmpty() && !it.contains("loading.jpg") }
            }?.let { absoluteUrl(it) }
            HanimeInfo(
                title = title,
                videoCode = id,
                coverUrl = cover,
                detailUrl = "$baseUrl/video/$id/",
                views = card.selectFirst("strong")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() },
                genre = genre,
            )
        }
    }

    private fun parseVideo(html: String, code: String): HanimeVideo {
        val doc = Ksoup.parse(html, baseUrl)
        fun meta(selector: String): String? =
            doc.selectFirst(selector)?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val title = doc.selectFirst("span.title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: meta("meta[property=og:title]")
                ?.substringBefore(" - 汤头条")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw DomainException(DomainError.Parse("汤头条 detail page has no title."))
        val player = doc.selectFirst("#article-videos")
        val dataUrl = player?.attr("data-url")?.trim()?.takeIf { it.isNotEmpty() }
            ?: DATA_URL_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
            ?: throw DomainException(
                DomainError.Parse("汤头条 detail page has no playable source.")
            )
        val cdnLine = player?.attr("data-cdnline")?.trim()?.trimEnd('/')
            ?.takeIf { it.startsWith("http") }
            ?: DATA_CDNLINE_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?.trim()?.trimEnd('/')?.takeIf { it.startsWith("http") }
            ?: FALLBACK_CDN_ORIGIN
        val streamUrl = when {
            dataUrl.startsWith("http://") -> "https://" + dataUrl.removePrefix("http://")
            dataUrl.startsWith("https://") -> dataUrl
            else -> cdnLine + "/" + dataUrl.trimStart('/')
        }
        if (!streamUrl.contains(".m3u8")) {
            throw DomainException(
                DomainError.Parse("汤头条 playable source is not HLS.")
            )
        }
        val tagAnchors = doc.select(".video-tags a[href*=/tag/]")
            .filter { it.text().trim().isNotEmpty() }
            .distinctBy { it.text().trim() }
            .take(MAX_TAGS)
        val related = parseCards(doc, genre = null)
            .filter { it.videoCode != code }
            .take(MAX_RELATED)
        return HanimeVideo(
            videoCode = code,
            title = title,
            coverUrl = meta("meta[property=og:image]")?.let { absoluteUrl(it) },
            chineseTitle = null,
            description = null,
            uploadTime = null,
            views = doc.selectFirst("span.people")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() },
            tags = tagAnchors.map { it.text().trim() },
            tagRoutes = tagAnchors.map { anchor ->
                val href = anchor.attr("href").trim()
                when {
                    href.startsWith("/") -> href
                    href.startsWith(baseUrl) -> href.removePrefix(baseUrl)
                    else -> ""
                }
            },
            sources = listOf(
                PlaybackSource(
                    label = "HLS",
                    url = streamUrl,
                    contentType = "application/x-mpegURL",
                    isDefault = true,
                    referer = "$baseUrl/video/$code/",
                )
            ),
            relatedHanimes = related,
            // Detail pages name no author/actress on this site.
            artist = null,
        )
    }

    /** Largest page number linked from the `#wr-page` pager, 0 if none. */
    private fun maxPage(html: String): Int {
        val pager = PAGER_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return 0
        return PAGER_LINK_REGEX.findAll(pager)
            .mapNotNull { it.groupValues.getOrNull(2)?.toIntOrNull() }
            .maxOrNull() ?: 0
    }

    // ------------------------------------------------------------- helpers

    private fun absoluteUrl(raw: String): String? {
        val url = raw.trim().replace("&amp;", "&")
        return when {
            url.isEmpty() -> null
            url.startsWith("//") -> "https:$url"
            url.startsWith("http://") -> "https://" + url.removePrefix("http://")
            url.startsWith("https://") -> url
            url.startsWith("/") -> baseUrl + url
            else -> "$baseUrl/$url"
        }
    }

    private fun encodePath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            if (segment.all { it.code < 128 }) segment else encodePathSegment(segment)
        }

    private fun encodePathSegment(segment: String): String {
        val bytes = segment.encodeToByteArray()
        val out = StringBuilder()
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            val char = value.toChar()
            // ASCII only: Char.isLetterOrDigit() also matches
            // Latin-1 letters, so UTF-8 bytes like 0xE7 ('ç')
            // slipped through unescaped and the HTTP layer then
            // re-encoded them, corrupting every Chinese keyword
            // (集合站 search/author taps returned total 0).
            if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
                char in "-._~"
            ) {
                out.append(char)
            } else {
                out.append('%')
                out.append("0123456789ABCDEF"[value shr 4])
                out.append("0123456789ABCDEF"[value and 0xF])
            }
        }
        return out.toString()
    }

    private data class TangtoutiaoCategory(
        val id: String,
        val title: String,
        val path: String,
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://tangttiao.cc"

        val DOMAIN_OPTIONS = listOf(
            SiteDomainOption(url = DEFAULT_BASE_URL, label = "主域名"),
            SiteDomainOption(url = "https://m.tangttiao.cc", label = "备用"),
        )

        private const val LATEST_ID = "latest"
        private const val MAX_SECTION_ITEMS = 18
        private const val MAX_RELATED = 18
        private const val MAX_TAGS = 20
        private const val MAX_HOME_RAILS = 6
        private const val MIN_FULL_PAGE = 20
        private const val HOME_SECTION_TIMEOUT_MILLIS = 15_000L
        private const val CATEGORY_ORDER_TIMEOUT_MILLIS = 10_000L
        private const val CATEGORY_ORDER_TTL_MILLIS = 10 * 60 * 1000L

        // Stream CDN origin from the previously shipped source, used
        // only when a detail page omits data-cdnline.
        private const val FALLBACK_CDN_ORIGIN = "https://fgds54gg.sxtmo.com"

        private val VIDEO_HREF_REGEX = Regex("""/video/(\d+)/""")
        private val CATEGORY_HREF_REGEX = Regex("""/category/(cate\d+)/""")
        private val DATA_URL_REGEX = Regex("""data-url="([^"]+)"""")
        private val DATA_CDNLINE_REGEX = Regex("""data-cdnline="([^"]+)"""")
        private val PAGER_REGEX = Regex("""id="wr-page"[^>]*>([\s\S]*?)</div>""")
        private val PAGER_LINK_REGEX = Regex("""/(\d+)/"[^>]*>(?:\.\.\.)?(\d+)<""")

        private val LATEST = TangtoutiaoCategory(LATEST_ID, "最新", "/")

        private val PREFERRED_RAIL_TITLES = setOf(
            "麻豆传媒", "糖心vlog", "91制片厂", "AV精选", "探花大神", "爆料头条",
        )

        /** Small fallback table (ids verified on the live nav). */
        private val FALLBACK_CATEGORIES = listOf(
            TangtoutiaoCategory("cate42", "麻豆传媒", "/category/cate42/"),
            TangtoutiaoCategory("cate43", "糖心vlog", "/category/cate43/"),
            TangtoutiaoCategory("cate47", "91制片厂", "/category/cate47/"),
            TangtoutiaoCategory("cate117", "AV精选", "/category/cate117/"),
            TangtoutiaoCategory("cate22", "探花大神", "/category/cate22/"),
        )
    }
}
