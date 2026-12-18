package com.yenaly.han1meviewer.shared.site

import com.yenaly.han1meviewer.shared.model.CommentPlace
import com.yenaly.han1meviewer.shared.model.CommentTargetType
import com.yenaly.han1meviewer.shared.model.DomainError
import com.yenaly.han1meviewer.shared.model.DomainException
import com.yenaly.han1meviewer.shared.model.HanimeInfo
import com.yenaly.han1meviewer.shared.model.HanimeVideo
import com.yenaly.han1meviewer.shared.model.HomePage
import com.yenaly.han1meviewer.shared.model.MySubscriptions
import com.yenaly.han1meviewer.shared.model.OnlineWatchHistorySort
import com.yenaly.han1meviewer.shared.model.PageResult
import com.yenaly.han1meviewer.shared.model.SearchParams
import com.yenaly.han1meviewer.shared.model.UserPlaylistPage
import com.yenaly.han1meviewer.shared.model.UserVideoListPage
import com.yenaly.han1meviewer.shared.model.UserVideoListType
import com.yenaly.han1meviewer.shared.model.VideoComment
import com.yenaly.han1meviewer.shared.model.VideoComments
import com.yenaly.han1meviewer.shared.repository.CommentRepository
import com.yenaly.han1meviewer.shared.repository.FollowingRepository
import com.yenaly.han1meviewer.shared.repository.HomeRepository
import com.yenaly.han1meviewer.shared.repository.OnlineWatchHistoryRepository
import com.yenaly.han1meviewer.shared.repository.SearchRepository
import com.yenaly.han1meviewer.shared.repository.UserPlaylistRepository
import com.yenaly.han1meviewer.shared.repository.UserVideoListRepository
import com.yenaly.han1meviewer.shared.repository.VideoRepository

/**
 * Adapts a [SiteContentRepository] to the repository interfaces the shared
 * features already consume. Account mutations a site does not support fail
 * with an auth error instead of pretending to succeed.
 */
class SiteRepositories(
    private val site: SiteContentRepository,
) : HomeRepository, SearchRepository, VideoRepository, FollowingRepository,
    UserVideoListRepository, UserPlaylistRepository, OnlineWatchHistoryRepository,
    CommentRepository {

    override suspend fun getHomePage(requireSession: Boolean): HomePage =
        site.home(requireSession)

    suspend fun catalog(): SiteCatalog = site.catalog()

    override suspend fun search(params: SearchParams, page: Int): PageResult<HanimeInfo> =
        site.search(params, page)

    override suspend fun getVideo(videoCode: String): HanimeVideo =
        site.video(videoCode)

    override suspend fun getSubscriptions(page: Int): MySubscriptions =
        site.subscriptions(page)

    override suspend fun getUserVideoList(
        userId: String,
        type: UserVideoListType,
        page: Int,
    ): UserVideoListPage = site.userVideoList(userId, type, page)

    override suspend fun getPlaylistVideos(listCode: String, page: Int): UserVideoListPage =
        site.playlistVideos(listCode, page)

    override suspend fun getPlaylists(userId: String, page: Int): UserPlaylistPage =
        site.playlists(userId, page)

    override suspend fun getHistories(
        userId: String,
        sort: OnlineWatchHistorySort,
        page: Int,
    ): UserVideoListPage = site.onlineHistory(userId, page)

    override suspend fun getComments(type: CommentTargetType, code: String): VideoComments =
        site.comments(code)

    override suspend fun getCommentReplies(commentId: String): VideoComments =
        site.commentReplies(commentId)

    private fun unsupported(): Nothing = throw DomainException(
        DomainError.Auth("This site does not support this account action in the app yet.")
    )

    override suspend fun setFavorite(
        videoCode: String,
        userId: String?,
        csrfToken: String?,
        isFavorite: Boolean,
    ): Unit = unsupported()

    override suspend fun setMyListItem(
        listCode: String,
        videoCode: String,
        csrfToken: String?,
        isSelected: Boolean,
    ): Unit = unsupported()

    override suspend fun setArtistSubscription(
        userId: String,
        artistId: String,
        csrfToken: String?,
        isSubscribed: Boolean,
    ): Unit = unsupported()

    override suspend fun removeUserVideoListItem(
        userId: String,
        type: UserVideoListType,
        videoCode: String,
        csrfToken: String?,
    ): Unit = unsupported()

    override suspend fun addToMyList(
        listCode: String,
        videoCode: String,
        isChecked: Boolean,
        csrfToken: String?,
    ): Unit = unsupported()

    override suspend fun createPlaylist(
        csrfToken: String?,
        videoCode: String,
        title: String,
        description: String,
    ): Unit = unsupported()

    override suspend fun modifyPlaylist(
        listCode: String,
        title: String,
        description: String,
        delete: Boolean,
        csrfToken: String?,
    ): Unit = unsupported()

    override suspend fun removeHistoryItem(videoCode: String, csrfToken: String?): Unit =
        unsupported()

    override suspend fun postComment(
        csrfToken: String?,
        currentUserId: String,
        targetId: String,
        type: CommentTargetType,
        text: String,
    ): Unit = unsupported()

    override suspend fun postReply(
        csrfToken: String?,
        replyCommentId: String,
        text: String,
    ): Unit = unsupported()

    override suspend fun likeComment(
        csrfToken: String?,
        place: CommentPlace,
        isPositive: Boolean,
        comment: VideoComment,
    ): Unit = unsupported()

    override suspend fun reportComment(
        userId: String?,
        csrfToken: String?,
        redirectUrl: String,
        reportableId: String?,
        reportableType: String?,
        reason: String,
    ): Unit = unsupported()
}
