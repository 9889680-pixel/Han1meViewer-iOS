package com.yenaly.han1meviewer.shared.site.missav

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.yenaly.han1meviewer.shared.model.Artist
import com.yenaly.han1meviewer.shared.model.DomainError
import com.yenaly.han1meviewer.shared.model.DomainException
import com.yenaly.han1meviewer.shared.model.HanimeInfo
import com.yenaly.han1meviewer.shared.model.HanimeVideo
import com.yenaly.han1meviewer.shared.model.HomePage
import com.yenaly.han1meviewer.shared.model.HomeSection
import com.yenaly.han1meviewer.shared.model.MySubscriptions
import com.yenaly.han1meviewer.shared.model.PageResult
import com.yenaly.han1meviewer.shared.model.PlaybackSource
import com.yenaly.han1meviewer.shared.model.SearchParams
import com.yenaly.han1meviewer.shared.model.SubscriptionItem
import com.yenaly.han1meviewer.shared.model.UserPlaylist
import com.yenaly.han1meviewer.shared.model.UserPlaylistPage
import com.yenaly.han1meviewer.shared.model.UserVideoListPage
import com.yenaly.han1meviewer.shared.model.UserVideoListType
import com.yenaly.han1meviewer.shared.model.VideoComments
import com.yenaly.han1meviewer.shared.network.createHan1meHttpClient
import com.yenaly.han1meviewer.shared.network.hasCloudflareChallengeBody
import com.yenaly.han1meviewer.shared.network.hasCloudflareIpBlockBody
import com.yenaly.han1meviewer.shared.repository.HanimeNetworkDefaults
import com.yenaly.han1meviewer.shared.session.KtorCookieBridge
import com.yenaly.han1meviewer.shared.session.SessionStore
import com.yenaly.han1meviewer.shared.site.SiteCatalog
import com.yenaly.han1meviewer.shared.site.SiteCatalogOption
import com.yenaly.han1meviewer.shared.site.SiteContentRepository
import com.yenaly.han1meviewer.shared.site.entryHomeSections
import com.yenaly.han1meviewer.shared.site.scrapedLinkOrder
import com.yenaly.han1meviewer.shared.util.currentEpochMillis
import com.yenaly.han1meviewer.shared.site.SiteId
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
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
 * MissAV (missav.fans, mirrors missav.media / missav.mrst.one) content provider.
 *
 * Everything lives under the `/cn/` locale prefix: list pages are
 * `/cn/<category>`, genre pages `/cn/genres/<name>`, search is
 * `/cn/search/<keyword>` and a video detail page is `/cn/<slug>` where the
 * slug is the lower-case dvd id (optionally suffixed, e.g.
 * `hmn-916-chinese-subtitle`). [HanimeInfo.videoCode] is that slug.
 *
 * The detail page hides its HLS sources in a Dean Edwards packed script
 * (`eval(function(p,a,c,k,e,d){...})`); [unpackPackedScript] re-implements
 * that unpacking in plain Kotlin — no JS engine — and the unpacked
 * `source` / `source842` / `source1280` assignments carry the master
 * playlist plus the concrete quality playlists that actually exist.
 *
 * Requests go through the shared client (whose validator throws
 * [DomainError.CloudflareBlocked]) with the same mobile-Safari user agent
 * the WebView verification uses, and carry the stored cookies for the
 * current domain — including the `cf_clearance` synced back after
 * verification and any login session — via [KtorCookieBridge]. The Swift
 * layer reacts to the blocked error by presenting the WebView and retrying.
 *
 * Covers and streams are served from `*.mrstcdn.store` and need no Referer
 * (verified from the cloud: cover and m3u8 both answer 200 bare), so cover
 * URLs are handed to the image loader as-is. The legacy `fourhoi.com` /
 * `c.surrit.com` hosts the old plugin source rewrote to no longer answer;
 * if a page still references them they are rewritten to the current CDN
 * hosts (`d-surrit.mrstcdn.store` for covers, `c-surrit.mrstcdn.store`
 * for streams).
 *
 * MissAV has no comment thread. Account pages (saved / playlists /
 * history / saved actresses) are login-gated on the site; they are parsed
 * with the stored session when present and report an auth error /
 * `authRequired` for guests.
 */
class MissAvSiteRepository(
    sessionStore: SessionStore,
    baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
) : SiteContentRepository {

    override val siteId: SiteId = SiteId.MissAv

    override val baseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    override suspend fun home(requireSession: Boolean): HomePage {
        // One list request per home section, concurrently, with the
        // category-order scrape running alongside instead of serially
        // before them. Every request is time-bounded well under the
        // shared client's 30s timeout: on a network where the domain
        // hangs (connect tarpit / stalled challenge) the old shape
        // spun for the scrape timeout plus a section timeout (~60s)
        // before surfacing anything. A section that fails or times
        // out is dropped instead of taking the whole home page down;
        // if every section fails the first error (typically
        // CloudflareBlocked) is rethrown so the UI lands on its error
        // state with retry / verification instead of loading forever.
        val (ordered, results) = supervisorScope {
            val orderDeferred = async { scrapedCategories() }
            val sectionDeferreds = HOME_CATEGORIES.map { category ->
                async {
                    runCatching {
                        val section = withTimeoutOrNull(HOME_SECTION_TIMEOUT_MILLIS) {
                            val html = fetch(category.path, requireSession = requireSession)
                            val items = withContext(Dispatchers.Default) {
                                parseListItems(Ksoup.parse(html, this@MissAvSiteRepository.baseUrl))
                            }
                            HomeSection(
                                key = "${category.title}|${category.id}",
                                title = category.title,
                                items = items.take(MAX_SECTION_ITEMS),
                            )
                        }
                        section ?: throw DomainException(
                            DomainError.Network("MissAV home section timed out.")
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
            throw DomainException(DomainError.Parse("MissAV home page returned no videos."))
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

    override suspend fun catalog(): SiteCatalog = SiteCatalog(
        categories = CATEGORIES.map { SiteCatalogOption(it.title, it.id) },
        sorts = listOf(
            SiteCatalogOption("发行日期", "released_at"),
            SiteCatalogOption("最近更新", "published_at"),
            SiteCatalogOption("收藏数", "saved"),
            SiteCatalogOption("今日浏览", "today_views"),
            SiteCatalogOption("本周浏览", "weekly_views"),
            SiteCatalogOption("本月浏览", "monthly_views"),
            SiteCatalogOption("总浏览", "views"),
        ),
        homeSections = homeSectionOptions(scrapedCategories()),
    )

    /**
     * Fetched home rails first, then every remaining category as an
     * entry, each group in the site homepage's own link order.
     */
    private fun homeSectionOptions(ordered: List<MissAvCategory>): List<SiteCatalogOption> =
        (ordered.filter { it in HOME_CATEGORIES } + ordered.filter { it !in HOME_CATEGORIES })
            .map { SiteCatalogOption(it.title, "${it.title}|${it.id}") }

    private var cachedCategoryOrder: List<MissAvCategory>? = null
    private var cachedCategoryOrderAt: Long = 0L

    /**
     * Category order scraped from the site's own home page links, so
     * homepage layout changes flow into the default section order.
     * Falls back to the built-in table (home rails first) when the home
     * page cannot be fetched or links too few known categories.
     */
    private suspend fun scrapedCategories(): List<MissAvCategory> {
        val now = currentEpochMillis()
        cachedCategoryOrder?.let { cached ->
            if (now - cachedCategoryOrderAt < CATEGORY_ORDER_TTL_MILLIS) return cached
        }
        // Bounded: the order scrape is cosmetic, it must never hold
        // the home page (or the section-order page) hostage on a
        // hanging network; the built-in table is the fallback.
        val html = runCatching {
            withTimeoutOrNull(CATEGORY_ORDER_TIMEOUT_MILLIS) { fetch("/cn/") }
        }.getOrNull()
        val scraped = html?.let {
            scrapedLinkOrder(it, CATEGORIES) { category ->
                listOf(category.path, (category.path).trimEnd('/'))
            }
        }.orEmpty()
        val ordered = if (scraped.size >= 2) {
            scraped + CATEGORIES.filter { it !in scraped }
        } else {
            HOME_CATEGORIES + CATEGORIES.filter { it !in HOME_CATEGORIES }
        }
        cachedCategoryOrder = ordered
        cachedCategoryOrderAt = now
        return ordered
    }

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val requestedPage = page.coerceAtLeast(1)
        val (path, query) = resolveListRequest(params)
        val fullQuery = LinkedHashMap(query)
        params.sort?.let { sort ->
            SORT_VALUES[sort.trim()]?.let { value ->
                if (!fullQuery.containsKey("sort")) fullQuery["sort"] = value
            }
        }
        if (requestedPage > 1) fullQuery["page"] = requestedPage.toString()
        val html = fetch(path, fullQuery)
        return withContext(Dispatchers.Default) {
            val items = parseListItems(Ksoup.parse(html, baseUrl))
            PageResult(items = items, page = requestedPage, hasNext = hasNextPage(html, requestedPage, items))
        }
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val code = normalizeVideoCode(videoCode)
        if (code.isBlank()) {
            throw DomainException(DomainError.Parse("MissAV video code is empty."))
        }
        // Detail HTML and related list only need the code: run
        // them together instead of serially (related failure
        // still falls back to the parsed page's own related).
        val (html, relatedFetched) = supervisorScope {
            val htmlDeferred = async { fetch("/cn/${encodePathSegment(code)}") }
            val relatedDeferred = async {
                runCatching { fetchRelated(code) }
                    .getOrElse { if (it is CancellationException) throw it else emptyList() }
            }
            htmlDeferred.await() to relatedDeferred.await()
        }
        val video = withContext(Dispatchers.Default) { parseVideo(html, code) }
        val related = relatedFetched.ifEmpty { video.relatedHanimes }
        // MissAV shows no actress avatar; the UI substitutes the site logo.
        return video.copy(relatedHanimes = related)
    }

    /** MissAV has no comment thread at all. */
    override suspend fun comments(videoCode: String): VideoComments =
        VideoComments(comments = emptyList())

    // ------------------------------------------------------------- account

    /**
     * MissAV has a single saved-videos list (`/cn/saved`); both shared list
     * types map onto it. Guests get an auth error instead of an empty list
     * so the UI can offer login.
     */
    override suspend fun userVideoList(
        userId: String,
        type: UserVideoListType,
        page: Int,
    ): UserVideoListPage = accountVideoList("/cn/saved", page)

    override suspend fun onlineHistory(userId: String, page: Int): UserVideoListPage =
        accountVideoList("/cn/history", page)

    override suspend fun subscriptions(page: Int): MySubscriptions {
        val html = fetch("/cn/saved/actresses", requireSession = true)
        return withContext(Dispatchers.Default) {
            if (isGuestPage(html)) {
                MySubscriptions(
                    subscriptions = emptyList(),
                    subscriptionVideos = emptyList(),
                    page = page.coerceAtLeast(1),
                    hasNext = false,
                    authRequired = true,
                )
            } else {
                val document = Ksoup.parse(html, baseUrl)
                val names = LinkedHashSet<String>()
                for (anchor in document.select("a[href*=\"/cn/actresses/\"]")) {
                    val slug = anchor.attr("href").substringAfter("/cn/actresses/")
                        .substringBefore('?').trim('/')
                    if (slug.isEmpty() || slug == "ranking" || '/' in slug) continue
                    anchor.text().trim().replace(WHITESPACE_REGEX, " ")
                        .takeIf { it.isNotEmpty() && it.length <= 40 }
                        ?.let(names::add)
                }
                MySubscriptions(
                    subscriptions = names.map { SubscriptionItem(artistName = it, avatarUrl = "") },
                    subscriptionVideos = emptyList(),
                    page = page.coerceAtLeast(1),
                    hasNext = false,
                    authRequired = false,
                )
            }
        }
    }

    override suspend fun playlists(userId: String, page: Int): UserPlaylistPage {
        val requestedPage = page.coerceAtLeast(1)
        val html = fetch("/cn/playlists", requireSession = true)
        return withContext(Dispatchers.Default) {
            if (isGuestPage(html)) {
                throw DomainException(
                    DomainError.Auth("Login required to view MissAV playlists.")
                )
            }
            val document = Ksoup.parse(html, baseUrl)
            val playlists = mutableListOf<UserPlaylist>()
            val seen = mutableSetOf<String>()
            for (anchor in document.select("a[href*=\"/cn/playlists/\"]")) {
                val code = anchor.attr("href").substringAfter("/cn/playlists/")
                    .substringBefore('?').trim('/')
                if (code.isEmpty() || '/' in code || !seen.add(code)) continue
                val title = anchor.text().trim().replace(WHITESPACE_REGEX, " ")
                if (title.isEmpty()) continue
                playlists += UserPlaylist(
                    listCode = code,
                    title = title,
                    total = TOTAL_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0,
                    coverUrl = anchor.selectFirst("img")?.let { img ->
                        listOf("data-src", "src")
                            .firstNotNullOfOrNull { attr -> img.absUrl(attr).takeIf { it.isNotBlank() } }
                    }?.let(::normalizeCoverUrl),
                )
            }
            UserPlaylistPage(
                playlists = playlists,
                csrfToken = null,
                page = requestedPage,
                hasNext = false,
            )
        }
    }

    override suspend fun playlistVideos(listCode: String, page: Int): UserVideoListPage {
        val code = listCode.trim().trim('/').substringAfterLast('/')
        if (code.isBlank()) {
            throw DomainException(DomainError.Parse("MissAV playlist code is empty."))
        }
        return accountVideoList("/cn/playlists/${encodePathSegment(code)}", page)
    }

    private suspend fun accountVideoList(path: String, page: Int): UserVideoListPage {
        val requestedPage = page.coerceAtLeast(1)
        val query = if (requestedPage > 1) mapOf("page" to requestedPage.toString()) else emptyMap()
        val html = fetch(path, query, requireSession = true)
        return withContext(Dispatchers.Default) {
            if (isGuestPage(html)) {
                throw DomainException(
                    DomainError.Auth("Login required to view this MissAV list.")
                )
            }
            val items = parseListItems(Ksoup.parse(html, baseUrl))
            UserVideoListPage(
                items = items,
                listDescription = null,
                csrfToken = null,
                page = requestedPage,
                hasNext = hasNextPage(html, requestedPage, items),
            )
        }
    }

    /** The Alpine root carries `user: null` for guests on every page. */
    private fun isGuestPage(html: String): Boolean = GUEST_USER_REGEX.containsMatchIn(html)

    // ------------------------------------------------------------------ HTTP

    private suspend fun fetch(
        path: String,
        query: Map<String, String> = emptyMap(),
        requireSession: Boolean = false,
    ): String {
        val (cleanPath, inlineQuery) = splitInlineQuery(path)
        val response = client.get(baseUrl + encodePath(cleanPath)) {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9")
            header(HttpHeaders.Referrer, "$baseUrl/cn/")
            inlineQuery.forEach { (name, value) -> parameter(name, value) }
            query.forEach { (name, value) -> parameter(name, value) }
            cookieBridge.applyStoredCookies(this, requireSession)
        }
        cookieBridge.saveUnobservedCookies(response)
        val body = response.bodyAsText()
        // The shared client's validator already throws for 403/503 challenge
        // responses; this also catches a challenge page served with a 200.
        if (body.hasCloudflareIpBlockBody()) {
            throw DomainException(
                DomainError.IpBlocked(
                    "Cloudflare has blocked this network address. Change networks or use another site domain."
                )
            )
        }
        if (body.hasCloudflareChallengeBody() && !body.contains("thumbnail")) {
            throw DomainException(
                DomainError.CloudflareBlocked(
                    "Cloudflare blocked this request. Open the site in the login browser and try again."
                )
            )
        }
        if (response.status.value !in 200..299) {
            throw DomainException(
                DomainError.Network("MissAV request failed.", response.status.value)
            )
        }
        return body
    }

    private fun splitInlineQuery(path: String): Pair<String, Map<String, String>> {
        val queryStart = path.indexOf('?')
        if (queryStart < 0) return path to emptyMap()
        val query = path.substring(queryStart + 1).split('&')
            .mapNotNull { pair ->
                val eq = pair.indexOf('=')
                if (eq <= 0) null else pair.substring(0, eq) to pair.substring(eq + 1)
            }
            .toMap()
        return path.substring(0, queryStart) to query
    }

    /** Percent-encodes non-ASCII path segments (genre / actress names). */
    private fun encodePath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            if (PERCENT_ESCAPE_REGEX.containsMatchIn(segment)) segment
            else encodePathSegment(segment)
        }

    private fun encodePathSegment(segment: String): String {
        val out = StringBuilder()
        for (byte in segment.encodeToByteArray()) {
            val value = byte.toInt() and 0xFF
            val char = value.toChar()
            if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
                char == '-' || char == '.' || char == '_' || char == '~'
            ) {
                out.append(char)
            } else {
                out.append('%')
                out.append(HEX_DIGITS[value shr 4])
                out.append(HEX_DIGITS[value and 0x0F])
            }
        }
        return out.toString()
    }

    // ------------------------------------------------------------ list routing

    private fun resolveListRequest(params: SearchParams): Pair<String, Map<String, String>> {
        val keyword = params.keyword.trim()
        // Home-section keys arrive as "<title>|<genre>"; the genre is
        // the part after the last "|".
        val genre = params.genre?.trim()?.substringAfterLast('|')?.trim()
            ?.takeIf { it.isNotEmpty() && it != "全部" }

        if (keyword.isNotEmpty()) {
            // Exact dvd-id searches only return SSR results lower-cased
            // (`/cn/search/start-679` hits, `START-679` returns none).
            val term = if (DVD_ID_REGEX.matches(keyword)) keyword.lowercase() else keyword
            val query = mutableMapOf<String, String>()
            // A genre that maps onto the site's own search filter rides
            // along; any other genre is dropped in favour of the keyword.
            genre?.let { SEARCH_FILTERS[it] ?: categoryByGenre(it)?.let { c -> SEARCH_FILTERS[c.id] } }
                ?.let { query["filters"] = it }
            return "/cn/search/${encodePathSegment(term)}" to query
        }

        if (genre != null) {
            categoryByGenre(genre)?.let { return it.path to emptyMap() }
            explicitPath(genre)?.let { return it to emptyMap() }
            GENRE_TITLES.firstOrNull { it == genre }?.let {
                return "/cn/genres/${encodePathSegment(it)}" to emptyMap()
            }
            GENRE_ALIASES[genre]?.let { return it to emptyMap() }
            // Unknown genre vocabulary: search it as a keyword rather than
            // guessing a category slug that may not exist.
            return "/cn/search/${encodePathSegment(genre)}" to emptyMap()
        }

        val tags = params.tags.map { it.trim() }.filter { it.isNotEmpty() }
        if (tags.isNotEmpty()) {
            if (tags.size == 1) {
                categoryByGenre(tags[0])?.let { return it.path to emptyMap() }
                GENRE_TITLES.firstOrNull { it == tags[0] }?.let {
                    return "/cn/genres/${encodePathSegment(it)}" to emptyMap()
                }
                GENRE_ALIASES[tags[0]]?.let { return it to emptyMap() }
            }
            return "/cn/search/${encodePathSegment(tags.joinToString(" "))}" to emptyMap()
        }

        params.brands.firstOrNull { it.isNotBlank() }?.let { brand ->
            return "/cn/makers/${encodePathSegment(brand.trim())}" to emptyMap()
        }

        return "/cn/new" to emptyMap()
    }

    private fun categoryByGenre(genre: String): MissAvCategory? {
        val normalized = genre.trim().trim('/').removePrefix("cn/")
        return CATEGORIES.firstOrNull { category ->
            category.id == normalized || category.title == normalized ||
                category.aliases.any { it == normalized }
        }
    }

    /**
     * Genre values that already carry a site path, e.g. `genres/巨乳`,
     * `actresses/星乃莉子`, `makers/SOD`, `directors/JEDI`, `series/<name>`,
     * `labels/<name>` or a full `/cn/...` path.
     */
    private fun explicitPath(genre: String): String? {
        val trimmed = genre.trim().substringBefore('?').trimEnd('/')
        val path = when {
            trimmed.startsWith("/cn/") -> trimmed
            PATH_PREFIXES.any { trimmed.startsWith("$it/") } -> "/cn/$trimmed"
            else -> return null
        }
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.size < 3 || segments.any { it == ".." || it.contains('\\') }) return null
        return path
    }

    // ---------------------------------------------------------------- parsing

    private fun parseListItems(document: Document): List<HanimeInfo> {
        val items = mutableListOf<HanimeInfo>()
        val seen = mutableSetOf<String>()
        for (card in document.select("div.thumbnail")) {
            // Alpine template placeholders link to '#' / javascript:; the
            // first real /cn/<slug> anchor is the video. Category slugs
            // never contain a digit, video slugs always do.
            val link = card.select("a[href]").firstOrNull { anchor ->
                val slug = videoSlugOf(anchor.attr("href"))
                slug != null && slug.any { it.isDigit() } && slug !in NON_VIDEO_SLUGS
            } ?: continue
            val code = videoSlugOf(link.attr("href")) ?: continue
            if (!seen.add(code)) continue

            val img = card.selectFirst("img")
            val title = card.selectFirst("div.my-2 a")?.text()?.trim()
                ?.replace(WHITESPACE_REGEX, " ")
                ?.takeIf { it.isNotEmpty() }
                ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: code.uppercase()
            val cover = img?.let { element ->
                listOf("data-src", "src")
                    .firstNotNullOfOrNull { attr ->
                        element.absUrl(attr).takeIf { it.startsWith("http") }
                    }
            }?.let(::normalizeCoverUrl)
                ?: "$COVER_CDN/${code.lowercase()}/cover-t.jpg"
            val duration = card.select("span").firstNotNullOfOrNull { span ->
                span.text().trim().takeIf { DURATION_REGEX.matches(it) }
            }
            val badge = card.select("span").firstNotNullOfOrNull { span ->
                span.text().trim().takeIf { it == "中文字幕" || it == "英文字幕" }
            }
            items += HanimeInfo(
                title = title,
                videoCode = code,
                coverUrl = cover,
                detailUrl = "$baseUrl/cn/$code",
                duration = duration,
                genre = badge,
                currentArtist = title.substringAfterLast("——", "")
                    .trim().takeIf { it.isNotEmpty() && it.length <= 40 },
            )
        }
        return items
    }

    /** Extracts the video slug from a `/cn/<slug>` href, or null. */
    private fun videoSlugOf(href: String): String? {
        val path = href.substringBefore('?').substringBefore('#').trimEnd('/')
        val slug = when {
            "/cn/" in path -> path.substringAfterLast("/cn/")
            path.startsWith("/") && path.count { it == '/' } == 1 -> path.trim('/')
            else -> return null
        }
        if (slug.isEmpty() || '/' in slug || slug.contains(':')) return null
        return slug
    }

    private fun hasNextPage(html: String, page: Int, items: List<HanimeInfo>): Boolean {
        if (items.isEmpty()) return false
        val maxPage = PAGE_PARAM_REGEX.findAll(html)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .maxOrNull() ?: 0
        return maxPage > page
    }

    private fun parseVideo(html: String, code: String): HanimeVideo {
        val document = Ksoup.parse(html, baseUrl)

        // Detail info rows: <div class="text-secondary"><span>女优:</span> <a …>
        val info = LinkedHashMap<String, List<Pair<String, String>>>()
        var releaseDate: String? = null
        for (row in document.select("div.text-secondary")) {
            val label = row.selectFirst("span")?.text()?.trim()
                ?.removeSuffix(":")?.removeSuffix("：") ?: continue
            if (label == "发行日期") {
                releaseDate = row.selectFirst("time")?.attr("datetime")
                    ?.substringBefore('T')?.takeIf { DATE_REGEX.matches(it) }
                    ?: DATE_REGEX.find(row.text())?.value
                continue
            }
            val links = row.select("a[href]").mapNotNull { anchor ->
                val name = anchor.text().trim().replace(WHITESPACE_REGEX, " ")
                if (name.isEmpty()) null else name to anchor.attr("href")
            }
            if (links.isNotEmpty()) info[label] = links
        }

        val actressLinks = info["女优"].orEmpty() + info["女演员"].orEmpty()
        val actresses = actressLinks.map { it.first }

        var title = metaContent(document, "og:title")
            ?: document.title().substringBefore(" - MissAV").trim()
        // og:title appends " - <actress>"; the list title does not.
        actresses.firstOrNull()?.let { actress ->
            title = title.removeSuffix(" - $actress").trim()
        }
        if (title.isBlank()) title = code.uppercase()

        val cover = metaContent(document, "og:image")?.let(::normalizeCoverUrl)
            ?: "$COVER_CDN/${code.lowercase()}/cover-n.jpg"

        val description = metaContent(document, "og:description")
            ?.takeIf { it.isNotBlank() && !it.startsWith(GENERIC_DESCRIPTION_PREFIX) }
            ?: document.selectFirst("div.line-clamp-2")?.text()?.trim()
                ?.replace(WHITESPACE_REGEX, " ")
                ?.takeIf { it.isNotEmpty() && it != title }

        // Each info chip links to its own list (/cn/genres/…, /cn/series/…,
        // /cn/makers/…, /cn/labels/…, /cn/actresses/…, /cn/directors/…);
        // keep that route per tag so a tap opens the list, not a keyword
        // search. explicitPath() in search routing accepts /cn/… paths.
        fun routeOf(href: String): String {
            val path = href.trim().replace("&amp;", "&").substringBefore('?').substringBefore('#')
            val rootRelative = when {
                path.startsWith("/cn/") -> path
                "/cn/" in path -> "/cn/" + path.substringAfter("/cn/")
                else -> return ""
            }
            return rootRelative.trimEnd('/').takeIf { it.count { c -> c == '/' } >= 2 } ?: ""
        }
        val tagPairs = LinkedHashMap<String, String>()
        fun addPairs(pairs: List<Pair<String, String>>) {
            pairs.forEach { (name, href) ->
                if (name.isNotEmpty() && name !in tagPairs) tagPairs[name] = routeOf(href)
            }
        }
        addPairs(info["类型"].orEmpty())
        addPairs(info["系列"].orEmpty())
        addPairs(info["发行商"].orEmpty() + info["制造商"].orEmpty())
        addPairs(info["标籤"].orEmpty() + info["标签"].orEmpty())
        addPairs(info["演员"].orEmpty())
        // Only the first actress fits the shared Artist slot; keep the rest
        // reachable as tags instead of dropping them.
        addPairs(actressLinks.drop(1))
        addPairs(info["导演"].orEmpty())
        val tagList = tagPairs.entries.take(MAX_TAGS)

        return HanimeVideo(
            videoCode = code,
            title = title,
            coverUrl = cover,
            chineseTitle = null,
            description = description,
            uploadTime = releaseDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            views = null,
            tags = tagList.map { it.key },
            tagRoutes = tagList.map { it.value },
            sources = parsePlaybackSources(html),
            // Detail recommendations load client-side; video() replaces
            // this SSR fallback with the recommendation list.
            relatedHanimes = parseListItems(document)
                .filter { it.videoCode != code }
                .take(MAX_RELATED),
            artist = actressLinks.firstOrNull()?.let { (name, href) ->
                // 女优页 route, e.g. actresses/春日々音 — search() fetches
                // /cn/actresses/<name> as the works list.
                val slug = href.substringAfter("/actresses/", "")
                    .substringBefore('?').trim('/')
                Artist(
                    name = name,
                    avatarUrl = "",
                    genre = if (slug.isNotEmpty()) "actresses/$slug" else "actresses/$name",
                )
            },
        )
    }


    /**
     * The web detail page fills its related rail from the site's
     * recommendation service (signed with the public frontend token the
     * page itself ships). A throwaway guest id is registered through a
     * detail-view ping first, mirroring the page; any failure returns
     * empty so the caller keeps the SSR fallback.
     */
    private suspend fun fetchRelated(code: String): List<HanimeInfo> = runCatching {
        val userId = randomUuid()
        recombeePost(
            "/detailviews/",
            """{"userId":"$userId","itemId":"$code","cascadeCreate":true}""",
        )
        val body = recombeePost(
            "/recomms/items/${encodePathSegment(code)}/items/",
            """{"targetUserId":"$userId","count":$MAX_RELATED,"scenario":"mobile-watch-next",""" +
                """"returnProperties":true,"includedProperties":["title_cn","duration","dm","has_chinese_subtitle"]}""",
        ) ?: return emptyList()
        val items = mutableListOf<HanimeInfo>()
        for (match in RECOMM_REGEX.findAll(body)) {
            val itemCode = match.groupValues[1]
            if (itemCode == code) continue
            val values = match.groupValues[2]
            val title = jsonString(values, "title_cn") ?: itemCode.uppercase()
            val seconds = Regex(""""duration"\s*:\s*(\d+)""").find(values)
                ?.groupValues?.getOrNull(1)?.toLongOrNull()
            items += HanimeInfo(
                title = title,
                videoCode = itemCode,
                coverUrl = "$COVER_CDN/${itemCode.lowercase()}/cover-t.jpg",
                detailUrl = "$baseUrl/cn/$itemCode",
                duration = seconds?.let(::formatDuration),
                genre = if (values.contains("\"has_chinese_subtitle\":true") ||
                    values.contains("\"has_chinese_subtitle\": true")
                ) "中文字幕" else null,
                currentArtist = title.substringAfterLast("——", "")
                    .trim().takeIf { it.isNotEmpty() && it.length <= 40 },
            )
        }
        items.distinctBy { it.videoCode }.take(MAX_RELATED)
    }.getOrElse { if (it is CancellationException) throw it else emptyList() }

    private suspend fun recombeePost(path: String, json: String): String? {
        val timestamp = currentEpochMillis() / 1000
        val signedPath = "/$RECOMBEE_DB$path?frontend_timestamp=$timestamp"
        val sign = hmacSha1Hex(RECOMBEE_TOKEN, signedPath)
        val response = client.post("$RECOMBEE_HOST$signedPath&frontend_sign=$sign") {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(HttpHeaders.Origin, baseUrl)
            header(HttpHeaders.Referrer, "$baseUrl/")
            contentType(ContentType.Application.Json)
            setBody(json)
        }
        if (response.status.value !in 200..299) return null
        return response.bodyAsText()
    }

    private fun jsonString(json: String, key: String): String? {
        val raw = Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            .find(json)?.groupValues?.getOrNull(1) ?: return null
        return raw.replace(Regex("""\\u([0-9a-fA-F]{4})""")) {
            it.groupValues[1].toInt(16).toChar().toString()
        }.replace("\\\"", "\"").replace("\\\\", "\\")
            .trim().takeIf { it.isNotEmpty() }
    }

    private fun formatDuration(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val sec = seconds % 60
        fun pad(value: Long) = value.toString().padStart(2, '0')
        return if (h > 0) "$h:${pad(m)}:${pad(sec)}" else "${pad(m)}:${pad(sec)}"
    }

    private fun randomUuid(): String {
        val hex = "0123456789abcdef"
        val random = kotlin.random.Random(currentEpochMillis())
        fun part(length: Int) = buildString {
            repeat(length) { append(hex[random.nextInt(16)]) }
        }
        return "${part(8)}-${part(4)}-4${part(3)}-a${part(3)}-${part(12)}"
    }

    private fun metaContent(document: Document, property: String): String? =
        document.selectFirst("meta[property=\"$property\"]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() }

    // --------------------------------------------------------------- playback

    private fun parsePlaybackSources(html: String): List<PlaybackSource> {
        val urls = LinkedHashSet<String>()
        for (script in SCRIPT_REGEX.findAll(html)) {
            val body = script.groupValues[1]
            if ("eval(function(p,a,c,k,e,d)" in body) {
                unpackPackedScript(body)?.let { unpacked ->
                    M3U8_URL_REGEX.findAll(unpacked).forEach { urls += it.value }
                }
            }
        }
        if (urls.isEmpty()) {
            M3U8_URL_REGEX.findAll(html).forEach { urls += it.value }
        }
        if (urls.isEmpty()) {
            // Packed payload changed shape but the stream uuid is still on
            // the page: the master playlist alone is enough to play.
            STREAM_UUID_REGEX.find(html)?.let { match ->
                urls += "$STREAM_CDN/${match.groupValues[1].lowercase()}/playlist.m3u8"
            }
        }
        if (urls.isEmpty()) {
            throw DomainException(
                DomainError.Parse("MissAV page did not contain an HLS stream.")
            )
        }

        val normalized = urls.map(::normalizeStreamUrl).distinct()
        val master = normalized.firstOrNull { it.substringBefore('?').endsWith("/playlist.m3u8") }
        val qualities = normalized
            .filter { it != master }
            .map { url -> qualityOf(url) to url }
            .sortedByDescending { it.first ?: 0 }

        val sources = mutableListOf<PlaybackSource>()
        if (master != null) {
            sources += PlaybackSource(
                label = "auto",
                url = master,
                contentType = "application/x-mpegURL",
                isDefault = true,
            )
        }
        for ((quality, url) in qualities) {
            sources += PlaybackSource(
                label = quality?.let { "${it}P" } ?: "HLS",
                url = url,
                contentType = "application/x-mpegURL",
                isDefault = master == null && sources.isEmpty(),
            )
        }
        return sources
    }

    private fun qualityOf(url: String): Int? =
        QUALITY_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()

    /**
     * Dean Edwards packer unpacking, equivalent to the JS the page runs:
     * `eval(function(p,a,c,k,e,d){...}('payload', radix, count, 'k|e|y'.split('|')))`.
     * Every word in the payload that names a dictionary slot (the slot index
     * written in base [radix] over `0-9a-zA-Z`) is replaced by that slot's
     * keyword; empty slots keep the word itself.
     */
    private fun unpackPackedScript(script: String): String? {
        val match = PACKED_REGEX.find(script) ?: return null
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        if (radix !in 2..62 || count !in 0..200_000) return null
        val keywords = match.groupValues[4].split('|')
        val lookup = HashMap<String, String>(count)
        for (index in 0 until count) {
            val key = toBase(index, radix)
            lookup[key] = keywords.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: key
        }
        return WORD_REGEX.replace(payload) { word -> lookup[word.value] ?: word.value }
            .replace("\\'", "'")
    }

    private fun toBase(value: Int, base: Int): String {
        if (value == 0) return "0"
        var remaining = value
        val out = StringBuilder()
        while (remaining > 0) {
            out.append(BASE_DIGITS[remaining % base])
            remaining /= base
        }
        return out.toString().reversed()
    }

    private fun normalizeVideoCode(videoCode: String): String {
        val trimmed = videoCode.trim()
        val slug = videoSlugOf(trimmed)
            ?: trimmed.substringBefore('?').substringBefore('#').trim('/').substringAfterLast('/')
        return slug.lowercase()
    }

    /**
     * Cover anti-hotlink handling: current covers already sit on
     * `d-surrit.mrstcdn.store` and load bare. Legacy `fourhoi.*` hosts no
     * longer answer, so they are rewritten onto the current cover CDN,
     * keeping the `/<slug>/cover-*.jpg` path.
     */
    private fun normalizeCoverUrl(rawUrl: String): String? {
        var url = rawUrl.trim().replace("&amp;", "&")
        if (url.startsWith("//")) url = "https:$url"
        if (url.startsWith("/")) url = baseUrl + url
        if (!url.startsWith("https://") && !url.startsWith("http://")) return null
        if (url.endsWith(".mp4")) return null
        val host = url.substringAfter("://").substringBefore('/')
        if ("fourhoi" in host) {
            val path = url.substringAfter(host)
            return COVER_CDN + path
        }
        return url.replaceFirst("http://", "https://")
    }

    /** Same legacy-host rewrite for stream URLs. */
    private fun normalizeStreamUrl(rawUrl: String): String {
        var url = rawUrl.trim().replace("\\/", "/").replace("&amp;", "&")
        if (url.startsWith("//")) url = "https:$url"
        val host = url.substringAfter("://", "").substringBefore('/')
        if (host == "c.surrit.com" || host.endsWith(".surrit.com") ||
            host == "surrit.mrstcdn.store"
        ) {
            url = STREAM_CDN + url.substringAfter(host)
        }
        return url.replaceFirst("http://", "https://")
    }

    data class MissAvCategory(
        val id: String,
        val title: String,
        val group: String,
        val path: String,
        val aliases: List<String> = emptyList(),
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://missav.fans"

        /**
         * Preset domains in priority order: main first, then the mirrors
         * verified reachable from the cloud. `missav.live` / `missav.ai` /
         * `missav.ws` (the old plugin list) answered 403 / dropped the
         * connection and are not offered.
         */
        val DOMAIN_OPTIONS = listOf(
            "https://missav.fans",
            "https://missav.media",
            "https://missav.mrst.one",
        )

        private const val COVER_CDN = "https://d-surrit.mrstcdn.store"
        private const val STREAM_CDN = "https://c-surrit.mrstcdn.store"
        private const val GENERIC_DESCRIPTION_PREFIX = "免费高清日本 AV 在线看"
        private const val MAX_SECTION_ITEMS = 18
        private const val HOME_SECTION_TIMEOUT_MILLIS = 15_000L
        private const val CATEGORY_ORDER_TIMEOUT_MILLIS = 10_000L
        private const val CATEGORY_ORDER_TTL_MILLIS = 10 * 60 * 1000L
        private const val MAX_RELATED = 24
        private const val RECOMBEE_HOST = "https://client-rapi-missav.missav.fans"
        private const val RECOMBEE_DB = "missav-default"
        // Public frontend token shipped in the site's own page script.
        private const val RECOMBEE_TOKEN = "Ikkg568nlM51RHvldlPvc2GzZPE9R4XGzaH9Qj4zK9npbbbTly1gj9K4mgRn0QlV"
        private const val MAX_TAGS = 24
        private const val BASE_DIGITS =
            "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private const val HEX_DIGITS = "0123456789ABCDEF"

        /** Every genre on `/cn/genres`, in site order. */
        val GENRE_TITLES: List<String> = listOf(
            "VR", "高清", "独家", "中出", "单体作品", "巨乳", "人妻", "熟女",
            "素人", "美少女", "口交", "多人运动", "骑乘", "痴女", "薄格",
            "4小时以上", "女高中生", "潮吹", "苗条", "自拍", "乳交", "合集",
            "美乳", "NTR", "恋物癖", "企划", "乱伦", "4K", "淫乱", "颜射",
            "搭讪", "偷拍", "剧情", "自慰", "手淫", "姐姐", "纪录片",
        )

        /**
         * Full category table, mirroring the site navigation under `/cn/`:
         * rankings, latest lists, Chinese-subtitle / uncensored-leak,
         * amateur labels, uncensored labels and Asian-AV labels, followed
         * by every `/cn/genres/<name>` genre. Genre values handed to
         * [search] are the ids below; explicit `genres/<name>` /
         * `actresses/<name>` / `makers/<name>` / `directors/<name>` /
         * `series/<name>` / `labels/<name>` paths are also accepted.
         * The actress / maker index pages and the account pages are not
         * video lists and are not categories.
         */
        val CATEGORIES: List<MissAvCategory> = listOf(
            // 排行
            MissAvCategory("today-hot", "今日热门", "排行", "/cn/today-hot", listOf("今日熱門")),
            MissAvCategory("weekly-hot", "本週热门", "排行", "/cn/weekly-hot", listOf("本周热门", "本週熱門")),
            MissAvCategory("monthly-hot", "本月热门", "排行", "/cn/monthly-hot", listOf("本月熱門", "月度热门")),
            // 最新
            MissAvCategory("release", "新作上市", "最新", "/cn/release", listOf("最新发布", "最新上市")),
            MissAvCategory("new", "最近更新", "最新", "/cn/new", listOf("最新上傳", "最新上传")),
            // 分类
            MissAvCategory("chinese-subtitle", "中文字幕", "分类", "/cn/chinese-subtitle"),
            MissAvCategory("uncensored-leak", "无码流出", "分类", "/cn/uncensored-leak", listOf("無碼流出")),
            // 素人
            MissAvCategory("siro", "SIRO", "素人", "/cn/siro", listOf("SIRO 素人")),
            MissAvCategory("luxu", "LUXU", "素人", "/cn/luxu"),
            MissAvCategory("gana", "GANA", "素人", "/cn/gana"),
            MissAvCategory("maan", "PRESTIGE PREMIUM", "素人", "/cn/maan"),
            MissAvCategory("scute", "S-CUTE", "素人", "/cn/scute"),
            MissAvCategory("ara", "ARA", "素人", "/cn/ara"),
            // 无码影片
            MissAvCategory("fc2", "FC2", "无码影片", "/cn/fc2"),
            MissAvCategory("heyzo", "HEYZO", "无码影片", "/cn/heyzo"),
            MissAvCategory("tokyohot", "东京热", "无码影片", "/cn/tokyohot", listOf("東京熱")),
            MissAvCategory("1pondo", "一本道", "无码影片", "/cn/1pondo"),
            MissAvCategory("caribbeancom", "Caribbeancom", "无码影片", "/cn/caribbeancom"),
            MissAvCategory("caribbeancompr", "Caribbeancompr", "无码影片", "/cn/caribbeancompr"),
            MissAvCategory("10musume", "10musume", "无码影片", "/cn/10musume"),
            MissAvCategory("pacopacomama", "pacopacomama", "无码影片", "/cn/pacopacomama"),
            MissAvCategory("gachinco", "Gachinco", "无码影片", "/cn/gachinco"),
            MissAvCategory("xxxav", "XXX-AV", "无码影片", "/cn/xxxav"),
            MissAvCategory("marriedslash", "人妻斩", "无码影片", "/cn/marriedslash", listOf("人妻斬")),
            MissAvCategory("naughty4610", "顽皮 4610", "无码影片", "/cn/naughty4610", listOf("頑皮 4610")),
            MissAvCategory("naughty0930", "顽皮 0930", "无码影片", "/cn/naughty0930", listOf("頑皮 0930")),
            // 亚洲 AV
            MissAvCategory("madou", "麻豆传媒", "亚洲AV", "/cn/madou", listOf("麻豆", "麻豆傳媒")),
            MissAvCategory("twav", "TWAV", "亚洲AV", "/cn/twav"),
            MissAvCategory("furuke", "Furuke", "亚洲AV", "/cn/furuke"),
            MissAvCategory("klive", "韩国直播", "亚洲AV", "/cn/klive", listOf("韓國直播")),
            MissAvCategory("clive", "中国直播", "亚洲AV", "/cn/clive", listOf("中國直播")),
        ) + GENRE_TITLES.map { title ->
            MissAvCategory(
                id = "genres/$title",
                title = title,
                group = "类型",
                path = "/cn/genres/$title",
            )
        }

        /** Categories shown as home sections, in display order. */
        private val HOME_CATEGORY_IDS = listOf(
            "today-hot", "release", "new", "chinese-subtitle",
            "uncensored-leak", "weekly-hot", "monthly-hot", "fc2",
        )

        private val HOME_CATEGORIES: List<MissAvCategory> =
            HOME_CATEGORY_IDS.mapNotNull { id -> CATEGORIES.firstOrNull { it.id == id } }

        /**
         * Accepted `sort` values, keyed by the shared sort vocabulary and
         * by the site's own labels. Sorts with no MissAV equivalent
         * (like ratio, duration) are ignored.
         */
        private val SORT_VALUES = mapOf(
            "released_at" to "released_at",
            "published_at" to "published_at",
            "saved" to "saved",
            "today_views" to "today_views",
            "weekly_views" to "weekly_views",
            "monthly_views" to "monthly_views",
            "views" to "views",
            "发行日期" to "released_at",
            "最新上市" to "released_at",
            "最新发布" to "released_at",
            "最近更新" to "published_at",
            "最新上傳" to "published_at",
            "最新上传" to "published_at",
            "收藏数" to "saved",
            "今日浏览数" to "today_views",
            "本日排行" to "today_views",
            "本週浏览数" to "weekly_views",
            "本周浏览数" to "weekly_views",
            "本週排行" to "weekly_views",
            "本周排行" to "weekly_views",
            "本月浏览数" to "monthly_views",
            "本月排行" to "monthly_views",
            "总浏览数" to "views",
            "观看次数" to "views",
            "觀看次數" to "views",
            "他们在看" to "today_views",
            "他們在看" to "today_views",
        )

        /** Genre values that map onto the site's search `filters` parameter. */
        private val SEARCH_FILTERS = mapOf(
            "chinese-subtitle" to "chinese-subtitle",
            "中文字幕" to "chinese-subtitle",
            "uncensored-leak" to "uncensored-leak",
            "无码流出" to "uncensored-leak",
            "uncensored" to "uncensored",
            "无码" to "uncensored",
            "無碼" to "uncensored",
            "jav" to "jav",
            "日本AV" to "jav",
            "individual" to "individual",
            "单人作品" to "individual",
            "單人作品" to "individual",
        )

        /** Shared-catalog genre vocabulary with a MissAV equivalent list. */
        private val GENRE_ALIASES = mapOf(
            "日本AV" to "/cn/new",
            "素人業餘" to "/cn/siro",
            "素人业余" to "/cn/siro",
            "高清無碼" to "/cn/uncensored-leak",
            "高清无码" to "/cn/uncensored-leak",
            "無碼" to "/cn/uncensored-leak",
            "无码" to "/cn/uncensored-leak",
            "國產AV" to "/cn/madou",
            "国产AV" to "/cn/madou",
            "國產素人" to "/cn/twav",
            "国产素人" to "/cn/twav",
        )

        private val PATH_PREFIXES = listOf(
            "genres", "actresses", "makers", "directors", "series", "labels",
        )

        /** `/cn/<slug>` destinations that are pages, not videos. */
        private val NON_VIDEO_SLUGS = setOf(
            "new", "release", "today-hot", "weekly-hot", "monthly-hot",
            "chinese-subtitle", "uncensored-leak", "actresses", "genres",
            "makers", "saved", "playlists", "history", "vip", "search",
        )

        private val DVD_ID_REGEX = Regex("""[A-Za-z]{2,}[-_]?\d[\w-]*""")
        private val DURATION_REGEX = Regex("""\d{1,2}:\d{2}(:\d{2})?""")
        private val DATE_REGEX = Regex("""\d{4}-\d{2}-\d{2}""")
        private val PAGE_PARAM_REGEX = Regex("""[?&]page=(\d+)""")
        private val PERCENT_ESCAPE_REGEX = Regex("""%[0-9A-Fa-f]{2}""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val TOTAL_REGEX = Regex("""(\d+)\s*(?:条|部|支)?\s*(?:影片|视频)?""")
        private val GUEST_USER_REGEX = Regex("""(?m)^\s*user:\s*null\s*,""")
        private val SCRIPT_REGEX = Regex(
            """<script[^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val PACKED_REGEX = Regex(
            """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*?)',\s*(\d+),\s*(\d+),\s*'([^']*)'\s*\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val WORD_REGEX = Regex("""\b\w+\b""")
        private val M3U8_URL_REGEX = Regex(
            """https?://[^\s'"<>\\]+\.m3u8(?:\?[^\s'"<>\\]*)?""",
            RegexOption.IGNORE_CASE,
        )
        private val STREAM_UUID_REGEX = Regex(
            """[a-z0-9.\-]*surrit[a-z0-9.\-]*/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/""",
            RegexOption.IGNORE_CASE,
        )
        private val RECOMM_REGEX = Regex(
            """"id"\s*:\s*"([^"]+)"\s*,\s*"values"\s*:\s*\{([^}]*)\}"""
        )
        private val QUALITY_REGEX = Regex("""/(\d{3,4})p/""", RegexOption.IGNORE_CASE)
    }
}

/** HMAC-SHA1 (hex) in plain Kotlin for the recommendation signature. */
private fun hmacSha1Hex(key: String, message: String): String {
    val blockSize = 64
    var keyBytes = key.encodeToByteArray()
    if (keyBytes.size > blockSize) keyBytes = sha1(keyBytes)
    val padded = ByteArray(blockSize)
    keyBytes.copyInto(padded)
    val inner = ByteArray(blockSize) { (padded[it].toInt() xor 0x36).toByte() }
    val outer = ByteArray(blockSize) { (padded[it].toInt() xor 0x5c).toByte() }
    val digest = sha1(outer + sha1(inner + message.encodeToByteArray()))
    return digest.joinToString("") { byte ->
        val value = byte.toInt() and 0xFF
        "0123456789abcdef"[value shr 4].toString() + "0123456789abcdef"[value and 0x0F]
    }
}

private fun sha1(input: ByteArray): ByteArray {
    var h0 = 0x67452301
    var h1 = 0xEFCDAB89.toInt()
    var h2 = 0x98BADCFE.toInt()
    var h3 = 0x10325476
    var h4 = 0xC3D2E1F0.toInt()
    val bitLength = input.size.toLong() * 8
    val paddedSize = ((input.size + 9 + 63) / 64) * 64
    val padded = ByteArray(paddedSize)
    input.copyInto(padded)
    padded[input.size] = 0x80.toByte()
    for (i in 0 until 8) {
        padded[paddedSize - 1 - i] = (bitLength shr (8 * i)).toByte()
    }
    val w = IntArray(80)
    for (chunk in 0 until paddedSize step 64) {
        for (i in 0 until 16) {
            val offset = chunk + i * 4
            w[i] = ((padded[offset].toInt() and 0xFF) shl 24) or
                ((padded[offset + 1].toInt() and 0xFF) shl 16) or
                ((padded[offset + 2].toInt() and 0xFF) shl 8) or
                (padded[offset + 3].toInt() and 0xFF)
        }
        for (i in 16 until 80) {
            w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
        }
        var a = h0
        var b = h1
        var c = h2
        var d = h3
        var e = h4
        for (i in 0 until 80) {
            val f: Int
            val k: Int
            when {
                i < 20 -> { f = (b and c) or (b.inv() and d); k = 0x5A827999 }
                i < 40 -> { f = b xor c xor d; k = 0x6ED9EBA1 }
                i < 60 -> { f = (b and c) or (b and d) or (c and d); k = 0x8F1BBCDC.toInt() }
                else -> { f = b xor c xor d; k = 0xCA62C1D6.toInt() }
            }
            val temp = a.rotateLeft(5) + f + e + k + w[i]
            e = d
            d = c
            c = b.rotateLeft(30)
            b = a
            a = temp
        }
        h0 += a; h1 += b; h2 += c; h3 += d; h4 += e
    }
    val out = ByteArray(20)
    listOf(h0, h1, h2, h3, h4).forEachIndexed { index, value ->
        for (i in 0 until 4) out[index * 4 + i] = (value shr (24 - 8 * i)).toByte()
    }
    return out
}
