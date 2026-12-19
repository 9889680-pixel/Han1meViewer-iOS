import SwiftUI
import UIKit
import Han1meShared

struct HomeView: View {
    @StateObject private var viewModel: HomeViewModel
    @StateObject private var titleState = HomeScrollTitleState()
    private let videoFeature: VideoFeature
    private let commentFeature: CommentFeature
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.searchFeature) private var searchFeature
    @AppStorage(VideoCardGridPreference.key) private var preferredColumns = VideoCardGridPreference.automatic
    /// User-customised home-section ordering. Stored as a comma-separated
    /// list of section keys in NSUserDefaults for the active site.
    /// Edited by HomeSectionOrderView (外观 → 首页栏目排序). Empty = use
    /// the order the server returned. Sections present in the snapshot
    /// but absent from the saved order are appended at the end (so newly
    /// added server sections still surface).
    @AppStorage(HomeSectionStorage.current.orderKey) private var homeSectionOrderRaw: String = ""

    /// Comma-separated list of section keys the user has hidden from the
    /// home page. Defaults to `aiGenerated` so a fresh install hides AI-
    /// generated anime out of the box; the user can drag it into "已显示"
    /// in the section-order page to bring it back.
    @AppStorage(HomeSectionStorage.current.hiddenKey) private var homeSectionHiddenRaw: String = ""

    /// Measured once at the root ScrollView so individual category rails
    /// don't each trigger a second layout pass + duplicate image resize
    /// when scrolling into view on iPad.
    @State private var viewportWidth: CGFloat = 0
    /// True only while this home's view is in a window. The
    /// visible marker requires it: onAppear alone fired for
    /// off-screen / torn-down trees during white-screen boots,
    /// clearing the very marker the watchdog needed.
    @State private var isInWindow = false

    /// The site this home instance was built for, passed in with
    /// the environment so menu checkmark, loading label and data
    /// source can never disagree (reading live current_site in
    /// the menu while an old site's view model still rendered
    /// was the cross-site screenshot: check on 糖心， Pornhub data).
    let site: AppSite

    init(environment: SharedAppEnvironment, site: AppSite = AppDomain.currentSite, isLaunchSite: Bool = false) {
        self.site = site
        self.videoFeature = environment.videoFeature()
        self.commentFeature = environment.commentFeature()
        _viewModel = StateObject(wrappedValue: HomeViewModel(
            homeFeature: environment.homeFeature(),
            site: site,
            isLaunchSite: isLaunchSite
        ))
    }

    var body: some View {
        CompatibleNavigationStack {
            content
                // System nav bar is hidden so it carries no "首页" title that
                // could cross-fade on top of the full-bleed video player while
                // popping back from VideoDetailView. The large title is drawn
                // inside the content instead (option 3 in the known-issue doc).
                .toolbar(.hidden, for: .navigationBar)
                .navigationDestination(for: HomeRoute.self) { route in
                    switch route {
                    case .video(let preview):
                        VideoDetailView(
                            videoCode: preview.videoCode,
                            videoFeature: videoFeature,
                            commentFeature: commentFeature,
                            preview: preview
                        )
                    case .section(let key, let title):
                        if let searchFeature {
                            ArtistVideosView(
                                title: title,
                                mode: .homeSection(SearchLaunchRequest(
                                    sectionKey: key,
                                    sectionTitle: title
                                )),
                                searchFeature: searchFeature,
                                videoFeature: videoFeature,
                                commentFeature: commentFeature
                            )
                        }
                    }
                }
                .logScreen("Home")
                .onGeometryChange(for: CGFloat.self) { geometry in
                    geometry.size.width.rounded(.down)
                } action: { width in
                    if width > 0, width != viewportWidth {
                        viewportWidth = width
                    }
                }
                .environment(\.detailPrefetch, DetailPrefetchAction { [videoFeature, site] code in
                    VideoDetailPrefetchCache.shared.prefetch(
                        site: site, videoCode: code, feature: videoFeature)
                })
                .task {
                    viewModel.loadIfNeeded()
                }
                .background(WindowVisibilityProbe { inWindow in
                    isInWindow = inWindow
                    if inWindow { markHomeVisibleIfRendered() }
                })
                .onAppear { markHomeVisibleIfRendered() }
                .onChange(of: homeRenderedKind) { _, _ in
                    markHomeVisibleIfRendered()
                }
                .refreshable {
                    await viewModel.refresh()
                }
        }
    }

    /// 0 = not rendered yet (idle/loading), 1 = loaded,
    /// 2 = failed. Drives the pending-marker clear below.
    private var homeRenderedKind: Int {
        switch viewModel.state {
        case .idle, .loading: return 0
        case .loaded: return 1
        case .failed: return 2
        }
    }

    /// First visible loaded/failed frame: only now may the
    /// launch pending marker clear (and the site count as
    /// known-good). Clearing it in view-model init / load
    /// completion let white-screen launches erase the very
    /// marker the next launch needed to fall back.
    private func markHomeVisibleIfRendered() {
        guard isInWindow else { return }
        switch viewModel.state {
        case .loaded:
            AppDomain.markHomeVisible(site)
            AppDomain.markSiteHomeLoaded(site)
        case .failed:
            AppDomain.markHomeVisible(site)
            AppDomain.clearLaunchHomePending(for: site)
        case .idle, .loading:
            break
        }
    }

    private var resolvedCardWidth: CGFloat {
        let requested = VideoCardGridPreference.requestedCount(preferredColumns)
        return VideoCardLayoutMetrics.homeCoverWidth(requested: requested, viewportWidth: viewportWidth)
    }

    @ViewBuilder
    private var content: some View {
        switch viewModel.state {
        case .idle, .loading:
            // Named loading state, not a bare spinner on white:
            // a slow or hung site must read as "loading X" with a
            // visible escape (top-right switch menu), never as a
            // frozen blank page.
            VStack(spacing: 12) {
                ProgressView()
                Text("正在加载 \(site.displayName)…")
                    .font(.headline)
                Text("长时间无响应时，可点右上角切换到其他站点。")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                HomeSiteSwitchButton(currentSite: site, showsTitle: true)
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Color(.systemGroupedBackground))
            .overlay(alignment: .topTrailing) {
                HomeSiteSwitchButton(currentSite: site)
                    .padding(.horizontal, 16)
                    .padding(.top, 8)
            }
        case .failed(let message, let isIPBlocked):
            GeometryReader { proxy in
                ScrollView {
                VStack(spacing: 12) {
                    Image(systemName: isIPBlocked ? "network.badge.shield.half.filled" : "wifi.exclamationmark")
                        .font(.largeTitle)
                        .foregroundStyle(.secondary)
                    Group {
                        if isIPBlocked {
                            Text("当前网络已被站点封锁")
                        } else {
                            Text("首页加载失败")
                        }
                    }
                        .font(.headline)
                    Text(message)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                    Button("重试") {
                        viewModel.load()
                    }
                    .buttonStyle(.borderedProminent)
                    HomeSiteSwitchButton(currentSite: site, showsTitle: true)
                    if !isIPBlocked {
                        CloudflareVerifyButton(errorMessage: message)
                    }
                }
                .padding(24)
                .frame(maxWidth: .infinity)
                .frame(minHeight: proxy.size.height * 0.65)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Color(.systemGroupedBackground))
                .overlay(alignment: .topTrailing) {
                    HomeSiteSwitchButton(currentSite: site)
                        .padding(.horizontal, 16)
                        .padding(.top, 8)
                }
            }
        case .loaded(let snapshot) where !snapshot.hasContent:
            // Defensive: an empty snapshot must not render as a
            // blank page (load path already rejects these).
            VStack(spacing: 12) {
                Image(systemName: "wifi.exclamationmark")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
                Text("首页加载失败")
                    .font(.headline)
                Button("重试") {
                    viewModel.load()
                }
                .buttonStyle(.borderedProminent)
                HomeSiteSwitchButton(currentSite: site, showsTitle: true)
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Color(.systemGroupedBackground))
        case .loaded(let snapshot):
            let scroll = loadedScrollView(
                banners: snapshot.banners,
                sections: orderedSections(snapshot.sections),
                cardWidth: resolvedCardWidth,
                showsMoreLink: searchFeature != nil
            )
            .background(Color(.systemGroupedBackground))

            if #available(iOS 26.0, *) {
                scroll.safeAreaBar(edge: .top, spacing: 0) {
                    HomeInlineTitleBar(titleState: titleState, site: site, usesBarMaterial: false)
                }
            } else {
                scroll.overlay(alignment: .top) {
                    HomeInlineTitleBar(titleState: titleState, site: site, usesBarMaterial: true)
                }
            }
        }
    }

    @ViewBuilder
    private func loadedScrollView(
        banners: [HomeBannerRow],
        sections: [HomeSectionRow],
        cardWidth: CGFloat,
        showsMoreLink: Bool
    ) -> some View {
        let scroll = ScrollView {
            if #unavailable(iOS 18.0) {
                GeometryReader { proxy in
                    Color.clear.preference(
                        key: HomeScrollOffsetPreferenceKey.self,
                        value: -proxy.frame(in: .named("homeScroll")).minY
                    )
                }
                .frame(height: 0)
            }

            LazyVStack(alignment: .leading, spacing: 18) {
                HomeLargeTitleView(titleState: titleState, site: site)

                if !banners.isEmpty {
                    HomeBannerCarousel(
                        banners: banners,
                        usesCompactBanner: horizontalSizeClass == .regular
                    )
                    .padding(.horizontal, 16)
                    .padding(.bottom, horizontalSizeClass == .regular ? 10 : 0)
                }

                // Every category is a title+card shelf with 更多, in
                // the user's section order. Fetched rails render
                // directly; entry-only sections (the rest of the
                // site's category table) lazy-load their cards when
                // scrolled into view instead of a bottom button grid.
                ForEach(sections) { section in
                    if !section.videos.isEmpty, site == .tangxin {
                        // 糖心栏目一排横滑，不全部展开；点更多看全量。
                        TangxinHomeSection(section: section, cardWidth: cardWidth, showsMoreLink: showsMoreLink)
                            .equatable()
                    } else if !section.videos.isEmpty {
                        HomeCategorySection(
                            section: section,
                            cardWidth: cardWidth,
                            showsMoreLink: showsMoreLink
                        )
                        .equatable()
                    } else if showsMoreLink, let searchFeature {
                        HomeLazyCategorySection(
                            section: section,
                            site: site,
                            cardWidth: cardWidth,
                            searchFeature: searchFeature
                        )
                        // Rebuild after each home refresh so a shelf
                        // that failed/loaded empty retries instead of
                        // staying blank under its old identity; loaded
                        // shelves come back from the in-memory cache.
                        .id("\(section.key)#\(viewModel.loadCount)")
                    }
                }
            }
            // Negative top padding pulls the large title (and the
            // content under it) up into the invisible inline title
            // bar's safe-area inset; the bar itself is unchanged
            // and still appears on scroll.
            .padding(.top, Self.usesTopSafeAreaBar ? -26 : 0)
            .padding(.bottom, 12)
        }

        if #available(iOS 18.0, *) {
            scroll.onScrollGeometryChange(for: Bool.self) { geometry in
                (geometry.contentOffset.y + geometry.contentInsets.top) > 28
            } action: { _, isScrolled in
                titleState.setVisible(isScrolled)
            }
        } else {
            scroll
                .coordinateSpace(name: "homeScroll")
                .onPreferenceChange(HomeScrollOffsetPreferenceKey.self) { value in
                    titleState.setVisible(value > 28)
                }
        }
    }

    /// Reorders the snapshot's home sections according to the user's
    /// saved preference. Sections in the saved order are emitted first;
    /// any snapshot sections not yet ordered (e.g. new server sections)
    /// keep their original relative order at the end. Saved keys that
    /// no longer correspond to any current snapshot section are
    /// silently ignored.
    /// Apply the user's home-section preferences to the snapshot's
    /// sections. Two-step:
    /// 1. Drop any section listed in the hidden preference (defaults to
    ///    `aiGenerated`).
    /// 2. Reorder the remaining sections by their saved order. Sections
    ///    in the snapshot but absent from the saved order are appended at
    ///    the end (so newly added server sections still surface).
    /// Saved keys that don't correspond to any section in the snapshot
    /// are silently ignored.
    private static var usesTopSafeAreaBar: Bool {
        if #available(iOS 26.0, *) {
            return true
        }
        return false
    }

    private func orderedSections(_ sections: [HomeSectionRow]) -> [HomeSectionRow] {
        let separator = HomeSectionStorage.current.separator
        let hidden = Set(homeSectionHiddenRaw.split(separator: separator).map(String.init))
        // Dedupe by key first: a snapshot carrying duplicate
        // section keys (older build / bad cache) must not crash
        // Dictionary(uniqueKeysWithValues:) or ForEach identity.
        var seenKeys = Set<String>()
        let filtered = sections.filter {
            !hidden.contains($0.key) && seenKeys.insert($0.key).inserted
        }
        let preferred = homeSectionOrderRaw
            .split(separator: separator)
            .map(String.init)
        guard !preferred.isEmpty else { return filtered }
        let bySectionKey = Dictionary(
            filtered.map { ($0.key, $0) },
            uniquingKeysWith: { first, _ in first }
        )
        var seen = Set<String>()
        var result: [HomeSectionRow] = []
        for key in preferred {
            if let section = bySectionKey[key], !seen.contains(key) {
                result.append(section)
                seen.insert(key)
            }
        }
        for section in filtered where !seen.contains(section.key) {
            result.append(section)
        }
        return result
    }
}

private enum HomeRoute: Hashable {
    case video(VideoDetailPreview)
    case section(key: String, title: String)
}

@MainActor
private final class HomeScrollTitleState: ObservableObject {
    @Published private(set) var showsInlineTitle = false

    func setVisible(_ visible: Bool) {
        guard showsInlineTitle != visible else { return }
        withAnimation(.easeInOut(duration: 0.16)) {
            showsInlineTitle = visible
        }
    }
}

private struct HomeLargeTitleView: View {
    @ObservedObject var titleState: HomeScrollTitleState
    let site: AppSite

    var body: some View {
        HStack(alignment: .center) {
            Text("首页")
                .font(.largeTitle.bold())
                .accessibilityAddTraits(.isHeader)
            Spacer()
            HomeSiteSwitchButton(currentSite: site)
        }
        .padding(.horizontal, 16)
        .padding(.top, {
            if #available(iOS 26.0, *) { return 0 }
            return 4
        }())
        .opacity(titleState.showsInlineTitle ? 0 : 1)
        .allowsHitTesting(!titleState.showsInlineTitle)
    }
}

/// Three-dot button at the home top-right: opens the site menu
/// (current site checked). Picking a site switches immediately
/// unless 外观 → 切站确认 is on, in which case the confirm alert
/// shows first — same rule as 我的 → 来源 and 网络 → 站点.
/// `showsTitle` renders a labelled button for the loading / error
/// states, where the escape hatch must be unmissable.
struct HomeSiteSwitchButton: View {
    /// Site this home was built for; the checkmark reads this,
    /// not live current_site, so it always matches the data
    /// on screen even mid-switch.
    let currentSite: AppSite
    var showsTitle = false

    @State private var pendingSite: AppSite?

    var body: some View {
        Menu {
            ForEach(AppSite.allCases) { site in
                Button {
                    guard site != currentSite else { return }
                    if AppDomain.siteSwitchConfirmationEnabled {
                        pendingSite = site
                    } else {
                        AppDomain.applySite(site)
                    }
                } label: {
                    if site == currentSite {
                        Label(site.displayName, systemImage: "checkmark")
                    } else {
                        Text(verbatim: site.displayName)
                    }
                }
            }
        } label: {
            if showsTitle {
                Label("切换站点", systemImage: "ellipsis.circle")
                    .font(.body.weight(.semibold))
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(.ultraThinMaterial, in: Capsule())
                    .contentShape(Rectangle())
            } else {
                // Ellipsis inside a liquid-glass circle: the button
                // sits in page content (not the system bar), so no
                // disc is provided. The material backing keeps it
                // visible on plain light backgrounds (loading /
                // error states), where bare glass disappeared.
                Image(systemName: "ellipsis")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(.primary)
                    .frame(width: 38, height: 38)
                    .background(.ultraThinMaterial, in: Circle())
                    .glassEffect(.regular.interactive(), in: Circle())
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
        }
        .accessibilityLabel("切换站点")
        .alert(item: $pendingSite) { site in
            Alert(
                title: Text("确认切换站点？"),
                message: Text("目标站点：") +
                    Text(verbatim: site.displayName) +
                    Text(verbatim: "\n") +
                    Text("确认后立即切换，不需要重启应用。"),
                primaryButton: .destructive(Text("切换")) {
                    AppDomain.applySite(site)
                    UserDefaults.standard.synchronize()
                },
                secondaryButton: .cancel(Text("取消"))
            )
        }
    }
}

private struct HomeInlineTitleBar: View {
    @ObservedObject var titleState: HomeScrollTitleState
    let site: AppSite
    let usesBarMaterial: Bool

    var body: some View {
        // Keep a constant height inside safeAreaBar on iOS 26; conditionally
        // inserting/removing the title mutates ScrollView.contentInsets.top
        // mid-scroll and causes a visible bounce/jump.
        Group {
            if usesBarMaterial {
                title.background(.bar)
            } else {
                title
            }
        }
        .opacity(titleState.showsInlineTitle ? 1 : 0)
        .allowsHitTesting(titleState.showsInlineTitle)
        .accessibilityHidden(!titleState.showsInlineTitle)
    }

    private var title: some View {
        ZStack {
            Text("首页")
                .font(.headline)
            HStack {
                Spacer()
                HomeSiteSwitchButton(currentSite: site)
            }
            .padding(.horizontal, 16)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 6)
    }
}

/// Reports HomeView's scroll offset on iOS 16–17 so the self-drawn large title
/// can collapse into a compact inline header (option 3, see
/// docs/known-issues/nav-bar-title-crossfade-over-player.md).
private struct HomeScrollOffsetPreferenceKey: PreferenceKey {
    static var defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = nextValue()
    }
}

/// Swipeable hero carousel: paging TabView with page dots, gentle
/// auto-advance that stops while covered or backgrounded.
private struct HomeBannerCarousel: View {
    let banners: [HomeBannerRow]
    let usesCompactBanner: Bool
    @State private var selection = 0
    @State private var isVisible = false
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Group {
            if banners.count == 1, let banner = banners.first {
                HomeBannerView(banner: banner, usesCompactBanner: usesCompactBanner)
            } else {
                TabView(selection: $selection) {
                    ForEach(Array(banners.enumerated()), id: \.element.id) { index, banner in
                        HomeBannerView(banner: banner, usesCompactBanner: usesCompactBanner)
                            .tag(index)
                    }
                }
                .tabViewStyle(.page(indexDisplayMode: .always))
                .aspectRatio(16.0 / 9.0, contentMode: .fit)
                .frame(maxWidth: usesCompactBanner ? 440 : .infinity, alignment: .leading)
            }
        }
        .onAppear { isVisible = true }
        .onDisappear { isVisible = false }
        .task(id: autoAdvanceKey) {
            guard banners.count > 1, isVisible, scenePhase == .active else { return }
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(5))
                guard !Task.isCancelled, isVisible, scenePhase == .active else { return }
                withAnimation(.easeInOut(duration: 0.35)) {
                    selection = (selection + 1) % banners.count
                }
            }
        }
    }

    private var autoAdvanceKey: String {
        "\(banners.count)-\(isVisible)-\(scenePhase == .active)"
    }
}

private struct HomeBannerView: View, Equatable {
    let banner: HomeBannerRow
    let usesCompactBanner: Bool
    @Environment(\.detailPrefetch) private var detailPrefetch

    static func == (lhs: HomeBannerView, rhs: HomeBannerView) -> Bool {
        lhs.banner == rhs.banner && lhs.usesCompactBanner == rhs.usesCompactBanner
    }

    var body: some View {
        Group {
            if let videoCode = banner.videoCode, !videoCode.isEmpty {
                NavigationLink(value: HomeRoute.video(VideoDetailPreview(
                    videoCode: videoCode,
                    title: banner.title,
                    coverUrl: banner.imageUrl
                ))) {
                    bannerContent
                }
                .buttonStyle(DetailPrefetchButtonStyle {
                    detailPrefetch?.run(videoCode)
                })
            } else {
                bannerContent
            }
        }
        .frame(maxWidth: .infinity, alignment: usesCompactBanner ? .leading : .center)
    }

    private var bannerContent: some View {
        bannerFrame
            .frame(maxWidth: usesCompactBanner ? 440 : .infinity, alignment: usesCompactBanner ? .leading : .center)
            .frame(maxWidth: .infinity, alignment: usesCompactBanner ? .leading : .center)
    }

    private var bannerFrame: some View {
        // The clear spacer owns the fixed 16:9 size; the image fills and
        // crops inside it whatever its intrinsic ratio, so the hero height
        // is identical before and after loading on every site.
        Color.clear
            .aspectRatio(16.0 / 9.0, contentMode: .fit)
            .overlay {
                CachedRemoteImage(urlString: banner.imageUrl, resizeWidth: 440)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .overlay {
                LinearGradient(
                    colors: [
                        .clear,
                        .black.opacity(0.72)
                    ],
                    startPoint: .top,
                    endPoint: .bottom
                )
            }
            .overlay(alignment: .bottomLeading) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(banner.title)
                        .font(.title3.weight(.bold))
                        .foregroundStyle(.white)
                        .lineLimit(1)

                    if let description = banner.description, !description.isEmpty {
                        Text(description)
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.82))
                            .lineLimit(2)
                    }
                }
                .padding(16)
            }
            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
    }
}

private struct TangxinHomeSection: View, Equatable {
    let section: HomeSectionRow
    let cardWidth: CGFloat
    let showsMoreLink: Bool
    @Environment(\.detailPrefetch) private var detailPrefetch

    static func == (lhs: TangxinHomeSection, rhs: TangxinHomeSection) -> Bool {
        lhs.section == rhs.section && lhs.cardWidth == rhs.cardWidth
            && lhs.showsMoreLink == rhs.showsMoreLink
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .center) {
                Text(section.title)
                    .font(.headline.weight(.bold))
                    .lineLimit(1)
                    .accessibilityAddTraits(.isHeader)
                Spacer()
                if showsMoreLink {
                    NavigationLink(value: HomeRoute.section(key: section.key, title: section.title)) {
                        Text("更多")
                            .font(.caption.weight(.semibold))
                    }
                }
            }
            .padding(.horizontal, VideoCardLayoutMetrics.homeSideInset)

            HomeVideoCardRail(fixedCardWidth: cardWidth) { width in
                ForEach(section.videos) { video in
                    NavigationLink(value: HomeRoute.video(VideoDetailPreview(
                        videoCode: video.videoCode,
                        title: video.title,
                        coverUrl: video.coverUrl,
                        artist: video.artist,
                        views: video.views,
                        uploadTime: video.uploadTime
                    ))) {
                        HomeVideoCard(video: video, width: width)
                            .equatable()
                    }
                    .buttonStyle(DetailPrefetchButtonStyle {
                        detailPrefetch?.run(video.videoCode)
                    })
                }
            }
        }
    }
}

private struct HomeCategorySection: View, Equatable {
    let section: HomeSectionRow
    let cardWidth: CGFloat
    let showsMoreLink: Bool
    @Environment(\.detailPrefetch) private var detailPrefetch

    static func == (lhs: HomeCategorySection, rhs: HomeCategorySection) -> Bool {
        lhs.section == rhs.section && lhs.cardWidth == rhs.cardWidth
            && lhs.showsMoreLink == rhs.showsMoreLink
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .center) {
                Text(section.title)
                    .font(.headline.weight(.bold))
                    .lineLimit(1)
                    .accessibilityAddTraits(.isHeader)

                Spacer()

                if showsMoreLink {
                    NavigationLink(value: HomeRoute.section(key: section.key, title: section.title)) {
                        Text("更多")
                            .font(.caption.weight(.semibold))
                    }
                }
            }
            .padding(.horizontal, VideoCardLayoutMetrics.homeSideInset)

            HomeVideoCardRail(fixedCardWidth: cardWidth) { width in
                ForEach(section.videos) { video in
                    NavigationLink(value: HomeRoute.video(VideoDetailPreview(
                        videoCode: video.videoCode,
                        title: video.title,
                        coverUrl: video.coverUrl,
                        artist: video.artist,
                        views: video.views,
                        uploadTime: video.uploadTime
                    ))) {
                        HomeVideoCard(video: video, width: width)
                            .equatable()
                    }
                    .buttonStyle(DetailPrefetchButtonStyle {
                        detailPrefetch?.run(video.videoCode)
                    })
                }
            }
        }
    }
}

/// Measure the visible scroll viewport, not the unbounded width of its content.
/// Settings previews use this same rail and card; HomeView passes a pre-measured
/// `fixedCardWidth` to avoid per-rail secondary layout passes during scrolling.
struct HomeVideoCardRail<Content: View>: View {
    @AppStorage(VideoCardGridPreference.key) private var preferredColumns = VideoCardGridPreference.automatic
    @State private var viewportWidth: CGFloat = 0
    private let fixedCardWidth: CGFloat?
    private let content: (CGFloat) -> Content

    init(
        fixedCardWidth: CGFloat? = nil,
        @ViewBuilder content: @escaping (CGFloat) -> Content
    ) {
        self.fixedCardWidth = fixedCardWidth
        self.content = content
    }

    var body: some View {
        let width: CGFloat = {
            if let fixedCardWidth {
                return fixedCardWidth
            }
            let requested = VideoCardGridPreference.requestedCount(preferredColumns)
            return VideoCardLayoutMetrics.homeCoverWidth(requested: requested, viewportWidth: viewportWidth)
        }()

        let rail = ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(alignment: .top, spacing: VideoCardLayoutMetrics.spacing) {
                content(width)
            }
            .padding(.horizontal, VideoCardLayoutMetrics.homeSideInset)
        }
        .frame(maxWidth: .infinity)

        if fixedCardWidth == nil {
            rail.onGeometryChange(for: CGFloat.self) { geometry in
                geometry.size.width.rounded(.down)
            } action: { measured in
                if measured != viewportWidth {
                    viewportWidth = measured
                }
            }
        } else {
            rail
        }
    }
}

struct HomeVideoCard: View, Equatable {
    let video: HomeVideoRow
    let width: CGFloat

    private var resizeWidth: CGFloat {
        // Keep the existing default request; bucket larger covers so small
        // changes to window width don't create a new image request every point.
        let defaultWidth = VideoCardLayoutMetrics.defaultHomeCoverWidth
        guard width > defaultWidth else { return defaultWidth }
        let bucket: CGFloat = 64
        let roundedWidth: CGFloat = (width / bucket).rounded(.up) * bucket
        return min(roundedWidth, 640)
    }

    private var hasCoverMetadata: Bool {
        (video.views?.isEmpty == false) || (video.duration?.isEmpty == false)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            VideoCardCover(
                urlString: video.coverUrl,
                resizeWidth: resizeWidth,
                layout: AppDomain.currentSite.coverLayout,
                cornerRadius: 12
            ) {
                VideoWatchedOverlay(videoCode: video.videoCode, duration: video.duration)
                if hasCoverMetadata {
                    VStack(spacing: 0) {
                        Spacer()
                        LinearGradient(
                            colors: [.clear, Color.black.opacity(0.72)],
                            startPoint: .top,
                            endPoint: .bottom
                        )
                        .frame(height: 36)
                        .overlay(alignment: .bottom) {
                            HStack(spacing: 5) {
                                if let views = video.views, !views.isEmpty {
                                    Label(views, systemImage: "play.circle")
                                }
                                Spacer(minLength: 8)
                                if let duration = video.duration, !duration.isEmpty {
                                    Label(duration, systemImage: "clock")
                                }
                            }
                            .font(.caption2)
                            .foregroundStyle(.white.opacity(0.92))
                            .lineLimit(1)
                            .padding(.horizontal, 7)
                            .padding(.bottom, 5)
                        }
                    }
                }
            }
            .frame(width: width)

            Text(video.title)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(.primary)
                .lineLimit(2)
                .frame(height: 38, alignment: .topLeading)

            // Footer row: artist on the left (auto-scrolls if too long),
            // upload time on the right with fixed layout priority so it
            // always shows in full and the marquee gets the remainder.
            HStack(spacing: 6) {
                if let artistLabel = video.artistLabel {
                    MarqueeText(text: artistLabel)
                } else {
                    Spacer(minLength: 0)
                }
                if let uploadTime = video.uploadTime, !uploadTime.isEmpty {
                    Text(uploadTime)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                        .layoutPriority(1)
                }
            }
            .frame(height: 17)
        }
        .frame(width: width, alignment: .leading)
        .videoCardSurface()
        // No tap gesture here: a simultaneousGesture TapGesture
        // on the card label swallowed the NavigationLink tap on
        // device (home cards dead, history cards fine). Idle
        // prefetch pauses from VideoDetailView.onAppear via
        // AppDomain.detailPageEntered() instead.
    }
}

private extension HomeVideoRow {
    var artistLabel: String? {
        guard let artist, !artist.trimmingCharacters(in: .whitespaces).isEmpty else {
            return nil
        }
        return artist
    }
}

/// In-memory loaded-shelf cache, keyed by site + section key.
private final class HomeLazyShelfCache: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [String: [HomeVideoRow]] = [:]

    func videos(for key: String) -> [HomeVideoRow] {
        lock.lock()
        defer { lock.unlock() }
        return storage[key] ?? []
    }

    func store(_ videos: [HomeVideoRow], for key: String) {
        lock.lock()
        defer { lock.unlock() }
        storage[key] = videos
    }
}

/// Bounds how many lazy shelves fetch at once. A site's full
/// category table is 100+ shelves; firing every visible shelf's
/// request together (plus the home rails) trips site rate limits /
/// Cloudflare and leaves the shelves blank.
@MainActor
private enum HomeLazyLoadGate {
    private static let maxConcurrent = 3
    private static var running = 0
    private static var waiters: [CheckedContinuation<Void, Never>] = []

    static func acquire() async {
        if running < maxConcurrent {
            running += 1
            return
        }
        await withCheckedContinuation { continuation in
            waiters.append(continuation)
        }
    }

    static func release() {
        if waiters.isEmpty {
            running = max(0, running - 1)
        } else {
            // Hand the slot straight to the next waiter.
            waiters.removeFirst().resume()
        }
    }
}

/// Entry-only home section rendered as the same title+card shelf
/// as a fetched rail: cards lazy-load (same request as the rail's
/// 更多 list) when the section scrolls into view, so a site's full
/// category table becomes shelves without fetching every category
/// up front or falling back to a button grid. Loaded shelves are
/// cached in memory so scrolling away and back (or a home refresh)
/// does not refetch; a failed or empty load shows a retry instead
/// of a permanently blank shelf.
private struct HomeLazyCategorySection: View {
    let section: HomeSectionRow
    let site: AppSite
    let cardWidth: CGFloat
    @StateObject private var viewModel: SearchViewModel
    @State private var cachedVideos: [HomeVideoRow]
    @State private var isLoading = false
    @Environment(\.detailPrefetch) private var detailPrefetch

    private static let cache = HomeLazyShelfCache()

    private var cacheKey: String {
        "\(site.rawValue)|\(section.key)"
    }

    init(section: HomeSectionRow, site: AppSite, cardWidth: CGFloat, searchFeature: SearchFeature) {
        self.section = section
        self.site = site
        self.cardWidth = cardWidth
        _viewModel = StateObject(wrappedValue: SearchViewModel(searchFeature: searchFeature))
        _cachedVideos = State(initialValue: Self.cache.videos(for: "\(site.rawValue)|\(section.key)"))
    }

    private var loadedVideos: [HomeVideoRow] {
        switch viewModel.state {
        case .loaded(let snapshot), .loadingMore(let snapshot):
            return snapshot.results.prefix(18).map { row in
                HomeVideoRow(
                    videoCode: row.videoCode,
                    title: row.title,
                    coverUrl: row.coverUrl,
                    duration: row.duration,
                    views: row.views,
                    uploadTime: row.uploadTime,
                    artist: row.artist,
                    reviews: nil
                )
            }
        case .idle, .loading, .failed:
            return []
        }
    }

    private var videos: [HomeVideoRow] {
        loadedVideos.isEmpty ? cachedVideos : loadedVideos
    }

    private var hasFailed: Bool {
        if case .failed = viewModel.state { return videos.isEmpty }
        if case .loaded(let snapshot) = viewModel.state {
            return snapshot.results.isEmpty && videos.isEmpty
        }
        return false
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .center) {
                Text(section.title)
                    .font(.headline.weight(.bold))
                    .lineLimit(1)
                    .accessibilityAddTraits(.isHeader)

                Spacer()

                NavigationLink(value: HomeRoute.section(key: section.key, title: section.title)) {
                    Text("更多")
                        .font(.caption.weight(.semibold))
                }
            }
            .padding(.horizontal, VideoCardLayoutMetrics.homeSideInset)

            if videos.isEmpty {
                // Reserve roughly one card row so shelves below do
                // not jump while this category loads.
                Group {
                    if hasFailed && !isLoading {
                        Button("加载失败，点按重试") {
                            startLoading()
                        }
                        .font(.caption.weight(.semibold))
                    } else {
                        ProgressView()
                    }
                }
                .frame(maxWidth: .infinity)
                .frame(height: cardWidth * 0.62 + 62)
            } else {
                HomeVideoCardRail(fixedCardWidth: cardWidth) { width in
                    ForEach(videos) { video in
                        NavigationLink(value: HomeRoute.video(VideoDetailPreview(
                        videoCode: video.videoCode,
                        title: video.title,
                        coverUrl: video.coverUrl,
                        artist: video.artist,
                        views: video.views,
                        uploadTime: video.uploadTime
                    ))) {
                            HomeVideoCard(video: video, width: width)
                                .equatable()
                        }
                        .buttonStyle(DetailPrefetchButtonStyle {
                            detailPrefetch?.run(video.videoCode)
                        })
                    }
                }
            }
        }
        .onAppear {
            if videos.isEmpty {
                startLoading()
            }
        }
        .onChange(of: loadedVideos) { _, newVideos in
            guard !newVideos.isEmpty else { return }
            cachedVideos = newVideos
            Self.cache.store(newVideos, for: cacheKey)
        }
    }

    private func startLoading() {
        guard !isLoading, videos.isEmpty else { return }
        isLoading = true
        Task {
            await HomeLazyLoadGate.acquire()
            let request = SearchLaunchRequest(sectionKey: section.key, sectionTitle: section.title)
            if viewModel.openSectionRoute(request) {
                await viewModel.waitForLoadCompletion()
            } else {
                let catalog = await viewModel.loadCatalog()
                viewModel.openHomeSection(request, catalog: catalog)
                await viewModel.waitForLoadCompletion()
            }
            HomeLazyLoadGate.release()
            isLoading = false
        }
    }
}


/// Reports whether the hosting view is actually in a window
/// (didMoveToWindow), so "visible" means on screen, not merely
/// appeared in a detached SwiftUI tree.
private struct WindowVisibilityProbe: UIViewRepresentable {
    let onChange: (Bool) -> Void

    final class ProbeView: UIView {
        var onChange: ((Bool) -> Void)?
        override func didMoveToWindow() {
            super.didMoveToWindow()
            let inWindow = window != nil
            DispatchQueue.main.async { [weak self] in
                self?.onChange?(inWindow)
            }
        }
    }

    func makeUIView(context: Context) -> ProbeView {
        let view = ProbeView()
        view.isUserInteractionEnabled = false
        view.backgroundColor = .clear
        view.onChange = onChange
        return view
    }

    func updateUIView(_ uiView: ProbeView, context: Context) {
        uiView.onChange = onChange
        if uiView.window != nil {
            DispatchQueue.main.async { onChange(true) }
        }
    }
}

/// Press-to-prefetch plumbing: the action travels by environment
/// so shelf views stay Equatable on their data alone.
struct DetailPrefetchAction {
    let run: (String) -> Void
}

private struct DetailPrefetchKey: EnvironmentKey {
    static let defaultValue: DetailPrefetchAction? = nil
}

extension EnvironmentValues {
    var detailPrefetch: DetailPrefetchAction? {
        get { self[DetailPrefetchKey.self] }
        set { self[DetailPrefetchKey.self] = newValue }
    }
}

/// Reports the press so detail prefetch starts under the finger.
/// A ButtonStyle cannot swallow the NavigationLink tap the way
/// the removed simultaneousGesture did; the label only dims.
struct DetailPrefetchButtonStyle: ButtonStyle {
    let onPress: () -> Void

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .opacity(configuration.isPressed ? 0.85 : 1)
            .onChange(of: configuration.isPressed) { _, pressed in
                if pressed { onPress() }
            }
    }
}
