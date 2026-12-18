package com.yenaly.han1meviewer.shared.site.tangxin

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
import com.yenaly.han1meviewer.shared.model.VideoComments
import com.yenaly.han1meviewer.shared.network.createDirectHttpClient
import com.yenaly.han1meviewer.shared.network.createHan1meHttpClient
import com.yenaly.han1meviewer.shared.preferences.PreferencesStore
import com.yenaly.han1meviewer.shared.session.KtorCookieBridge
import com.yenaly.han1meviewer.shared.session.SessionStore
import com.yenaly.han1meviewer.shared.site.SiteCatalog
import com.yenaly.han1meviewer.shared.site.SiteCatalogOption
import com.yenaly.han1meviewer.shared.site.SiteContentRepository
import com.yenaly.han1meviewer.shared.site.SiteDomainOption
import com.yenaly.han1meviewer.shared.site.SiteId
import com.yenaly.han1meviewer.shared.site.entryHomeSections
import com.yenaly.han1meviewer.shared.site.tangxin.TangxinCrypto.toHex
import com.yenaly.han1meviewer.shared.util.currentEpochMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.random.Random

/**
 * 糖心Vlog official API (txapi).
 *
 * Home sections come from `txapi/movie/navBlock`, search and author works
 * from `txapi/search/movie`, author profile from `txapi/user/home`, and
 * detail/playback from `txapi/movie/detail` — the same list the official
 * app shows. Requests use the official envelope: JSON
 * `{token, deviceId, data}` gzipped, AES-256-CBC encrypted with an
 * HMAC-SHA256 key derived from the request uuid, MD5-signed headers.
 *
 * The account token is refreshed at startup from the distribution
 * service's splash config (the same flow the aggregator app uses), so
 * VIP titles return full-length playlists instead of 30-second previews.
 * No user login and no comments are exposed.
 */
class TangxinSiteRepository(
    sessionStore: SessionStore,
    override val baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
    /** 糖心VLOG standalone site: short-canvas feed only. */
    private val vlogOnly: Boolean = false,
    private val preferencesStore: PreferencesStore? = null,
) : SiteContentRepository {

    override val siteId: SiteId = if (vlogOnly) SiteId.TangxinVlog else SiteId.Tangxin

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val injectedClient: HttpClient? = client
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    private var workingBase: String? = null

    private data class NavSection(
        val channelId: String,
        val id: String,
        val title: String,
        val items: List<HanimeInfo>,
        /** Official column filter for search/movie pagination. */
        val filter: JsonObject?,
    )

    private data class NavChannel(
        val id: String,
        val title: String,
        val sections: List<NavSection>,
    )

    private val navLock = Mutex()
    private var cachedChannels: List<NavChannel>? = null
    private var cachedChannelsAt: Long = 0L

    override suspend fun home(requireSession: Boolean): HomePage {
        if (vlogOnly) {
            // Standalone VLOG site: the home tab is a vertical feed
            // in the UI layer; this single section backs the snapshot
            // cache and idle prefetch.
            val items = searchMovies(vlogParams(1), 1).items
            return HomePage(
                csrfToken = null,
                avatarUrl = null,
                username = null,
                banners = emptyList(),
                sections = listOf(HomeSection(key = "VLOG|$GENRE_VLOG", title = "VLOG", items = items)),
                userId = null,
            )
        }
        val channels = loadChannels()
        // Official layout: the default channel （精选） columns in
        // server order, each a two-column grid in the UI layer,
        // then the remaining channels （最新/原创/网黄/福利姬/典藏/
        // AV/国产） as entry shelves in official channel order,
        // lazy-loaded on scroll. VLOG lives on its own site now,
        // no shelf here.
        val sections = channels.firstOrNull()?.sections.orEmpty().map { section ->
            HomeSection(
                key = "${section.title}|sec:${section.channelId}:${section.id}",
                title = section.title,
                items = section.items,
            )
        }
        val first = sections.firstOrNull()?.items?.firstOrNull()
        val banner = first?.coverUrl?.let { cover ->
            HomeBanner(
                title = first.title,
                description = first.currentArtist,
                imageUrl = cover,
                videoCode = first.videoCode,
            )
        }
        return HomePage(
            csrfToken = null,
            avatarUrl = null,
            username = null,
            banners = listOfNotNull(banner),
            sections = sections.let { fetched ->
                fetched + entryHomeSections(
                    fetched.map { it.key }.toSet(),
                    homeSectionOptions(channels),
                )
            },
            userId = null,
        )
    }

    private fun vlogParams(page: Int): JsonObject = buildJsonObject {
        put("canvas", "short")
        put("page", page)
        put("page_size", PAGE_SIZE)
        // Official vlog_nav order.
        put("order", "new")
    }

    override suspend fun catalog(): SiteCatalog {
        if (vlogOnly) {
            return SiteCatalog(
                categories = listOf(SiteCatalogOption("VLOG", GENRE_VLOG)),
                homeSections = listOf(SiteCatalogOption("VLOG", "VLOG|$GENRE_VLOG")),
            )
        }
        val channels = loadChannels()
        return SiteCatalog(
            // Official order: channels first （精选/最新/原创/网黄/
            // 福利姬/典藏/AV/国产）, then every channel's columns
            // grouped in channel order.
            categories = channels.map { SiteCatalogOption(it.title, "chan:${it.id}") } +
                channels.flatMap { channel ->
                    channel.sections.map { section ->
                        SiteCatalogOption(
                            "${channel.title} · ${section.title}",
                            "sec:${channel.id}:${section.id}",
                        )
                    }
                },
            homeSections = homeSectionOptions(channels),
        )
    }

    private fun homeSectionOptions(channels: List<NavChannel>): List<SiteCatalogOption> =
        channels.flatMapIndexed { index, channel ->
            if (index == 0) {
                channel.sections.map { section ->
                    SiteCatalogOption(section.title, "${section.title}|sec:${channel.id}:${section.id}")
                }
            } else {
                listOf(SiteCatalogOption(channel.title, "${channel.title}|chan:${channel.id}"))
            }
        }

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val current = page.coerceAtLeast(1)
        val genre = params.genre?.trim()?.substringAfterLast('|')?.trim().orEmpty()
        val keyword = params.keyword.trim()
        return when {
            genre == GENRE_VLOG -> searchMovies(vlogParams(current), current)
            genre.startsWith("author:") -> {
                val uid = genre.removePrefix("author:").trim()
                searchMovies(
                    buildJsonObject {
                        put("home_id", uid)
                        put("page", current)
                        put("page_size", PAGE_SIZE)
                        put("order", "new")
                    },
                    current,
                )
            }
            genre.startsWith("chan:") && keyword.isEmpty() -> {
                val channel = loadChannels()
                    .firstOrNull { it.id == genre.removePrefix("chan:") }
                if (channel == null) {
                    PageResult(items = emptyList(), page = current, hasNext = false)
                } else if (current == 1) {
                    // Channel page one: its columns flattened in
                    // official order, deduped; later pages page
                    // through the first column's filter.
                    val items = channel.sections
                        .flatMap { it.items }
                        .distinctBy { it.videoCode }
                    val filter = channel.sections.firstOrNull()?.filter
                    if (items.isEmpty() && filter != null) {
                        // 典藏/国产 fallback column carries no items.
                        searchMovies(filterPageParams(filter, current), current)
                    } else {
                        PageResult(items = items, page = current, hasNext = true)
                    }
                } else {
                    val filter = channel.sections.firstOrNull()?.filter
                    if (filter == null) {
                        PageResult(items = emptyList(), page = current, hasNext = false)
                    } else {
                        searchMovies(filterPageParams(filter, current), current)
                    }
                }
            }
            genre.startsWith("sec:") && keyword.isEmpty() -> {
                val parts = genre.removePrefix("sec:").split(":")
                val section = loadChannels()
                    .firstOrNull { it.id == parts.getOrNull(0) }
                    ?.sections?.firstOrNull { it.id == parts.getOrNull(1) }
                val filter = section?.filter
                if (section == null) {
                    PageResult(items = emptyList(), page = current, hasNext = false)
                } else if (filter == null) {
                    PageResult(
                        items = if (current == 1) section.items else emptyList(),
                        page = current,
                        hasNext = false,
                    )
                } else {
                    searchMovies(filterPageParams(filter, current), current)
                }
            }
            genre.startsWith("tag:") && keyword.isEmpty() -> searchMovies(
                buildJsonObject {
                    put("keywords", genre.removePrefix("tag:"))
                    put("page", current)
                    put("page_size", PAGE_SIZE)
                    put("order", "new")
                },
                current,
            )
            else -> {
                val query = when {
                    keyword.isNotEmpty() -> keyword
                    params.tags.isNotEmpty() -> params.tags.joinToString(" ")
                    genre.isNotEmpty() && genre != "latest" && genre != "all" -> genre
                    else -> ""
                }
                searchMovies(
                    buildJsonObject {
                        put("keywords", query)
                        put("page", current)
                        put("page_size", PAGE_SIZE)
                        put("order", "new")
                    },
                    current,
                )
            }
        }
    }

    private suspend fun searchMovies(data: JsonObject, page: Int): PageResult<HanimeInfo> {
        val result = callApi("txapi/search/movie", data)
        val payload = result["data"] as? JsonObject
            ?: throw DomainException(DomainError.Parse("糖心Vlog 搜索结果解析失败"))
        val items = (payload["data"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.toInfo() }
        val lastPage = payload.str("last_page")?.toIntOrNull() ?: page
        return PageResult(items = items, page = page, hasNext = page < lastPage)
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val id = videoCode.trim().substringAfterLast('/').substringBefore('?')
        if (id.isBlank()) {
            throw DomainException(DomainError.Parse("糖心Vlog 无效的视频 id：$videoCode"))
        }
        val detailParams = buildJsonObject {
            put("id", id)
            put("lid", "")
            put("referer", JsonPrimitive(null as String?))
        }
        var result = callApi("txapi/movie/detail", detailParams)
        var data = result["data"] as? JsonObject
            ?: throw DomainException(DomainError.Parse("糖心Vlog 详情解析失败"))
        // Preview timing trap: detail answers status "y" even with an
        // empty/stale token, just with a 30-second preview playlist
        // (free_play.limit == "y"; a full-rights token answers "n").
        // callApi only force-refreshes the token on status "n", so a
        // token that had not landed yet (splash failed on home load
        // and the empty fallback was cached, or the persisted token
        // rotated inside its TTL) left the player stuck on the
        // preview with no re-pull. Detect the limited playlist,
        // force a fresh token, and fetch detail once more.
        if ((data["free_play"] as? JsonObject)?.str("limit") == "y") {
            val retry = runCatching {
                callApi("txapi/movie/detail", detailParams, forceTokenRefresh = true)
            }.getOrNull()
            val retryData = retry?.get("data") as? JsonObject
            if (retry != null && retryData != null &&
                (retryData["free_play"] as? JsonObject)?.str("limit") != "y"
            ) {
                result = retry
                data = retryData
            }
        }
        val title = data.str("name").orEmpty()
        if (title.isBlank()) {
            throw DomainException(DomainError.Network("糖心Vlog 视频不存在：$id", 404))
        }
        val base = workingBase ?: DEFAULT_BASE_URL
        val playLinks = (data["play_links"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
        val sources = playLinks
            .mapIndexedNotNull { index, link ->
                val path = link.str("m3u8_url")?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                PlaybackSource(
                    label = link.str("name")?.takeIf { it.isNotBlank() } ?: "线路${index + 1}",
                    url = if (path.startsWith("http")) path else base.trimEnd('/') + path,
                    contentType = "application/x-mpegURL",
                    // Line 2 starts by default: on device it loads
                    // instantly while line 1 stalls (2026-12-19).
                    // Order stays line 1 then line 2 in the picker.
                    isDefault = if (playLinks.size > 1) index == 1 else index == 0,
                    referer = base.trimEnd('/') + "/",
                )
            }
        if (sources.isEmpty()) {
            throw DomainException(DomainError.Parse("糖心Vlog 未找到可播放地址：$id"))
        }
        val tags = (data["tags"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.str("name") }
            .filter { it.isNotBlank() && !it.startsWith("首页精选") }
            .distinct()
        val actor = (data["actors"] as? JsonArray)?.firstOrNull() as? JsonObject
        val artist = actor?.let {
            val name = it.str("nickname")?.takeIf { n -> n.isNotBlank() } ?: return@let null
            Artist(
                name = name,
                avatarUrl = it.str("headico").orEmpty(),
                genre = "author:${it.str("id").orEmpty()}",
            )
        }
        val related = runCatching {
            val keyword = tags.firstOrNull() ?: artist?.name.orEmpty()
            if (keyword.isBlank()) emptyList()
            else searchMovies(
                buildJsonObject {
                    put("keywords", keyword)
                    put("page", 1)
                    put("page_size", RELATED_SIZE)
                    put("order", "new")
                },
                1,
            ).items.filter { it.videoCode != id }.take(RELATED_SIZE)
        }.getOrDefault(emptyList())
        return HanimeVideo(
            videoCode = id,
            title = title,
            coverUrl = data.str("img"),
            chineseTitle = null,
            description = data.str("description")?.takeIf { it.isNotBlank() && it.trim() != title.trim() },
            uploadTime = data.str("show_at")?.take(10)
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            views = data.str("click"),
            tags = tags,
            sources = sources,
            relatedHanimes = related,
            artist = artist,
            tagRoutes = tags.map { "tag:$it" },
        )
    }

    /** 糖心Vlog comments are not exposed. */
    override suspend fun comments(videoCode: String): VideoComments =
        VideoComments(comments = emptyList())

    // ---- home sections ----

    /**
     * Official channel/column table: channel order from
     * `txapi/system/info` movie_nav （关注 follow feed dropped, no
     * account here), each channel's columns from
     * `txapi/movie/navBlock {id}` in server order. Channels whose
     * navBlock carries only ad blocks （典藏/国产） get one fallback
     * column so the channel still lists and pages.
     */
    private suspend fun loadChannels(): List<NavChannel> = navLock.withLock {
        val cached = cachedChannels
        if (cached != null && currentEpochMillis() - cachedChannelsAt < NAV_TTL_MILLIS) {
            return@withLock cached
        }
        val channelHeads = runCatching {
            val info = callApi("txapi/system/info", buildJsonObject {})
            ((info["data"] as? JsonObject)?.get("movie_nav") as? JsonArray).orEmpty()
                .mapNotNull { it as? JsonObject }
                .mapNotNull { nav ->
                    val id = nav.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val title = nav.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    if (id == "-1" || nav.str("code") == "follow") null else id to title
                }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: FALLBACK_CHANNELS
        val channels = coroutineScope {
            channelHeads.map { (id, title) ->
                async {
                    val sections = runCatching { loadChannelSections(id) }
                        .getOrDefault(emptyList())
                    NavChannel(
                        id = id,
                        title = title,
                        sections = sections.ifEmpty {
                            listOf(
                                NavSection(
                                    channelId = id,
                                    id = "all",
                                    title = title,
                                    items = emptyList(),
                                    filter = fallbackChannelFilter(id),
                                ),
                            )
                        },
                    )
                }
            }.map { it.await() }
        }
        if (channels.all { channel -> channel.sections.all { it.items.isEmpty() } }) {
            throw DomainException(DomainError.Parse("糖心Vlog 首页栏目解析失败"))
        }
        cachedChannels = channels
        cachedChannelsAt = currentEpochMillis()
        channels
    }

    private suspend fun loadChannelSections(channelId: String): List<NavSection> {
        val result = callApi(
            "txapi/movie/navBlock",
            buildJsonObject { put("id", channelId.toIntOrNull() ?: 1) },
        )
        return (result["data"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .filter { (it.str("style")?.toIntOrNull() ?: 0) >= 0 }
            .mapNotNull { section ->
                val items = (section["items"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.toInfo() }
                val title = section.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (items.isEmpty()) null
                else NavSection(
                    channelId = channelId,
                    id = section.str("id").orEmpty(),
                    title = title,
                    items = items,
                    filter = section["filter"] as? JsonObject,
                )
            }
    }

    /** 典藏/国产 navBlock returns ad blocks only; list via search. */
    private fun fallbackChannelFilter(channelId: String): JsonObject = when (channelId) {
        "21" -> buildJsonObject {
            put("cat_id", "56")
            put("canvas", "long")
            put("order", "hot")
            put("position", "normal")
        }
        else -> buildJsonObject {
            put("canvas", "long")
            put("order", "favorite")
            put("position", "normal")
        }
    }

    private fun filterPageParams(filter: JsonObject, page: Int): JsonObject =
        buildJsonObject {
            filter.forEach { (key, value) -> put(key, value) }
            put("page", page)
            put("page_size", PAGE_SIZE)
        }

    private fun JsonObject.toInfo(): HanimeInfo? {
        if (str("type") != null && str("type") != "video") return null
        val id = str("id")?.takeIf { it.isNotBlank() } ?: return null
        val title = str("name")?.takeIf { it.isNotBlank() } ?: return null
        val author = (this["user_id"] as? JsonArray)?.firstOrNull() as? JsonObject
        val tags = (this["tags"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.str("name") }
        return HanimeInfo(
            title = title,
            videoCode = id,
            coverUrl = str("img"),
            detailUrl = null,
            duration = str("duration")?.removePrefix("00:"),
            views = str("click"),
            uploadTime = null,
            genre = tags.firstOrNull(),
            currentArtist = author?.str("nickname"),
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

    // ---- official API envelope ----

    private suspend fun callApi(
        path: String,
        data: JsonObject,
        forceTokenRefresh: Boolean = false,
    ): JsonObject {
        var lastError: Exception? = null
        // One token refresh retry: a stale token answers status "n".
        // Detail preview detection passes forceTokenRefresh so the
        // first attempt already waits for a freshly fetched token.
        repeat(2) { attempt ->
            val token = accountToken(forceRefresh = forceTokenRefresh || attempt > 0)
            if (workingBase == null) selectApiBase(token)
            for (base in apiBases()) {
                try {
                    val result = withTimeoutOrNull(REQUEST_TIMEOUT_MILLIS) {
                        callApiOnce(base, path, data, token)
                    } ?: throw DomainException(DomainError.Network("糖心Vlog 请求超时"))
                    if (result.str("status") == "y") {
                        workingBase = base
                        preferencesStore?.tangxinApiBase?.set(base)
                        return result
                    }
                    lastError = DomainException(
                        DomainError.Network(
                            "糖心Vlog 接口返回异常：${result.str("msg") ?: result.str("status")}" +
                                if (token.isBlank()) {
                                    "（令牌未拉到${lastSplashError?.let { "：$it" } ?: ""}）"
                                } else {
                                    "（令牌已失效）"
                                },
                        ),
                    )
                    break // token problem, not a line problem
                } catch (e: DomainException) {
                    lastError = e
                } catch (e: Exception) {
                    lastError = e
                }
            }
        }
        throw lastError ?: DomainException(DomainError.Network("糖心Vlog 请求失败"))
    }

    private fun apiBases(): List<String> {
        val remembered = preferencesStore?.tangxinApiBase?.get()?.takeIf { it in API_BASES }
        val preferred = listOfNotNull(workingBase, remembered, baseUrl.takeIf { it in API_BASES })
        return (preferred + API_BASES).distinct()
    }

    // Aggregator flow: ping all seven API lines, first answer wins,
    // remembered for next launch. Playback playlists are bound to the
    // answering line, so detail must use the same base.
    private suspend fun selectApiBase(token: String): String? = coroutineScope {
        val jobs = API_BASES.map { base ->
            async {
                runCatching {
                    withTimeoutOrNull(6_000L) {
                        callApiOnce(base, "txapi/ping", buildJsonObject {}, token)
                    }
                }.getOrNull()?.let { base }
            }
        }
        var winner: String? = null
        var pending = jobs.toMutableList()
        while (winner == null && pending.isNotEmpty()) {
            val done = select<Pair<kotlinx.coroutines.Deferred<String?>, String?>> {
                pending.forEach { job -> job.onAwait { job to it } }
            }
            pending.remove(done.first)
            winner = done.second
        }
        jobs.forEach { it.cancel() }
        winner?.also {
            workingBase = it
            preferencesStore?.tangxinApiBase?.set(it)
        }
    }

    private suspend fun callApiOnce(
        base: String,
        path: String,
        data: JsonObject,
        token: String,
    ): JsonObject {
        val uuid = randomUuid()
        val time = currentEpochMillis()
        val uri = base.trimEnd('/') + "/" + path
        val plain = buildJsonObject {
            put("token", token)
            put("deviceId", DEVICE_ID)
            put("data", data)
        }.toString().encodeToByteArray()
        val key = TangxinCrypto.hmacSha256(
            KEY_SEED.encodeToByteArray(),
            TangxinCrypto.hexToBytes(uuid.replace("-", "")),
        )
        val iv = Random.nextBytes(16)
        val payload = iv + TangxinCrypto.aesCbcEncrypt(
            key, iv, TangxinCrypto.gzipCompress(plain),
        )
        val signSource = "$SIGN_SECRET|$SESSION_ID|$uuid|$time|${uri.removePrefix("https://")}"
        val sign = TangxinCrypto.md5(signSource.encodeToByteArray()).toHex() + "_$time"
        val response = client.post(uri) {
            header("time", time.toString())
            header("uuid", uuid)
            header("systemname", "Android")
            header("devicebrand", "nubia")
            header("systemversion", "9")
            header("devicefingerprint", DEVICE_FINGERPRINT)
            header("devicetype", "android")
            header("version", "4.79.0")
            header("fpversion", "3.0.0")
            header("sdkversion", "1.4.8")
            header("devicemodel", "NX729J")
            header("requestid", uuid)
            header("sessionid", SESSION_ID)
            header("sign", sign)
            header(HttpHeaders.UserAgent, "Dart/3.12 (dart:io)")
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        val body = response.bodyAsBytes()
        if (response.status.value !in 200..299 || body.size <= 16) {
            throw DomainException(
                DomainError.Network("糖心Vlog 请求失败（HTTP ${response.status.value}）", response.status.value),
            )
        }
        val decrypted = TangxinCrypto.aesCbcDecrypt(
            key,
            body.copyOfRange(0, 16),
            body.copyOfRange(16, body.size),
        )
        val text = TangxinCrypto.gzipDecompress(decrypted).decodeToString()
        return Json.parseToJsonElement(text).jsonObject
    }

    /**
     * Refresh the account token from the distribution splash config,
     * rotating its lines until one answers.
     */
    private suspend fun accountToken(forceRefresh: Boolean): String = tokenLock.withLock {
        val now = currentEpochMillis()
        val cached = cachedToken
        if (!forceRefresh && cached != null && now - cachedTokenAt < TOKEN_TTL_MILLIS) {
            return@withLock cached
        }
        if (!forceRefresh && cached == null) {
            // Persisted token from an earlier launch: splash lines are
            // bare-IP http hosts that can be slow or unreachable on
            // device networks (5s sequential tries all timed out and
            // every video fell back to the 30-second preview), so a
            // stored token is used first and refreshed in its TTL.
            val stored = preferencesStore?.tangxinToken?.get().orEmpty()
            val storedAt = preferencesStore?.tangxinTokenAt?.get()?.toLongOrNull() ?: 0L
            if (stored.isNotBlank() && now - storedAt < TOKEN_TTL_MILLIS) {
                cachedToken = stored
                cachedTokenAt = storedAt
                return@withLock stored
            }
        }
        // Fail-fast cooldown: a just-failed race (all lines dead,
        // ~25s) must not repeat immediately for the detail-preview
        // force-refresh and the status-n retry in the same call
        // chain. The stored summary stays for the error message.
        if (now - lastSplashFailAt < SPLASH_FAIL_COOLDOWN_MILLIS) {
            val fallback = cached?.takeIf { it.isNotBlank() }
                ?: preferencesStore?.tangxinToken?.get()?.takeIf { it.isNotBlank() }
                ?: ""
            cachedToken = fallback
            cachedTokenAt = now - TOKEN_TTL_MILLIS + TOKEN_FAIL_TTL_MILLIS
            return@withLock fallback
        }
        val fetched = runCatching { raceSplashToken() }.getOrNull()
        if (fetched != null) {
            cachedToken = fetched
            cachedTokenAt = currentEpochMillis()
            preferencesStore?.tangxinToken?.set(fetched)
            preferencesStore?.tangxinTokenAt?.set(cachedTokenAt.toString())
            return@withLock fetched
        }
        // Splash unreachable must not blank the whole site: nav and
        // detail still answer with an empty token (preview-length
        // playlists). A stale stored token beats an empty one.
        val fallback = cached?.takeIf { it.isNotBlank() }
            ?: preferencesStore?.tangxinToken?.get()?.takeIf { it.isNotBlank() }
            ?: ""
        cachedToken = fallback
        cachedTokenAt = currentEpochMillis() - TOKEN_TTL_MILLIS + TOKEN_FAIL_TTL_MILLIS
        fallback
    }

    private data class SplashAttempt(
        val host: String,
        val token: String?,
        val error: String?,
    )

    /**
     * Sequential splash fetch, one line at a time, mirroring the
     * flow that works on device in the plugin host: bare-IP hosts
     * in their original order through the regular client (system
     * proxy routing intact), 8s per line. The hedged race this
     * replaces fired up to six concurrent connects at the
     * nonstandard port and every line failed on device, and the
     * direct-only round after it removed the proxied path that
     * the plugin host had just proved works — direct connects
     * from the device network to those hosts do not answer.
     * So: proxied sequential first (remembered host first), then
     * a direct sequential pass as fallback for networks where
     * the proxy node rejects the port but direct lines answer.
     * Each pass has its own deadline so a dead first pass cannot
     * stall detail forever; failures from both passes are
     * collected with full error codes for the error summary.
     */
    private suspend fun raceSplashToken(): String {
        val remembered = preferencesStore?.tangxinSplashHost?.get().orEmpty()
        val hosts = (listOf(remembered) + SPLASH_IPS.map { "http://$it:6868" })
            .filter { it.isNotBlank() }.distinct()
        val startedAt = currentEpochMillis()
        val failures = mutableListOf<SplashAttempt>()
        // Pass 1: regular client, system proxy routing (proven
        // path). Pass 2: direct client, proxy bypassed.
        val passes = listOf(false, true)
        for ((passIndex, useDirect) in passes.withIndex()) {
            val passDeadline = startedAt +
                if (passIndex == 0) SPLASH_PROXY_DEADLINE_MILLIS
                else SPLASH_PROXY_DEADLINE_MILLIS + SPLASH_DIRECT_DEADLINE_MILLIS
            for (host in hosts) {
                if (currentEpochMillis() >= passDeadline) break
                val attempt = runCatching {
                    withTimeoutOrNull(SPLASH_LINE_TIMEOUT_MILLIS) {
                        fetchSplashToken(host, useDirect)
                    } ?: throw DomainException(
                        DomainError.Network("令牌线路超时"),
                    )
                }.fold(
                    onSuccess = { SplashAttempt(host, it, null) },
                    onFailure = { e -> SplashAttempt(host, null, splashErrorLabel(e)) },
                )
                if (attempt.token != null) {
                    preferencesStore?.tangxinSplashHost?.set(host)
                    lastSplashError = null
                    lastSplashFailAt = 0L
                    return attempt.token
                }
                failures += attempt
            }
        }
        val elapsedSeconds = (currentEpochMillis() - startedAt) / 1000
        lastSplashError = summarizeSplashFailures(hosts.size, failures, elapsedSeconds)
        lastSplashFailAt = currentEpochMillis()
        throw DomainException(DomainError.Network("糖心Vlog 令牌刷新失败：$lastSplashError"))
    }

    /** Full-code label for one splash failure, e.g. -1004无法连接. */
    private fun splashErrorLabel(e: Throwable): String {
        val message = e.message.orEmpty()
        val nsCode = NS_ERROR_CODE.find(message)?.groupValues?.get(1)
        if (nsCode != null) {
            val meaning = when (nsCode) {
                "-1001" -> "超时"
                "-1003" -> "DNS失败"
                "-1004" -> "无法连接"
                "-1005" -> "连接中断"
                "-1006" -> "DNS查找失败"
                "-1009" -> "无网络"
                "-1011" -> "响应无效"
                "-1017" -> "无法解析响应"
                "-1022" -> "ATS拦截"
                "-1200" -> "TLS失败"
                "-1202" -> "证书不受信"
                else -> ""
            }
            return "$nsCode$meaning"
        }
        val http = HTTP_CODE.find(message)?.groupValues?.get(1)
        if (http != null) return "HTTP$http"
        if (message.contains("超时")) return "线路超时"
        if (message.contains("解析")) return "解析失败"
        val simple = e::class.simpleName.orEmpty()
        return if (simple.isNotBlank()) simple else "未知错误"
    }

    private fun summarizeSplashFailures(
        total: Int,
        failures: List<SplashAttempt>,
        elapsedSeconds: Long,
    ): String {
        val counts = failures.groupingBy { it.error.orEmpty() }.eachCount()
            .entries.sortedByDescending { it.value }
            .joinToString(" ") { (label, count) ->
                if (label.startsWith("未完成")) label else "$label×$count"
            }
        val firstHost = failures.firstOrNull { it.host.isNotBlank() }?.host
            ?.removePrefix("http://").orEmpty()
        return "${total}线顺序+直连全败(${elapsedSeconds}s) $counts" +
            if (firstHost.isNotBlank()) " 首线$firstHost" else ""
    }

    private suspend fun fetchSplashToken(host: String, useDirect: Boolean): String {
        val time = currentEpochMillis()
        val uuid = TangxinCrypto.md5(
            "/box/api/splash${time}$SPLASH_SECRET".encodeToByteArray(),
        ).toHex()
        // Pass 1 uses the regular client (system proxy routing,
        // the path proven on device); pass 2 the direct client
        // (proxy bypassed). An injected client in tests still
        // handles splash so mocks apply.
        val splashClient = injectedClient ?: if (useDirect) directSplashClient else client
        val response = splashClient.get("$host/box/api/splash") {
            header("time", time.toString())
            header("uuid", uuid)
            header("token", "")
            header(HttpHeaders.UserAgent, "Dart/3.12 (dart:io)")
            header(HttpHeaders.Accept, "*/*")
        }
        val body = response.bodyAsText().trim()
        if (response.status.value !in 200..299 || body.isEmpty()) {
            throw DomainException(
                DomainError.Network("糖心Vlog 令牌刷新失败（HTTP ${response.status.value}）", response.status.value),
            )
        }
        val encoded = runCatching {
            Json.parseToJsonElement(body).jsonPrimitive.content
        }.getOrDefault(body)
        val decrypted = TangxinCrypto.aesCbcDecrypt(
            SPLASH_KEY.encodeToByteArray(),
            SPLASH_IV.encodeToByteArray(),
            TangxinCrypto.base64Decode(encoded),
        )
        val config = Json.parseToJsonElement(
            TangxinCrypto.gzipDecompress(decrypted).decodeToString(),
        ).jsonObject
        val tokens = ((config["data"] as? JsonObject)?.get("token") as? JsonArray).orEmpty()
        return tokens.mapNotNull { it as? JsonObject }
            .firstOrNull { it.str("name") == "token_txvlog" }
            ?.str("token")
            ?: throw DomainException(DomainError.Parse("糖心Vlog 令牌解析失败"))
    }

    private fun randomUuid(): String {
        val bytes = Random.nextBytes(16)
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
        val hex = bytes.toHex()
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    companion object {
        // Shared across the 糖心 and 糖心VLOG repository instances:
        // both sites use the same token, and separate locks meant
        // two splash races bursting at once on site switch/prefetch.
        // One direct (proxy-bypassing) client for splash lines,
        // shared by both site instances like the token state.
        private val directSplashClient: HttpClient by lazy { createDirectHttpClient() }
        private val tokenLock = Mutex()
        private var cachedToken: String? = null
        private var cachedTokenAt: Long = 0L
        private var lastSplashError: String? = null
        private var lastSplashFailAt: Long = 0L

        const val DEFAULT_BASE_URL = "https://api.0yhxyky2v099lb9.com"

        val API_BASES = listOf(
            "https://api.0yhxyky2v099lb9.com",
            "https://w5r.ogrj4sml9o.com",
            "https://voi.w9xntvyv4y.com",
            "https://vtd.mjjvv8hckz.com",
            "https://2uo.37qq1vajex.com",
            "https://jnd.hkcch70le4.com",
            "https://k0f.55txli9922.com",
        )

        /** Official API lines; the repository rotates on failure. */
        val DOMAIN_OPTIONS = API_BASES.mapIndexed { index, url ->
            SiteDomainOption(url = url, label = if (index == 0) "默认线路" else "线路${index + 1}")
        }

        /** Distribution splash servers (http, port 6868). */
        private val SPLASH_IPS = listOf(
            "38.46.10.6",
            "38.46.10.2",
            "38.46.10.3",
            "38.46.10.4",
            "38.46.10.5",
            "168.76.70.26",
            "168.76.70.27",
            "168.76.70.28",
            "168.76.70.29",
            "168.76.70.30",
            "202.95.22.200",
            "202.95.22.201",
            "202.95.22.202",
            "202.95.22.203",
            "202.95.22.204",
            "122.10.20.249",
            "198.44.248.101",
            "198.44.248.102",
        )

        private const val DEVICE_ID = "4310ced81499c24b"
        private const val SESSION_ID = "2bd557a935cc4f889d4a13c689d5051f"
        private const val DEVICE_FINGERPRINT =
            "45f96859303705101251d93fe9d3adc59bf7d6d768be80860e8695cc40cbb983"
        private const val SIGN_SECRET = "2DCiXDoNmuQrJjxktdLPy5cXcVhoC5pw"
        private const val KEY_SEED = "45f6af497734161d"
        private const val SPLASH_SECRET = "1f2b2cd0f9503f960c2ad3f0194b4175"
        private const val SPLASH_KEY = "8992d27bceae2962"
        private const val SPLASH_IV = "62233532ac9029c6"

        /** Official movie_nav order, used when system/info fails. */
        private val FALLBACK_CHANNELS = listOf(
            "1" to "精选",
            "2" to "最新",
            "4" to "原创",
            "7" to "网黄",
            "8" to "福利姬",
            "20" to "典藏",
            "9" to "AV",
            "21" to "国产",
        )

        private const val GENRE_VLOG = "vlog"
        private const val PAGE_SIZE = 24
        private const val RELATED_SIZE = 12
        private const val NAV_TTL_MILLIS = 10 * 60 * 1000L
        private const val TOKEN_TTL_MILLIS = 6 * 60 * 60 * 1000L
        private const val TOKEN_FAIL_TTL_MILLIS = 30 * 1000L
        private const val SPLASH_LINE_TIMEOUT_MILLIS = 8_000L
        private const val SPLASH_PROXY_DEADLINE_MILLIS = 30_000L
        private const val SPLASH_DIRECT_DEADLINE_MILLIS = 20_000L
        private const val SPLASH_FAIL_COOLDOWN_MILLIS = 8_000L
        private val NS_ERROR_CODE = Regex("Code=(-?\\d+)")
        private val HTTP_CODE = Regex("HTTP (\\d{3})")
        private const val REQUEST_TIMEOUT_MILLIS = 15_000L
    }
}
