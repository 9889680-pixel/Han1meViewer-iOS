import Foundation
import Han1meShared

/// Card data carried into the detail page so it can render the cover,
/// title and artist immediately while the full detail (playback sources,
/// description, related) loads behind it, instead of a blank spinner.
struct VideoDetailPreview: Hashable {
    let videoCode: String
    let title: String
    let coverUrl: String?
    let artist: String?
    let views: String?
    let uploadTime: String?
    let tags: [VideoTagRow]

    init(
        videoCode: String,
        title: String,
        coverUrl: String?,
        artist: String? = nil,
        views: String? = nil,
        uploadTime: String? = nil,
        tags: [VideoTagRow] = []
    ) {
        self.videoCode = videoCode
        self.title = title
        self.coverUrl = coverUrl
        self.artist = artist
        self.views = views
        self.uploadTime = uploadTime
        self.tags = tags
    }

    var metadata: String {
        [views, uploadTime]
            .compactMap { value in
                guard let value, !value.isEmpty else { return nil }
                return value
            }
            .joined(separator: " · ")
    }
}

struct VideoArtistRow: Hashable {
    let name: String
    let avatarUrl: String?
    let genre: String?
    let isSubscribed: Bool
    let subscriptionUserId: String?
    let subscriptionArtistId: String?

    func updatingSubscription(isSubscribed: Bool) -> VideoArtistRow {
        VideoArtistRow(
            name: name,
            avatarUrl: avatarUrl,
            genre: genre,
            isSubscribed: isSubscribed,
            subscriptionUserId: subscriptionUserId,
            subscriptionArtistId: subscriptionArtistId
        )
    }
}

/// Detail tag chip. `route` is the site's own list route for the tag
/// (Pornhub chips link to a list page); nil means the
/// tag has no route and tapping it falls back to keyword search.
struct VideoTagRow: Hashable {
    let name: String
    let route: String?
}

struct VideoPlaybackSourceRow: Identifiable, Hashable {
    let label: String
    let url: String
    let contentType: String?
    let isDefault: Bool
    /// Per-source Referer override (live rooms); nil uses the site home.
    var referer: String? = nil

    var id: String { "\(label)-\(url)" }

    var isHLS: Bool {
        if let contentType, contentType.lowercased().contains("mpegurl") { return true }
        return url.split(separator: "?").first?.lowercased().hasSuffix(".m3u8") == true
    }
}

struct VideoRelatedRow: Identifiable {
    let videoCode: String
    let title: String
    let coverUrl: String?
    let duration: String?
    let views: String?
    let artist: String?
    let uploadTime: String?
    let isPlaying: Bool

    var id: String { videoCode }

    init(_ item: VideoRelatedSnapshot) {
        videoCode = item.videoCode
        title = item.title
        coverUrl = item.coverUrl
        duration = item.duration
        views = item.views
        artist = item.artist
        uploadTime = item.uploadTime
        isPlaying = item.isPlaying
    }

    var metadata: String {
        [artist, uploadTime, duration, views]
            .compactMap { value in
                guard let value, !value.isEmpty else { return nil }
                return value
            }
            .joined(separator: " · ")
    }
}

struct VideoMyListRow: Identifiable, Hashable {
    let code: String
    let title: String
    let isSelected: Bool

    var id: String { code }

    func updatingSelection(_ isSelected: Bool) -> VideoMyListRow {
        VideoMyListRow(code: code, title: title, isSelected: isSelected)
    }
}
