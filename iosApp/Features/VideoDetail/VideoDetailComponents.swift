import SwiftUI
import UIKit
import Han1meShared

struct AndroidStyleIntroduction: View {
    let snapshot: VideoDetailScreenSnapshot
    let videoFeature: VideoFeature
    let commentFeature: CommentFeature
    let onToggleFavorite: () -> Void
    let onShowMessage: (String) -> Void
    let onOpenSeriesVideo: (String) -> Void
    let showsRelated: Bool
    /// Second render stage: playlist + related grid mount after
    /// player + introduction, not in the loaded first frame.
    var showsHeavySections: Bool = true

    var body: some View {
        LazyVStack(alignment: .leading, spacing: 16) {
            if let artist = snapshot.artist {
                ArtistCard(
                    artist: artist,
                    videoFeature: videoFeature,
                    commentFeature: commentFeature
                )
            }

            TitleBlock(snapshot: snapshot)
            MetadataRow(snapshot: snapshot)

            if let description = snapshot.videoDescription, !description.isEmpty {
                ExpandableDescription(text: description)
            }

            ActionButtonRow(
                snapshot: snapshot,
                onToggleFavorite: onToggleFavorite,
                onShowMessage: onShowMessage,
                onDownload: { source in
                    DownloadManager.shared.enqueue(
                        videoCode: snapshot.videoCode,
                        quality: source.label,
                        title: snapshot.chineseTitle?.isEmpty == false ? snapshot.chineseTitle! : snapshot.title,
                        coverUrl: snapshot.coverUrl,
                        remoteUrl: source.url
                    )
                    onShowMessage(String(localized: "已加入下载"))
                }
            )

            if !snapshot.tags.isEmpty {
                TagFlow(tags: snapshot.tags, videoFeature: videoFeature, commentFeature: commentFeature)
            }

            if showsHeavySections && !snapshot.playlistVideos.isEmpty {
                HorizontalVideoSection(
                    title: (snapshot.playlistName?.hasPrefix("选集") == true) ? "选集" : "系列影片",
                    subtitle: snapshot.playlistName,
                    videos: snapshot.playlistVideos,
                    showPlaying: true,
                    onOpenVideo: onOpenSeriesVideo
                )
            }

            if showsHeavySections && showsRelated && !snapshot.relatedVideos.isEmpty {
                RelatedVideoGrid(
                    videos: snapshot.relatedVideos,
                    videoFeature: videoFeature,
                    commentFeature: commentFeature,
                    coverLayout: AppDomain.currentSite.coverLayout
                )
            }
        }
        .padding(.horizontal, 16)
    }
}

private struct ArtistCard: View {
    let artist: VideoArtistRow
    let videoFeature: VideoFeature
    let commentFeature: CommentFeature
    @Environment(\.searchFeature) private var searchFeature

    var body: some View {
        // No subscribe button: following is removed; tapping the artist
        // still opens their works list.
        HStack(spacing: 12) {
            artistInfoTappable
            Spacer()
        }
        .padding(12)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    @ViewBuilder
    private var artistInfoTappable: some View {
        if let searchFeature {
            NavigationLink {
                ArtistVideosView(
                    artistName: artist.name,
                    artistGenre: artist.genre,
                    searchFeature: searchFeature,
                    videoFeature: videoFeature,
                    commentFeature: commentFeature
                )
            } label: {
                artistInfoLabel
            }
            .buttonStyle(.plain)
        } else {
            artistInfoLabel
        }
    }

    private var artistInfoLabel: some View {
        HStack(spacing: 12) {
            if artist.avatarUrl?.isEmpty != false {
                // The site shows no artist avatar: substitute the site
                // logo in a circle instead of a grey square placeholder.
                ZStack {
                    Circle().fill(Color(.tertiarySystemFill))
                    CachedRemoteImage(
                        urlString: AppDomain.currentSite.logoURL,
                        contentMode: .fit,
                        resizeWidth: 52
                    )
                    .padding(8)
                }
                .frame(width: 52, height: 52)
                .clipShape(Circle())
            } else {
                CachedRemoteImage(urlString: artist.avatarUrl, resizeWidth: 52)
                .frame(width: 52, height: 52)
                .clipShape(Circle())
            }

            VStack(alignment: .leading, spacing: 4) {
                Text(artist.name)
                    .font(.headline)
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                // Route-like genres (actresses/<name>, /model/<slug>/videos,
                // blogger:<name>, uprofile.php?UID=…) are list routes, not
                // display text; a genre equal to the name adds nothing.
                if let genre = artist.genre, !genre.isEmpty, genre != artist.name,
                   !genre.contains("/"), !genre.contains("?"), !genre.contains("="),
                   !genre.hasPrefix("blogger:"), !genre.hasPrefix("uprofile"),
                   !genre.hasPrefix("author:") {
                    Text(genre).font(.subheadline).foregroundStyle(.secondary)
                }
            }
        }
        .contentShape(Rectangle())
    }
}

private struct TitleBlock: View {
    let snapshot: VideoDetailScreenSnapshot

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(snapshot.chineseTitle?.isEmpty == false ? snapshot.chineseTitle! : snapshot.title)
                .font(.title2.weight(.bold))
                .foregroundStyle(.primary)
                .textSelection(.enabled)
            if let chineseTitle = snapshot.chineseTitle, !chineseTitle.isEmpty, chineseTitle != snapshot.title {
                Text(snapshot.title).font(.headline).foregroundStyle(.secondary).textSelection(.enabled)
            }
        }
    }
}

private struct MetadataRow: View {
    let snapshot: VideoDetailScreenSnapshot

    var body: some View {
        HStack(spacing: 8) {
            if let views = snapshot.views, !views.isEmpty {
                Text(String(format: String(localized: "video.views.count"), views))
            }
            if snapshot.views?.isEmpty == false && snapshot.uploadDate?.isEmpty == false {
                Divider().frame(height: 16)
            }
            if let uploadDate = snapshot.uploadDate, !uploadDate.isEmpty {
                Text(uploadDate)
            }
        }
        .font(.subheadline)
        .foregroundStyle(.secondary)
    }
}

private struct ExpandableDescription: View {
    let text: String
    @State private var expanded = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(text).font(.body).foregroundStyle(.primary).lineLimit(expanded ? nil : 4).textSelection(.enabled)
            // Only offer expand when the text is actually truncated.
            if text.count > 120 {
                Button(expanded ? String(localized: "收起") : String(localized: "展开")) {
                    withAnimation(.easeInOut(duration: 0.18)) { expanded.toggle() }
                }
                .font(.caption.weight(.semibold))
            }
        }
    }
}

private struct ActionButtonRow: View {
    let snapshot: VideoDetailScreenSnapshot
    let onToggleFavorite: () -> Void
    let onShowMessage: (String) -> Void
    let onDownload: (VideoPlaybackSourceRow) -> Void
    @Environment(\.openURL) private var openURL
    @State private var isShowingMoreActions = false
    @State private var isShowingShareSheet = false
    @State private var isShowingDownloadQuality = false

    private var videoURL: URL? { AppDomain.videoPageURL(code: snapshot.videoCode) }
    private var downloadableSources: [VideoPlaybackSourceRow] {
        // Pornhub lists the same quality twice (HLS + MP4, labels may
        // differ only by case). Downloading a direct MP4 is one file
        // transfer; HLS needs segment assembly, so keep one entry per
        // quality and prefer the MP4. Sites with only HLS keep their HLS
        // entry and go through the HLS downloader. An "auto" master
        // playlist (Hanime1) is dropped only when real quality
        // tiers exist beside it; as the sole source it is downloadable.
        let usable = snapshot.playbackSources.filter { !$0.url.isEmpty }
        let hasTier = usable.contains { $0.label.uppercased() != "AUTO" }
        var byLabel: [String: VideoPlaybackSourceRow] = [:]
        var seenURLs: Set<String> = []
        var order: [String] = []
        for source in usable where !(hasTier && source.label.uppercased() == "AUTO") {
            guard seenURLs.insert(source.url).inserted else { continue }
            let key = source.label.uppercased()
            if let existing = byLabel[key] {
                if existing.isHLS && !source.isHLS {
                    byLabel[key] = source
                }
            } else {
                byLabel[key] = source
                order.append(key)
            }
        }
        return order.compactMap { byLabel[$0] }
    }
    /// Menu title follows what the entries actually are: episode lists
    /// (episode lists) are not quality tiers.
    private var downloadMenuTitle: String {
        downloadableSources.contains { $0.label.hasPrefix("第") && $0.label.hasSuffix("集") }
            ? "选择下载剧集"
            : "选择下载画质"
    }

    var body: some View {
        HStack(spacing: 6) {
            LabelButton(title: snapshot.isFav ? "已收藏" : "收藏", systemImage: snapshot.isFav ? "heart.fill" : "heart", action: onToggleFavorite)
            LabelButton(title: "更多", systemImage: "ellipsis.circle") { isShowingMoreActions = true }
            LabelButton(title: "分享", systemImage: "square.and.arrow.up") {
                if videoURL != nil { isShowingShareSheet = true }
            }
        }
        .confirmationDialog("更多操作", isPresented: $isShowingMoreActions, titleVisibility: .visible) {
            Button("下载") {
                if downloadableSources.isEmpty {
                    // No playable source resolved: say so instead of
                    // opening a guessed /download page (only Hanime1 has
                    // one; every other site would 404 or bounce home).
                    onShowMessage(String(localized: "暂无可下载的视频源"))
                } else if downloadableSources.count == 1, let only = downloadableSources.first {
                    // Single-source sites （糖心）:
                    // download directly, no one-item quality menu.
                    onDownload(only)
                } else {
                    Task { @MainActor in
                        try? await Task.sleep(nanoseconds: 150_000_000)
                        isShowingDownloadQuality = true
                    }
                }
            }
            if snapshot.originalComic?.isEmpty == false {
                Button("原作漫画") {
                    if let originalComic = snapshot.originalComic, let url = URL(string: originalComic) { openURL(url) }
                }
            }
            Button("网页") { if let videoURL { openURL(videoURL) } }
            Button("取消", role: .cancel) {}
        }
        .sheet(isPresented: $isShowingShareSheet) {
            if let videoURL { ActivityView(activityItems: [videoURL]).presentationDragIndicator(.visible) }
        }
        .confirmationDialog(downloadMenuTitle, isPresented: $isShowingDownloadQuality, titleVisibility: .visible) {
            ForEach(downloadableSources) { source in Button(source.label) { onDownload(source) } }
        }
    }
}

private struct ActivityView: UIViewControllerRepresentable {
    let activityItems: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        let controller = UIActivityViewController(activityItems: activityItems, applicationActivities: nil)
        controller.popoverPresentationController?.sourceView = controller.view
        controller.popoverPresentationController?.sourceRect = CGRect(x: controller.view.bounds.midX, y: controller.view.bounds.midY, width: 0, height: 0)
        return controller
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

private struct LabelButton: View {
    let title: String
    let systemImage: String
    var action: () -> Void = {}

    var body: some View {
        Button(action: action) { LabelButtonContent(title: title, systemImage: systemImage) }
            .buttonStyle(.borderless)
            .frame(maxWidth: .infinity)
    }
}

private struct LabelButtonContent: View {
    let title: String
    let systemImage: String

    var body: some View {
        VStack(spacing: 6) {
            Image(systemName: systemImage).font(.title3)
            Text(title).font(.caption).lineLimit(1)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 8)
    }
}

struct TagFlow: View {
    let tags: [VideoTagRow]
    let videoFeature: VideoFeature
    let commentFeature: CommentFeature
    @Environment(\.searchFeature) private var searchFeature

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("标签").font(.headline)
            FlowLayout(spacing: 8, lineSpacing: 8) {
                ForEach(Array(tags.enumerated()), id: \.offset) { _, tag in
                    if let searchFeature {
                        NavigationLink {
                            ArtistVideosView(
                                title: "#\(tag.name)",
                                // Chips with a site list route open that
                                // list; keyword search is only for tags
                                // the site gives no route for.
                                mode: tag.route.map { .tagRoute(route: $0, title: tag.name) }
                                    ?? .keyword(tag.name),
                                searchFeature: searchFeature,
                                videoFeature: videoFeature,
                                commentFeature: commentFeature
                            )
                        } label: {
                            Text(tag.name).font(.caption)
                        }
                        .buttonStyle(.bordered)
                    } else {
                        Button(tag.name) {}.font(.caption).buttonStyle(.bordered).disabled(true)
                    }
                }
            }
        }
    }
}

private struct FlowLayout: Layout {
    var spacing: CGFloat = 8
    var lineSpacing: CGFloat = 8

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let maxWidth = proposal.width ?? .infinity
        let result = arrange(in: maxWidth, subviews: subviews)
        return CGSize(width: maxWidth.isFinite ? maxWidth : result.usedWidth, height: result.totalHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let result = arrange(in: bounds.width, subviews: subviews)
        for (index, frame) in result.frames.enumerated() {
            let origin = CGPoint(x: bounds.minX + frame.origin.x, y: bounds.minY + frame.origin.y)
            subviews[index].place(at: origin, anchor: .topLeading, proposal: ProposedViewSize(width: frame.width, height: frame.height))
        }
    }

    private struct Arranged {
        let frames: [CGRect]
        let totalHeight: CGFloat
        let usedWidth: CGFloat
    }

    private func arrange(in maxWidth: CGFloat, subviews: Subviews) -> Arranged {
        var frames: [CGRect] = []
        var x: CGFloat = 0
        var y: CGFloat = 0
        var currentRowHeight: CGFloat = 0
        var maxRowEnd: CGFloat = 0
        for subview in subviews {
            let size = subview.sizeThatFits(.unspecified)
            if x > 0 && x + size.width > maxWidth {
                y += currentRowHeight + lineSpacing
                x = 0
                currentRowHeight = 0
            }
            frames.append(CGRect(x: x, y: y, width: size.width, height: size.height))
            x += size.width + spacing
            currentRowHeight = max(currentRowHeight, size.height)
            maxRowEnd = max(maxRowEnd, x - spacing)
        }
        return Arranged(frames: frames, totalHeight: y + currentRowHeight, usedWidth: maxRowEnd)
    }
}
