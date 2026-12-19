package com.yenaly.han1meviewer.shared.site.wbbb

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
import com.yenaly.han1meviewer.shared.model.VideoPlaylist
import com.yenaly.han1meviewer.shared.network.createHan1meHttpClient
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
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 歪比巴卜 (wbbb1.com) 影视站 provider: 电影 / 电视剧 / 综艺 / 动漫,
 * multi-line episode playback, no account, no comments.
 *
 * Cloud note (2026-12-20): the site answers the cloud egress IP with
 * a 403 JS-redirect stub on every path, so the exact template could
 * not be scraped from here; the user's device network is expected to
 * reach it. The parser therefore accepts the common 影视站 (MacCMS
 * family) shapes tolerantly instead of one template's class names:
 *
 * - Detail links: `/voddetail/<id>.html`, `/detail/<id>.html`,
 *   `/vod/<id>.html`, `/video/<id>/`, `?m=vod-detail-id-<id>`.
 * - Play links: `/vodplay/<id>-<line>-<ep>.html` (and the
 *   `/play/`, `/vod-play-id-…-src-…-num-…` spellings), grouped by
 *   line into 线路一/二/… with per-line episode lists （选集）.
 * - Playback URL: `player_aaaa` JSON `url`, `var url = "…"`, a bare
 *   `.m3u8` in the play page, or an iframe player whose `url=`
 *   parameter carries the stream. Each line's current-episode play
 *   page is fetched in parallel (bounded), never serially.
 * - Category / search routes race their common spellings in
 *   parallel and take the first page that yields cards, so a wrong
 *   guess costs no serial wait.
 *
 * videoCode shape: `"<id>"` from lists, `"<id>-<line>-<ep>"` for an
 * episode. The detail's playlist is the current line's episode list
 * (isPlaying marks the current episode), which drives both the 选集
 * section and auto-next-episode on playback end.
 */
class WbbbSiteRepository(
    sessionStore: SessionStore,
    baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
) : SiteContentRepository {

    override val siteId: SiteId = SiteId.Wbbb

    override val baseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    // ------------------------------------------------------------- home

    override suspend fun home(requireSession: Boolean): HomePage {
        // Home page first: its own rails （热榜 / 电影榜 / 剧集榜 /
        // 动漫榜 / 综艺榜 …) in the site's order when they parse.
        val homeHtml = runCatching {
            withTimeoutOrNull(HOME_TIMEOUT_MILLIS) { fetch("/") }
        }.getOrNull()
        val scraped = homeHtml?.let { html ->
            withContext(Dispatchers.Default) { parseHomeSections(html) }
        }.orEmpty()
        val sections = if (scraped.size >= 2) {
            scraped
        } else {
            // Fallback: category rails in parallel, site order
            // 电影 / 电视剧 / 动漫 / 综艺； home cards lead as 推荐.
            val rails = supervisorScope {
                CATEGORIES.map { category ->
                    async {
                        runCatching {
                            withTimeoutOrNull(HOME_TIMEOUT_MILLIS) {
                                val items = listFromPaths(categoryPaths(category.id, 1))
                                HomeSection(
                                    key = "${category.title}|${category.id}",
                                    title = category.title,
                                    items = items.take(MAX_SECTION_ITEMS),
                                )
                            }
                        }.getOrNull()
                    }
                }.map { it.await() }
            }.filterNotNull().filter { it.items.isNotEmpty() }
            val recommended = homeHtml?.let { html ->
                withContext(Dispatchers.Default) {
                    parseCards(Ksoup.parse(html, baseUrl), genre = null)
                }
            }.orEmpty()
            val lead = if (recommended.isNotEmpty()) {
                listOf(
                    HomeSection(
                        key = "推荐|latest",
                        title = "推荐",
                        items = recommended.take(MAX_SECTION_ITEMS),
                    )
                )
            } else {
                emptyList()
            }
            lead + rails
        }
        if (sections.isEmpty()) {
            throw DomainException(
                DomainError.Network("歪比巴卜首页没有返回内容，可能是域名失效或网络拦截。")
            )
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
        (listOf(WbbbCategory("latest", "推荐")) + CATEGORIES)
            .map { SiteCatalogOption(it.title, "${it.title}|${it.id}") }

    /**
     * Group home cards under their nearest preceding rail heading in
     * document order, keeping the site's own section order.
     */
    private fun parseHomeSections(html: String): List<HomeSection> {
        val doc = Ksoup.parse(html, baseUrl)
        val grouped = LinkedHashMap<String, MutableList<HanimeInfo>>()
        val seen = HashSet<String>()
        var current: String? = null
        for (element in doc.getAllElements()) {
            val tag = element.tagName().lowercase()
            if (tag in HEADING_TAGS || element.className().contains("pannel__head") ||
                element.className().contains("panel-head") ||
                element.className().contains("module-title")
            ) {
                val text = element.text().trim()
                val heading = SECTION_HEADINGS.firstOrNull { text.contains(it) }
                if (heading != null) current = heading
                continue
            }
            if (tag != "a") continue
            val id = detailId(element.attr("href")) ?: continue
            val section = current ?: continue
            if (!seen.add("$section|$id")) continue
            val card = cardFromAnchor(element, id, genre = null) ?: continue
            grouped.getOrPut(section) { mutableListOf() } += card
        }
        return grouped.entries
            .filter { it.value.isNotEmpty() }
            .map { (title, items) ->
                HomeSection(
                    key = "$title|${categoryIdForTitle(title) ?: "latest"}",
                    title = title,
                    items = items.take(MAX_SECTION_ITEMS),
                )
            }
    }

    private fun categoryIdForTitle(title: String): String? = when {
        title.contains("电影") -> "1"
        title.contains("剧集") || title.contains("电视剧") -> "2"
        title.contains("综艺") -> "3"
        title.contains("动漫") -> "4"
        else -> null
    }

    // ------------------------------------------------------------- search

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val requestedPage = page.coerceAtLeast(1)
        val genre = params.genre?.trim()?.substringAfterLast('|')?.trim().orEmpty()
        val keyword = params.keyword.trim()
        val paths = when {
            keyword.isNotEmpty() -> searchPaths(keyword, requestedPage)
            genre.isEmpty() || genre == "latest" ->
                if (requestedPage > 1) {
                    listOf("/vodshow/1--------$requestedPage---.html", "/?page=$requestedPage")
                } else {
                    listOf("/")
                }
            else -> categoryPaths(genre, requestedPage)
        }
        val items = listFromPaths(paths, genre = genre.ifBlank { null })
        return PageResult(
            items = items,
            page = requestedPage,
            hasNext = items.size >= MIN_FULL_PAGE,
        )
    }

    private fun categoryPaths(id: String, page: Int): List<String> =
        if (page <= 1) {
            listOf(
                "/vodtype/$id.html",
                "/index.php/vod/type/id/$id.html",
                "/type/$id.html",
                "/vodshow/$id-----------.html",
            )
        } else {
            listOf(
                "/vodtype/$id-$page.html",
                "/index.php/vod/type/id/$id/page/$page.html",
                "/type/$id-$page.html",
                "/vodshow/$id--------$page---.html",
            )
        }

    private fun searchPaths(keyword: String, page: Int): List<String> {
        val encoded = encodePathSegment(keyword)
        return if (page <= 1) {
            listOf(
                "/vodsearch/$encoded.html",
                "/index.php/vod/search/wd/$encoded.html",
                "/search.php?searchword=$encoded",
                "/vodsearch.html?wd=$encoded",
            )
        } else {
            listOf(
                "/vodsearch/$encoded----------$page---.html",
                "/index.php/vod/search/wd/$encoded/page/$page.html",
                "/search.php?searchword=$encoded&page=$page",
            )
        }
    }

    /** Race route spellings in parallel; first page with cards wins. */
    private suspend fun listFromPaths(
        paths: List<String>,
        genre: String? = null,
    ): List<HanimeInfo> {
        if (paths.size == 1) {
            val html = fetch(paths.single())
            return withContext(Dispatchers.Default) {
                parseCards(Ksoup.parse(html, baseUrl), genre = genre)
            }
        }
        val results = supervisorScope {
            paths.map { path ->
                async {
                    runCatching {
                        val html = withTimeoutOrNull(ROUTE_TIMEOUT_MILLIS) { fetch(path) }
                            ?: return@runCatching emptyList()
                        withContext(Dispatchers.Default) {
                            parseCards(Ksoup.parse(html, baseUrl), genre = genre)
                        }
                    }.getOrDefault(emptyList())
                }
            }.map { it.await() }
        }
        return results.maxByOrNull { it.size }.orEmpty()
    }

    // ------------------------------------------------------------- detail

    override suspend fun video(videoCode: String): HanimeVideo {
        val parts = videoCode.trim().trim('/').split('-')
        val id = parts.getOrNull(0)?.takeIf { it.all { c -> c.isDigit() } }
            ?: detailId(videoCode)
            ?: throw DomainException(DomainError.Parse("歪比巴卜 video code is empty."))
        val wantedLine = parts.getOrNull(1)?.toIntOrNull()
        val wantedEpisode = parts.getOrNull(2)?.toIntOrNull()

        val html = fetchFirst(
            listOf(
                "/voddetail/$id.html",
                "/index.php/vod/detail/id/$id.html",
                "/detail/$id.html",
                "/vod/$id.html",
            )
        ) ?: throw DomainException(DomainError.Network("歪比巴卜详情页没有返回内容。"))

        val detail = withContext(Dispatchers.Default) { parseDetail(html, id) }

        // Current line/episode: requested, else first line first ep.
        val line = detail.lines.firstOrNull { it.index == wantedLine }
            ?: detail.lines.firstOrNull()
        val episode = line?.episodes?.firstOrNull { it.index == wantedEpisode }
            ?: line?.episodes?.firstOrNull()

        // One playable source per line for the current episode,
        // fetched in parallel; a line whose play page fails is
        // dropped instead of blocking the others.
        val sources = if (detail.lines.isEmpty()) {
            detail.inlineSources
        } else {
            val epIndex = episode?.index ?: 1
            supervisorScope {
                detail.lines.take(MAX_LINES).map { candidate ->
                    async {
                        val ep = candidate.episodes.firstOrNull { it.index == epIndex }
                            ?: candidate.episodes.firstOrNull()
                            ?: return@async null
                        val url = runCatching {
                            withTimeoutOrNull(PLAY_TIMEOUT_MILLIS) {
                                resolvePlayUrl(ep.href)
                            }
                        }.getOrNull() ?: return@async null
                        PlaybackSource(
                            label = candidate.name,
                            url = url,
                            contentType = if (url.contains(".m3u8")) {
                                "application/x-mpegURL"
                            } else {
                                null
                            },
                            isDefault = candidate.index == line?.index,
                            referer = "$baseUrl${ep.href}",
                        )
                    }
                }.map { it.await() }
            }.filterNotNull()
        }
        if (sources.isEmpty()) {
            throw DomainException(
                DomainError.Parse("歪比巴卜详情页没有可播放线路，换一集或稍后重试。")
            )
        }
        val normalizedSources = if (sources.any { it.isDefault }) {
            sources
        } else {
            sources.mapIndexed { index, source ->
                if (index == 0) source.copy(isDefault = true) else source
            }
        }

        val episodes = line?.episodes.orEmpty()
        val playlist = if (episodes.size > 1 && line != null) {
            VideoPlaylist(
                name = "选集 · ${line.name}",
                videos = episodes.map { ep ->
                    HanimeInfo(
                        title = ep.name,
                        videoCode = "$id-${line.index}-${ep.index}",
                        coverUrl = detail.coverUrl,
                        detailUrl = "$baseUrl${ep.href}",
                        duration = ep.name,
                        isPlaying = ep.index == episode?.index,
                    )
                },
            )
        } else {
            null
        }

        return HanimeVideo(
            videoCode = if (line != null && episode != null) {
                "$id-${line.index}-${episode.index}"
            } else {
                id
            },
            title = detail.title,
            coverUrl = detail.coverUrl,
            chineseTitle = null,
            description = detail.description,
            uploadTime = null,
            views = detail.views,
            tags = detail.tags,
            tagRoutes = detail.tags.map { "" },
            sources = normalizedSources,
            playlist = playlist,
            relatedHanimes = detail.related,
            artist = detail.artistName?.let { name ->
                Artist(
                    name = name,
                    avatarUrl = "$baseUrl/favicon.ico",
                    genre = name,
                )
            },
        )
    }

    /** No comment thread on this site. */
    override suspend fun comments(videoCode: String): VideoComments =
        VideoComments(comments = emptyList())

    private data class WbbbEpisode(val index: Int, val name: String, val href: String)
    private data class WbbbLine(
        val index: Int,
        val name: String,
        val episodes: List<WbbbEpisode>,
    )

    private data class WbbbDetail(
        val title: String,
        val coverUrl: String?,
        val description: String?,
        val views: String?,
        val tags: List<String>,
        val artistName: String?,
        val lines: List<WbbbLine>,
        val inlineSources: List<PlaybackSource>,
        val related: List<HanimeInfo>,
    )

    private fun parseDetail(html: String, id: String): WbbbDetail {
        val doc = Ksoup.parse(html, baseUrl)
        fun meta(selector: String): String? =
            doc.selectFirst(selector)?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: meta("meta[property=og:title]")
                ?.substringBefore(" - 歪比巴卜")?.substringBefore("_歪比巴卜")
                ?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw DomainException(DomainError.Parse("歪比巴卜详情页没有标题。"))
        val cover = meta("meta[property=og:image]")?.let { absoluteUrl(it) }
            ?: doc.selectFirst(".stui-content__thumb img, .vod-pic img, .detail-pic img, img.lazyload")
                ?.let { img ->
                    img.attr("data-original").ifBlank { img.attr("src") }
                        .takeIf { it.isNotEmpty() }?.let { absoluteUrl(it) }
                }
        val bodyText = doc.body()?.text().orEmpty()
        val description = doc.selectFirst(
            ".stui-content__detail .desc, .vod-desc, .detail-desc, .content-desc, .desc"
        )?.text()?.trim()?.takeIf { it.length > 10 }
            ?: meta("meta[name=description]")?.takeIf { it.length > 10 }
        val artistName = ACTOR_REGEX.find(bodyText)?.groupValues?.getOrNull(1)
            ?.split('/', '、', ',', '，', ' ')
            ?.firstOrNull { it.isNotBlank() }?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 20 }
        val views = VIEWS_REGEX.find(bodyText)?.groupValues?.getOrNull(1)
        val tags = doc.select("a[href*=/vodsearch/], a[href*=/tag/], .tag a, .tags a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && it.length <= 12 }
            .distinct()
            .take(MAX_TAGS)

        // Lines × episodes from play anchors.
        val lineNames = parseLineNames(doc)
        val episodesByLine = LinkedHashMap<Int, MutableMap<Int, WbbbEpisode>>()
        for (anchor in doc.select("a[href]")) {
            val href = anchor.attr("href").trim()
            val match = PLAY_HREF_REGEX.find(href) ?: continue
            if (match.groupValues[1] != id) continue
            val lineIndex = match.groupValues[2].toIntOrNull() ?: continue
            val epIndex = match.groupValues[3].toIntOrNull() ?: continue
            val name = anchor.text().trim().ifBlank { "第${epIndex}集" }
            val byEp = episodesByLine.getOrPut(lineIndex) { mutableMapOf() }
            if (epIndex !in byEp) {
                byEp[epIndex] = WbbbEpisode(epIndex, name, normalizeHref(href))
            }
        }
        val lines = episodesByLine.entries.sortedBy { it.key }.map { (index, byEp) ->
            WbbbLine(
                index = index,
                name = lineNames[index] ?: "线路$index",
                episodes = byEp.values.sortedBy { it.index },
            )
        }

        val inlineUrl = extractStreamUrl(html)
        val inlineSources = if (lines.isEmpty() && inlineUrl != null) {
            listOf(
                PlaybackSource(
                    label = "线路一",
                    url = inlineUrl,
                    contentType = if (inlineUrl.contains(".m3u8")) {
                        "application/x-mpegURL"
                    } else {
                        null
                    },
                    isDefault = true,
                    referer = "$baseUrl/voddetail/$id.html",
                )
            )
        } else {
            emptyList()
        }

        val related = parseCards(doc, genre = null)
            .filter { it.videoCode != id }
            .take(MAX_RELATED)
        return WbbbDetail(
            title = title,
            coverUrl = cover,
            description = description,
            views = views,
            tags = tags,
            artistName = artistName,
            lines = lines,
            inlineSources = inlineSources,
            related = related,
        )
    }

    /** Line tab labels （线路一 / 高清线路 …) in page order. */
    private fun parseLineNames(doc: Document): Map<Int, String> {
        val names = doc.select(
            ".stui-pannel__head .title, .play-tab a, .tab a, .line-tab a, " +
                "[class*=playlist] h3, [class*=play] h3"
        ).map { it.text().trim() }
            .filter { it.contains("线") && it.length <= 12 }
            .distinct()
        return names.mapIndexed { index, name -> (index + 1) to name }.toMap()
    }

    /**
     * Play page → stream URL: player_aaaa JSON, var url, bare m3u8,
     * or an iframe player carrying `url=` (followed one hop).
     */
    private suspend fun resolvePlayUrl(href: String): String? {
        val html = fetch(href)
        extractStreamUrl(html)?.let { return it }
        val iframe = IFRAME_SRC_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.replace("&amp;", "&") ?: return null
        urlParameter(iframe)?.let { param ->
            if (param.contains(".m3u8") || param.contains(".mp4")) return param
        }
        val iframeUrl = absoluteUrl(iframe) ?: return null
        val iframeHtml = runCatching { fetchAbsolute(iframeUrl) }.getOrNull() ?: return null
        return extractStreamUrl(iframeHtml)
    }

    private fun extractStreamUrl(html: String): String? {
        val unescaped = html.replace("\\/", "/")
        PLAYER_URL_REGEX.find(unescaped)?.groupValues?.getOrNull(1)
            ?.let { candidate ->
                val url = candidate.trim()
                if (url.startsWith("http")) return url
                absoluteUrl(url)?.let { return it }
            }
        M3U8_REGEX.find(unescaped)?.value?.let { return it }
        return null
    }

    private fun urlParameter(url: String): String? {
        val query = url.substringAfter('?', "")
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val key = pair.substringBefore('=')
            if (key == "url" || key == "v" || key == "vid") {
                val value = pair.substringAfter('=', "")
                if (value.isNotEmpty()) return percentDecode(value)
            }
        }
        return null
    }

    // ------------------------------------------------------------- cards

    private fun parseCards(doc: Document, genre: String?): List<HanimeInfo> {
        val seen = HashSet<String>()
        val cards = mutableListOf<HanimeInfo>()
        for (anchor in doc.select("a[href]")) {
            val id = detailId(anchor.attr("href")) ?: continue
            if (!seen.add(id)) continue
            cardFromAnchor(anchor, id, genre)?.let { cards += it }
        }
        return cards
    }

    private fun cardFromAnchor(
        anchor: com.fleeksoft.ksoup.nodes.Element,
        id: String,
        genre: String?,
    ): HanimeInfo? {
        // Card container: climb a few levels to find cover + remarks.
        var container: com.fleeksoft.ksoup.nodes.Element? = anchor
        repeat(4) {
            val parent = container?.parent() as? com.fleeksoft.ksoup.nodes.Element
                ?: return@repeat
            if (parent.selectFirst("img") != null) container = parent
        }
        val img = anchor.selectFirst("img") ?: container?.selectFirst("img")
        val cover = img?.let {
            it.attr("data-original").ifBlank { it.attr("data-src") }
                .ifBlank { it.attr("src") }
                .takeIf { src -> src.isNotEmpty() && !src.contains("loading") }
                ?.let { src -> absoluteUrl(src) }
        }
        val title = anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: container?.selectFirst(
                ".stui-vodlist__title a, .title a, h3 a, h4 a, .name a"
            )?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: anchor.text().trim().takeIf { it.isNotEmpty() && it.length <= 80 }
            ?: return null
        val remarks = container?.selectFirst(
            ".pic-text, .remarks, .note, .stui-vodlist__detail, .text-right"
        )?.text()?.trim()?.takeIf { it.isNotEmpty() && it.length <= 24 }
        return HanimeInfo(
            title = title,
            videoCode = id,
            coverUrl = cover,
            detailUrl = "$baseUrl/voddetail/$id.html",
            duration = remarks,
            genre = genre,
        )
    }

    private fun detailId(href: String): String? {
        val value = href.trim()
        if (value.isEmpty()) return null
        return DETAIL_HREF_REGEX.find(value)?.groupValues?.getOrNull(1)
    }

    // ------------------------------------------------------------- network

    /** First spelling whose page looks like real content (not a stub). */
    private suspend fun fetchFirst(paths: List<String>): String? {
        val results = supervisorScope {
            paths.map { path ->
                async {
                    runCatching {
                        withTimeoutOrNull(ROUTE_TIMEOUT_MILLIS) { fetch(path) }
                    }.getOrNull()
                }
            }.map { it.await() }
        }
        return results.filterNotNull().maxByOrNull { it.length }
    }

    private suspend fun fetch(path: String): String =
        fetchAbsolute(if (path.startsWith("http")) path else baseUrl + encodePath(path))

    private suspend fun fetchAbsolute(url: String): String {
        val response = client.get(url) {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9")
            header(HttpHeaders.Referrer, "$baseUrl/")
            cookieBridge.applyStoredCookies(this, false)
        }
        cookieBridge.saveUnobservedCookies(response)
        val body = response.bodyAsText()
        if (response.status.value !in 200..299) {
            throw DomainException(
                DomainError.Network("歪比巴卜请求失败。", response.status.value)
            )
        }
        if (body.isBlank() || body.length < 200) {
            throw DomainException(DomainError.Parse("歪比巴卜返回空页面：$url"))
        }
        return body
    }

    // ------------------------------------------------------------- helpers

    private fun normalizeHref(href: String): String {
        val value = href.trim().replace("&amp;", "&")
        return when {
            value.startsWith(baseUrl) -> value.removePrefix(baseUrl)
            value.startsWith("http://") || value.startsWith("https://") -> {
                val pathStart = value.indexOf('/', value.indexOf("://") + 3)
                if (pathStart >= 0) value.substring(pathStart) else value
            }
            value.startsWith("/") -> value
            else -> "/$value"
        }
    }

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
            val queryStart = segment.indexOf('?')
            if (queryStart < 0) {
                if (segment.all { it.code < 128 }) segment else encodePathSegment(segment)
            } else {
                val head = segment.substring(0, queryStart)
                val tail = segment.substring(queryStart)
                (if (head.all { it.code < 128 }) head else encodePathSegment(head)) + tail
            }
        }

    private fun encodePathSegment(segment: String): String {
        val bytes = segment.encodeToByteArray()
        val out = StringBuilder()
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            val char = value.toChar()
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

    private fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < value.length) {
            val hex = if (value[i] == '%' && i + 2 < value.length) {
                value.substring(i + 1, i + 3).toIntOrNull(16)
            } else {
                null
            }
            if (hex != null) {
                bytes += hex.toByte()
                i += 3
            } else {
                bytes += value[i].toString().encodeToByteArray().toList()
                i += 1
            }
        }
        return bytes.toByteArray().decodeToString()
    }

    private data class WbbbCategory(val id: String, val title: String)

    companion object {
        const val DEFAULT_BASE_URL = "https://wbbb1.com"

        val DOMAIN_OPTIONS = listOf(
            SiteDomainOption(url = DEFAULT_BASE_URL, label = "主域名"),
        )

        private const val MAX_SECTION_ITEMS = 18
        private const val MAX_RELATED = 18
        private const val MAX_TAGS = 12
        private const val MAX_LINES = 6
        private const val MIN_FULL_PAGE = 20
        private const val HOME_TIMEOUT_MILLIS = 15_000L
        private const val ROUTE_TIMEOUT_MILLIS = 12_000L
        private const val PLAY_TIMEOUT_MILLIS = 12_000L

        // MacCMS-family default type ids, site nav order.
        private val CATEGORIES = listOf(
            WbbbCategory("1", "电影"),
            WbbbCategory("2", "电视剧"),
            WbbbCategory("4", "动漫"),
            WbbbCategory("3", "综艺"),
        )

        private val HEADING_TAGS = setOf("h1", "h2", "h3", "h4")
        private val SECTION_HEADINGS = listOf(
            "热榜", "电影榜", "剧集榜", "动漫榜", "综艺榜",
            "电影", "电视剧", "剧集", "动漫", "综艺", "短剧", "推荐",
        )

        private val DETAIL_HREF_REGEX = Regex(
            """(?:/voddetail/|/detail/|/vod/|/video/|vod-detail-id-|/show/)(\d+)"""
        )
        private val PLAY_HREF_REGEX = Regex(
            """(?:/vodplay/|/play/|/vod-play-id-)(\d+)[-/](\d+)[-/](\d+)"""
        )
        private val PLAYER_URL_REGEX = Regex(
            """(?:"url"\s*:\s*"|var\s+url\s*=\s*"|url\s*[:=]\s*')([^"']+\.(?:m3u8|mp4)[^"']*)"""
        )
        private val M3U8_REGEX = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
        private val IFRAME_SRC_REGEX = Regex(
            """<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE
        )
        private val ACTOR_REGEX = Regex("""主演[:：]\s*([^\s<]{2,40})""")
        private val VIEWS_REGEX = Regex("""(?:播放|人气)[:：]?\s*([\d.,]+[万wW]?)""")
    }
}
