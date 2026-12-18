package com.yenaly.han1meviewer.shared.video

import com.yenaly.han1meviewer.shared.history.WatchHistoryStore
import com.yenaly.han1meviewer.shared.model.HanimeItemType
import com.yenaly.han1meviewer.shared.model.PlaybackSource
import com.yenaly.han1meviewer.shared.repository.VideoRepository
import com.yenaly.han1meviewer.shared.util.currentEpochMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.atStartOfDayIn
import kotlinx.serialization.Serializable

class VideoFeature(
    private val repository: VideoRepository,
    private val watchHistoryStore: WatchHistoryStore? = null,
    // Default-quality preference (e.g. "1080P"), treated as a cap: see
    // selectDefaultSource. Null keeps each site's own default source.
    private val qualityPreferenceProvider: (() -> String)? = null,
) {
    @Throws(Exception::class)
    suspend fun loadVideo(videoCode: String): VideoDetailSnapshot {
        val video = repository.getVideo(videoCode)
        val defaultSource = selectDefaultSource(
            video.sources,
            qualityPreferenceProvider?.invoke(),
        )
        val releaseDateMillis = video.uploadTime
            ?.atStartOfDayIn(kotlinx.datetime.TimeZone.UTC)
            ?.toEpochMilliseconds()
            ?: 0L

        val playbackPositionMillis = watchHistoryStore?.let { store ->
            withContext(Dispatchers.Default) {
                store.recordAndGetPlaybackPosition(
                    videoCode = video.videoCode,
                    title = video.title.ifBlank { "Untitled" },
                    coverUrl = video.coverUrl,
                    watchedAtEpochMillis = currentEpochMillis(),
                    releaseDateEpochMillis = releaseDateMillis,
                )
            }
        } ?: 0L

        return VideoDetailSnapshot(
            videoCode = video.videoCode,
            title = video.title.ifBlank { "Untitled" },
            chineseTitle = video.chineseTitle,
            videoDescription = video.description?.trim()?.takeIf { it.isNotEmpty() },
            coverUrl = video.coverUrl,
            views = video.views,
            tagSummary = video.tags.take(6).joinToString(separator = ", "),
            sourceCount = video.sources.size,
            defaultSourceLabel = defaultSource?.label,
            defaultSourceUrl = defaultSource?.url,
            artistName = video.artist?.name,
            artistAvatarUrl = video.artist?.avatarUrl,
            artistGenre = video.artist?.genre,
            isArtistSubscribed = video.artist?.subscription?.isSubscribed ?: false,
            artistSubscriptionUserId = video.artist?.subscription?.userId,
            artistSubscriptionArtistId = video.artist?.subscription?.artistId,
            favTimes = video.favTimes,
            isFav = video.isFav,
            csrfToken = video.csrfToken,
            currentUserId = video.currentUserId,
            isWatchLater = video.myList?.isWatchLater ?: false,
            originalComic = video.originalComic,
            playbackPositionMillis = playbackPositionMillis,
            playbackSources = video.sources.map { source ->
                VideoPlaybackSourceSnapshot(
                    label = source.label,
                    url = source.url,
                    contentType = source.contentType,
                    isDefault = source == defaultSource,
                    referer = source.referer,
                )
            },
            uploadDate = video.uploadTime?.toString(),
            tags = video.tags,
            tagRoutes = video.tags.indices.map { video.tagRoutes.getOrNull(it).orEmpty() },
            playlistName = video.playlist?.name,
            relatedVideosUsePortraitCovers = video.relatedHanimes.isNotEmpty() &&
                video.relatedHanimes.count { it.itemType == HanimeItemType.Simplified } * 2 >= video.relatedHanimes.size,
            playlistVideos = video.playlist?.videos.orEmpty().map { item ->
                VideoRelatedSnapshot(
                    videoCode = item.videoCode,
                    title = item.title,
                    coverUrl = item.coverUrl,
                    duration = item.duration,
                    views = item.views,
                    artist = item.currentArtist,
                    uploadTime = item.uploadTime,
                    isPlaying = item.isPlaying,
                )
            },
            myListItems = video.myList?.items.orEmpty().map { item ->
                VideoMyListItemSnapshot(
                    code = item.code,
                    title = item.title,
                    isSelected = item.isSelected,
                )
            },
            relatedVideos = video.relatedHanimes.map { item ->
                VideoRelatedSnapshot(
                    videoCode = item.videoCode,
                    title = item.title,
                    coverUrl = item.coverUrl,
                    duration = item.duration,
                    views = item.views,
                    artist = item.currentArtist,
                    uploadTime = item.uploadTime,
                    isPlaying = item.isPlaying,
                )
            },
        )
    }

    fun recordPlaybackPosition(
        videoCode: String,
        playbackPositionMillis: Long,
    ) {
        watchHistoryStore?.updateProgress(
            videoCode = videoCode,
            playbackPositionMillis = playbackPositionMillis.coerceAtLeast(0L),
        )
    }

    @Throws(Exception::class)
    suspend fun setFavorite(
        videoCode: String,
        currentUserId: String?,
        csrfToken: String?,
        isFavorite: Boolean,
    ) {
        repository.setFavorite(
            videoCode = videoCode,
            userId = currentUserId,
            csrfToken = csrfToken,
            isFavorite = isFavorite,
        )
    }

    @Throws(Exception::class)
    suspend fun setMyListItem(
        listCode: String,
        videoCode: String,
        csrfToken: String?,
        isSelected: Boolean,
    ) {
        repository.setMyListItem(
            listCode = listCode,
            videoCode = videoCode,
            csrfToken = csrfToken,
            isSelected = isSelected,
        )
    }

    @Throws(Exception::class)
    suspend fun setArtistSubscription(
        userId: String,
        artistId: String,
        csrfToken: String?,
        isSubscribed: Boolean,
    ) {
        repository.setArtistSubscription(
            userId = userId,
            artistId = artistId,
            csrfToken = csrfToken,
            isSubscribed = isSubscribed,
        )
    }
}

@Serializable
data class VideoDetailSnapshot(
    val videoCode: String,
    val title: String,
    val chineseTitle: String?,
    val videoDescription: String?,
    val coverUrl: String?,
    val views: String?,
    val tagSummary: String,
    val sourceCount: Int,
    val defaultSourceLabel: String?,
    val defaultSourceUrl: String?,
    val artistName: String?,
    val artistAvatarUrl: String?,
    val artistGenre: String?,
    val isArtistSubscribed: Boolean,
    val artistSubscriptionUserId: String?,
    val artistSubscriptionArtistId: String?,
    val favTimes: Int?,
    val isFav: Boolean,
    val csrfToken: String?,
    val currentUserId: String?,
    val isWatchLater: Boolean,
    val originalComic: String?,
    val playbackPositionMillis: Long,
    private val playbackSources: List<VideoPlaybackSourceSnapshot>,
    val uploadDate: String?,
    private val tags: List<String>,
    private val tagRoutes: List<String> = emptyList(),
    val playlistName: String?,
    val relatedVideosUsePortraitCovers: Boolean,
    private val playlistVideos: List<VideoRelatedSnapshot>,
    private val myListItems: List<VideoMyListItemSnapshot>,
    private val relatedVideos: List<VideoRelatedSnapshot>,
) {
    val hasPlayableSource: Boolean
        get() = !defaultSourceUrl.isNullOrBlank()

    fun relatedVideoCount(): Int = relatedVideos.size

    fun relatedVideoAt(index: Int): VideoRelatedSnapshot? = relatedVideos.getOrNull(index)

    fun playbackSourceCount(): Int = playbackSources.size

    fun playbackSourceAt(index: Int): VideoPlaybackSourceSnapshot? = playbackSources.getOrNull(index)

    fun tagCount(): Int = tags.size

    fun tagAt(index: Int): String? = tags.getOrNull(index)

    fun tagRouteAt(index: Int): String? = tagRoutes.getOrNull(index)?.takeIf { it.isNotEmpty() }

    fun playlistVideoCount(): Int = playlistVideos.size

    fun playlistVideoAt(index: Int): VideoRelatedSnapshot? = playlistVideos.getOrNull(index)

    fun myListItemCount(): Int = myListItems.size

    fun myListItemAt(index: Int): VideoMyListItemSnapshot? = myListItems.getOrNull(index)
}

@Serializable
data class VideoPlaybackSourceSnapshot(
    val label: String,
    val url: String,
    val contentType: String?,
    val isDefault: Boolean,
    val referer: String? = null,
)

@Serializable
data class VideoRelatedSnapshot(
    val videoCode: String,
    val title: String,
    val coverUrl: String?,
    val duration: String?,
    val views: String?,
    val artist: String?,
    val uploadTime: String?,
    val isPlaying: Boolean = false,
)

@Serializable
data class VideoMyListItemSnapshot(
    val code: String,
    val title: String,
    val isSelected: Boolean,
)

/**
 * Picks the starting source for the default-quality preference, treated
 * as a cap rather than an exact demand (not every site offers 1080P):
 * - a single source plays as-is;
 * - otherwise the highest tier at or below the cap wins, so a 1080P cap
 *   on a 720P-max site starts at 720P, never the lowest tier;
 * - if every tier is above the cap, the closest one above it wins;
 * - sources without a numeric tier (HLS/auto/高清/episode labels) keep
 *   the site's own default, so episode lists still start at episode 1.
 * Ties keep the site's ordering (e.g. Pornhub HLS before MP4).
 */
internal fun selectDefaultSource(
    sources: List<PlaybackSource>,
    qualityPreference: String?,
): PlaybackSource? {
    val siteDefault = sources.firstOrNull { it.isDefault } ?: sources.firstOrNull()
    if (sources.size <= 1) return siteDefault
    val cap = qualityPreference?.let { HEIGHT_REGEX.find(it)?.value?.toIntOrNull() }
        ?: return siteDefault
    // Multi-episode tier lists label sources "<quality> · <episode>";
    // the cap applies within the default source's episode only, so a
    // later episode offering a higher tier never becomes the start.
    val episodeSuffix = siteDefault?.label?.substringAfter(" · ", "")
        ?.takeIf { it.isNotEmpty() }
    val candidates = if (episodeSuffix != null) {
        sources.filter { it.label.endsWith(" · $episodeSuffix") }
            .ifEmpty { sources }
    } else {
        sources
    }
    val tiered = candidates.mapNotNull { source ->
        HEIGHT_REGEX.find(source.label)?.value?.toIntOrNull()
            ?.takeIf { it in 100..4320 }
            ?.let { height -> height to source }
    }
    if (tiered.isEmpty()) return siteDefault
    val atOrBelow = tiered.filter { it.first <= cap }
    return if (atOrBelow.isNotEmpty()) {
        atOrBelow.maxByOrNull { it.first }?.second
    } else {
        tiered.minByOrNull { it.first }?.second
    } ?: siteDefault
}

private val HEIGHT_REGEX = Regex("""\d+""")
