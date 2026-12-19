package com.yenaly.han1meviewer.shared.site.asmrhoney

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
import com.yenaly.han1meviewer.shared.network.createHan1meHttpClient
import com.yenaly.han1meviewer.shared.repository.HanimeNetworkDefaults
import com.yenaly.han1meviewer.shared.session.KtorCookieBridge
import com.yenaly.han1meviewer.shared.session.SessionStore
import com.yenaly.han1meviewer.shared.site.SiteCatalog
import com.yenaly.han1meviewer.shared.site.SiteCatalogOption
import com.yenaly.han1meviewer.shared.site.SiteContentRepository
import com.yenaly.han1meviewer.shared.site.SiteDomainOption
import com.yenaly.han1meviewer.shared.site.SiteId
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * ASMRHoney (asmrhoney.com), tenth site, added 2026-12-18 at
 * David's direction. Static JSON catalogue, cloud-verified:
 * - `/data/clips-page-1.json` newest 48 of 3221 videos,
 *   `/data/clips-search.json` the full index (3252 clips, ~3 MB)
 *   backing category / creator / keyword search locally,
 *   `/data/clips/<slug>.json` detail with direct mp4 `videoUrl`
 *   on cdn.asmrhoney.com (range requests OK, no Referer needed),
 *   plus a `backgroundAudioUrl` m4a offered as a second source.
 * - `/data/streamers.json` 280 creators with display name and
 *   avatar for the author card; tapping it lists that creator's
 *   clips from the index.
 * - `/data/audio.json` 326 audio tracks (mp3) exposed as the
 *   音频 section; their videoCode carries an `audio:` prefix.
 * - 37 trigger categories with Chinese labels (triggers.json);
 *   the table is built in so home/catalog need no extra fetch.
 * No account system and no comments; 本站无需登录, no 评论 segment.
 */
class AsmrHoneySiteRepository(
    sessionStore: SessionStore,
    baseUrl: String = DEFAULT_BASE_URL,
    client: HttpClient? = null,
) : SiteContentRepository {

    override val siteId: SiteId = SiteId.AsmrHoney

    override val baseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    private val cookieBridge = KtorCookieBridge(sessionStore)
    private val client: HttpClient =
        client ?: createHan1meHttpClient(saveCookies = cookieBridge::saveResponseCookies)

    private data class Clip(
        val slug: String,
        val title: String,
        val titleEn: String,
        val creator: String,
        val tags: List<String>,
        val language: String,
        val durationSeconds: Int,
        val playCount: Int,
        val publishedAt: String,
        val coverUrl: String?,
    )

    private data class Creator(
        val slug: String,
        val displayName: String,
        val avatarUrl: String,
    )

    private data class AudioTrack(
        val slug: String,
        val title: String,
        val creator: String,
        val durationSeconds: Int,
        val publishedAt: String,
        val audioUrl: String,
        val coverUrl: String?,
    )

    private val cacheLock = Mutex()
    private var cachedIndex: List<Clip>? = null
    private var cachedIndexAt: Long = 0L
    private var cachedCreators: Map<String, Creator>? = null
    private var cachedCreatorsAt: Long = 0L
    private var cachedAudio: List<AudioTrack>? = null
    private var cachedAudioAt: Long = 0L

    override suspend fun home(requireSession: Boolean): HomePage {
        // Latest rail from the small first page; every other
        // section is a lazy entry the UI loads on scroll (the
        // full index is ~3 MB, not a home-page fetch).
        // Bounded: the two sequential fetches otherwise stack the
        // client's 30s timeout twice before entry sections render.
        val latest = runCatching {
            withTimeoutOrNull(HOME_FETCH_TIMEOUT_MILLIS) {
                val root = fetchJson("$baseUrl/data/clips-page-1.json")
                withContext(Dispatchers.Default) {
                    root.clips().mapNotNull { parseClip(it) }
                }
            } ?: emptyList()
        }.getOrDefault(emptyList())
        val creators = runCatching {
            withTimeoutOrNull(HOME_FETCH_TIMEOUT_MILLIS) { loadCreators() } ?: emptyMap()
        }.getOrDefault(emptyMap())
        val sections = mutableListOf<HomeSection>()
        sections += HomeSection(
            key = "最新发布|$GENRE_LATEST",
            title = "最新发布",
            items = latest.take(SECTION_SIZE).map { it.toInfo(creators) },
        )
        sections += entrySection("热门", GENRE_HOT)
        sections += entrySection("中文", GENRE_ZH)
        sections += entrySection("音频", GENRE_AUDIO)
        TRIGGERS.forEach { (slug, label) ->
            sections += entrySection(label, "tag:$slug")
        }
        val banner = latest.firstOrNull()?.let { clip ->
            clip.coverUrl?.let { cover ->
                HomeBanner(
                    title = clip.title,
                    description = creators[clip.creator]?.displayName ?: clip.creator,
                    imageUrl = cover,
                    videoCode = clip.slug,
                )
            }
        }
        return HomePage(
            csrfToken = null,
            avatarUrl = null,
            username = null,
            banners = listOfNotNull(banner),
            sections = sections,
            userId = null,
        )
    }

    override suspend fun catalog(): SiteCatalog = SiteCatalog(
        categories = listOf(
            SiteCatalogOption("最新发布", GENRE_LATEST),
            SiteCatalogOption("热门", GENRE_HOT),
            SiteCatalogOption("中文", GENRE_ZH),
            SiteCatalogOption("音频", GENRE_AUDIO),
        ) + TRIGGERS.map { (slug, label) -> SiteCatalogOption(label, "tag:$slug") },
        homeSections = homeSectionOptions(),
    )

    private fun homeSectionOptions(): List<SiteCatalogOption> =
        listOf(
            SiteCatalogOption("最新发布", "最新发布|$GENRE_LATEST"),
            SiteCatalogOption("热门", "热门|$GENRE_HOT"),
            SiteCatalogOption("中文", "中文|$GENRE_ZH"),
            SiteCatalogOption("音频", "音频|$GENRE_AUDIO"),
        ) + TRIGGERS.map { (slug, label) ->
            SiteCatalogOption(label, "$label|tag:$slug")
        }

    private fun entrySection(title: String, genre: String): HomeSection =
        HomeSection(key = "$title|$genre", title = title, items = emptyList())

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> {
        val current = page.coerceAtLeast(1)
        val genre = params.genre?.trim()?.substringAfterLast('|')?.trim().orEmpty()
        val keyword = params.keyword.trim()
        val creators = runCatching { loadCreators() }.getOrDefault(emptyMap())
        if (genre == GENRE_AUDIO && keyword.isEmpty()) {
            val tracks = loadAudio()
            return pageOf(tracks.map { it.toInfo(creators) }, current)
        }
        val clips = loadIndex()
        var matched = when {
            genre == GENRE_HOT -> clips.sortedByDescending { it.playCount }
            genre == GENRE_ZH -> clips.filter { it.language == "zh" }
            genre.startsWith("tag:") -> {
                val tag = genre.removePrefix("tag:")
                clips.filter { tag in it.tags }
            }
            genre.startsWith("creator:") -> {
                val creator = genre.removePrefix("creator:")
                clips.filter { it.creator == creator }
            }
            else -> clips
        }
        if (keyword.isNotEmpty()) {
            val tokens = keyword.lowercase().split(Regex("""\s+"""))
                .filter { it.isNotBlank() }
            matched = matched.filter { clip ->
                val haystack = buildString {
                    append(clip.title).append(' ').append(clip.titleEn).append(' ')
                    append(clip.creator).append(' ')
                    append(creators[clip.creator]?.displayName.orEmpty()).append(' ')
                    append(clip.tags.joinToString(" ") { TRIGGER_LABELS[it] ?: it })
                }.lowercase()
                tokens.all { it in haystack }
            }
            // Keyword search also covers the audio library.
            val audioMatched = runCatching { loadAudio() }.getOrDefault(emptyList())
                .filter { track ->
                    val haystack = "${track.title} ${track.creator} " +
                        (creators[track.creator]?.displayName.orEmpty())
                    tokens.all { it in haystack.lowercase() }
                }
            val items = matched.map { it.toInfo(creators) } +
                audioMatched.map { it.toInfo(creators) }
            return pageOf(items, current)
        }
        return pageOf(matched.map { it.toInfo(creators) }, current)
    }

    private fun pageOf(items: List<HanimeInfo>, page: Int): PageResult<HanimeInfo> {
        val start = (page - 1) * PAGE_SIZE
        return PageResult(
            items = items.drop(start).take(PAGE_SIZE),
            page = page,
            hasNext = start + PAGE_SIZE < items.size,
        )
    }

    override suspend fun video(videoCode: String): HanimeVideo {
        val code = videoCode.trim().trim('/')
        if (code.startsWith(AUDIO_PREFIX)) {
            return audioVideo(code.removePrefix(AUDIO_PREFIX))
        }
        val slug = code.substringAfterLast('/')
            .takeIf { it.isNotEmpty() }
            ?: throw DomainException(DomainError.Parse("ASMRHoney video code is empty."))
        // Clip, creators and index are independent fetches:
        // run them in parallel instead of serially.
        val (root, creators, index) = supervisorScope {
            val rootDeferred = async {
                fetchJson("$baseUrl/data/clips/${encodePathSegment(slug)}.json")
            }
            val creatorsDeferred = async {
                runCatching { loadCreators() }
                    .getOrElse { if (it is CancellationException) throw it else emptyMap() }
            }
            val indexDeferred = async {
                runCatching { loadIndex() }
                    .getOrElse { if (it is CancellationException) throw it else emptyList() }
            }
            Triple(rootDeferred.await(), creatorsDeferred.await(), indexDeferred.await())
        }
        val clipJson = (root["clip"] as? JsonObject)
            ?: throw DomainException(DomainError.Parse("ASMRHoney video not found."))
        val related = runCatching {
            val creator = clipJson.stringField("creator").orEmpty()
            val tags = clipJson.stringList("tags").toSet()
            val sameCreator = index.filter { it.creator == creator && it.slug != slug }
            val sameTag = index.filter {
                it.slug != slug && it.creator != creator &&
                    it.tags.any { tag -> tag in tags }
            }
            (sameCreator + sameTag).take(MAX_RELATED).map { it.toInfo(creators) }
        }.getOrDefault(emptyList())
        return withContext(Dispatchers.Default) {
            parseVideo(clipJson, slug, creators, related)
        }
    }

    private fun parseVideo(
        json: JsonObject,
        slug: String,
        creators: Map<String, Creator>,
        related: List<HanimeInfo>,
    ): HanimeVideo {
        val title = json.stringField("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw DomainException(DomainError.Parse("ASMRHoney detail has no title."))
        val sources = mutableListOf<PlaybackSource>()
        json.stringField("videoUrl")?.takeIf { it.startsWith("https://") }?.let { url ->
            sources += PlaybackSource(
                label = "默认",
                url = url,
                contentType = "video/mp4",
                isDefault = true,
            )
        }
        json.stringField("backgroundAudioUrl")
            ?.takeIf { it.startsWith("https://") }?.let { url ->
                sources += PlaybackSource(
                    label = "背景音",
                    url = url,
                    contentType = "audio/mp4",
                    isDefault = sources.isEmpty(),
                )
            }
        if (sources.isEmpty()) {
            throw DomainException(DomainError.Parse("ASMRHoney detail has no playable source."))
        }
        val tags = json.stringList("tags")
        val creatorSlug = json.stringField("creator").orEmpty()
        val creator = creators[creatorSlug]
        return HanimeVideo(
            videoCode = slug,
            title = title,
            coverUrl = json.stringField("coverUrl"),
            chineseTitle = null,
            description = json.stringField("description")?.trim()
                ?.takeIf { it.isNotEmpty() },
            uploadTime = json.stringField("publishedAt")?.substringBefore('T')
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            views = json.intField("playCount")?.takeIf { it > 0 }?.toString(),
            tags = tags.map { TRIGGER_LABELS[it] ?: it },
            tagRoutes = tags.map { "tag:$it" },
            sources = sources,
            relatedHanimes = related,
            artist = creatorSlug.takeIf { it.isNotEmpty() }?.let {
                Artist(
                    name = creator?.displayName ?: it,
                    avatarUrl = creator?.avatarUrl.orEmpty(),
                    genre = "creator:$it",
                )
            },
        )
    }

    private suspend fun audioVideo(slug: String): HanimeVideo {
        val tracks = loadAudio()
        val track = tracks.firstOrNull { it.slug == slug }
            ?: throw DomainException(DomainError.Parse("ASMRHoney audio not found."))
        val creators = runCatching { loadCreators() }.getOrDefault(emptyMap())
        val creator = creators[track.creator]
        val related = tracks
            .filter { it.creator == track.creator && it.slug != slug }
            .take(MAX_RELATED)
            .map { it.toInfo(creators) }
        return HanimeVideo(
            videoCode = AUDIO_PREFIX + slug,
            title = track.title,
            coverUrl = track.coverUrl,
            chineseTitle = null,
            description = null,
            uploadTime = track.publishedAt.substringBefore('T')
                .let { runCatching { LocalDate.parse(it) }.getOrNull() },
            views = null,
            tags = listOf("音频"),
            tagRoutes = listOf(GENRE_AUDIO),
            sources = listOf(
                PlaybackSource(
                    label = "默认",
                    url = track.audioUrl,
                    contentType = "audio/mpeg",
                    isDefault = true,
                )
            ),
            relatedHanimes = related,
            artist = track.creator.takeIf { it.isNotEmpty() }?.let {
                Artist(
                    name = creator?.displayName ?: it,
                    avatarUrl = creator?.avatarUrl.orEmpty(),
                    genre = "creator:$it",
                )
            },
        )
    }

    /** No comment thread on this site. */
    override suspend fun comments(videoCode: String): VideoComments =
        VideoComments(comments = emptyList())

    // ------------------------------------------------------------- loading

    private suspend fun loadIndex(): List<Clip> = cacheLock.withLock {
        val cached = cachedIndex
        if (cached != null && currentEpochMillis() - cachedIndexAt < CACHE_TTL_MILLIS) {
            return@withLock cached
        }
        val root = fetchJson("$baseUrl/data/clips-search.json")
        val clips = withContext(Dispatchers.Default) {
            root.clips().mapNotNull { parseClip(it) }
        }
        if (clips.isEmpty()) {
            throw DomainException(DomainError.Parse("ASMRHoney index has no clips."))
        }
        cachedIndex = clips
        cachedIndexAt = currentEpochMillis()
        clips
    }

    private suspend fun loadCreators(): Map<String, Creator> = cacheLock.withLock {
        val cached = cachedCreators
        if (cached != null && currentEpochMillis() - cachedCreatorsAt < CACHE_TTL_MILLIS) {
            return@withLock cached
        }
        val root = fetchJson("$baseUrl/data/streamers.json")
        val creators = withContext(Dispatchers.Default) {
            (root["streamers"] as? JsonArray).orEmpty()
                .mapNotNull { element ->
                    val json = runCatching { element.jsonObject }.getOrNull()
                        ?: return@mapNotNull null
                    val slug = json.stringField("slug")?.takeIf { it.isNotEmpty() }
                        ?: return@mapNotNull null
                    Creator(
                        slug = slug,
                        displayName = json.stringField("displayName")
                            ?.takeIf { it.isNotEmpty() }
                            ?: json.stringField("name")?.takeIf { it.isNotEmpty() }
                            ?: slug,
                        avatarUrl = absolute(json.stringField("avatarUrl")),
                    )
                }
                .associateBy { it.slug }
        }
        cachedCreators = creators
        cachedCreatorsAt = currentEpochMillis()
        creators
    }

    private suspend fun loadAudio(): List<AudioTrack> = cacheLock.withLock {
        val cached = cachedAudio
        if (cached != null && currentEpochMillis() - cachedAudioAt < CACHE_TTL_MILLIS) {
            return@withLock cached
        }
        val root = fetchJson("$baseUrl/data/audio.json")
        val tracks = withContext(Dispatchers.Default) {
            (root["tracks"] as? JsonArray).orEmpty()
                .mapNotNull { element ->
                    val json = runCatching { element.jsonObject }.getOrNull()
                        ?: return@mapNotNull null
                    val slug = json.stringField("slug")?.takeIf { it.isNotEmpty() }
                        ?: return@mapNotNull null
                    val audioUrl = json.stringField("audioUrl")
                        ?.takeIf { it.startsWith("https://") }
                        ?: return@mapNotNull null
                    AudioTrack(
                        slug = slug,
                        title = json.stringField("title")?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null,
                        creator = json.stringField("creator").orEmpty(),
                        durationSeconds = json.intField("duration") ?: 0,
                        publishedAt = json.stringField("publishedAt").orEmpty(),
                        audioUrl = audioUrl,
                        coverUrl = json.stringField("coverUrl"),
                    )
                }
        }
        cachedAudio = tracks
        cachedAudioAt = currentEpochMillis()
        tracks
    }

    private suspend fun fetchJson(url: String): JsonObject {
        val response = client.get(url) {
            header(HttpHeaders.UserAgent, HanimeNetworkDefaults.DEFAULT_USER_AGENT)
            header(HttpHeaders.Accept, "application/json,text/plain,*/*;q=0.8")
            header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9")
            header(HttpHeaders.Referrer, "$baseUrl/")
            cookieBridge.applyStoredCookies(this, requireSession = false)
        }
        cookieBridge.saveUnobservedCookies(response)
        val body = response.bodyAsText()
        if (body.contains("challenges.cloudflare.com") ||
            body.contains("_cf_chl_opt")
        ) {
            throw DomainException(
                DomainError.CloudflareBlocked("ASMRHoney 开启了 Cloudflare 人机验证")
            )
        }
        if (response.status.value !in 200..299) {
            throw DomainException(
                DomainError.Network("ASMRHoney request failed.", response.status.value)
            )
        }
        return runCatching { Json.parseToJsonElement(body).jsonObject }
            .getOrElse {
                throw DomainException(DomainError.Parse("ASMRHoney returned non-JSON data."))
            }
    }

    // ------------------------------------------------------------- parsing

    private fun parseClip(json: JsonObject): Clip? {
        val slug = json.stringField("slug")?.takeIf { it.isNotEmpty() } ?: return null
        val title = json.stringField("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        return Clip(
            slug = slug,
            title = title,
            titleEn = json.stringField("title_en").orEmpty(),
            creator = json.stringField("creator").orEmpty(),
            tags = json.stringList("tags"),
            language = json.stringField("language").orEmpty(),
            durationSeconds = json.intField("duration") ?: 0,
            playCount = json.intField("playCount") ?: 0,
            publishedAt = json.stringField("publishedAt").orEmpty(),
            coverUrl = json.stringField("coverUrl"),
        )
    }

    private fun Clip.toInfo(creators: Map<String, Creator>): HanimeInfo = HanimeInfo(
        title = title,
        videoCode = slug,
        coverUrl = coverUrl,
        detailUrl = "$baseUrl/clip/$slug/",
        duration = formatDuration(durationSeconds),
        views = playCount.takeIf { it > 0 }?.let { "$it 次观看" },
        uploadTime = publishedAt.substringBefore('T').takeIf { it.isNotEmpty() },
        genre = tags.firstOrNull()?.let { "tag:$it" },
        currentArtist = creators[creator]?.displayName
            ?: creator.takeIf { it.isNotEmpty() },
    )

    private fun AudioTrack.toInfo(creators: Map<String, Creator>): HanimeInfo = HanimeInfo(
        title = title,
        videoCode = AUDIO_PREFIX + slug,
        coverUrl = coverUrl,
        detailUrl = "$baseUrl/audio/",
        duration = formatDuration(durationSeconds),
        views = null,
        uploadTime = publishedAt.substringBefore('T').takeIf { it.isNotEmpty() },
        genre = GENRE_AUDIO,
        currentArtist = creators[creator]?.displayName
            ?: creator.takeIf { it.isNotEmpty() },
    )

    private fun formatDuration(seconds: Int): String? {
        if (seconds <= 0) return null
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val rest = seconds % 60
        return if (hours > 0) {
            "$hours:${minutes.toString().padStart(2, '0')}:" +
                rest.toString().padStart(2, '0')
        } else {
            "$minutes:${rest.toString().padStart(2, '0')}"
        }
    }

    private fun absolute(url: String?): String = when {
        url.isNullOrEmpty() -> ""
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> baseUrl + url
        else -> url
    }

    private fun encodePathSegment(value: String): String {
        val bytes = value.encodeToByteArray()
        val out = StringBuilder()
        for (byte in bytes) {
            val intValue = byte.toInt() and 0xFF
            val char = intValue.toChar()
            // ASCII only, same fix as the 集合站 keyword encoding.
            if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
                char in "-._~"
            ) {
                out.append(char)
            } else {
                out.append('%')
                out.append("0123456789ABCDEF"[intValue shr 4])
                out.append("0123456789ABCDEF"[intValue and 0xF])
            }
        }
        return out.toString()
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://asmrhoney.com"

        val DOMAIN_OPTIONS = listOf(
            SiteDomainOption(url = DEFAULT_BASE_URL, label = "主域名"),
        )

        private const val GENRE_LATEST = "latest"
        private const val GENRE_HOT = "hot"
        private const val GENRE_ZH = "zh"
        private const val GENRE_AUDIO = "audio"
        private const val AUDIO_PREFIX = "audio:"
        private const val PAGE_SIZE = 24
        private const val SECTION_SIZE = 18
        private const val MAX_RELATED = 18
        private const val HOME_FETCH_TIMEOUT_MILLIS = 15_000L
        private const val CACHE_TTL_MILLIS = 10 * 60 * 1000L

        /** Trigger categories from triggers.json, site order. */
        private val TRIGGERS = listOf(
            "sfw" to "助眠向",
            "whisper" to "耳语",
            "tapping" to "轻敲",
            "mouth_sounds" to "口腔音",
            "ear_cleaning" to "掏耳",
            "roleplay" to "角色扮演",
            "eating" to "吃播",
            "breathing" to "呼吸",
            "brushing" to "刷子",
            "scratching" to "摩擦",
            "paper" to "纸张",
            "keyboard" to "键盘",
            "rain" to "雨声",
            "fire" to "火声",
            "water" to "水声",
            "sleep_aid" to "助眠",
            "focus" to "专注",
            "comfort" to "陪伴",
            "soft_spoken" to "软声",
            "trigger_sounds" to "触发音",
            "ear_licking" to "舔耳",
            "tongue" to "舌头",
            "wet" to "湿润",
            "eareating" to "吃耳朵",
            "heart" to "心跳",
            "vision" to "视觉触发",
            "tonguevibrating" to "弹舌",
            "aloevera" to "芦荟胶",
            "pantyhose" to "丝袜",
            "sexy" to "情趣",
            "kiss" to "亲吻",
            "nsfw" to "18+",
            "feet" to "足",
            "kissing" to "接吻",
            "visual_triggers" to "视觉刺激",
            "vtuber" to "vtuber",
            "oldbutgole" to "经典咏流传",
        )

        private val TRIGGER_LABELS: Map<String, String> = TRIGGERS.toMap()
    }
}

private fun JsonObject.clips(): List<JsonObject> =
    (this["clips"] as? JsonArray)
        ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
        .orEmpty()

private fun JsonObject.stringField(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.intField(name: String): Int? =
    (this[name] as? JsonPrimitive)?.intOrNull
        ?: (this[name] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

private fun JsonObject.stringList(name: String): List<String> =
    (this[name] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
