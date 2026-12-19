package com.yenaly.han1meviewer.shared.site.porn91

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
import com.yenaly.han1meviewer.shared.model.VideoComment
import com.yenaly.han1meviewer.shared.model.VideoCommentPost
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
import com.yenaly.han1meviewer.shared.site.SiteDomainOption
import com.yenaly.han1meviewer.shared.site.SiteId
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
 * 91Porn (91porn.com) content provider.
 *
 * Verified against the live site (mobile-Safari UA, guest session):
 * - Lists are `v.php?category=<id>&viewtype=basic&page=<n>` (24 per page).
 *   The category nav carries 11 entries; `top&m=-1` （每月最热） is the
 *   monthly variant of `top`, so there are 10 distinct category ids.
 * - Category pages interleave decoy cards whose title / cover / viewkey are
 *   shuffled against each other. Real cards sit in a `col-lg-3` column and
 *   their `playvthumb_<vid>` id matches the cover `thumb/<vid>.jpg`; decoys
 *   sit in `col-lg-8`. Search / index / related cards have no decoys.
 * - Detail pages need the rotating `c` token from the list link: a bare
 *   `view_video.php?viewkey=` request is answered with a Cloudflare
 *   challenge (403), while the same URL with `c` returns 200 even from a
 *   fresh session. [HanimeInfo.videoCode] therefore keeps the detail path
 *   (`view_video.php?viewkey=…&c=…`) plus a `#vid=<numeric id>` fragment so
 *   comments can be loaded without re-fetching the detail page.
 * - Playback source is a percent-encoded `<source>` inside
 *   `strencode2("…")` (signed MP4 on `*.rsc.cdn77.org` / `la.btc620.com`);
 *   it plays without a Referer and supports Range. Covers on the same CDN
 *   also load directly, no Referer needed.
 * - Guests cannot play recent videos (the page currently says 10 days:
 *   “最新视频仅限登录用户观看…游客可以观看 10 天前的视频”); the player block
 *   is simply absent. That case throws [DomainError.Auth] so the UI can
 *   prompt for the web login (`login.php`, cookies via [KtorCookieBridge])
 *   instead of pretending the video is playable.
 * - Comments are guest-readable: `show_comments2.php?VID=<vid>&start=1&
 *   comment_per_page=20` returns an HTML fragment.
 *
 * Requests go through the shared client with
 * [HanimeNetworkDefaults.DEFAULT_USER_AGENT]; Cloudflare challenges surface
 * as [DomainError.CloudflareBlocked] for the Swift WebView verification +
 * retry flow.
 */
class Porn91SiteRepository(
    sessionStore: SessionStore,
    baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
) : SiteContentRepository {

    override val siteId: SiteId = SiteId.Porn91

    override val baseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    override suspend fun home(requireSession: Boolean): HomePage {
        // Index page （今日排行） plus a few category lists, concurrently. A
        // section that fails is dropped; if every section fails the first
        // error (typically CloudflareBlocked) is rethrown for the UI.
        val jobs: List<suspend () -> HomeSection> =
            listOf<suspend () -> HomeSection>({
                val html = fetch("/index.php", requireSession = requireSession)
                val items = withContext(Dispatchers.Default) {
                    parseCards(Ksoup.parse(html, baseUrl), genre = "hot")
                }
                HomeSection(key = "今日排行|hot", title = "今日排行", items = items.take(MAX_SECTION_ITEMS))
            }) + scrapedCategories().filter { it in HOME_CATEGORIES }.map { category ->
                suspend {
                    val html = fetchList(category.id, page = 1, requireSession = requireSession)
                    val items = withContext(Dispatchers.Default) {
                        parseCards(Ksoup.parse(html, baseUrl), genre = category.id)
                    }
                    HomeSection(
                        key = "${category.title}|${category.id}",
                        title = category.title,
                        items = items.take(MAX_SECTION_ITEMS),
                    )
                }
            }
        // Per-rail bound (same as Jable/MissAV/AVToday): a hanging
        // domain must drop its rail, not hold home on the client's
        // full 30s request timeout.
        val results = supervisorScope {
            jobs.map { job ->
                async {
                    runCatching {
                        withTimeoutOrNull(HOME_SECTION_TIMEOUT_MILLIS) { job() }
                            ?: throw DomainException(
                                DomainError.Network("91Porn 首页栏目加载超时。")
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
            throw DomainException(DomainError.Parse("91Porn home page returned no videos."))
        }
        return HomePage(
            csrfToken = null,
            avatarUrl = null,
            username = null,
            banners = emptyList(),
            sections = sections + entryHomeSections(
                sections.map { it.key }.toSet(),
                homeSectionOptions(scrapedCategories()),
            ),
            userId = null,
        )
    }

    override suspend fun catalog(): SiteCatalog = SiteCatalog(
        categories = CATEGORIES.map { SiteCatalogOption(it.title, it.id) },
        sorts = listOf(
            SiteCatalogOption("热度", "viewnum"),
            SiteCatalogOption("时长", "duration"),
            SiteCatalogOption("收藏", "favorite"),
            SiteCatalogOption("评论", "comment"),
        ),
        durations = MIN_DURATIONS.sortedBy { it.toInt() }.map {
            SiteCatalogOption("${it}分钟以上", it)
        },
        homeSections = homeSectionOptions(scrapedCategories()),
    )

    /**
     * 今日排行 plus fetched rails first, then remaining categories, each
     * group in the site homepage's own nav-link order.
     */
    private fun homeSectionOptions(ordered: List<Porn91Category>): List<SiteCatalogOption> =
        listOf(SiteCatalogOption("今日排行", "今日排行|hot")) +
            (ordered.filter { it in HOME_CATEGORIES } + ordered.filter { it !in HOME_CATEGORIES })
                .map { SiteCatalogOption(it.title, "${it.title}|${it.id}") }

    private var cachedCategoryOrder: List<Porn91Category>? = null
    private var cachedCategoryOrderAt: Long = 0L

    /**
     * Category order scraped from the index page's nav links
     * (`v.php?category=<id>`), falling back to the built-in table when
     * the index cannot be fetched or links too few known categories.
     */
    private suspend fun scrapedCategories(): List<Porn91Category> {
        val now = currentEpochMillis()
        cachedCategoryOrder?.let { cached ->
            if (now - cachedCategoryOrderAt < CATEGORY_ORDER_TTL_MILLIS) return cached
        }
        val html = runCatching {
            withTimeoutOrNull(CATEGORY_ORDER_TIMEOUT_MILLIS) { fetch("/index.php") }
        }.getOrNull()
        val scraped = html?.let {
            scrapedLinkOrder(it, CATEGORIES) { category ->
                when (category.id) {
                    // 本月最热 vs 每月最热 share category=top; the month
                    // offset distinguishes them.
                    "top" -> listOf("category=top&viewtype")
                    "top&m=-1" -> listOf("category=top&m=-1")
                    else -> listOf("category=${category.id}")
                }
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
        // Author card route: genre carries uprofile.php?UID=… (the
        // profile link from the detail page), but uprofile itself is a
        // profile page with no video cards (guests get a 302 to login);
        // the uploader's video list is uvideos.php?UID=…&type=public,
        // whose cards match parseCards and which guests can read too.
        val profileRoute = params.genre?.trim()?.takeIf { it.startsWith("uprofile.php") }
        if (profileRoute != null) {
            val query = LinkedHashMap<String, String>()
            profileRoute.substringAfter('?', "").split('&')
                .filter { it.isNotEmpty() }
                .forEach { pair ->
                    val eq = pair.indexOf('=')
                    if (eq > 0) query[pair.substring(0, eq)] = pair.substring(eq + 1)
                }
            query["type"] = "public"
            if (requestedPage > 1) query["page"] = requestedPage.toString()
            val html = fetch("/uvideos.php", query)
            return withContext(Dispatchers.Default) {
                val items = parseCards(Ksoup.parse(html, baseUrl), genre = profileRoute)
                PageResult(items = items, page = requestedPage, hasNext = hasNextPage(html, requestedPage, items))
            }
        }
        val keyword = params.keyword.trim().ifBlank { params.tags.firstOrNull()?.trim().orEmpty() }
        val category = resolveCategory(params.genre)
        // The site cannot combine a keyword with a category list; a keyword
        // search wins, otherwise the genre selects the category list.
        return if (keyword.isNotEmpty() && (category == null || params.keyword.isNotBlank())) {
            val query = LinkedHashMap<String, String>()
            query["search_id"] = keyword
            query["search_type"] = "search_videos"
            query["viewtype"] = "basic"
            query["page"] = requestedPage.toString()
            SORT_VALUES[params.sort?.trim()]?.let { query["sort"] = it }
            params.duration?.trim()?.takeIf { it in MIN_DURATIONS }?.let { query["min_duration"] = it }
            val html = fetch("/search_result.php", query)
            withContext(Dispatchers.Default) {
                val items = parseCards(Ksoup.parse(html, baseUrl), genre = category?.id)
                PageResult(items = items, page = requestedPage, hasNext = hasNextPage(html, requestedPage, items))
            }
        } else {
            val cat = category ?: CATEGORIES.first()
            val html = fetchList(cat.id, requestedPage)
            withContext(Dispatchers.Default) {
                val items = parseCards(Ksoup.parse(html, baseUrl), genre = cat.id)
                PageResult(items = items, page = requestedPage, hasNext = hasNextPage(html, requestedPage, items))
            }
        }
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val ref = parseVideoRef(videoCode)
            ?: throw DomainException(DomainError.Parse("91Porn video code is invalid: $videoCode"))
        val html = fetchDetail(ref)
        val parsed = withContext(Dispatchers.Default) { parseVideo(html, ref) }
        if (parsed.sources.isNotEmpty()) return parsed

        // No player block: either the guest gate or a structure change. The
        // HD page occasionally serves gated videos, so try it once before
        // reporting the login requirement.
        val gateDays = GUEST_GATE_DAYS_REGEX.find(html)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
        val gated = gateDays != null || GUEST_GATE_REGEX.containsMatchIn(html)
        if (gated) {
            val hdSources = runCatching {
                val hdQuery = LinkedHashMap<String, String>()
                hdQuery["viewkey"] = ref.viewKey
                ref.token?.let { hdQuery["c"] = it }
                val hdHtml = fetch("/view_video_hd.php", hdQuery, refererPath = "/${ref.detailPath}")
                withContext(Dispatchers.Default) { extractSources(hdHtml) }
            }.getOrElse { if (it is CancellationException) throw it else emptyList() }
            if (hdSources.isNotEmpty()) return parsed.copy(sources = hdSources)
            val days = gateDays ?: "10"
            throw DomainException(
                DomainError.Auth(
                    "该视频是最近 $days 天内的新视频，91Porn 限制游客观看。" +
                        "请先登录 91Porn 账号后再播放，或等满 $days 天后再看。"
                )
            )
        }
        throw DomainException(DomainError.Parse("91Porn detail page has no playable source."))
    }

    override suspend fun comments(videoCode: String): VideoComments {
        val ref = parseVideoRef(videoCode)
            ?: throw DomainException(DomainError.Parse("91Porn video code is invalid: $videoCode"))
        val vid = ref.vid ?: run {
            val html = fetchDetail(ref)
            VID_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?: POSTER_VID_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?: throw DomainException(DomainError.Parse("91Porn detail page has no comment id."))
        }
        val html = fetch(
            "/show_comments2.php",
            mapOf("VID" to vid, "start" to "1", "comment_per_page" to "20"),
            refererPath = "/${ref.detailPath}",
        )
        return withContext(Dispatchers.Default) { parseComments(html) }
    }

    // ------------------------------------------------------------------ HTTP

    private suspend fun fetchList(categoryId: String, page: Int, requireSession: Boolean = false): String {
        val query = LinkedHashMap<String, String>()
        // "top&m=-1" is a category id plus its month offset parameter.
        categoryId.split('&').forEach { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size == 2) query[kv[0]] = kv[1] else query["category"] = kv[0]
        }
        if (!query.containsKey("category")) query["category"] = categoryId.substringBefore('&')
        query["viewtype"] = "basic"
        query["page"] = page.toString()
        return fetch("/v.php", query, requireSession = requireSession)
    }

    private suspend fun fetchDetail(ref: VideoRef): String {
        val query = LinkedHashMap<String, String>()
        query["viewkey"] = ref.viewKey
        ref.token?.let { query["c"] = it }
        return try {
            fetch("/view_video.php", query, refererPath = "/v.php?category=rf&viewtype=basic&page=1")
        } catch (e: DomainException) {
            // A stale `c` token can be rejected while a logged-in session
            // would pass without it; retry bare once before giving up.
            val retryable = e.error is DomainError.CloudflareBlocked ||
                (e.error as? DomainError.Network)?.statusCode == 403
            if (!retryable || ref.token == null) throw e
            fetch("/view_video.php", mapOf("viewkey" to ref.viewKey))
        }
    }

    private suspend fun fetch(
        path: String,
        query: Map<String, String> = emptyMap(),
        refererPath: String = "/index.php",
        requireSession: Boolean = false,
    ): String {
        val response = client.get(baseUrl + path) {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9,en;q=0.7")
            header(HttpHeaders.Referrer, baseUrl + refererPath)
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
        // Real 91Porn pages embed Cloudflare's JSD script; a page that
        // already carries video cards is content, never a challenge,
        // whatever markers it contains.
        val hasVideoCards = body.contains("view_video.php?viewkey=") ||
            body.contains("article class=\"vitem")
        if (!hasVideoCards && body.hasCloudflareChallengeBody()) {
            throw DomainException(
                DomainError.CloudflareBlocked(
                    "Cloudflare blocked this request. Open the site in the login browser and try again."
                )
            )
        }
        if (body.isBlank()) {
            throw DomainException(DomainError.Parse("91Porn returned an empty page: $path"))
        }
        return body
    }

    // --------------------------------------------------------------- parsing

    private fun parseCards(doc: Document, genre: String?): List<HanimeInfo> {
        val cards = doc.select("article.vitem, div.well-sm")
        // Prefer real cards; decoys (shuffled title/cover/viewkey) live in a
        // col-lg-8 column on category pages. Fall back to every card if the
        // layout changes and no card matches the real-card shape.
        val real = cards.filter { card -> card.parent()?.hasClass("col-lg-8") != true }
        val chosen = real.ifEmpty { cards }
        val seen = HashSet<String>()
        return chosen.mapNotNull { card -> parseCard(card, genre) }
            .filter { seen.add(it.videoCode.substringBefore('#')) }
    }

    private fun parseCard(card: Element, genre: String?): HanimeInfo? {
        val link = card.select("a[href*=view_video]").firstOrNull { element ->
            val href = element.attr("href")
            href.contains("view_video") && !href.contains("c=acvqqa")
        } ?: return null
        val href = link.attr("href").replace("&amp;", "&")
        val viewKey = VIEWKEY_REGEX.find(href)?.groupValues?.getOrNull(1) ?: return null
        val title = cleanText(
            card.selectFirst("bdi")?.text()
                ?: card.selectFirst(".video-title")?.text()
                ?: link.attr("title")
        )
        if (title.isBlank()) return null
        // Try every cover candidate in order: a placeholder/lazy src on
        // the first img must not block data-src / data-original or a
        // later img (imageUrl rejects placeholders and data: URIs).
        val cover = card.select("img").firstNotNullOfOrNull { img ->
            listOf("src", "data-src", "data-original", "data-lazy-src")
                .firstNotNullOfOrNull { attr ->
                    imageUrl(img.absUrl(attr).ifBlank { img.attr(attr) })
                }
        }
        val vid = card.selectFirst(".thumb-overlay")?.attr("id")
            ?.let { THUMB_ID_REGEX.find(it)?.groupValues?.getOrNull(1) }
            ?: cover?.let { POSTER_VID_REGEX.find(it)?.groupValues?.getOrNull(1) }
        val token = TOKEN_REGEX.find(href)?.groupValues?.getOrNull(1)
        val code = buildString {
            append("view_video.php?viewkey=").append(viewKey)
            if (!token.isNullOrBlank()) append("&c=").append(token)
            if (!vid.isNullOrBlank()) append("#vid=").append(vid)
        }
        val text = cleanText(card.text())
        return HanimeInfo(
            title = title,
            videoCode = code,
            coverUrl = cover,
            detailUrl = "$baseUrl/${code.substringBefore('#')}",
            duration = cleanText(card.selectFirst(".duration")?.text()).ifBlank { null },
            views = VIEWS_REGEX.find(text)?.groupValues?.getOrNull(1),
            uploadTime = UPLOAD_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null },
            genre = genre,
            reviews = REVIEWS_REGEX.find(text)?.groupValues?.getOrNull(1),
            currentArtist = AUTHOR_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { it.isNotBlank() && it.length <= 30 && !it.contains("登录可见") && !it.contains("热度") },
        )
    }

    private fun parseVideo(html: String, ref: VideoRef): HanimeVideo {
        val doc = Ksoup.parse(html, baseUrl)
        val title = doc.select("#videodetails h4, h4.login_register_header")
            .map { cleanText(it.text()) }
            .firstOrNull { it.isNotBlank() && it != "视频信息" && it != "此视频留言" }
            ?: cleanText(doc.selectFirst("meta[property=og:title]")?.attr("content"))
                .ifBlank { ref.viewKey }
        // Poster first, og:image as fallback — including when the poster
        // is present but a placeholder (imageUrl returns null for it).
        val cover = imageUrl(
            doc.selectFirst("#player_one")?.let { it.absUrl("poster").ifBlank { it.attr("poster") } }
        ) ?: imageUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"))
            ?: doc.select("img").firstNotNullOfOrNull { img ->
                listOf("src", "data-src", "data-original")
                    .firstNotNullOfOrNull { attr ->
                        imageUrl(img.absUrl(attr).ifBlank { img.attr(attr) })
                    }
            }
        val text = cleanText(doc.body().text())
        val uploadDate = UPLOAD_DATE_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val author = parseAuthor(doc)
        val tags = doc.select("a[href*=tag]")
            .map { cleanText(it.text()) }
            .filter { it.isNotBlank() && it.length <= 40 }
            .distinct()
            .take(20)
        val related = parseCards(doc, genre = null)
            .filter { !it.videoCode.contains("viewkey=${ref.viewKey}") }
            .take(MAX_RELATED)
        return HanimeVideo(
            videoCode = ref.code,
            title = title,
            coverUrl = cover,
            chineseTitle = null,
            description = parseDescription(text),
            uploadTime = uploadDate,
            views = VIEWS_REGEX.find(text)?.groupValues?.getOrNull(1),
            tags = tags,
            sources = extractSources(html),
            relatedHanimes = related,
            artist = author,
            favTimes = FAV_REGEX.find(text)?.groupValues?.getOrNull(1)
                ?.replace(",", "")?.toIntOrNull(),
        )
    }

    /**
     * Uploader from the video-information block (verified live, guest
     * and both markup variants): the profile link is
     * `uprofile.php?UID=…`; its own text is just the label 作者/From or
     * empty, and the name sits in the sibling `span.title-yakov >
     * span.title`, whose text is empty: the visible name is assembled
     * from data-* fragments by a generated CSS attr() content rule
     * (guests get masked 登录../Login.. fragments, logged-in pages the
     * real name). When only the masked form resolves, the card still
     * shows 登录可见 (site logo, tap opens the uploader's uvideos list)
     * rather than vanishing. The
     * block is present even on banned videos （违法91规定简介）, whose
     * description is replaced but whose author row remains.
     */
    private fun parseAuthor(doc: Document): Artist? {
        val anchor = doc.selectFirst("#videodetails-content a[href*=uprofile.php]")
            ?: doc.selectFirst("a[href*=uprofile.php]")
        val uid = anchor?.attr("href")?.let { UID_REGEX.find(it)?.groupValues?.getOrNull(1) }
            ?: doc.selectFirst(".btn-follow, .btn-unfollow")?.attr("data-rid")
                ?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        // Author row scope: the div holding the From/作者 anchor, the
        // name span and the follow button.
        val block = anchor?.parent()?.parent()
            ?: doc.selectFirst("#videodetails-content")
        val stopwords = setOf(
            "作者", "From", "VIP", "发送消息", "Send PM", "点此关注",
            "click to follow", "登录可见", "Login to view",
        )
        // The name is obfuscated: span.title-yakov > span > span.title
        // carries empty text and data-* fragments, assembled for display
        // by a generated CSS rule (.nXXXX::before{content:attr(data-a)
        // attr(data-b)}). Guests get the masked 登录../Login.. fragments;
        // a logged-in page carries the real name the same way, so resolve
        // the CSS attr() content instead of reading text alone.
        //
        // The same mechanism on the uploader's uvideos header ships
        // three sibling spans: only one is visible, the others are
        // hidden decoys (opacity:0 / offscreen) whose fragments are
        // shuffled garbage. Taking the first span in document order
        // therefore risks surfacing a decoy (on device it rendered as
        // tofu boxes), so candidates from visible spans rank first and
        // unreadable assemblies (private-use / replacement / control
        // code points, which iOS renders as tofu) never win.
        val styleText = doc.select("style").joinToString("\n") { it.data() + it.text() }
        val nameElements = buildList {
            block?.select("span.title-yakov span")?.let { addAll(it) }
            addAll(doc.select("#videodetails-content span.title-yakov span"))
        }.distinct()
        // Hidden decoys are never eligible while a visible span
        // exists: otherwise a masked visible name (登录可见) would be
        // filtered out and a shuffled decoy would win instead.
        val visible = nameElements.filterNot { element ->
            isHiddenByStyle(styleText, element)
        }
        val ranked = visible.ifEmpty { nameElements }
        val candidates = buildList {
            ranked.forEach { element ->
                add(cleanText(decodeNameFragments(cssAttrContent(styleText, element))))
                add(cleanText(decodeNameFragments(element.ownText())))
            }
            anchor?.let { add(cleanText(it.text())) }
        }
        val masked = candidates.any { candidate ->
            candidate.contains("登录") ||
                candidate.contains("Login", ignoreCase = true) ||
                candidate.contains("ogin", ignoreCase = true)
        }
        val name = candidates.firstOrNull { candidate ->
            candidate.isNotBlank() && candidate.length <= 60 &&
                candidate !in stopwords &&
                isReadableName(candidate) &&
                !candidate.contains("登录") &&
                !candidate.contains("Login", ignoreCase = true) &&
                !candidate.contains("ogin", ignoreCase = true)
        } ?: if (masked) "登录可见" else "91Porn 博主"
        // No avatar on the guest detail page; if a logged-in page adds
        // one in the author row, use it, else the UI substitutes the
        // site logo. Icon images (vip/like/hd) are not avatars.
        val avatar = block?.select("img")?.firstNotNullOfOrNull { img ->
            val src = img.attr("src").ifBlank { img.attr("data-src") }
            if (src.contains("images/") || src.contains("icon", ignoreCase = true)) {
                null
            } else {
                imageUrl(src)
            }
        } ?: ""
        return Artist(
            name = name,
            avatarUrl = avatar,
            genre = "uprofile.php?UID=$uid",
        )
    }

    /**
     * Resolves generated `content: attr(data-x) attr(data-y)` pseudo
     * element rules for [element]'s classes against the page <style>
     * text, returning before + own text + after as the browser would
     * render it. Empty when no rule matches.
     */
    private fun cssAttrContent(styleText: String, element: Element): String {
        if (styleText.isBlank()) return ""
        val classes = element.attr("class").split(WHITESPACE_REGEX)
            .filter { it.isNotBlank() }
        if (classes.isEmpty()) return ""
        fun pseudo(kind: String): String {
            for (cls in classes) {
                val rule = Regex(
                    """\.${Regex.escape(cls)}::$kind\s*\{[^}]*content\s*:\s*([^;}]+)"""
                ).find(styleText) ?: continue
                val assembled = StringBuilder()
                CSS_CONTENT_TOKEN_REGEX.findAll(rule.groupValues[1]).forEach { token ->
                    val attrName = token.groupValues[1]
                    val literal = token.groupValues[2].ifEmpty { token.groupValues[3] }
                    if (attrName.isNotEmpty()) assembled.append(element.attr(attrName))
                    else assembled.append(literal)
                }
                if (assembled.isNotEmpty()) return assembled.toString()
            }
            return ""
        }
        return pseudo("before") + element.ownText() + pseudo("after")
    }

    /**
     * Whether the generated style hides [element]: a direct class rule
     * with display:none / opacity:0 / offscreen positioning (the
     * uvideos-header decoys), or a parent>.class display:none rule
     * whose nth-child / nth-last-child display:inline override does
     * not cover this element (the detail-page name span is shown by
     * exactly such an override, so it must not count as hidden).
     */
    private fun isHiddenByStyle(styleText: String, element: Element): Boolean {
        if (styleText.isBlank()) return false
        val classes = element.attr("class").split(WHITESPACE_REGEX)
            .filter { it.isNotBlank() }
        for (cls in classes) {
            val direct = Regex(
                """(?<![\w\-.>])\.${Regex.escape(cls)}\s*\{([^}]*)\}"""
            ).find(styleText)?.groupValues?.getOrNull(1).orEmpty()
            if (HIDDEN_STYLE_REGEX.containsMatchIn(direct)) return true
            val parentClasses = element.parent()?.attr("class")
                ?.split(WHITESPACE_REGEX)?.filter { it.isNotBlank() }.orEmpty()
            for (parentCls in parentClasses) {
                val childRule = Regex(
                    """\.${Regex.escape(parentCls)}\s*>\s*\.${Regex.escape(cls)}\s*\{([^}]*)\}"""
                ).find(styleText)?.groupValues?.getOrNull(1).orEmpty()
                if (!childRule.contains("display:none") &&
                    !childRule.contains("display: none")
                ) {
                    continue
                }
                val siblings = element.parent()?.children().orEmpty()
                val index = siblings.indexOf(element)
                if (index < 0) return true
                val shown = Regex(
                    """\.${Regex.escape(parentCls)}\s*>\s*\.${Regex.escape(cls)}""" +
                        """:nth-(last-)?child\((\d+)\)\s*\{[^}]*display\s*:\s*(inline|block)"""
                ).findAll(styleText).any { match ->
                    val position = match.groupValues[2].toIntOrNull() ?: -1
                    if (match.groupValues[1] == "last-") {
                        siblings.size - index == position
                    } else {
                        index + 1 == position
                    }
                }
                if (!shown) return true
            }
        }
        return false
    }

    /**
     * Decodes fragment text that arrived entity- or escape-encoded:
     * numeric/named HTML entities (in case the parser left them raw)
     * and CSS hex escapes. Plain fragments pass through unchanged.
     */
    private fun decodeNameFragments(value: String): String {
        var result = HTML_ENTITY_REGEX.replace(value) { match ->
            val body = match.groupValues[1]
            val codePoint = when {
                body.startsWith("#x", ignoreCase = true) ->
                    body.drop(2).toIntOrNull(16)
                body.startsWith("#") -> body.drop(1).toIntOrNull()
                else -> HTML_NAMED_ENTITIES[body.lowercase()]
            }
            if (codePoint != null && codePoint in 1..0x10FFFF &&
                codePoint !in 0xD800..0xDFFF
            ) {
                codePointToString(codePoint)
            } else {
                match.value
            }
        }
        result = CSS_ESCAPE_REGEX.replace(result) { match ->
            val codePoint = match.groupValues[1].toIntOrNull(16)
            if (codePoint != null && codePoint in 1..0x10FFFF &&
                codePoint !in 0xD800..0xDFFF
            ) {
                codePointToString(codePoint)
            } else {
                match.value
            }
        }
        return result
    }

    private fun codePointToString(codePoint: Int): String =
        if (codePoint <= 0xFFFF) {
            codePoint.toChar().toString()
        } else {
            val adjusted = codePoint - 0x10000
            buildString {
                append((0xD800 + (adjusted shr 10)).toChar())
                append((0xDC00 + (adjusted and 0x3FF)).toChar())
            }
        }

    /**
     * A name iOS can actually render: at least one letter/digit and
     * no private-use, replacement, control or unassigned-plane code
     * points (those are the tofu boxes seen on device).
     */
    private fun isReadableName(value: String): Boolean {
        var hasLetterOrDigit = false
        var index = 0
        while (index < value.length) {
            val first = value[index]
            val codePoint: Int
            if (first.isHighSurrogate() && index + 1 < value.length &&
                value[index + 1].isLowSurrogate()
            ) {
                codePoint = 0x10000 +
                    ((first.code - 0xD800) shl 10) +
                    (value[index + 1].code - 0xDC00)
                index += 2
            } else {
                codePoint = first.code
                index += 1
            }
            when {
                codePoint in 0xE000..0xF8FF -> return false
                codePoint >= 0xF0000 -> return false
                codePoint == 0xFFFD -> return false
                codePoint < 0x20 || codePoint in 0x7F..0x9F -> return false
                codePoint in 0xD800..0xDFFF -> return false
            }
            if (codePoint <= 0xFFFF && codePoint.toChar().isLetterOrDigit()) {
                hasLetterOrDigit = true
            } else if (codePoint > 0xFFFF) {
                // Supplementary-plane letters/emoji render fine; treat
                // them as content so such names are not rejected.
                hasLetterOrDigit = true
            }
        }
        return hasLetterOrDigit
    }

    private fun parseDescription(text: String): String? {
        val start = text.indexOf("简介")
        if (start < 0) return null
        var segment = text.substring(start)
        // Drop the anti-scam preamble up to the closing "）:" when present.
        val colon = segment.indexOf("）:")
        if (colon in 0..220) segment = segment.substring(colon + 2)
        else segment = segment.removePrefix("简介").trimStart(':', '：', ' ')
        val endMarkers = listOf("91版主提醒", "此视频留言", "本月热播中")
        var end = segment.length
        endMarkers.forEach { marker ->
            val idx = segment.indexOf(marker)
            if (idx in 0 until end) end = idx
        }
        return segment.substring(0, end).trim().ifBlank { null }
    }

    private fun extractSources(html: String): List<PlaybackSource> {
        val urls = LinkedHashSet<String>()
        STREncode_REGEX.findAll(html).forEach { match ->
            val decoded = percentDecode(match.groupValues[2])
            val src = SOURCE_SRC_REGEX.find(decoded)?.groupValues?.getOrNull(2) ?: decoded
            cleanVideoUrl(src)?.let { urls.add(it) }
        }
        val doc = Ksoup.parse(html, baseUrl)
        listOf("#player_one source", "#player_one", "video source", "video").forEach { selector ->
            doc.selectFirst(selector)?.let { element ->
                cleanVideoUrl(element.absUrl("src").ifBlank { element.attr("src") })?.let { urls.add(it) }
            }
        }
        val visible = html.replace(COMMENT_REGEX, "")
        SOURCE_SRC_REGEX.find(visible)?.groupValues?.getOrNull(2)
            ?.let { cleanVideoUrl(it)?.let { url -> urls.add(url) } }
        DIRECT_MEDIA_REGEX.findAll(visible.replace("\\/", "/")).forEach { match ->
            cleanVideoUrl(match.value)?.let { urls.add(it) }
        }
        val ordered = urls.sortedByDescending { url -> TRUSTED_MEDIA_REGEX.containsMatchIn(url) }
        return ordered.mapIndexed { index, url ->
            val isHls = url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
            PlaybackSource(
                label = if (isHls) "HLS" else "MP4",
                url = url,
                contentType = if (isHls) "application/x-mpegURL" else "video/mp4",
                isDefault = index == 0,
            )
        }
    }

    private fun parseComments(html: String): VideoComments {
        val doc = Ksoup.parse(html, baseUrl)
        val comments = doc.select("table.comment-divider").mapNotNull { table ->
            val username = cleanText(table.selectFirst("a[href*=uprofile.php]")?.text())
            val body = table.selectFirst(".comment-body") ?: return@mapNotNull null
            val content = cleanText(body.text()).removeSuffix("举报").trim()
            if (username.isBlank() || content.isBlank()) return@mapNotNull null
            val id = COMMENT_ID_REGEX.find(body.attr("id"))?.groupValues?.getOrNull(1)
                ?: COMID_REGEX.find(table.html())?.groupValues?.getOrNull(1)
            val date = DATE_PAREN_REGEX.findAll(cleanText(table.selectFirst(".comment-info")?.text()))
                .lastOrNull()?.groupValues?.getOrNull(1)?.trim().orEmpty()
            VideoComment(
                avatarUrl = "",
                username = username,
                date = date,
                content = content,
                thumbUp = null,
                isChildComment = false,
                hasMoreReplies = false,
                replyCount = 0,
                id = id ?: "-1",
                post = VideoCommentPost(foreignId = id),
            )
        }
        return VideoComments(comments = comments)
    }

    private fun hasNextPage(html: String, page: Int, items: List<HanimeInfo>): Boolean {
        if (items.isEmpty()) return false
        val next = page + 1
        if (Regex("""[?&]page=$next(?:[&#"']|$)""").containsMatchIn(html.replace("&amp;", "&"))) return true
        val total = TOTAL_REGEX.find(html)?.groupValues?.getOrNull(1)?.replace(",", "")?.toIntOrNull()
        return total != null && total > page * PAGE_SIZE
    }

    // --------------------------------------------------------------- helpers

    private data class VideoRef(
        val viewKey: String,
        val token: String?,
        val vid: String?,
        val code: String,
    ) {
        val detailPath: String
            get() = "view_video.php?viewkey=$viewKey" + (token?.let { "&c=$it" } ?: "")
    }

    private fun parseVideoRef(videoCode: String): VideoRef? {
        val raw = videoCode.trim()
        if (raw.isBlank()) return null
        val viewKey = VIEWKEY_REGEX.find(raw)?.groupValues?.getOrNull(1)
            ?: raw.takeIf { VIEWKEY_VALUE_REGEX.matches(it) }
            ?: return null
        val token = TOKEN_REGEX.find(raw)?.groupValues?.getOrNull(1)
        val vid = VID_FRAGMENT_REGEX.find(raw)?.groupValues?.getOrNull(1)
        val code = buildString {
            append("view_video.php?viewkey=").append(viewKey)
            if (!token.isNullOrBlank()) append("&c=").append(token)
            if (!vid.isNullOrBlank()) append("#vid=").append(vid)
        }
        return VideoRef(viewKey = viewKey, token = token, vid = vid, code = code)
    }

    private fun resolveCategory(genre: String?): Porn91Category? {
        val value = genre?.trim()?.substringAfterLast('|')?.trim().orEmpty()
        if (value.isBlank()) return null
        return CATEGORIES.firstOrNull { it.id == value || it.title == value }
    }

    private fun imageUrl(value: String?): String? {
        var url = value?.trim()?.replace("&amp;", "&")?.replace("\\/", "/").orEmpty()
        if (url.isBlank() || url.startsWith("data:") || url.startsWith("javascript:")) return null
        if (url.startsWith("//")) url = "https:$url"
        if (url.startsWith("http://")) url = "https://" + url.removePrefix("http://")
        if (!url.startsWith("https://")) url = "$baseUrl/${url.trimStart('/')}"
        if (PLACEHOLDER_IMAGE_REGEX.containsMatchIn(url)) return null
        return url
    }

    private fun cleanVideoUrl(value: String?): String? {
        var url = value?.trim()
            ?.replace("\\/", "/")
            ?.replace("\\u0026", "&", ignoreCase = true)
            ?.replace("&amp;", "&")
            .orEmpty()
        SOURCE_SRC_REGEX.find(url)?.groupValues?.getOrNull(2)?.let { url = it }
        if (url.startsWith("//")) url = "https:$url"
        if (url.startsWith("http://")) url = "https://" + url.removePrefix("http://")
        return url.takeIf { it.startsWith("https://") }
    }

    private fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val bytes = ArrayList<Byte>(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.add(hex.toByte())
                    i += 3
                    continue
                }
            }
            c.toString().encodeToByteArray().forEach { bytes.add(it) }
            i++
        }
        return bytes.toByteArray().decodeToString()
    }

    private fun cleanText(value: String?): String =
        value.orEmpty().replace(WHITESPACE_REGEX, " ").trim()

    private data class Porn91Category(val id: String, val title: String)

    companion object {
        const val DEFAULT_BASE_URL = "https://91porn.com"

        /** Web-login page; cookies sync back into the session store. */
        const val LOGIN_PATH = "/login.php"

        /**
         * Preset domains in priority order. Only the main domain and its
         * `www.` host are verified live; the `*.91p52.com` / `*.btc620.com`
         * hosts in older source manifests are media CDNs, not site mirrors.
         */
        val DOMAIN_OPTIONS = listOf(
            SiteDomainOption(url = DEFAULT_BASE_URL, label = "主域名"),
            SiteDomainOption(url = "https://www.91porn.com", label = "备用域名"),
        )

        private const val PAGE_SIZE = 24
        private const val MAX_SECTION_ITEMS = 18
        private const val HOME_SECTION_TIMEOUT_MILLIS = 15_000L
        private const val CATEGORY_ORDER_TIMEOUT_MILLIS = 10_000L
        private const val CATEGORY_ORDER_TTL_MILLIS = 10 * 60 * 1000L
        private const val MAX_RELATED = 12

        /**
         * Full category table from the site nav, in nav order. Genre values
         * handed to [search] are these ids; `top&m=-1` （每月最热） is the
         * monthly variant of `top` （本月最热）, hence 11 entries over 10
         * distinct category ids.
         */
        private val CATEGORIES = listOf(
            Porn91Category("rf", "最近加精"),
            Porn91Category("ori", "91原创"),
            Porn91Category("hot", "当前最热"),
            Porn91Category("top", "本月最热"),
            Porn91Category("top&m=-1", "每月最热"),
            Porn91Category("tf", "本月收藏"),
            Porn91Category("md", "本月讨论"),
            Porn91Category("mf", "收藏最多"),
            Porn91Category("long", "10分钟以上"),
            Porn91Category("longer", "20分钟以上"),
            Porn91Category("hd", "高清"),
        )

        /** Categories shown as home sections after 今日排行， in display order. */
        private val HOME_CATEGORIES = listOf("rf", "ori", "hot", "top")
            .mapNotNull { id -> CATEGORIES.firstOrNull { it.id == id } }

        /** Accepted search `sort` values, keyed by shared/Chinese vocabulary. */
        private val SORT_VALUES = mapOf(
            "viewnum" to "viewnum",
            "popular" to "viewnum",
            "views" to "viewnum",
            "热度" to "viewnum",
            "duration" to "duration",
            "时长" to "duration",
            "favorite" to "favorite",
            "收藏" to "favorite",
            "comment" to "comment",
            "评论" to "comment",
        )

        private val MIN_DURATIONS = setOf("5", "10", "20")

        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val CSS_CONTENT_TOKEN_REGEX =
            Regex("""attr\(\s*([A-Za-z0-9_-]+)\s*\)|"([^"]*)"|'([^']*)'""")
        private val HIDDEN_STYLE_REGEX = Regex(
            """display\s*:\s*none|opacity\s*:\s*0(?![\d.])""" +
                """|visibility\s*:\s*hidden|(?:left|top)\s*:\s*-\d{3,}px"""
        )
        private val HTML_ENTITY_REGEX =
            Regex("""&(#x[0-9A-Fa-f]+|#\d+|[A-Za-z]+);""")
        private val CSS_ESCAPE_REGEX = Regex("""\\([0-9A-Fa-f]{1,6})\s?""")
        private val HTML_NAMED_ENTITIES = mapOf(
            "amp" to 0x26, "lt" to 0x3C, "gt" to 0x3E, "quot" to 0x22,
            "apos" to 0x27, "nbsp" to 0x20,
        )
        private val VIEWKEY_REGEX = Regex("""[?&]viewkey=([^&#]+)""", RegexOption.IGNORE_CASE)
        private val VIEWKEY_VALUE_REGEX = Regex("""[A-Za-z0-9_-]{8,}""")
        private val TOKEN_REGEX = Regex("""[?&]c=([^&#]+)""")
        private val VID_FRAGMENT_REGEX = Regex("""#vid=(\d+)""")
        private val VID_REGEX = Regex("""show_comments2\.php\?VID=(\d+)""", RegexOption.IGNORE_CASE)
        private val POSTER_VID_REGEX = Regex("""thumb/(\d+)\.jpg""")
        private val THUMB_ID_REGEX = Regex("""playvthumb_(\d+)""")
        private val VIEWS_REGEX = Regex("""热度[:：]?\s*([\d,]+)""")
        private val REVIEWS_REGEX = Regex("""留言[:：]?\s*([\d,]+)""")
        private val FAV_REGEX = Regex("""收藏[:：]?\s*([\d,]+)""")
        private val UPLOAD_REGEX = Regex("""添加时间[:：]?\s*(.+?)\s*(?:作者|热度|$)""")
        private val AUTHOR_REGEX = Regex("""作者[:：]?\s*(.+?)\s*(?:热度|$)""")
        private val UPLOAD_DATE_REGEX = Regex("""添加时间[:：]?\s*</span>\s*<span[^>]*>(\d{4}-\d{2}-\d{2})""")
        private val TOTAL_REGEX = Regex("""(?:视频|搜索结果)\s*\d+\s*-\s*\d+\s*的\s*([\d,]+)""")
        private val STREncode_REGEX = Regex("""strencode2\s*\(\s*(["'])([\s\S]*?)\1\s*\)""", RegexOption.IGNORE_CASE)
        private val SOURCE_SRC_REGEX = Regex("""<source\b[^>]*\bsrc\s*=\s*(["'])(.*?)\1""", RegexOption.IGNORE_CASE)
        private val DIRECT_MEDIA_REGEX =
            Regex("""https?://[^"'<>\\\s]+\.(?:mp4|m3u8)(?:\?[^"'<>\\\s]*)?""", RegexOption.IGNORE_CASE)
        private val COMMENT_REGEX = Regex("""<!--[\s\S]*?-->""")
        private val TRUSTED_MEDIA_REGEX =
            Regex("""^https://(?:[^/]+\.)?(?:btc620\.com|91p52\.com|killcovid2021\.com|rsc\.cdn77\.org)/""", RegexOption.IGNORE_CASE)
        private val PLACEHOLDER_IMAGE_REGEX =
            Regex("""(?:loading|spacer|blank|transparent)\.(?:gif|png|svg)(?:\?|$)""", RegexOption.IGNORE_CASE)
        private val GUEST_GATE_REGEX =
            Regex("""最新视频仅限登录|游客可以观看|Guests can watch|logged-in members only""", RegexOption.IGNORE_CASE)
        private val GUEST_GATE_DAYS_REGEX = Regex("""游客可以观看\s*(\d+)\s*天|older than\s*(\d+)\s*days""", RegexOption.IGNORE_CASE)
        private val UID_REGEX = Regex("""[?&]UID=([^&#]+)""")
        private val COMMENT_ID_REGEX = Regex("""comment_format_(\d+)""")
        private val COMID_REGEX = Regex("""COMID=(\d+)""")
        private val DATE_PAREN_REGEX = Regex("""\(([^)]+)\)""")
    }
}
