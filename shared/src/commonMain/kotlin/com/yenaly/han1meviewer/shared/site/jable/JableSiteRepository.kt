package com.yenaly.han1meviewer.shared.site.jable

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.yenaly.han1meviewer.shared.model.Artist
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
import com.yenaly.han1meviewer.shared.site.scrapedLinkOrder
import com.yenaly.han1meviewer.shared.util.currentEpochMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate

/**
 * Jable (jable.tv, backup fs1.app) provider.
 *
 * Cloud check (2026-12-18, cloud IP): both domains answer a Cloudflare
 * challenge (403), so the page structure below follows the site's
 * long-stable KVS layout as recorded in the previously shipped Jable
 * source and cross-checked against public extractor records; on device
 * the shared client's validator throws CloudflareBlocked and the Swift
 * layer presents the in-app verification WebView, then retries with
 * the synced clearance.
 *
 * - Lists: `/latest-updates/` （最近更新）, `/new-release/` （新片上架）,
 *   `/hot/` with `sort_by=video_viewed_today|week|month` （热门）,
 *   `/categories/<slug>/`, `/tags/<slug>/`, `/models/<slug>/`;
 *   pagination is the KVS `from=<page>` query.
 * - Cards are `div.video-img-box` with a `/videos/<slug>/` anchor, an
 *   `h6` title, a `span.label` duration and a lazy cover (`data-src`);
 *   views sit in the following `p.sub-title`. The image loader sends
 *   the site home Referer.
 * - Search is keyword-only: `/search/?q=<keyword>`.
 * - Detail `/videos/<slug>/`: `h4` title, og:image cover, `a.tag`
 *   tag anchors, `div.models` actress anchors (`/models/<slug>/`,
 *   name in the title attribute), related cards in the same card
 *   markup, and `var hlsUrl = '<m3u8>'` for playback. The stream CDN
 *   checks Referer + browser UA, so the source carries the site
 *   Referer and the player sends the same UA the page was fetched
 *   with.
 * - No account is needed to watch and there is no wired comment
 *   interface, so the account card reads 本站无需登录 and no 评论
 *   segment is shown.
 */
class JableSiteRepository(
    sessionStore: SessionStore,
    baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
) : SiteContentRepository {

    override val siteId: SiteId = SiteId.Jable

    override val baseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    override suspend fun home(requireSession: Boolean): HomePage {
        // Bounded concurrent rails plus the section-order scrape in
        // parallel, same shape as the other sites: a hanging domain
        // must land on the error state (retry / verification) instead
        // of spinning, and one failed rail must not take home down.
        val (ordered, results) = supervisorScope {
            val orderDeferred = async { scrapedCategories() }
            val sectionDeferreds = HOME_CATEGORIES.map { category ->
                async {
                    runCatching {
                        val section = withTimeoutOrNull(HOME_SECTION_TIMEOUT_MILLIS) {
                            val html = fetch(category.path, category.query, requireSession)
                            val items = withContext(Dispatchers.Default) {
                                parseCards(Ksoup.parse(html, baseUrl), genre = category.id)
                            }
                            HomeSection(
                                key = "${category.title}|${category.id}",
                                title = category.title,
                                items = items.take(MAX_SECTION_ITEMS),
                            )
                        }
                        section ?: throw DomainException(
                            DomainError.Network("Jable home section timed out.")
                        )
                    }
                }
            }
            orderDeferred.await() to sectionDeferreds.map { it.await() }
        }
        val orderIndex = ordered.withIndex().associate { (index, category) ->
            "${category.title}|${category.id}" to index
        }
        val sections = results.mapNotNull { it.getOrNull() }
            .filter { it.items.isNotEmpty() }
            .sortedBy { orderIndex[it.key] ?: Int.MAX_VALUE }
        if (sections.isEmpty()) {
            val failure = results.firstNotNullOfOrNull { it.exceptionOrNull() }
            if (failure is CancellationException) throw failure
            if (failure != null) throw failure
            throw DomainException(DomainError.Parse("Jable home page returned no videos."))
        }
        return HomePage(
            csrfToken = null,
            avatarUrl = null,
            username = null,
            banners = emptyList(),
            sections = sections + entryHomeSections(
                sections.map { it.key }.toSet(),
                homeSectionOptions(ordered),
            ),
            userId = null,
        )
    }

    override suspend fun catalog(): SiteCatalog {
        val ordered = scrapedCategories()
        return SiteCatalog(
            categories = ordered.map { SiteCatalogOption(it.title, it.id) },
            homeSections = homeSectionOptions(ordered),
        )
    }

    private fun homeSectionOptions(ordered: List<JableCategory>): List<SiteCatalogOption> =
        (ordered.filter { it.id in HOME_CATEGORY_IDS } +
            ordered.filter { it.id !in HOME_CATEGORY_IDS })
            .map { SiteCatalogOption(it.title, "${it.title}|${it.id}") }

    private var cachedCategories: List<JableCategory>? = null
    private var cachedCategoriesAt: Long = 0L

    /**
     * Category table in the site's own order: the built-in rails plus
     * every `/categories/<slug>/` entry scraped from the site's
     * categories page, ordered by where their links first appear on
     * the site home page. Falls back to the built-in table when the
     * scrape fails (e.g. Cloudflare before verification).
     */
    private suspend fun scrapedCategories(): List<JableCategory> {
        val now = currentEpochMillis()
        cachedCategories?.let { cached ->
            if (now - cachedCategoriesAt < CATEGORY_ORDER_TTL_MILLIS) return cached
        }
        val scraped = runCatching {
            withTimeoutOrNull(CATEGORY_ORDER_TIMEOUT_MILLIS) {
                val html = fetch("/categories/")
                withContext(Dispatchers.Default) { parseCategoryLinks(html) }
            }
        }.getOrNull().orEmpty()
        val merged = if (scraped.size >= 2) {
            val known = BUILT_IN_CATEGORIES.associateBy { it.id }
            BUILT_IN_CATEGORIES + scraped.filter { it.id !in known }
        } else {
            BUILT_IN_CATEGORIES
        }
        val homeHtml = runCatching {
            withTimeoutOrNull(CATEGORY_ORDER_TIMEOUT_MILLIS) { fetch("/") }
        }.getOrNull()
        val ordered = homeHtml?.let {
            scrapedLinkOrder(it, merged) { category ->
                listOf(category.path, category.path.trimEnd('/'))
            }
        }.orEmpty()
        val result = if (ordered.size >= 2) {
            ordered + merged.filter { it !in ordered }
        } else {
            merged
        }
        cachedCategories = result
        cachedCategoriesAt = now
        return result
    }

    private fun parseCategoryLinks(html: String): List<JableCategory> {
        val seen = HashSet<String>()
        return Ksoup.parse(html, baseUrl)
            .select("a[href*=/categories/]")
            .mapNotNull { anchor ->
                val href = anchor.attr("href").trim()
                val slug = CATEGORY_HREF_REGEX.find(href)?.groupValues?.getOrNull(1)
                    ?: return@mapNotNull null
                if (!seen.add(slug)) return@mapNotNull null
                val title = anchor.text().trim()
                    .replace(Regex("""\d[\d,]*\s*(部影片|videos?)?$"""), "")
                    .trim()
                    .takeIf { it.isNotEmpty() } ?: slug
                JableCategory(slug, title, "/categories/$slug/")
            }
    }

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val requestedPage = page.coerceAtLeast(1)
        val genre = params.genre?.trim()?.substringAfterLast('|')?.trim().orEmpty()
        val keyword = params.keyword.trim()
        val (path, query) = when {
            // Artist card / tag route: a site path fetched as a list.
            genre.startsWith("/models/") || genre.startsWith("/tags/") ||
                genre.startsWith("/categories/") -> {
                val q = LinkedHashMap<String, String>()
                genre.substringAfter('?', "").split('&')
                    .filter { it.isNotEmpty() }
                    .forEach { pair ->
                        val eq = pair.indexOf('=')
                        if (eq > 0) q[pair.substring(0, eq)] = percentDecode(pair.substring(eq + 1))
                    }
                genre.substringBefore('?') to q
            }
            keyword.isNotEmpty() -> "/search/" to linkedMapOf("q" to keyword)
            else -> {
                val category = BUILT_IN_CATEGORIES.firstOrNull {
                    it.id == genre || it.title == genre
                } ?: cachedCategories?.firstOrNull { it.id == genre }
                    ?: BUILT_IN_CATEGORIES.first()
                category.path to LinkedHashMap(category.query)
            }
        }
        val fullQuery = LinkedHashMap(query)
        if (requestedPage > 1) fullQuery["from"] = requestedPage.toString()
        val html = fetch(path, fullQuery)
        return withContext(Dispatchers.Default) {
            val items = parseCards(Ksoup.parse(html, baseUrl), genre = genre.ifBlank { null })
            PageResult(
                items = items,
                page = requestedPage,
                hasNext = items.isNotEmpty() && maxFromPage(html) > requestedPage,
            )
        }
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val code = videoCode.trim()
            .substringAfter("/videos/")
            .trim('/')
            .takeIf { it.isNotBlank() }
            ?: throw DomainException(DomainError.Parse("Jable video code is empty."))
        val html = fetch("/videos/$code/")
        return withContext(Dispatchers.Default) { parseVideo(html, code) }
    }

    /** No wired comment interface on this site. */
    override suspend fun comments(videoCode: String): VideoComments =
        VideoComments(comments = emptyList())

    // ------------------------------------------------------------- network

    private suspend fun fetch(
        path: String,
        query: Map<String, String> = emptyMap(),
        requireSession: Boolean = false,
    ): String {
        val response = client.get(baseUrl + encodePath(path)) {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9")
            header(HttpHeaders.Referrer, "$baseUrl/")
            // The site's Chinese UI is selected by this cookie.
            header(HttpHeaders.Cookie, "kt_rt_lang=zh")
            query.forEach { (name, value) -> parameter(name, value) }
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
                DomainError.Network("Jable request failed.", response.status.value)
            )
        }
        if (body.isBlank()) {
            throw DomainException(DomainError.Parse("Jable returned an empty page: $path"))
        }
        return body
    }

    // ------------------------------------------------------------- parsing

    private fun parseCards(doc: Document, genre: String?): List<HanimeInfo> {
        val seen = HashSet<String>()
        return doc.select("div.video-img-box").mapNotNull { card ->
            val anchor = card.selectFirst("a[href*=/videos/]") ?: return@mapNotNull null
            val slug = VIDEO_HREF_REGEX.find(anchor.attr("href"))
                ?.groupValues?.getOrNull(1) ?: return@mapNotNull null
            if (!seen.add(slug)) return@mapNotNull null
            val title = card.selectFirst("h6")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: slug.uppercase()
            val cover = card.selectFirst("img")?.let { img ->
                img.attr("data-src").trim().takeIf { it.isNotEmpty() }
                    ?: img.attr("src").trim().takeIf { it.isNotEmpty() }
            }?.let { absoluteUrl(it) }
            // Views live in the sub-title paragraph after the card box.
            val subTitle = card.nextElementSibling()
                ?.takeIf { it.hasClass("sub-title") }?.text()?.trim()
            HanimeInfo(
                title = title,
                videoCode = slug,
                coverUrl = cover,
                detailUrl = "$baseUrl/videos/$slug/",
                duration = card.selectFirst("span.label")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() },
                views = subTitle?.let {
                    VIEWS_REGEX.find(it)?.groupValues?.getOrNull(1)?.trim()
                },
                genre = genre,
            )
        }
    }

    private fun parseVideo(html: String, code: String): HanimeVideo {
        val doc = Ksoup.parse(html, baseUrl)
        fun meta(selector: String): String? =
            doc.selectFirst(selector)?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val title = doc.selectFirst("h4")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: meta("meta[property=og:title]")?.substringBefore(" - Jable")?.trim()
            ?: code.uppercase()
        val hlsUrl = HLS_URL_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.startsWith("http") }
            ?: throw DomainException(
                DomainError.Parse("Jable detail page has no playable source.")
            )
        val tagAnchors = doc.select("a.tag[href*=/tags/]")
            .filter { it.text().trim().isNotEmpty() }
            .distinctBy { it.text().trim() }
            .take(MAX_TAGS)
        val modelAnchors = doc.select("div.models a[href*=/models/]")
            .distinctBy { it.attr("href") }
        val firstModel = modelAnchors.firstOrNull()
        val modelName = firstModel?.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: firstModel?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val modelRoute = firstModel?.attr("href")?.trim()?.let { href ->
            when {
                href.startsWith("/") -> href
                href.startsWith(baseUrl) -> href.removePrefix(baseUrl)
                else -> null
            }
        }
        val modelAvatar = firstModel?.selectFirst("img")?.let { img ->
            img.attr("data-src").trim().takeIf { it.isNotEmpty() }
                ?: img.attr("src").trim().takeIf { it.isNotEmpty() }
        }?.let { absoluteUrl(it) }
        val uploadTime = RELEASE_DATE_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val related = parseCards(doc, genre = null)
            .filter { it.videoCode != code }
            .take(MAX_RELATED)
        return HanimeVideo(
            videoCode = code,
            title = title,
            coverUrl = meta("meta[property=og:image]")?.let { absoluteUrl(it) },
            chineseTitle = null,
            // Meta description is SEO text built around the title; only
            // keep it when it says materially more than the title.
            description = meta("meta[name=description]")
                ?.takeIf { it != title && !title.contains(it) && it.length > title.length + 20 },
            uploadTime = uploadTime,
            views = null,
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
                    url = hlsUrl,
                    contentType = "application/x-mpegURL",
                    isDefault = true,
                    referer = "$baseUrl/",
                )
            ),
            relatedHanimes = related,
            artist = if (modelName != null && modelRoute != null) {
                Artist(
                    name = modelName,
                    // Site avatar when present; empty falls back to the
                    // site logo in the UI, so the card never vanishes.
                    avatarUrl = modelAvatar ?: "",
                    genre = modelRoute,
                )
            } else {
                null
            },
        )
    }

    private fun maxFromPage(html: String): Int =
        FROM_PAGE_REGEX.findAll(html)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .maxOrNull() ?: 0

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

    private fun percentDecode(raw: String): String {
        val bytes = mutableListOf<Byte>()
        var index = 0
        while (index < raw.length) {
            val char = raw[index]
            if (char == '%' && index + 2 < raw.length) {
                val hex = raw.substring(index + 1, index + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.add(hex.toByte())
                    index += 3
                    continue
                }
            }
            if (char == '+') {
                bytes.add(' '.code.toByte())
            } else {
                char.toString().encodeToByteArray().forEach { bytes.add(it) }
            }
            index++
        }
        return bytes.toByteArray().decodeToString()
    }

    private data class JableCategory(
        val id: String,
        val title: String,
        val path: String,
        val query: Map<String, String> = emptyMap(),
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://jable.tv"

        val DOMAIN_OPTIONS = listOf(
            SiteDomainOption(url = DEFAULT_BASE_URL, label = "主域名"),
            SiteDomainOption(url = "https://fs1.app", label = "备用"),
        )

        private const val MAX_SECTION_ITEMS = 18
        private const val MAX_RELATED = 18
        private const val MAX_TAGS = 20
        private const val HOME_SECTION_TIMEOUT_MILLIS = 15_000L
        private const val CATEGORY_ORDER_TIMEOUT_MILLIS = 10_000L
        private const val CATEGORY_ORDER_TTL_MILLIS = 10 * 60 * 1000L

        private val VIDEO_HREF_REGEX = Regex("""/videos/([\w-]+)/?""")
        private val CATEGORY_HREF_REGEX = Regex("""/categories/([\w-]+)/?""")
        private val HLS_URL_REGEX = Regex("""hlsUrl\s*=\s*['"]([^'"]+\.m3u8[^'"]*)['"]""")
        private val FROM_PAGE_REGEX = Regex("""from(?:_videos)?[:=]0*(\d+)""")
        private val VIEWS_REGEX = Regex("""([\d.,]+[KMBkmb万]?)""")
        private val RELEASE_DATE_REGEX = Regex("""上市[於于]\s*(\d{4}-\d{2}-\d{2})""")

        /**
         * Built-in rails in the site's own homepage order （最近更新 /
         * 新片上架 / 本周热门 / 中文字幕 / 无码）; the full category table
         * is scraped from /categories/ at runtime.
         */
        private val BUILT_IN_CATEGORIES = listOf(
            JableCategory("latest", "最近更新", "/latest-updates/"),
            JableCategory("new", "新片上架", "/new-release/"),
            JableCategory(
                "hot-week", "本周热门", "/hot/",
                linkedMapOf("sort_by" to "video_viewed_week"),
            ),
            JableCategory(
                "hot-today", "今日热门", "/hot/",
                linkedMapOf("sort_by" to "video_viewed_today"),
            ),
            JableCategory(
                "hot-month", "本月热门", "/hot/",
                linkedMapOf("sort_by" to "video_viewed_month"),
            ),
            JableCategory("hot", "热门总榜", "/hot/"),
            JableCategory("chinese-subtitle", "中文字幕", "/categories/chinese-subtitle/"),
            JableCategory("uncensored", "无码", "/categories/uncensored/"),
        )

        private val HOME_CATEGORY_IDS =
            setOf("latest", "new", "hot-week", "chinese-subtitle", "uncensored")

        private val HOME_CATEGORIES =
            BUILT_IN_CATEGORIES.filter { it.id in HOME_CATEGORY_IDS }
    }
}
