import SwiftUI
import UIKit
import Han1meShared

struct VideoDetailView: View {
    let videoCode: String
    private let preview: VideoDetailPreview?
    private let videoFeature: VideoFeature
    private let commentFeature: CommentFeature
    @StateObject private var viewModel: VideoDetailViewModel
    @StateObject private var commentViewModel: CommentViewModel
    @State private var selectedTab = VideoPageTab.introduction
    @State private var isPlayerFullscreen = false
    @State private var pushedSeriesVideoCode: String?
    @State private var isPushingSeriesVideo = false
    @State private var orientationWorkItem: DispatchWorkItem?
    @State private var hasOrientationLock = false
    /// Natural size of the loaded video (reported by KSPlayer the first time
    /// the underlying player gets a non-zero presentation size). Used to
    /// decide whether fullscreen should lock the device to portrait or
    /// landscape: a video taller than wide on a phone shouldn't force a
    /// 90° rotation that produces black side-bars.
    @State private var videoNaturalSize: CGSize?
    /// Mirrors the KMP-shared `forcePortraitFullscreenForVerticalVideos`
    /// preference (default ON). When ON, fullscreen on a portrait-aspect
    /// video keeps the device in portrait instead of forcing landscape.
    @AppStorage("force_portrait_fullscreen_for_vertical_videos")
    private var forcePortraitForVerticalVideos: Bool = true
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.searchFeature) private var searchFeature
    /// Favorite state shown before the snapshot loads; nil until the
    /// user toggles, then mirrors the store write.
    @State private var previewFavoriteOverride: Bool?
    /// Staged rendering: player + introduction land first; the
    /// related grid / playlist / sidebar mount a beat later so the
    /// loaded transition is not one giant same-frame rebuild.
    @State private var heavySectionsReady = false
    /// Comments build + load only once the 评论 tab is opened.
    @State private var commentsActivated = false
    @State private var didPausePrefetch = false
    @Environment(\.dismiss) private var dismiss

    init(
        videoCode: String,
        videoFeature: VideoFeature,
        commentFeature: CommentFeature,
        preview: VideoDetailPreview? = nil
    ) {
        self.videoCode = videoCode
        self.preview = preview
        self.videoFeature = videoFeature
        self.commentFeature = commentFeature
        _viewModel = StateObject(wrappedValue: VideoDetailViewModel(videoFeature: videoFeature))
        _commentViewModel = StateObject(
            wrappedValue: CommentViewModel(feature: commentFeature, videoCode: videoCode)
        )
    }

    var body: some View {
        content
            .logScreen("VideoDetail v=\(videoCode)")
            .navigationDestination(
                isPresented: $isPushingSeriesVideo
            ) {
                if let pushedSeriesVideoCode {
                    VideoDetailView(
                        videoCode: pushedSeriesVideoCode,
                        videoFeature: videoFeature,
                        commentFeature: commentFeature
                    )
                    .id(pushedSeriesVideoCode)
                }
            }
            // Navigation bar (and its system back button) is hidden the
            // whole time. The player draws its own floating back button
            // inside the controls overlay — that way show/hide of the
            // back button is purely an overlay-layer change and doesn't
            // resize / shift the rest of the view tree.
            .toolbar(.hidden, for: .navigationBar)
            // SwiftUI's `.toolbar(.hidden, for: .navigationBar)` also turns
            // off the edge-swipe-to-go-back gesture on the underlying
            // UINavigationController. Re-enable it explicitly so the user
            // still has the standard iOS gesture to navigate back even
            // though we hide the nav bar.
            .enableInteractivePopOnHiddenNavBar(disabled: isPlayerFullscreen)
            // The video detail page always hides the tab bar — it's a
            // pushed sub-page that benefits from extra vertical space, not a
            // top-level tab. (Fullscreen state doesn't matter; both inline
            // and fullscreen want the tab bar gone.)
            // hidesTabBarOnAppear() drives the shared TabBarVisibilityController:
            // .onAppear sets hidden; .onDisappear withAnimation sets visible
            // again, producing the slide-in/out animation.
            .hidesTabBarOnAppear(animated: false)
            .statusBarHidden(isPlayerFullscreen)
            .ignoresSafeArea(edges: isPlayerFullscreen ? .all : [])
            .task {
                viewModel.loadIfNeeded(videoCode: videoCode)
                // Comments no longer load in parallel: they competed
                // with the detail request and player first frame.
                // They build + load when the 评论 tab is opened.
            }
            .task(id: loadedVideoCode) {
                // Second stage of the loaded render, ~one transition
                // beat after player + introduction are on screen.
                guard loadedVideoCode != nil, !heavySectionsReady else { return }
                try? await Task.sleep(nanoseconds: 350_000_000)
                guard !Task.isCancelled else { return }
                heavySectionsReady = true
            }
            .onValueChange(of: selectedTab) { tab in
                if tab == .comments, AppDomain.currentSite.supportsComments {
                    commentsActivated = true
                    commentViewModel.loadIfNeeded()
                }
            }
            .onAppear {
                if !didPausePrefetch {
                    didPausePrefetch = true
                    AppDomain.detailPageEntered()
                }
            }
            .onDisappear {
                if didPausePrefetch {
                    didPausePrefetch = false
                    AppDomain.detailPageExited()
                }
                orientationWorkItem?.cancel()
                orientationWorkItem = nil
                if isPlayerFullscreen || hasOrientationLock {
                    hasOrientationLock = false
                    AppOrientationController.shared.unlockAfterFullscreen()
                }
            }
            // Apple-Music-style centred HUD for action results
            // (favorited / errors).
            // .overlay so it floats on top of everything, including the
            // player. allowsHitTesting(false) so it never blocks taps.
            // The HUD self-dismisses 1.2s after appearing (see .task
            // modifier on the inner view that's keyed on the message id).
            .overlay(alignment: .center) {
                ZStack {
                    if let actionMessage = viewModel.actionMessage {
                        AppleStyleHUD(
                            systemImage: actionMessage.systemImage,
                            message: actionMessage.message
                        )
                        .transition(
                            .scale(scale: 0.85)
                            .combined(with: .opacity)
                        )
                        .allowsHitTesting(false)
                        .task(id: actionMessage.id) {
                            // Auto-dismiss timer. The .task is keyed on the
                            // message id so consecutive HUDs (e.g. user
                            // mashes the favorite button) reset the timer
                            // rather than dismissing early.
                            try? await Task.sleep(nanoseconds: 1_200_000_000)
                            // Make sure we're still showing the same message;
                            // if the user fired another action mid-sleep, the
                            // task is cancelled and we don't clear theirs.
                            if viewModel.actionMessage?.id == actionMessage.id {
                                withAnimation(.easeOut(duration: 0.25)) {
                                    viewModel.actionMessage = nil
                                }
                            }
                        }
                    }
                }
                .animation(.spring(response: 0.32, dampingFraction: 0.78), value: viewModel.actionMessage?.id)
            }
            .onValueChange(of: isPlayerFullscreen) { newValue in
                scheduleOrientationUpdate(fullscreen: newValue)
            }
            .onValueChange(of: videoNaturalSize) { _ in
                if isPlayerFullscreen {
                    hasOrientationLock = true
                    AppOrientationController.shared.lockForFullscreen(to: fullscreenOrientation)
                }
            }
    }

    private func scheduleOrientationUpdate(fullscreen: Bool) {
        orientationWorkItem?.cancel()
        if fullscreen {
            hasOrientationLock = true
        }
        let workItem = DispatchWorkItem {
            orientationWorkItem = nil
            if fullscreen {
                hasOrientationLock = true
                AppOrientationController.shared.lockForFullscreen(to: fullscreenOrientation)
            } else {
                hasOrientationLock = false
                AppOrientationController.shared.unlockAfterFullscreen()
            }
        }
        orientationWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.30, execute: workItem)
    }

    /// Decides whether the player should rotate to landscape or stay in
    /// portrait when entering fullscreen. Defaults to landscape (existing
    /// behaviour); switches to portrait only when both:
    /// 1. The video's reported natural size is taller than wide.
    /// 2. The user has the "force portrait fullscreen for vertical
    ///    videos" preference enabled (default ON).
    private var fullscreenOrientation: VideoFullscreenOrientation {
        let isPortraitVideo: Bool = {
            guard let size = videoNaturalSize else { return false }
            return size.height > size.width
        }()
        if isPortraitVideo && forcePortraitForVerticalVideos {
            return .portrait
        }
        return .landscape
    }

    private var loadedVideoCode: String? {
        if case .loaded(let snapshot) = viewModel.state {
            return snapshot.videoCode
        }
        return nil
    }

    @ViewBuilder
    private var content: some View {
        switch viewModel.state {
        case .idle, .loading:
            if let preview {
                detailPreview(preview: preview)
            } else {
                ProgressView()
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .overlay(alignment: .topLeading) { backButton }
            }
        case .failed(let message):
            VStack(spacing: 12) {
                Image(systemName: "wifi.exclamationmark")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
                Text("视频加载失败")
                    .font(.headline)
                Text(message)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                Button("重试") {
                    viewModel.load(videoCode: videoCode)
                }
                .buttonStyle(.borderedProminent)
                CloudflareVerifyButton(errorMessage: message)
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .overlay(alignment: .topLeading) { backButton }
        case .loaded(let snapshot):
            // Bilibili-style iPad layout: an outer HStack with two slots.
            // - Slot 0: a VStack (the "left panel") that hosts player + scroll.
            //   Player is ALWAYS the first child of this VStack at a stable tree
            //   position, so size-class flips never reparent it (which would
            //   rebuild @StateObject Coordinator + KSPlayerLayer → reload video).
            // - Slot 1: the related-videos sidebar, only mounted on iPad regular
            //   landscape. Mounting/unmounting it does NOT touch slot 0.
            //
            // Phone / iPad portrait collapses to a single full-width left panel
            // (no sidebar), giving the same visual as before for those modes.
            GeometryReader { proxy in
                let isWide = horizontalSizeClass == .regular
                    && proxy.size.width >= 900
                    && proxy.size.width > proxy.size.height
                    && !isPlayerFullscreen
                let leftWidth: CGFloat = isWide
                    ? min(max(proxy.size.width * 0.64, 620), proxy.size.width - 360)
                    : proxy.size.width

                HStack(alignment: .top, spacing: 0) {
                    VStack(spacing: 0) {
                        playerArea(snapshot: snapshot)
                            .frame(
                                width: leftWidth,
                                height: playerHeight(
                                    panelWidth: leftWidth,
                                    parentHeight: proxy.size.height
                                )
                            )

                        // Keep belowPlayerPager mounted in fullscreen so scroll
                        // position, expanded description, and comment state are
                        // preserved when exiting fullscreen.
                        belowPlayerPager(snapshot: snapshot, showsRelated: !isWide)
                            .frame(height: isPlayerFullscreen ? 0 : nil)
                            .frame(maxHeight: isPlayerFullscreen ? 0 : .infinity)
                            .opacity(isPlayerFullscreen ? 0 : 1)
                            .allowsHitTesting(!isPlayerFullscreen)
                            .clipped()
                    }
                    .frame(width: leftWidth)

                    if isWide {
                        Divider()
                        // Sidebar is heavy (full related grid): mount
                        // it in the second render stage, keep the
                        // slot width reserved meanwhile.
                        Group {
                            if heavySectionsReady {
                                TabletRelatedSidebar(
                                    videos: snapshot.relatedVideos,
                                    videoFeature: videoFeature,
                                    commentFeature: commentFeature,
                                    coverLayout: AppDomain.currentSite.coverLayout
                                )
                            } else {
                                Color(.systemBackground)
                            }
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .background(Color(.systemBackground))
                    }
                }
            }
            .background(Color(.systemGroupedBackground))
            // The parent TabView still reports the home-indicator safe area
            // after its tab bar has been hidden. Extend the detail layout —
            // not just its background — through that stale bottom inset so
            // the pager receives the full remaining screen height.
            .ignoresSafeArea(.container, edges: .bottom)
        }
    }

    private var backButton: some View {
        KSPlayerIconButton(systemImage: "chevron.backward", label: String(localized: "返回")) {
            dismiss()
        }
        .padding(8)
    }

    // Keep at least a third of a short window available for the pager.
    private func playerHeight(panelWidth: CGFloat, parentHeight: CGFloat) -> CGFloat {
        if isPlayerFullscreen { return parentHeight }
        return min(panelWidth * 9 / 16, parentHeight * 2 / 3)
    }

    private func playerArea(snapshot: VideoDetailScreenSnapshot) -> some View {
        return KSPlayerView(
            snapshot: snapshot,
            isFullscreen: $isPlayerFullscreen,
            onProgress: { viewModel.recordPlaybackPosition(seconds: $0) },
            onPlaybackEnded: {
                viewModel.recordPlaybackPosition(seconds: 0)
                // Auto next episode: when the detail carries an
                // episode list （选集 playlist) and a next episode
                // exists, push it as soon as playback ends.
                let episodes = snapshot.playlistVideos
                if let index = episodes.firstIndex(where: { $0.videoCode == snapshot.videoCode }),
                   index + 1 < episodes.count,
                   !isPushingSeriesVideo {
                    pushedSeriesVideoCode = episodes[index + 1].videoCode
                    isPushingSeriesVideo = true
                }
            },
            onBack: { dismiss() },
            onNaturalSize: { size in
                videoNaturalSize = size
            }
        )
    }

    private func belowPlayerPager(snapshot: VideoDetailScreenSnapshot, showsRelated: Bool) -> some View {
        VStack(spacing: 0) {
            // Sites without a comment thread （糖心） get no
            // 评论 segment at all, not an empty tab.
            Group {
                if AppDomain.currentSite.supportsComments {
                    Picker("Content", selection: $selectedTab) {
                        ForEach(VideoPageTab.allCases) { tab in
                            Text(tab.title).tag(tab)
                        }
                    }
                    .pickerStyle(.segmented)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                }
            }
            .background(Color(.systemBackground))

            Divider()

            detailPager(snapshot: snapshot, showsRelated: showsRelated)
        }
        .background(Color(.systemGroupedBackground))
    }

    private func detailPager(snapshot: VideoDetailScreenSnapshot, showsRelated: Bool) -> some View {
        TabView(selection: $selectedTab) {
            ScrollView {
                AndroidStyleIntroduction(
                    snapshot: snapshot,
                    videoFeature: videoFeature,
                    commentFeature: commentFeature,
                    onToggleFavorite: { viewModel.toggleFavorite(snapshot: snapshot) },
                    onShowMessage: { viewModel.showActionMessage($0) },
                    onOpenSeriesVideo: {
                        guard !isPushingSeriesVideo else { return }
                        pushedSeriesVideoCode = $0
                        isPushingSeriesVideo = true
                    },
                    showsRelated: showsRelated,
                    showsHeavySections: heavySectionsReady
                )
                .padding(.top, 16)
                .padding(.bottom, 44)
            }
            .refreshable {
                await viewModel.refresh(videoCode: videoCode)
            }
            .background(PagerEdgePopPriorityBridge())
            .tag(VideoPageTab.introduction)

            if AppDomain.currentSite.supportsComments {
                // Lazy: the comment tree is only built after the
                // user actually opens the 评论 tab, not during the
                // detail's first loaded frame.
                Group {
                    if commentsActivated {
                        CommentView(viewModel: commentViewModel)
                    } else {
                        Color(.systemGroupedBackground)
                    }
                }
                .background(PagerEdgePopPriorityBridge())
                .tag(VideoPageTab.comments)
            }
        }
        .tabViewStyle(.page(indexDisplayMode: .never))
    }

}

extension VideoDetailView {
    /// Instant first frame from card data, laid out exactly like the
    /// loaded page: cover + spinner in the player slot (the only part
    /// still loading), then the real artist card, title, metadata,
    /// action row and tags below. No grey placeholder blocks: the
    /// description and related grid simply arrive with the snapshot
    /// and fill in underneath.
    fileprivate func detailPreview(preview: VideoDetailPreview) -> some View {
        GeometryReader { proxy in
            VStack(spacing: 0) {
                Color.black
                    .frame(
                        width: proxy.size.width,
                        height: playerHeight(panelWidth: proxy.size.width, parentHeight: proxy.size.height)
                    )
                    .overlay {
                        // Same resize bucket as the home card so the
                        // preview hits the card's cached image instead
                        // of re-decoding a 720-wide variant (flash).
                        CachedRemoteImage(
                            urlString: preview.coverUrl,
                            resizeWidth: VideoCardLayoutMetrics.defaultHomeCoverWidth
                        )
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .clipped()
                    }
                    .overlay {
                        ProgressView()
                            .controlSize(.large)
                            .tint(.white)
                    }
                    .overlay(alignment: .topLeading) { backButton }
                    .clipped()

                if AppDomain.currentSite.supportsComments {
                    Picker("Content", selection: $selectedTab) {
                        ForEach(VideoPageTab.allCases) { tab in
                            Text(tab.title).tag(tab)
                        }
                    }
                    .pickerStyle(.segmented)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                    .background(Color(.systemBackground))
                    Divider()
                }

                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        if let artist = preview.artist, !artist.isEmpty {
                            previewArtistCard(name: artist)
                        }

                        Text(preview.title)
                            .font(.title2.weight(.bold))
                            .foregroundStyle(.primary)
                            .textSelection(.enabled)

                        if !preview.metadata.isEmpty {
                            Text(preview.metadata)
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }

                        previewActionRow(preview: preview)

                        if !preview.tags.isEmpty {
                            TagFlow(
                                tags: preview.tags,
                                videoFeature: videoFeature,
                                commentFeature: commentFeature
                            )
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.top, 16)
                    .padding(.bottom, 44)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
        .background(Color(.systemGroupedBackground))
        .ignoresSafeArea(.container, edges: .bottom)
    }

    /// Same card as the loaded page's artist row; the avatar falls back
    /// to the site logo until the detail brings the real one.
    private func previewArtistCard(name: String) -> some View {
        let label = HStack(spacing: 12) {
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

            Text(name)
                .font(.headline)
                .foregroundStyle(.primary)
                .lineLimit(1)
            Spacer()
        }
        .padding(12)
        .background(
            Color(.secondarySystemGroupedBackground),
            in: RoundedRectangle(cornerRadius: 12, style: .continuous)
        )

        return Group {
            if let searchFeature {
                NavigationLink {
                    ArtistVideosView(
                        artistName: name,
                        artistGenre: nil,
                        searchFeature: searchFeature,
                        videoFeature: videoFeature,
                        commentFeature: commentFeature
                    )
                } label: {
                    label
                }
                .buttonStyle(.plain)
            } else {
                label
            }
        }
    }

    /// 收藏 / 更多 / 分享， same row as the loaded page. Favorite and
    /// share work from card data alone; 更多 needs playback sources,
    /// so it waits for the snapshot.
    private func previewActionRow(preview: VideoDetailPreview) -> some View {
        let isFav = previewFavoriteOverride
            ?? LocalLibraryStore.shared.contains(kind: .favorites, videoCode: preview.videoCode)
        return HStack(spacing: 6) {
            Button {
                previewFavoriteOverride = viewModel.toggleFavorite(preview: preview)
            } label: {
                previewActionLabel(
                    title: isFav ? "已收藏" : "收藏",
                    systemImage: isFav ? "heart.fill" : "heart"
                )
            }
            .buttonStyle(.borderless)
            .frame(maxWidth: .infinity)

            Button {
                viewModel.showActionMessage(String(localized: "加载完成后可用"))
            } label: {
                previewActionLabel(title: "更多", systemImage: "ellipsis.circle")
            }
            .buttonStyle(.borderless)
            .frame(maxWidth: .infinity)

            if let url = AppDomain.videoPageURL(code: preview.videoCode) {
                ShareLink(item: url) {
                    previewActionLabel(title: "分享", systemImage: "square.and.arrow.up")
                }
                .buttonStyle(.borderless)
                .frame(maxWidth: .infinity)
            } else {
                previewActionLabel(title: "分享", systemImage: "square.and.arrow.up")
                    .frame(maxWidth: .infinity)
            }
        }
    }

    private func previewActionLabel(title: String, systemImage: String) -> some View {
        VStack(spacing: 6) {
            Image(systemName: systemImage).font(.title3)
            Text(title).font(.caption).lineLimit(1)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 8)
        .contentShape(Rectangle())
    }
}

private enum VideoPageTab: String, CaseIterable, Identifiable {
    case introduction
    case comments

    var id: String { rawValue }

    var title: String {
        switch self {
        case .introduction:
            return String(localized: "简介")
        case .comments:
            return String(localized: "评论")
        }
    }
}
