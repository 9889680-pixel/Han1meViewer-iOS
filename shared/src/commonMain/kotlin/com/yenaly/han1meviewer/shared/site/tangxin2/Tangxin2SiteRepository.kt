package com.yenaly.han1meviewer.shared.site.tangxin2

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
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 集合站 (internal id tangxin2): the 麻豆 CMS aggregator behind the
 * madou plugin, via its JSON API `api.php/provide/vod`, verified
 * from the cloud 2026-12-18 (guest, no Cloudflare challenge).
 * All 20 plugin categories are exposed (糖心Vlog first, as in the
 * plugin home); search covers the whole site.
 *
 * - Domains rotate 91md.me -> www.91md.me -> madou.io ->
 *   www.madou.io (the plugin fix for the madou.io TLS failure on
 *   device); the first domain that answers is remembered for the
 *   rest of the session. A user-picked domain is tried first.
 * - Lists: `ac=detail&t=<type_id>&pg=<n>` (30 a page, 糖心Vlog
 *   total 2091). Search: `ac=detail&wd=` returns full items in
 *   one request (the plugin's two-step `ac=list` + `ac=detail&ids=`
 *   chain is only the empty-result fallback).
 * - Detail: `ac=detail&ids=<vod_id>`; `vod_play_url` carries the
 *   direct HLS URL (lines split by $$$, episodes by #, name$url).
 *   Covers stay on their bare-IP host (the CDN rewrite 404s for
 *   older categories).
 * - The author name rides in the title at the start
 *   (HongKongDoll玩偶姐姐.…), the middle
 *   (厂牌.编号.作者.标题 / 厂牌.作者.标题) or the end
 *   (「糖心Vlog.标题-樱桃奈」); `vod_actor` wins when present.
 *   Tapping the author card searches the author name site-wide.
 *   Avatar is empty so the UI falls back to the site logo.
 * - No account system and no comment thread; the account card
 *   reads 本站无需登录 and no 评论 segment is shown.
 */
class Tangxin2SiteRepository(
    sessionStore: SessionStore,
    baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
) : SiteContentRepository {

    override val siteId: SiteId = SiteId.Tangxin2

    override val baseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    /** Last domain that answered; tried first on the next request. */
    private var workingBase: String? = null

    override suspend fun home(requireSession: Boolean): HomePage {
        // Titles first, cards lazy: return every category as an
        // entry section immediately and let the UI lazy-load each
        // shelf (bounded concurrency + cache + retry there).
        // Fetching all 21 rails up front — even batched — left the
        // whole home spinning on device. Only 最新更新 is fetched
        // here, bounded, for the banner/first shelf; its failure
        // just leaves it as another lazy entry, never a dead page.
        val latest = runCatching {
            withTimeoutOrNull(HOME_SECTION_TIMEOUT_MILLIS) {
                val page = listPage(LATEST.typeId, page = 1)
                HomeSection(
                    key = "${LATEST.title}|${LATEST.id}",
                    title = LATEST.title,
                    items = page.items.take(MAX_SECTION_ITEMS),
                )
            }
        }.getOrNull()?.takeIf { it.items.isNotEmpty() }
        val sections = listOf(
            latest ?: HomeSection(
                key = "${LATEST.title}|${LATEST.id}",
                title = LATEST.title,
                items = emptyList(),
            )
        ) + CATEGORIES.map { category ->
            HomeSection(
                key = "${category.title}|${category.id}",
                title = category.title,
                items = emptyList(),
            )
        }
        return HomePage(
            csrfToken = null,
            avatarUrl = null,
            username = null,
            banners = emptyList(),
            sections = sections,
            userId = null,
        )
    }

    override suspend fun catalog(): SiteCatalog = SiteCatalog(
        categories = CATEGORIES.map { SiteCatalogOption(it.title, it.id) },
        homeSections = homeSectionOptions(),
    )

    private fun homeSectionOptions(): List<SiteCatalogOption> =
        (listOf(LATEST) + CATEGORIES)
            .map { SiteCatalogOption(it.title, "${it.title}|${it.id}") }

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val requestedPage = page.coerceAtLeast(1)
        val genre = params.genre?.trim()?.substringAfterLast('|')?.trim().orEmpty()
        val keyword = params.keyword.trim()
        val authorName = genre.removePrefix(AUTHOR_PREFIX)
            .takeIf { genre.startsWith(AUTHOR_PREFIX) && it.isNotEmpty() }
        return when {
            authorName != null -> searchKeyword(authorName, requestedPage)
            keyword.isNotEmpty() -> searchKeyword(keyword, requestedPage)
            genre == LATEST.id -> listPage(typeId = null, page = requestedPage)
            else -> {
                // Unknown/empty genre (empty keyword submit, stale
                // route) shows 最新更新, not a silent 糖心Vlog list.
                val category = CATEGORIES.firstOrNull { it.id == genre }
                listPage(category?.typeId, requestedPage)
            }
        }
    }

    /** Category / latest list: `ac=detail[&t=<id>]&pg=<n>`. */
    private suspend fun listPage(typeId: Int?, page: Int): PageResult<HanimeInfo> {
        val typeQuery = typeId?.let { "&t=$it" }.orEmpty()
        val root = api("ac=detail$typeQuery&pg=$page")
        return withContext(Dispatchers.Default) {
            val items = root.listItems().mapNotNull { parseItem(it) }
            val pageCount = root.intField("pagecount") ?: page
            PageResult(items = items, page = page, hasNext = page < pageCount)
        }
    }

    /**
     * Site-wide title-keyword search. Author works are the same
     * search with the author name as keyword (the name rides in
     * the title), per David. `ac=detail&wd=` returns full items
     * in one request (cloud-verified: 小桃 total 172, 樱桃奈 1);
     * the older two-step `ac=list` + `ac=detail&ids=` chain came
     * back empty on device for author taps, so it is only the
     * fallback when the direct search finds nothing.
     */
    private suspend fun searchKeyword(keyword: String, page: Int): PageResult<HanimeInfo> {
        val direct = api("ac=detail&wd=${encodeQuery(keyword)}&pg=$page")
        val directItems = withContext(Dispatchers.Default) {
            direct.listItems().mapNotNull { parseItem(it) }
        }
        if (directItems.isNotEmpty()) {
            val pageCount = direct.intField("pagecount") ?: page
            return PageResult(items = directItems, page = page, hasNext = page < pageCount)
        }
        val root = api("ac=list&wd=${encodeQuery(keyword)}&pg=$page")
        val ids = withContext(Dispatchers.Default) {
            root.listItems().mapNotNull { it.stringField("vod_id") }
        }
        val pageCount = root.intField("pagecount") ?: page
        if (ids.isEmpty()) {
            return PageResult(items = emptyList(), page = page, hasNext = false)
        }
        val detail = api("ac=detail&ids=${ids.joinToString(",")}")
        return withContext(Dispatchers.Default) {
            val byId = detail.listItems().associateBy { it.stringField("vod_id") }
            val items = ids.mapNotNull { byId[it] }.mapNotNull { parseItem(it) }
            PageResult(items = items, page = page, hasNext = page < pageCount)
        }
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val code = videoCode.trim().trim('/')
            .takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } }
            ?: throw DomainException(DomainError.Parse("集合站 video code is empty."))
        val root = api("ac=detail&ids=$code")
        val vod = withContext(Dispatchers.Default) { root.listItems().firstOrNull() }
            ?: throw DomainException(DomainError.Parse("集合站 video not found."))
        val related = runCatching {
            // vod_rel_vod carries explicit related ids when the CMS
            // fills it; otherwise fall back to the same category.
            val relIds = vod.stringField("vod_rel_vod").orEmpty()
                .split(',', '，', ' ')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.all { c -> c.isDigit() } && it != code }
            if (relIds.isNotEmpty()) {
                val relRoot = api("ac=detail&ids=${relIds.take(MAX_RELATED).joinToString(",")}")
                withContext(Dispatchers.Default) {
                    relRoot.listItems().mapNotNull { parseItem(it) }
                }
            } else {
                val typeId = vod.intField("type_id")
                if (typeId == null) {
                    emptyList()
                } else {
                    listPage(typeId, page = 1).items
                        .filter { it.videoCode != code }
                        .take(MAX_RELATED)
                }
            }
        }.getOrDefault(emptyList())
        return withContext(Dispatchers.Default) { parseVideo(vod, code, related) }
    }

    /** No comment thread on this site. */
    override suspend fun comments(videoCode: String): VideoComments =
        VideoComments(comments = emptyList())

    // ------------------------------------------------------------- network

    /**
     * One CMS API call with domain rotation: the remembered working
     * domain (or the user-picked one) first, then the plugin order.
     * A domain only counts as working when it returns code == 1 JSON.
     */
    private suspend fun api(query: String): JsonObject {
        // Remembered working domain first, then the user-picked
        // domain (preset or custom mirror), then the rotation.
        // The picked preset used to be skipped here, so picking
        // e.g. www.madou.io in 网络 never actually took priority.
        val candidates = buildList {
            workingBase?.let { add(it) }
            add(baseUrl)
            addAll(DOMAIN_CANDIDATES)
        }.distinct()
        var lastFailure: Throwable? = null
        for (base in candidates) {
            try {
                // Bounded per domain: a hanging domain must not eat
                // the HTTP client's full 30s before rotation moves
                // on (four domains stacked left shelves spinning).
                val root = withTimeoutOrNull(DOMAIN_TIMEOUT_MILLIS) {
                    fetchJson(base, query)
                } ?: throw DomainException(
                    DomainError.Network("集合站 request timed out on $base.")
                )
                workingBase = base
                return root
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A remembered domain that just failed is not
                // retried first on every following request.
                if (base == workingBase) workingBase = null
                lastFailure = e
            }
        }
        throw lastFailure
            ?: DomainException(DomainError.Network("集合站 request failed."))
    }

    private suspend fun fetchJson(base: String, query: String): JsonObject {
        val response = client.get("$base/api.php/provide/vod/?$query") {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(HttpHeaders.Accept, "application/json,text/plain,*/*;q=0.8")
            header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9")
            header(HttpHeaders.Referrer, "$base/")
            cookieBridge.applyStoredCookies(this, requireSession = false)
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
                DomainError.Network("集合站 request failed.", response.status.value)
            )
        }
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }
            .getOrElse {
                throw DomainException(DomainError.Parse("集合站 returned non-JSON data."))
            }
        if (root.intField("code") != 1) {
            throw DomainException(DomainError.Parse("集合站 API returned an error."))
        }
        return root
    }

    // ------------------------------------------------------------- parsing

    private fun parseItem(vod: JsonObject): HanimeInfo? {
        val id = vod.stringField("vod_id")?.takeIf { it.isNotEmpty() } ?: return null
        val title = vod.stringField("vod_name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        return HanimeInfo(
            title = title,
            videoCode = id,
            coverUrl = coverUrlOf(vod),
            detailUrl = "${workingBase ?: baseUrl}/index.php/vod/detail/id/$id.html",
            duration = durationOf(vod),
            views = vod.stringField("vod_hits")?.takeIf { it.isNotEmpty() && it != "0" }
                ?.let { "$it 次观看" },
            uploadTime = dateOf(vod),
            genre = vod.intField("type_id")?.let { "cat:$it" },
            currentArtist = authorOf(vod, title),
        )
    }

    private fun parseVideo(
        vod: JsonObject,
        code: String,
        related: List<HanimeInfo>,
    ): HanimeVideo {
        val title = vod.stringField("vod_name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw DomainException(DomainError.Parse("集合站 detail has no title."))
        val sources = playSources(
            vod.stringField("vod_play_url").orEmpty(),
            vod.stringField("vod_play_from").orEmpty(),
        )
        if (sources.isEmpty()) {
            throw DomainException(DomainError.Parse("集合站 detail has no playable source."))
        }
        val typeId = vod.intField("type_id")
        val typeName = vod.stringField("type_name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: CATEGORIES.firstOrNull { it.typeId == typeId }?.title
        val extraTags = listOfNotNull(
            vod.stringField("vod_tag"),
            vod.stringField("vod_class"),
            vod.stringField("vod_area"),
            vod.stringField("vod_lang"),
            vod.stringField("vod_year")?.takeIf { it != "0" },
        )
            .flatMap { it.split(',', '，', '/', ' ') }
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != typeName }
            .distinct()
        val tags = listOfNotNull(typeName) + extraTags
        val tagRoutes = tags.map { tag ->
            if (tag == typeName && typeId != null) "cat:$typeId" else ""
        }
        val authorName = authorOf(vod, title)
        return HanimeVideo(
            videoCode = code,
            title = title,
            coverUrl = coverUrlOf(vod),
            chineseTitle = null,
            description = (vod.stringField("vod_content")
                ?: vod.stringField("vod_blurb"))
                ?.replace(HTML_TAG_REGEX, "")?.trim()?.takeIf { it.isNotEmpty() },
            uploadTime = dateOf(vod)
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            views = vod.stringField("vod_hits")?.takeIf { it.isNotEmpty() && it != "0" },
            tags = tags.take(MAX_TAGS),
            tagRoutes = tagRoutes.take(MAX_TAGS),
            sources = sources,
            relatedHanimes = related,
            artist = authorName?.let { name ->
                Artist(
                    name = name,
                    // No author avatar on the site; UI uses the site logo.
                    avatarUrl = "",
                    genre = AUTHOR_PREFIX + name,
                )
            },
        )
    }

    /**
     * `vod_play_url`: lines by $$$, episodes by #, `name$url`;
     * `vod_play_from` names the lines in the same $$$ order.
     */
    private fun playSources(raw: String, fromRaw: String): List<PlaybackSource> {
        val lineNames = fromRaw.split("$$$")
        val seen = LinkedHashSet<String>()
        val sources = mutableListOf<PlaybackSource>()
        for ((lineIndex, line) in raw.split("$$$").withIndex()) {
            for (episode in line.split('#')) {
                val parts = episode.split('$')
                val url = (if (parts.size > 1) parts[1] else parts[0]).trim()
                if (!url.startsWith("https://") || !seen.add(url)) continue
                val lineName = lineNames.getOrNull(lineIndex)?.trim()
                    ?.takeIf { lineNames.size > 1 && it.isNotEmpty() && it != "no" }
                sources.add(
                    PlaybackSource(
                        label = lineName
                            ?: if (sources.isEmpty()) "默认" else "线路${sources.size + 1}",
                        url = url,
                        contentType = if (url.contains(".m3u8")) {
                            "application/x-mpegURL"
                        } else {
                            "video/mp4"
                        },
                        isDefault = sources.isEmpty(),
                    )
                )
                if (sources.size >= MAX_SOURCES) return sources
            }
        }
        return sources
    }

    /** Cover: vod_pic, then thumb/slide/screenshot fallbacks. */
    private fun coverUrlOf(vod: JsonObject): String? =
        listOf("vod_pic", "vod_pic_thumb", "vod_pic_slide", "vod_pic_screenshot")
            .firstNotNullOfOrNull { coverUrl(vod.stringField(it)) }

    /**
     * Cover URLs stay as the CMS gives them (bare-IP host with
     * port, cert verifies for the IP). Rewriting the host to
     * t27.cdn2020.com only worked for recent 糖心 covers; older
     * categories （天美/蜜桃/皇家/兔子/性视界…) 404 there while
     * the raw URL is 200 image/jpeg — cloud-verified across all
     * 20 categories (2026-12-18).
     */
    private fun coverUrl(raw: String?): String? {
        var url = raw?.trim().orEmpty()
        if (url.startsWith("http://")) url = "https://" + url.removePrefix("http://")
        if (!url.startsWith("https://")) return null
        return url
    }

    /** Date: vod_time, then vod_pubdate. */
    private fun dateOf(vod: JsonObject): String? =
        listOf("vod_time", "vod_pubdate")
            .firstNotNullOfOrNull { field ->
                vod.stringField(field)?.substringBefore(' ')?.trim()
                    ?.takeIf { it.isNotEmpty() && it != "0" }
            }

    private fun durationOf(vod: JsonObject): String? {
        val remarks = vod.stringField("vod_remarks")?.trim().orEmpty()
        if (DURATION_REGEX.matches(remarks)) return remarks
        return vod.stringField("vod_duration")?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun authorOf(vod: JsonObject, title: String): String? =
        listOf("vod_actor", "vod_author")
            .firstNotNullOfOrNull { field ->
                vod.stringField(field)?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { cleanAuthorName(it) }
            }
            ?: parseAuthorName(title)

    /**
     * Author name from the title, in the positions this CMS uses
     * (1800-title cloud sample 2026-12-18, all 20 categories):
     * - start: 「HongKongDoll玩偶姐姐.标题」, uploader「tenshigao-…」
     * - middle: 「厂牌.编号.作者.标题」(the dominant form; 322 of
     *   384 vod_actor values sit in this segment) and
     *   「厂牌.作者.标题」
     * - end: 「糖心Vlog.标题-樱桃奈」, 「标题・作者」, 「…【作者】」
     * Returns null when no short name is present, so the author
     * card only shows for a name the title actually carries. The
     * old tail-only parse hit 415/1800 and matched 0 vod_actor
     * values; this hits 1127/1800 and matches 373/384.
     */
    private fun parseAuthorName(title: String): String? {
        val text = title.trim()
        BRACKET_AUTHOR_REGEX.find(text)?.groupValues?.getOrNull(1)
            ?.let { cleanAuthorName(it)?.let { name -> return name } }
        if (text.startsWith("HongKongDoll玩偶姐姐") || text.startsWith("玩偶姐姐")) {
            return "玩偶姐姐"
        }
        val segments = text.split('.').map { it.trim() }
        // Middle: 厂牌.编号.作者.标题
        if (segments.size >= 4 && isCodeSegment(segments[1])) {
            val candidate = segments[2]
            if (candidate.length <= 6 && candidate.none { it.isDigit() }) {
                cleanAuthorName(candidate)?.let { return it }
            }
        }
        // Middle: 厂牌.作者.标题
        if (segments.size >= 3 &&
            STUDIO_MARKERS.any { it in segments[0] } &&
            !isCodeSegment(segments[1])
        ) {
            val candidate = segments[1]
            if (candidate.length <= 5 &&
                candidate.none { it.isDigit() } &&
                segments[2].length >= 3
            ) {
                cleanAuthorName(candidate)?.let { return it }
            }
        }
        // End: 标题-作者 / 标题・作者 (short suffix only, so a
        // code dash like PH-180.标题 or a long title phrase after
        // the dash is not mistaken for a name).
        for (separator in listOf('・', '·', '-')) {
            if (separator !in text) continue
            val suffix = text.substringAfterLast(separator).trim()
            val hasCjk = suffix.any { it.code in 0x4E00..0x9FFF }
            val plausible = if (hasCjk) {
                suffix.length <= 6
            } else {
                suffix.length <= 16 && ASCII_AUTHOR_REGEX.matches(suffix)
            }
            if (plausible) {
                cleanAuthorName(suffix.replace(" ", ""))?.let { return it }
            }
        }
        // Start: uploader prefix「tenshigao-3918…」.
        ASCII_PREFIX_REGEX.find(text)?.groupValues?.getOrNull(1)
            ?.let { return it }
        return null
    }

    /** 番号 segment: ASCII letters/digits/dash with at least one digit. */
    private fun isCodeSegment(segment: String): Boolean =
        segment.any { it.isDigit() } && CODE_SEGMENT_REGEX.matches(segment)

    private fun cleanAuthorName(raw: String): String? {
        val name = raw.trim().trim('・', '·', ' ', '　')
        if (name.length !in 2..12) return null
        if (listOf("糖心", "传媒", "视频", "社区", "制片厂").any { it in name }) return null
        if (name.first().isDigit()) return null
        if (name.any { it.isWhitespace() || it in "，。！？、/・·-—()（）.【】" }) return null
        if (name in NON_AUTHOR_SEGMENTS) return null
        return name
    }

    private fun encodeQuery(keyword: String): String {
        val bytes = keyword.encodeToByteArray()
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

    private data class Tangxin2Category(
        val id: String,
        val title: String,
        val typeId: Int?,
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://91md.me"

        /** Plugin domain rotation order; first that answers wins. */
        private val DOMAIN_CANDIDATES = listOf(
            "https://91md.me",
            "https://www.91md.me",
            "https://madou.io",
            "https://www.madou.io",
        )

        val DOMAIN_OPTIONS = listOf(
            SiteDomainOption(url = "https://91md.me", label = "主域名"),
            SiteDomainOption(url = "https://www.91md.me", label = "备用"),
            SiteDomainOption(url = "https://madou.io", label = "备用"),
            SiteDomainOption(url = "https://www.madou.io", label = "备用"),
        )

        private const val AUTHOR_PREFIX = "author:"
        private const val MAX_SECTION_ITEMS = 18
        private const val MAX_RELATED = 18
        private const val MAX_TAGS = 20
        private const val MAX_SOURCES = 12
        private const val HOME_SECTION_TIMEOUT_MILLIS = 12_000L
        private const val DOMAIN_TIMEOUT_MILLIS = 15_000L

        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val DURATION_REGEX = Regex("""\d{1,2}:\d{2}(:\d{2})?""")
        private val BRACKET_AUTHOR_REGEX = Regex("""【([^】]{2,12})】""")
        private val CODE_SEGMENT_REGEX = Regex("""[A-Za-z0-9\-_]+""")
        private val ASCII_AUTHOR_REGEX = Regex("""[A-Za-z][A-Za-z0-9_ ]*""")
        private val ASCII_PREFIX_REGEX = Regex("""^([A-Za-z][A-Za-z0-9_]{2,15})[-_]""")

        /** Studio/brand words that mark a title's first segment. */
        private val STUDIO_MARKERS = listOf(
            "传媒", "映画", "视频", "社区", "制片厂", "色控", "先生",
            "杏吧", "杳吧", "糖心", "玩偶姐姐", "萝莉", "香蕉", "焦点",
            "内涵", "大象", "天美", "蜜桃", "皇家", "星空", "海角",
            "乌鸦", "性视界", "果冻", "爱神", "凹凸", "映秀", "大黄鸭",
            "扣扣", "SA国际", "mini", "PsychoPorn", "麻豆", "91", "兔子",
            "成人头条", "精东",
        )

        /** Short title segments that are not author names. */
        private val NON_AUTHOR_SEGMENTS = setOf(
            "上集", "下集", "中集", "第一集", "第二集", "最新",
            "私信短片", "番外篇", "特别篇", "情侣游戏",
        )

        private val LATEST = Tangxin2Category("latest", "最新更新", null)

        /** All 20 plugin categories, in plugin home order. */
        private val CATEGORIES = listOf(
            Tangxin2Category("cat:27", "糖心Vlog", 27),
            Tangxin2Category("cat:1", "麻豆视频", 1),
            Tangxin2Category("cat:2", "91制片厂", 2),
            Tangxin2Category("cat:3", "天美传媒", 3),
            Tangxin2Category("cat:4", "蜜桃传媒", 4),
            Tangxin2Category("cat:5", "皇家华人", 5),
            Tangxin2Category("cat:6", "星空传媒", 6),
            Tangxin2Category("cat:7", "精东影业", 7),
            Tangxin2Category("cat:8", "海角社区", 8),
            Tangxin2Category("cat:9", "成人头条", 9),
            Tangxin2Category("cat:10", "乌鸦传媒", 10),
            Tangxin2Category("cat:20", "兔子先生", 20),
            Tangxin2Category("cat:21", "杏吧原创", 21),
            Tangxin2Category("cat:22", "玩偶姐姐", 22),
            Tangxin2Category("cat:23", "mini传媒", 23),
            Tangxin2Category("cat:24", "大象传媒", 24),
            Tangxin2Category("cat:25", "91视频", 25),
            Tangxin2Category("cat:26", "PsychoPorn", 26),
            Tangxin2Category("cat:29", "萝莉社", 29),
            Tangxin2Category("cat:30", "性视界", 30),
        )
    }
}

private fun JsonObject.listItems(): List<JsonObject> =
    (this["list"] as? JsonArray)
        ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
        .orEmpty()

private fun JsonObject.stringField(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.intField(name: String): Int? =
    (this[name] as? JsonPrimitive)?.intOrNull
        ?: (this[name] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
