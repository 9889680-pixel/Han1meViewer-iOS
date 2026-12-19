package com.yenaly.han1meviewer.shared.site.pornhub

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.yenaly.han1meviewer.shared.model.Artist
import com.yenaly.han1meviewer.shared.model.DomainError
import com.yenaly.han1meviewer.shared.model.DomainException
import com.yenaly.han1meviewer.shared.model.HanimeInfo
import com.yenaly.han1meviewer.shared.model.HanimeVideo
import com.yenaly.han1meviewer.shared.model.HomeBanner
import com.yenaly.han1meviewer.shared.model.HomePage
import com.yenaly.han1meviewer.shared.model.HomeSection
import com.yenaly.han1meviewer.shared.model.PageResult
import com.yenaly.han1meviewer.shared.model.PlaybackSource
import com.yenaly.han1meviewer.shared.model.SearchParams
import com.yenaly.han1meviewer.shared.model.VideoComment
import com.yenaly.han1meviewer.shared.model.VideoCommentPost
import com.yenaly.han1meviewer.shared.model.VideoComments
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
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pornhub (cn.pornhub.com by default) content provider.
 *
 * Verified live from the cloud on 2026-12-17 with the shared mobile Safari UA
 * and a guest session: `/video` list (31 cards), category/sort/search lists,
 * detail page with `mediaDefinitions` (1080/720/480/240 HLS + MP4), the HLS
 * playlist itself (200 with and without Referer), cover images on
 * `*.phncdn.com` (200 with no Referer and with a foreign Referer, so cover
 * URLs are returned as-is and load directly), and guest comments via
 * `/comment/show` (200 without login and without the page token).
 *
 * Conventions:
 * - [HanimeInfo.videoCode] is the Pornhub `viewkey`.
 * - Home section keys are `"<display title>|<genre>"`; the genre part is what
 *   [search] receives via [SearchParams.genre]: `featured`, `sort:<code>`
 *   (cm/mv/tr/ht/lg), `c:<categoryId>`, or a site path such as
 *   `/model/<slug>/videos` (used for the detail-page artist).
 * - [HanimeVideo.chineseTitle] is left null: cn titles are often already
 *   Chinese, and non-Chinese titles go through the Swift-layer translation
 *   mechanism. [HanimeVideo.title] always carries the original title.
 * - Requests go through the injected [client] (the shared client raises
 *   CloudflareBlocked, which the Swift layer answers with WebView
 *   verification and a retry) and carry this site's stored cookies via
 *   [KtorCookieBridge.applyStoredCookies].
 */
class PornhubSiteRepository(
    sessionStore: SessionStore,
    override val baseUrl: String,
    private val client: HttpClient,
) : SiteContentRepository {
    override val siteId: SiteId = SiteId.Pornhub

    private val root: String = baseUrl.trim().trimEnd('/').ifBlank { PornhubCatalog.DEFAULT_BASE_URL }
    private val cookieBridge = KtorCookieBridge(sessionStore) { "cn" }

    override suspend fun home(requireSession: Boolean): HomePage {
        // Fetched sections carry items; the remaining sort/category sections
        // are entries only (empty items) so every sort and all 101 categories
        // are reachable from home without 101 requests. Opening an entry
        // passes its genre to search().
        val orderedOptions = scrapedHomeOptions()
        val fetched = HOME_FETCHED.sortedBy { section ->
            orderedOptions.indexOfFirst { it.value == "${section.title}|${section.genre}" }
                .takeIf { it >= 0 } ?: Int.MAX_VALUE
        }
        // Batched: six rails at once (on top of the options scrape)
        // trips Pornhub rate limiting on device and the rails come
        // back empty; three at a time stays under it.
        // Per-rail bound: batches are sequential, so unbounded
        // rails stacked the client's 30s timeout per batch.
        val results = mutableListOf<Result<List<HanimeInfo>>>()
        for (batch in fetched.chunked(3)) {
            results += coroutineScope {
                batch.map { section ->
                    async {
                        runCatching {
                            withTimeoutOrNull(HOME_SECTION_TIMEOUT_MILLIS) {
                                val html = fetchText(section.path, section.params, requireSession = requireSession)
                                withContext(Dispatchers.Default) { parseCards(html) }
                            } ?: throw DomainException(
                                DomainError.Network("Pornhub 首页栏目加载超时。")
                            )
                        }
                    }
                }.awaitAll()
            }
        }
        if (results.all { it.isFailure }) {
            throw results.first().exceptionOrNull()
                ?: DomainException(DomainError.Network("Pornhub home failed to load."))
        }
        val sections = mutableListOf<HomeSection>()
        fetched.forEachIndexed { index, section ->
            val items = results[index].getOrNull().orEmpty().take(HOME_SECTION_ITEMS)
            if (items.isNotEmpty()) {
                sections += HomeSection(
                    key = "${section.title}|${section.genre}",
                    title = section.title,
                    items = items,
                )
            }
        }
        // Every sort/category not already a fetched rail stays as an
        // entry-only section; a fetched rail that failed keeps its entry.
        sections += entryHomeSections(
            sections.map { it.key }.toSet(),
            orderedOptions,
        )
        val bannerItem = sections.firstOrNull()?.items?.firstOrNull { !it.coverUrl.isNullOrBlank() }
        return HomePage(
            csrfToken = null,
            avatarUrl = null,
            username = null,
            banners = listOfNotNull(bannerItem?.let {
                HomeBanner(title = it.title, description = null, imageUrl = it.coverUrl.orEmpty(), videoCode = it.videoCode)
            }),
            sections = sections,
            userId = null,
        )
    }

    override suspend fun catalog(): SiteCatalog = SiteCatalog(
        categories = PornhubCatalog.categories.map {
            SiteCatalogOption(it.title, it.genre)
        },
        sorts = PornhubCatalog.sorts.map { SiteCatalogOption(it.title, it.code) },
        durations = listOf(
            SiteCatalogOption("10分钟以内", "0-10"),
            SiteCatalogOption("10-20分钟", "10-20"),
            SiteCatalogOption("20-30分钟", "20-30"),
            SiteCatalogOption("30分钟以上", "30"),
        ),
        // Period filter (t=) only applies with mv/tr/ht sorts; see periodParam.
        releaseDates = listOf(
            SiteCatalogOption("本周", "w"),
            SiteCatalogOption("本月", "m"),
            SiteCatalogOption("本年", "y"),
        ),
        homeSections = scrapedHomeOptions(),
    )

    /** Fetched rails first, then remaining sorts and all 101 categories. */
    private fun homeSectionOptions(): List<SiteCatalogOption> {
        val fetchedGenres = HOME_FETCHED.map { it.genre }.toSet()
        return HOME_FETCHED.map { SiteCatalogOption(it.title, "${it.title}|${it.genre}") } +
            PornhubCatalog.sorts
                .filter { it.genre !in fetchedGenres }
                .map { SiteCatalogOption(it.title, "${it.title}|${it.genre}") } +
            PornhubCatalog.categories
                .filter { it.genre !in fetchedGenres }
                .map { SiteCatalogOption(it.title, "${it.title}|${it.genre}") }
    }

    private var cachedHomeOptions: List<SiteCatalogOption>? = null
    private var cachedHomeOptionsAt: Long = 0L

    /**
     * Home sections in the site homepage's own link order (`o=<sort>` /
     * `c=<category>` hrefs), rails first. Falls back to the built-in
     * table when the homepage cannot be fetched or links too few known
     * sections. 最新精选 has no distinguishing href and stays pinned first.
     */
    private suspend fun scrapedHomeOptions(): List<SiteCatalogOption> {
        val now = currentEpochMillis()
        cachedHomeOptions?.let { cached ->
            if (now - cachedHomeOptionsAt < CATEGORY_ORDER_TTL_MILLIS) return cached
        }
        val table = homeSectionOptions()
        val html = runCatching {
            withTimeoutOrNull(CATEGORY_ORDER_TIMEOUT_MILLIS) { fetchText("/") }
        }.getOrNull()
        val scraped = html?.let {
            scrapedLinkOrder(it, table) { option ->
                val genre = option.value.substringAfterLast('|')
                when {
                    genre.startsWith("c:") -> listOf("c=${genre.removePrefix("c:")}")
                    genre.startsWith("sort:") -> listOf("o=${genre.removePrefix("sort:")}")
                    else -> emptyList()
                }
            }
        }.orEmpty()
        val ordered = if (scraped.size >= 2) {
            val rails = table.take(HOME_FETCHED.size).toSet()
            val merged = scraped + table.filter { it !in scraped }
            val pinned = merged.filter { it.value.endsWith("|featured") }
            pinned + merged.filter { it in rails && it !in pinned } +
                merged.filter { it !in rails }
        } else {
            table
        }
        cachedHomeOptions = ordered
        cachedHomeOptionsAt = now
        return ordered
    }

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val safePage = page.coerceAtLeast(1)
        val genre = params.genre?.substringAfterLast('|')?.trim()?.takeIf { it.isNotEmpty() }
        val sortFromGenre = genre?.removePrefix("sort:")?.takeIf { genre.startsWith("sort:") }
        val sort = normalizeSort(params.sort) ?: normalizeSort(sortFromGenre)
        val categoryId = genre?.let { value ->
            when {
                value.startsWith("c:") -> value.removePrefix("c:").toIntOrNull()
                value.all { it.isDigit() } -> value.toIntOrNull()
                else -> PornhubCatalog.categoryByTitle(value)?.id
            }
        }
        val query = (listOf(params.keyword.trim()) + params.tags.map { it.trim() })
            .filter { it.isNotEmpty() }
            .joinToString(" ")

        val path: String
        val queryParams = mutableListOf<Pair<String, String>>()
        when {
            genre != null && genre.startsWith("/") -> {
                // Site path genre, e.g. an artist's /model/<slug>/videos
                // or a detail tag's /video?c=<id>. Keep its query: the
                // category id lives there, dropping it lists everything.
                path = genre.substringBefore('?')
                genre.substringAfter('?', "")
                    .split('&')
                    .filter { it.isNotEmpty() }
                    .forEach { pair ->
                        val eq = pair.indexOf('=')
                        if (eq > 0) {
                            queryParams += pair.substring(0, eq) to pair.substring(eq + 1)
                        }
                    }
            }
            query.isNotEmpty() -> {
                path = "/video/search"
                // /video/search?c= and o=ht/o=cm return 404 (verified), so a
                // category narrows the keyword instead and ht/cm fall back to
                // the default search order.
                val categoryTitle = categoryId?.let { PornhubCatalog.categoryById(it)?.title }
                queryParams += "search" to listOfNotNull(query, categoryTitle).joinToString(" ")
                sort?.takeIf { it in SEARCH_SORTS }?.let { queryParams += "o" to it }
            }
            else -> {
                path = "/video"
                categoryId?.let { queryParams += "c" to it.toString() }
                sort?.takeIf { it != "mr" }?.let { queryParams += "o" to it }
                periodParam(params.releaseDate, sort)?.let { queryParams += "t" to it }
                durationParams(params.duration).forEach { queryParams += it }
            }
        }
        if (safePage > 1) queryParams += "page" to safePage.toString()

        val html = fetchText(path, queryParams)
        val items = withContext(Dispatchers.Default) {
            parseCards(html, genreTitle = categoryId?.let { PornhubCatalog.categoryById(it)?.title })
        }
        // A browse list (category/sort, no keyword) always has cards
        // when the real page loads — verified live: /video?o=tr,
        // /video?c=732, /video?o=lg each carry 30+ cards. Zero cards
        // on a 200 means a gate/soft-block page, not an empty
        // category; surface it as a failure so the shelf/list shows
        // retry (and the Cloudflare verify path) instead of blank.
        if (items.isEmpty() && query.isEmpty() && safePage == 1) {
            throw DomainException(
                DomainError.Network("Pornhub list returned no videos.")
            )
        }
        return PageResult(
            items = items,
            page = safePage,
            hasNext = items.isNotEmpty() && html.contains("page=${safePage + 1}"),
        )
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val viewkey = extractViewkey(videoCode)
            ?: throw DomainException(DomainError.Parse("Invalid Pornhub video code."))
        val html = fetchText("/view_video.php", listOf("viewkey" to viewkey))
        return withContext(Dispatchers.Default) { parseVideo(html, viewkey) }
    }

    override suspend fun comments(videoCode: String): VideoComments {
        val viewkey = extractViewkey(videoCode) ?: return VideoComments(comments = emptyList())
        // The numeric video id only appears on the detail page; the comment
        // endpoint itself is guest-readable and needs no token (verified).
        val detail = fetchText("/view_video.php", listOf("viewkey" to viewkey))
        val videoId = COMMENT_ID_REGEX.find(detail)?.groupValues?.getOrNull(1)
            ?: VIDEO_ID_REGEX.find(detail)?.groupValues?.getOrNull(1)
            ?: return VideoComments(comments = emptyList())
        val html = fetchText(
            path = "/comment/show",
            params = listOf(
                "id" to videoId,
                "popular" to "1",
                "what" to "video",
                "full" to "true",
            ),
            referer = "$root/view_video.php?viewkey=$viewkey",
            ajax = true,
        )
        return withContext(Dispatchers.Default) { parseComments(html) }
    }

    // -- networking -------------------------------------------------------

    private suspend fun fetchText(
        path: String,
        params: List<Pair<String, String>> = emptyList(),
        referer: String = "$root/",
        ajax: Boolean = false,
        requireSession: Boolean = false,
    ): String {
        val response = client.get(root + path) {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(
                HttpHeaders.Accept,
                if (ajax) "text/html, */*; q=0.01"
                else "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            )
            header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9")
            header(HttpHeaders.Referrer, referer)
            if (ajax) header("X-Requested-With", "XMLHttpRequest")
            params.forEach { (name, value) -> parameter(name, value) }
            cookieBridge.applyStoredCookies(this, requireSession)
        }
        cookieBridge.saveUnobservedCookies(response)
        if (response.status.value !in 200..299) {
            throw DomainException(
                DomainError.Network("Pornhub request failed.", response.status.value)
            )
        }
        val body = response.bodyAsText()
        if (body.isBlank()) {
            throw DomainException(DomainError.Parse("Pornhub returned an empty page: $path"))
        }
        return body
    }

    // -- parsing ----------------------------------------------------------

    private fun parseCards(html: String, genreTitle: String? = null): List<HanimeInfo> {
        val body = Ksoup.parse(html, root).body()
        val seen = mutableSetOf<String>()
        return body.select("[data-video-vkey]").mapNotNull { card ->
            val viewkey = card.attr("data-video-vkey").trim()
            if (viewkey.isEmpty() || !seen.add(viewkey)) return@mapNotNull null
            val img = card.selectFirst("img.videoThumb") ?: card.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: card.selectFirst("a[title]")?.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
                ?: card.selectFirst(".title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            if (!isSafeTitle(title)) return@mapNotNull null
            val cover = img?.let { coverUrl(it) } ?: return@mapNotNull null
            HanimeInfo(
                title = title,
                videoCode = viewkey,
                coverUrl = cover,
                detailUrl = "$root/view_video.php?viewkey=$viewkey",
                duration = card.selectFirst(".duration")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                views = normalizeViews(card.selectFirst(".views")?.text()),
                uploadTime = card.selectFirst(".added")?.text()?.trim()?.takeIf { it.isNotEmpty() },
                genre = genreTitle,
                currentArtist = card
                    .selectFirst("a[href^=/model/], a[href^=/pornstar/], a[href^=/channels/]")
                    ?.text()?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }

    private fun coverUrl(img: Element): String? {
        for (attr in COVER_ATTRS) {
            val raw = img.attr(attr).trim()
            if (raw.isEmpty()) continue
            val url = when {
                raw.startsWith("//") -> "https:$raw"
                raw.startsWith("http://") -> "https://" + raw.removePrefix("http://")
                raw.startsWith("https://") -> raw
                else -> continue
            }
            if ("blank.gif" in url || "{index}" in url || url.endsWith(".mp4")) continue
            return url
        }
        val srcset = img.attr("srcset").trim()
        if (srcset.isNotEmpty()) {
            val first = srcset.split(",").firstOrNull()?.trim()?.substringBefore(" ")?.trim().orEmpty()
            val url = when {
                first.startsWith("//") -> "https:$first"
                first.startsWith("http://") -> "https://" + first.removePrefix("http://")
                first.startsWith("https://") -> first
                else -> ""
            }
            if (url.isNotEmpty() && "blank.gif" !in url && "{index}" !in url && !url.endsWith(".mp4")) {
                return url
            }
        }
        return null
    }

    /** "3.5M 次观看" / "2M views" -> "3.5M"; the UI appends its own suffix. */
    private fun normalizeViews(raw: String?): String? =
        raw?.trim()
            ?.removeSuffix("次观看")?.trim()
            ?.removeSuffix("views")?.trim()
            ?.removeSuffix("view")?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun parseVideo(html: String, viewkey: String): HanimeVideo {
        val doc = Ksoup.parse(html, root)
        val body = doc.body()
        // ld+json sits in <head> on cn detail pages; searching only the
        // body missed creator/views/title structured data entirely.
        val ld = doc.select("script[type=\"application/ld+json\"]")
            .firstNotNullOfOrNull { script ->
                runCatching { Json.parseToJsonElement(script.data()).jsonObject }.getOrNull()
            }
        fun ldString(name: String): String? =
            ld?.get(name)?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
                ?.trim()?.takeIf { it.isNotEmpty() }

        // Meta tags live in <head>, not <body>; search the whole document
        // and fall back through every title source instead of failing the
        // whole detail page when one of them is missing.
        fun metaContent(selector: String): String? =
            doc.selectFirst(selector)?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val title = ldString("name")
            ?: metaContent("meta[property=\"og:title\"]")
            ?: metaContent("meta[name=\"twitter:title\"]")
            ?: body.selectFirst("h1.title, h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.title().trim().takeIf { it.isNotEmpty() }
                ?.substringBeforeLast(" - Pornhub")?.trim()?.takeIf { it.isNotEmpty() }
            ?: parseCards(html).firstOrNull { it.videoCode == viewkey }?.title
            ?: "Pornhub 视频"
        val cover = ldString("thumbnailUrl")
            ?: doc.selectFirst("meta[property=\"og:image\"]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val uploadTime = ldString("uploadDate")?.substringBefore('T')
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val views = ld?.get("interactionStatistic")
            ?.let { runCatching { it.jsonArray }.getOrNull() }
            ?.firstNotNullOfOrNull { entry ->
                runCatching {
                    entry.jsonObject["userInteractionCount"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
            }
            ?: normalizeViews(
                body.selectFirst("li.views span")?.text()
                    ?: body.selectFirst(".views")?.text(),
            )

        // Keep each chip's own href as its list route (category:
        // /video?c=<id>, tag: the site's tag/search path) so tapping a
        // chip opens that list instead of a keyword search for its text.
        fun chipPairs(selector: String): List<Pair<String, String>> =
            body.select(selector).mapNotNull { anchor ->
                val name = anchor.text().trim()
                if (name.isEmpty()) null else name to sitePathOf(anchor.attr("href"))
            }
        val tagPairs = (chipPairs("a[data-label=category]") + chipPairs("a[data-label=tag]"))
            .distinctBy { it.first }
            .take(MAX_TAGS)

        // Creator from structured data: `creator` may sit on the video
        // object, inside an @graph entry, or be a list; check them all.
        val ldObjects = doc.select("script[type=\"application/ld+json\"]")
            .flatMap { script ->
                val parsed = runCatching { Json.parseToJsonElement(script.data()) }.getOrNull()
                val rootObject = parsed?.let { runCatching { it.jsonObject }.getOrNull() }
                val graph = rootObject?.get("@graph")
                    ?.let { runCatching { it.jsonArray }.getOrNull() }
                    ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                    .orEmpty()
                listOfNotNull(rootObject) + graph
            }
        val creator = ldObjects.firstNotNullOfOrNull { obj ->
            val raw = obj["creator"] ?: obj["author"] ?: return@firstNotNullOfOrNull null
            runCatching { raw.jsonObject }.getOrNull()
                ?: runCatching { raw.jsonArray }.getOrNull()
                    ?.firstNotNullOfOrNull { runCatching { it.jsonObject }.getOrNull() }
        }
        val creatorName = creator?.get("name")
            ?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
            ?.trim()?.takeIf { it.isNotEmpty() }
        val creatorPath = creator?.get("url")
            ?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
            ?.let { sitePathOf(it) }
            ?.takeIf { it.isNotEmpty() }
        // Uploader box (verified on cn detail pages for model, pornstar,
        // channel and user uploads): .userBoxWrapper holds an avatar
        // anchor (img.userAvatar) and .usernameWrapper > a with the name;
        // both point at /model/, /pornstar/, /channels/ or /users/.
        val uploaderBox = body.selectFirst(".userBoxWrapper")
        val uploaderAnchor = uploaderBox?.selectFirst(".usernameWrapper a[href]")
            ?: uploaderBox?.select("a[href]")?.firstOrNull { it.text().trim().isNotEmpty() }
        // Credited performers row: a[data-label=pornstar] chips with an
        // img.avatar inside .pornstarsWrapper (not the nav menu wrapper).
        val creditedAnchors = body.select(".pornstarsWrapper a[data-label=pornstar][href]")
            .filter { it.text().trim().isNotEmpty() }
        val credited = creditedAnchors.map { it.text().trim() }.distinct()
        val artistAnchor = uploaderAnchor ?: creditedAnchors.firstOrNull()
        val artistName = creatorName
            ?: artistAnchor?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val artistPath = creatorPath
            ?: artistAnchor?.attr("href")?.let { sitePathOf(it) }?.takeIf { it.isNotEmpty() }
        fun imgUrl(img: Element?): String? {
            img ?: return null
            return listOf("data-src", "data-original", "src").firstNotNullOfOrNull { attr ->
                val raw = img.attr(attr).trim()
                when {
                    raw.isEmpty() || "blank.gif" in raw -> null
                    raw.startsWith("//") -> "https:$raw"
                    raw.startsWith("http") -> raw
                    else -> img.absUrl(attr).takeIf { it.startsWith("http") }
                }
            }
        }
        // Avatar: uploader box image first, credited chip image when the
        // artist fell back to a credited performer; empty means the
        // detail card substitutes the site logo.
        val avatarUrl = imgUrl(uploaderBox?.selectFirst("img.userAvatar"))
            ?: imgUrl(body.selectFirst("img.userAvatar"))
            ?: imgUrl(artistAnchor?.selectFirst("img.avatar, img"))
            ?: ""
        val artist = artistName?.let { name ->
            Artist(
                name = name,
                avatarUrl = avatarUrl,
                // Path genre: search() fetches the profile page as a
                // list. Model uploads live under /videos/upload (plain
                // /videos lists nothing, verified); pornstar/channel/
                // user profiles use /videos.
                genre = artistPath?.let { path ->
                    val clean = path.trimEnd('/')
                    when {
                        clean.endsWith("/videos") || clean.endsWith("/videos/upload") -> clean
                        clean.startsWith("/model/") -> "$clean/videos/upload"
                        else -> "$clean/videos"
                    }
                } ?: name,
                subscription = null,
            )
        }

        val sources = parsePlaybackSources(html)
        if (sources.isEmpty()) {
            throw DomainException(
                DomainError.Parse("Pornhub page has no playable source (verification or region restriction?)."),
            )
        }
        val related = parseCards(html).filter { it.videoCode != viewkey }.take(RELATED_ITEMS)
        // ld+json description is SEO boilerplate ("上Pornhub.com观看性爱
        // 视频：<title>。我们是全球最牛的色情网站…", verified 2026-12-18)
        // and the page has no uploader description block; only a
        // non-boilerplate value counts as an actual intro.
        val descriptionParts = buildList {
            ldString("description")?.takeIf {
                it != title &&
                    !it.startsWith("上Pornhub") &&
                    !it.contains("我们是全球最牛的色情网站") &&
                    !it.contains("on Pornhub.com", ignoreCase = true)
            }?.let { add(it) }
        }
        return HanimeVideo(
            videoCode = viewkey,
            title = title,
            coverUrl = cover,
            chineseTitle = null,
            description = descriptionParts.joinToString("\n").takeIf { it.isNotEmpty() },
            uploadTime = uploadTime,
            views = views,
            tags = tagPairs.map { it.first },
            tagRoutes = tagPairs.map { it.second },
            sources = sources,
            relatedHanimes = related,
            artist = artist,
        )
    }

    /** Absolute or root-relative href -> root-relative path+query route. */
    private fun sitePathOf(href: String): String {
        val trimmed = href.trim().replace("&amp;", "&")
        val path = when {
            trimmed.startsWith(root) -> trimmed.removePrefix(root)
            trimmed.startsWith("http://") || trimmed.startsWith("https://") ->
                "/" + trimmed.substringAfter("://").substringAfter('/', "")
            trimmed.startsWith("/") -> trimmed
            else -> return ""
        }
        val clean = path.substringBefore('#')
        return if (clean.startsWith("/") && clean.length > 1) clean else ""
    }

    private fun parsePlaybackSources(html: String): List<PlaybackSource> {
        val raw = balancedArray(html, "\"mediaDefinitions\"") ?: return emptyList()
        val entries = runCatching { Json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
        data class Candidate(val height: Int, val format: String, val url: String)
        val candidates = entries.mapNotNull { entry ->
            val obj = runCatching { entry.jsonObject }.getOrNull() ?: return@mapNotNull null
            val url = obj["videoUrl"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
                ?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            val format = obj["format"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
                ?.lowercase() ?: return@mapNotNull null
            val height = obj["height"]?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }
                ?: obj["quality"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
                    ?.filter { it.isDigit() }?.toIntOrNull()
                ?: 0
            Candidate(height, format, url)
        }.distinctBy { it.url }
        val hls = candidates.filter { it.format == "hls" }.sortedByDescending { it.height }
        val mp4 = candidates.filter { it.format == "mp4" }.sortedByDescending { it.height }
        val ordered = hls + mp4
        return ordered.mapIndexed { index, candidate ->
            PlaybackSource(
                label = when {
                    candidate.height > 0 -> "${candidate.height}p"
                    candidate.format == "mp4" -> "MP4"
                    else -> "HLS"
                },
                url = candidate.url,
                contentType = if (candidate.format == "hls") {
                    "application/vnd.apple.mpegurl"
                } else {
                    "video/mp4"
                },
                isDefault = index == 0,
            )
        }
    }

    private fun parseComments(html: String): VideoComments {
        val body = Ksoup.parse(html, root).body()
        val comments = body.select(".commentBlock").mapNotNull { block ->
            val username = block.selectFirst("a.usernameLink")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() && "[[" !in it } ?: return@mapNotNull null
            val content = block.selectFirst(".commentMessage")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() && "[[" !in it } ?: return@mapNotNull null
            val id = COMMENT_TAG_REGEX.find(block.attr("class"))?.groupValues?.getOrNull(1)
            VideoComment(
                avatarUrl = block.selectFirst("a.userLink img")?.absUrl("src").orEmpty(),
                username = username,
                date = block.selectFirst(".date")?.text()?.trim().orEmpty(),
                content = content,
                thumbUp = block.selectFirst("span[class*=thumbsUpVote]")?.text()?.trim()?.toIntOrNull(),
                isChildComment = block.parents().any { it.hasClass("commentBlock") },
                hasMoreReplies = false,
                replyCount = 0,
                id = id ?: "-1",
                post = VideoCommentPost(foreignId = id),
            )
        }
        return VideoComments(comments = comments)
    }

    // -- helpers ----------------------------------------------------------

    private data class FetchedSection(
        val title: String,
        val genre: String,
        val path: String,
        val params: List<Pair<String, String>>,
    )

    private fun normalizeSort(raw: String?): String? {
        val value = raw?.trim()?.lowercase()?.removePrefix("sort:") ?: return null
        return when (value) {
            "mr", "featured", "最新精选", "精选", "推荐" -> "mr"
            "cm", "latest", "new", "最新" -> "cm"
            "mv", "most-viewed", "最多次观看", "最多观看" -> "mv"
            "tr", "top-rated", "最高分", "评分最高" -> "tr"
            "ht", "hot", "最热门", "热门" -> "ht"
            "lg", "longest", "最长" -> "lg"
            else -> null
        }
    }

    private fun periodParam(releaseDate: String?, sort: String?): String? {
        if (sort !in setOf("mv", "tr", "ht")) return null
        return when (releaseDate?.trim()?.lowercase()) {
            "w", "week", "本周", "一周" -> "w"
            "m", "month", "本月", "一月" -> "m"
            "y", "year", "本年", "一年" -> "y"
            else -> null
        }
    }

    /** Maps a "min-max" minute range (either side optional) to PH duration filters. */
    private fun durationParams(duration: String?): List<Pair<String, String>> {
        val numbers = duration?.let { Regex("""\d+""").findAll(it).map { m -> m.value }.toList() }
            ?: return emptyList()
        return when (numbers.size) {
            1 -> listOf("min_duration" to numbers[0])
            2 -> listOf("min_duration" to numbers[0], "max_duration" to numbers[1])
            else -> emptyList()
        }
    }

    private fun extractViewkey(videoCode: String): String? {
        val value = videoCode.trim()
        VIEWKEY_REGEX.find(value)?.let { return it.groupValues[1] }
        return value.takeIf { it.matches(Regex("[A-Za-z0-9]+")) }
    }

    private fun balancedArray(html: String, marker: String): String? {
        val markerIndex = html.indexOf(marker)
        if (markerIndex < 0) return null
        val open = html.indexOf('[', markerIndex + marker.length)
        if (open < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in open until html.length) {
            val c = html[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return html.substring(open, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun isSafeTitle(title: String): Boolean {
        val padded = " " + title.lowercase() + " "
        return BLOCKED_TITLE_TERMS.none { it in padded }
    }

    private companion object {
        const val HOME_SECTION_ITEMS = 24
        private const val HOME_SECTION_TIMEOUT_MILLIS = 15_000L
        private const val CATEGORY_ORDER_TIMEOUT_MILLIS = 10_000L
        private const val CATEGORY_ORDER_TTL_MILLIS = 10 * 60 * 1000L

        private val HOME_FETCHED = listOf(
            FetchedSection("最新精选", "featured", "/video", emptyList()),
            FetchedSection("最多次观看", "sort:mv", "/video", listOf("o" to "mv")),
            FetchedSection("最新", "sort:cm", "/video", listOf("o" to "cm")),
            FetchedSection("最热门", "sort:ht", "/video", listOf("o" to "ht")),
            FetchedSection("日本", "c:111", "/video", listOf("c" to "111")),
            FetchedSection("亚洲", "c:1", "/video", listOf("c" to "1")),
        )
        const val RELATED_ITEMS = 30
        const val MAX_TAGS = 24
        val SEARCH_SORTS = setOf("mr", "mv", "tr", "lg")
        val COVER_ATTRS = listOf(
            "data-mediumthumb", "data-thumb_url", "data-poster", "data-path",
            "data-image", "data-src", "data-original", "src",
        )
        val VIEWKEY_REGEX = Regex("""viewkey=([A-Za-z0-9]+)""")
        val COMMENT_ID_REGEX = Regex("""/comment/show\?id=(\d+)""")
        val VIDEO_ID_REGEX = Regex(""""video_id"\s*:\s*"?(\d+)""")
        val COMMENT_TAG_REGEX = Regex("""commentTag([0-9a-fA-F-]{36})""")
        // Same title blocklist as the existing Pornhub sources.
        val BLOCKED_TITLE_TERMS = listOf(
            "underage", "under age", "minor ", "minors", "preteen", "pre-teen", "child",
            "kid ", "kids", "loli", "shota", "schoolgirl", "school girl", "jailbait",
            "rape", "raped", "forced", "non-consensual", "nonconsensual", "non consent",
            "drugged", "unconscious", "sleeping", "passed out", "hidden cam",
            "hidden camera", "spy cam", "upskirt",
            "未成年", "幼女", "萝莉", "蘿莉", "中学生", "中學生", "小学生", "小學生",
            "强奸", "強姦", "强暴", "迷奸", "迷姦", "偷拍", "下药", "下藥",
        )
    }
}
