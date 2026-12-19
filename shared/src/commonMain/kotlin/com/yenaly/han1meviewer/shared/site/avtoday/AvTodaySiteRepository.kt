package com.yenaly.han1meviewer.shared.site.avtoday

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.fleeksoft.ksoup.nodes.Element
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * AVToday (avtoday.io, simplified-Chinese section `/chs/`) provider.
 *
 * Verified against the live site (mobile-Safari UA, guest):
 * - Lists: `/chs/new.html` （新片上架）, `/chs/hot.html` （人气视频） and
 *   `/chs/catalog/<slug>.html` for the 16 catalog categories (slugs keep
 *   the site's traditional-Chinese names); `?page=<n>` paginates.
 * - Cards are `.video-card[data-spcode]` inside a `.thumbnail` wrapper
 *   carrying `.video-title`, `.video-date` and `.video-actor`; the cover
 *   is the preview video's CSS background under `/pic/…`. Covers answer
 *   with the site Referer (the image loader sends the site home URL).
 * - Detail `/chs/video/<code>.html` carries 番号/标题/上架日期/女优/标签
 *   rows; actresses link to `/chs/actor/<name>.html`, tags to
 *   `/search?s=<tag>`. Related videos come from
 *   `/api/related_video/<code>.html` (JSON).
 * - Playback: `/player?s=<code>` embeds `var m3u8_url` (often empty) and
 *   `var video_link` (signed MP4 on video.xdmm.workers.dev, signature
 *   bound to the requesting UA); sources carry the site Referer and the
 *   player sends the same UA the page was fetched with.
 * - Search `/search?s=<keyword>` sits behind a Cloudflare challenge
 *   (403 from the cloud, re-verified 2026-12-18; home/catalog/detail
 *   answer 200 and issue no cf_clearance, cookie reuse from home
 *   does not pass search, and no alternate search API/path avoids
 *   the challenge). The verification WebView therefore opens
 *   `/search?s=` itself (AppDomain.cloudflareChallengeURL) so
 *   clearance is issued, completion is content-based, cookies sync,
 *   and the original search retries automatically.
 * - No account system and no comment thread.
 */
class AvTodaySiteRepository(
    sessionStore: SessionStore,
    baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
) : SiteContentRepository {

    override val siteId: SiteId = SiteId.AvToday

    override val baseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    override suspend fun home(requireSession: Boolean): HomePage {
        // Per-rail bound, same shape as Jable/MissAV: this site was
        // the odd one out relying on the shared client's 30s
        // request timeout, so a hanging/blocked domain left the
        // home spinning (white) far longer than every other site
        // before the error state could surface. A timed-out rail
        // is dropped; all rails failing rethrows the first error.
        val rails = CATEGORIES.filter { it.id in HOME_CATEGORY_IDS }
        val results = supervisorScope {
            rails.map { category ->
                async {
                    runCatching {
                        val section = withTimeoutOrNull(HOME_SECTION_TIMEOUT_MILLIS) {
                            val html = fetch(category.path, requireSession = requireSession)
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
                            DomainError.Network("AVToday 首页栏目加载超时。")
                        )
                    }
                }
            }.map { it.await() }
        }
        val sections = results.mapNotNull { it.getOrNull() }.filter { it.items.isNotEmpty() }
        if (sections.isEmpty()) {
            val failure = results.firstNotNullOfOrNull { it.exceptionOrNull() }
            if (failure is CancellationException) throw failure
            if (failure != null) throw failure
            throw DomainException(DomainError.Parse("AVToday home page returned no videos."))
        }
        return HomePage(
            csrfToken = null,
            avatarUrl = null,
            username = null,
            banners = emptyList(),
            sections = sections + entryHomeSections(
                sections.map { it.key }.toSet(),
                homeSectionOptions(),
            ),
            userId = null,
        )
    }

    override suspend fun catalog(): SiteCatalog = SiteCatalog(
        categories = CATEGORIES.map { SiteCatalogOption(it.title, it.id) },
        homeSections = homeSectionOptions(),
    )

    private fun homeSectionOptions(): List<SiteCatalogOption> =
        (CATEGORIES.filter { it.id in HOME_CATEGORY_IDS } +
            CATEGORIES.filter { it.id !in HOME_CATEGORY_IDS })
            .map { SiteCatalogOption(it.title, "${it.title}|${it.id}") }

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val requestedPage = page.coerceAtLeast(1)
        val genre = params.genre?.trim()?.substringAfterLast('|')?.trim().orEmpty()
        val keyword = params.keyword.trim()
        val (path, query) = when {
            // Artist card / tag route: a site path fetched as a list.
            genre.startsWith("/chs/") || genre.startsWith("/search") -> {
                val q = LinkedHashMap<String, String>()
                genre.substringAfter('?', "").split('&')
                    .filter { it.isNotEmpty() }
                    .forEach { pair ->
                        val eq = pair.indexOf('=')
                        if (eq > 0) q[pair.substring(0, eq)] = percentDecode(pair.substring(eq + 1))
                    }
                genre.substringBefore('?') to q
            }
            keyword.isNotEmpty() -> "/search" to linkedMapOf("s" to keyword)
            else -> {
                val category = CATEGORIES.firstOrNull { it.id == genre || it.title == genre }
                    ?: CATEGORIES.first()
                category.path to LinkedHashMap()
            }
        }
        val fullQuery = LinkedHashMap(query)
        if (requestedPage > 1) fullQuery["page"] = requestedPage.toString()
        val html = fetch(path, fullQuery)
        return withContext(Dispatchers.Default) {
            val items = parseCards(Ksoup.parse(html, baseUrl), genre = genre.ifBlank { null })
            PageResult(
                items = items,
                page = requestedPage,
                hasNext = items.isNotEmpty() && html.contains("page=${requestedPage + 1}"),
            )
        }
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val code = videoCode.trim()
            .substringAfterLast('/')
            .removeSuffix(".html")
            .takeIf { it.isNotBlank() }
            ?: throw DomainException(DomainError.Parse("AVToday video code is empty."))
        // Detail, player and related only need the code: fetch
        // all three in parallel; player/related failures keep
        // their empty fallbacks.
        val (html, playerHtml, related) = supervisorScope {
            val htmlDeferred = async { fetch("/chs/video/${encodePathSegment(code)}.html") }
            val playerDeferred = async {
                runCatching { fetch("/player", linkedMapOf("s" to code)) }
                    .getOrElse { if (it is CancellationException) throw it else "" }
            }
            val relatedDeferred = async {
                runCatching { fetchRelated(code) }
                    .getOrElse { if (it is CancellationException) throw it else emptyList() }
            }
            Triple(htmlDeferred.await(), playerDeferred.await(), relatedDeferred.await())
        }
        return withContext(Dispatchers.Default) {
            parseVideo(html, playerHtml, code, related)
        }
    }

    /** AVToday has no comment thread. */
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
                DomainError.Network("AVToday request failed.", response.status.value)
            )
        }
        if (body.isBlank()) {
            throw DomainException(DomainError.Parse("AVToday returned an empty page: $path"))
        }
        return body
    }

    private suspend fun fetchRelated(code: String): List<HanimeInfo> {
        val body = fetch("/api/related_video/${encodePathSegment(code)}.html")
        return withContext(Dispatchers.Default) {
            val entries = runCatching { Json.parseToJsonElement(body).jsonArray }
                .getOrNull() ?: return@withContext emptyList()
            entries.mapNotNull { entry ->
                val obj = runCatching { entry.jsonObject }.getOrNull()
                    ?: return@mapNotNull null
                fun field(name: String): String? =
                    obj[name]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
                        ?.trim()?.takeIf { it.isNotEmpty() }
                val spcode = field("spcode") ?: return@mapNotNull null
                if (spcode == code) return@mapNotNull null
                HanimeInfo(
                    title = field("title_chs") ?: field("title") ?: spcode,
                    videoCode = spcode,
                    coverUrl = field("cover_path")?.let { absoluteUrl("/pic$it") },
                    detailUrl = "$baseUrl/chs/video/$spcode.html",
                    duration = field("duration"),
                    currentArtist = field("actor_chs")?.takeIf { it != "[]" },
                )
            }.take(MAX_RELATED)
        }
    }

    // ------------------------------------------------------------- parsing

    private fun parseCards(doc: Document, genre: String?): List<HanimeInfo> {
        val seen = HashSet<String>()
        return doc.select(".video-card[data-spcode]").mapNotNull { card ->
            val code = card.attr("data-spcode").trim()
            if (code.isEmpty() || !seen.add(code)) return@mapNotNull null
            val wrapper = card.parent()
            val title = wrapper?.selectFirst(".video-title a")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: code
            val cover = card.selectFirst("video.preview-video, video")
                ?.attr("style")
                ?.let { COVER_STYLE_REGEX.find(it)?.groupValues?.getOrNull(1) }
                ?.let { absoluteUrl(it) }
            HanimeInfo(
                title = title,
                videoCode = code,
                coverUrl = cover,
                detailUrl = "$baseUrl/chs/video/$code.html",
                duration = card.selectFirst(".video-duration")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() },
                uploadTime = wrapper?.selectFirst(".video-date")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() },
                genre = genre,
                currentArtist = wrapper?.selectFirst(".video-actor")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() },
            )
        }
    }

    private fun parseVideo(
        html: String,
        playerHtml: String,
        code: String,
        related: List<HanimeInfo>,
    ): HanimeVideo {
        val doc = Ksoup.parse(html, baseUrl)
        fun meta(selector: String): String? =
            doc.selectFirst(selector)?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        // Detail rows: 番号/标题/上架日期/女优/标签 as label+value divs.
        val rows = doc.select(".detail-container .text")
        fun rowValue(label: String): Element? = rows.firstOrNull { row ->
            row.selectFirst("span")?.text()?.trim()?.trimEnd(':', '：') == label
        }
        val title = rowValue("标题")?.select("span")?.getOrNull(1)?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: meta("meta[property=og:title]")?.substringBefore(" | AVToday")?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: code
        val uploadTime = rowValue("上架日期")?.select("span")?.getOrNull(1)?.text()?.trim()
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val actressAnchor = rowValue("女优")?.selectFirst("a[href*=/actor/]")
            ?: doc.selectFirst(".detail-container a[href*=/actor/]")
        val actressName = actressAnchor?.text()?.trim()?.takeIf { it.isNotEmpty() }
        // Tag anchors carry a duplicate class attribute, so select by
        // href, not by the hashtag_link class.
        val tagAnchors = rowValue("标签")?.select("a[href*=/search]")
            .orEmpty()
            .filter { it.text().trim().isNotEmpty() }
            .distinctBy { it.text().trim() }
            .take(MAX_TAGS)
        val sources = parseSources(playerHtml)
        if (sources.isEmpty()) {
            throw DomainException(
                DomainError.Parse("AVToday player page has no playable source.")
            )
        }
        return HanimeVideo(
            videoCode = code,
            title = title,
            coverUrl = meta("meta[property=og:image]")?.let { absoluteUrl(it) },
            chineseTitle = null,
            // Meta description is "<code> <title>" (verified 2026-12-18);
            // the detail page carries no separate intro text, so only keep
            // a meta value that says materially more than the title.
            description = meta("meta[name=description]")
                ?.removePrefix(code)?.trim()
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
            sources = sources,
            relatedHanimes = related,
            artist = actressName?.let { name ->
                Artist(
                    name = name,
                    // No actress avatar on the site; UI uses the site logo.
                    avatarUrl = "",
                    genre = actressAnchor?.attr("href")?.trim()
                        ?.takeIf { it.startsWith("/chs/actor/") }
                        ?: name,
                )
            },
        )
    }

    private fun parseSources(playerHtml: String): List<PlaybackSource> {
        fun variable(name: String): String? =
            Regex("""var\s+$name\s*=\s*'([^']*)'""").find(playerHtml)
                ?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.startsWith("http") }
        val sources = mutableListOf<PlaybackSource>()
        variable("m3u8_url")?.let { url ->
            sources += PlaybackSource(
                label = "HLS",
                url = url,
                contentType = "application/x-mpegURL",
                isDefault = true,
                referer = "$baseUrl/",
            )
        }
        variable("video_link")?.let { url ->
            sources += PlaybackSource(
                label = "MP4",
                url = url,
                contentType = "video/mp4",
                isDefault = sources.isEmpty(),
                referer = "$baseUrl/",
            )
        }
        return sources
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

    /** Percent-encodes non-ASCII path segments (catalog / actress names). */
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

    private data class AvTodayCategory(val id: String, val title: String, val path: String)

    companion object {
        const val DEFAULT_BASE_URL = "https://avtoday.io"

        val DOMAIN_OPTIONS = listOf(
            SiteDomainOption(url = DEFAULT_BASE_URL, label = "主域名"),
        )

        private const val HOME_SECTION_TIMEOUT_MILLIS = 15_000L
        private const val MAX_SECTION_ITEMS = 18
        private const val MAX_RELATED = 18
        private const val MAX_TAGS = 20

        private val COVER_STYLE_REGEX =
            Regex("""background:\s*url\(['"]?([^'")]+)['"]?\)""")

        /**
         * 新片上架/人气视频 plus the 16 catalog categories in site nav
         * order. Catalog slugs keep the site's traditional-Chinese
         * names; display titles are simplified.
         */
        private val CATEGORIES = listOf(
            AvTodayCategory("new", "新片上架", "/chs/new.html"),
            AvTodayCategory("hot", "人气视频", "/chs/hot.html"),
            AvTodayCategory("中文字幕", "中文字幕", "/chs/catalog/中文字幕.html"),
            AvTodayCategory("無碼", "无码", "/chs/catalog/無碼.html"),
            AvTodayCategory("絲襪", "丝袜", "/chs/catalog/絲襪.html"),
            AvTodayCategory("FC2", "FC2", "/chs/catalog/FC2.html"),
            AvTodayCategory("多人", "多人", "/chs/catalog/多人.html"),
            AvTodayCategory("長腿", "长腿", "/chs/catalog/長腿.html"),
            AvTodayCategory("巨乳", "巨乳", "/chs/catalog/巨乳.html"),
            AvTodayCategory("自慰", "自慰", "/chs/catalog/自慰.html"),
            AvTodayCategory("素人", "素人", "/chs/catalog/素人.html"),
            AvTodayCategory("足交", "足交", "/chs/catalog/足交.html"),
            AvTodayCategory("潮吹", "潮吹", "/chs/catalog/潮吹.html"),
            AvTodayCategory("痴女", "痴女", "/chs/catalog/痴女.html"),
            AvTodayCategory("熟女", "熟女", "/chs/catalog/熟女.html"),
            AvTodayCategory("制服", "制服", "/chs/catalog/制服.html"),
            AvTodayCategory("人妻", "人妻", "/chs/catalog/人妻.html"),
            AvTodayCategory("泡泡浴", "泡泡浴", "/chs/catalog/泡泡浴.html"),
        )

        private val HOME_CATEGORY_IDS = setOf("new", "hot", "中文字幕", "無碼")
    }
}
