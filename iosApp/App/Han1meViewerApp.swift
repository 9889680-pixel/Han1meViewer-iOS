import SwiftUI
import UIKit
import Han1meShared
import Nuke

/// Shared search-field state. The UIKit search controller (see
/// UIKitTabBarContainer) writes keyword/launch requests here and
/// SearchView observes them; programmatic opens bump
/// activationRequest so the container expands the field.
final class SearchFieldState: ObservableObject {
    @Published var keyword = ""
    @Published var launchRequest: SearchLaunchRequest?
    @Published var activationRequest = UUID()
}

/// Boot rescue card state, timer-driven from App init on the
/// main queue. The previous onAppear Tasks never ran when the
/// root produced no visible frame, so the card never appeared
/// during a white-screen boot.
final class BootRescueState: ObservableObject {
    @Published private(set) var show = false
    private var dismissed = false

    init(launchSite: AppSite) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { [weak self] in
            guard let self, !self.dismissed,
                  AppDomain.visibleHomeSite != launchSite,
                  AppDomain.currentSite == launchSite else { return }
            self.show = true
        }
        // Hide once the home is visible or the user switched away.
        for delay in stride(from: 3.0, through: 30.0, by: 1.0) {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
                guard let self, self.show else { return }
                if AppDomain.visibleHomeSite == launchSite
                    || AppDomain.currentSite != launchSite {
                    self.show = false
                }
            }
        }
    }

    func dismiss() {
        dismissed = true
        show = false
    }
}

@main
struct Han1meViewerApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    /// Built after the first frame renders (see onAppear):
    /// constructing the Kotlin environment (database, HTTP
    /// client, repositories) synchronously in App init kept
    /// the launch screen / a blank window up and starved
    /// every boot timer. Nil renders the boot placeholder.
    @State private var sharedEnvironment: SharedAppEnvironment?
    @State private var siteGeneration = UUID()
    /// Site the current environment / view tree was built for.
    /// Passed down explicitly so home data, menu checkmark and
    /// environment always describe the same site.
    @State private var activeSite: AppSite
    @AppStorage(AppAppearance.storageKey) private var appearanceRaw = AppAppearance.system.rawValue

    private static func makeEnvironment() -> SharedAppEnvironment {
        // First call resolves the launch site (dead-site boot
        // fallback); site switches return the current site.
        SiteEnvironmentCache.shared.environment(for: AppDomain.resolveLaunchSite())
    }

    /// True until the first site switch: the launch site's home
    /// failure auto-falls-back to a known-good site, a manually
    /// switched-to site shows its error state instead.
    @State private var isLaunchSite = true
    @State private var didStartLaunchWatchdog = false
    /// Boot rescue card: shown over the root if the launch home
    /// has not marked itself visible shortly after launch, so a
    /// blank container still offers a way out (switch site)
    /// instead of a pure white lock-in.
    @StateObject private var bootRescue: BootRescueState

    /// Launch watchdog: if the launch site's home has not
    /// reached a visible loaded/failed state within 3s, the
    /// launch is wedged (white screen) — force-switch to the
    /// fallback site instead of leaving the user locked out.
    /// A rendered home marks itself visible from HomeView, so
    /// a healthy slow load that already failed/loaded (or a
    /// snapshot home) never trips this.
    private func startLaunchWatchdog() {
        guard !didStartLaunchWatchdog else { return }
        didStartLaunchWatchdog = true
        let launchSite = activeSite
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard isLaunchSite,
                  activeSite == launchSite,
                  AppDomain.currentSite == launchSite,
                  AppDomain.visibleHomeSite != launchSite,
                  let fallback = AppDomain.fallbackSite(excluding: launchSite)
            else { return }
            AppLogger.log("launch watchdog: \(launchSite.rawValue) home not visible in 3s, falling back to \(fallback.rawValue)")
            AppDomain.applySite(fallback)
        }
    }

    /// Idle prefetch of the other sites' homes into the snapshot
    /// cache, so switching lands on rendered content. One site at a
    /// time, low priority, fresh snapshots skipped, failures silent
    /// (a Cloudflare-blocked site simply stays uncached until the
    /// user actually switches to it and verifies there).
    @State private var prefetchTask: Task<Void, Never>?

    private func startIdlePrefetch() {
        prefetchTask?.cancel()
        let current = AppDomain.currentSite
        prefetchTask = Task(priority: .background) {
            // Only after the current home is actually visible,
            // plus a 10s settle: prefetching during boot/switch
            // competed with the first frame and snapshot writes.
            var waited = 0
            while AppDomain.visibleHomeSite != current, waited < 60 {
                if Task.isCancelled { return }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                waited += 1
            }
            try? await Task.sleep(nanoseconds: 10_000_000_000)
            for site in AppSite.allCases where site != current {
                if Task.isCancelled { return }
                if HomeSnapshotCache.shared.isFresh(for: site) { continue }
                let environment = SiteEnvironmentCache.shared.prefetchEnvironment(for: site)
                // Bounded per site: one hung site must not stall
                // prefetch for the rest (or hold its environment /
                // database connections open indefinitely).
                if let snapshot = try? await Self.loadHomeForPrefetch(environment) {
                    let home = HomeScreenSnapshot(snapshot, isAVSite: site != .hanime1, site: site)
                    if home.hasContent {
                        HomeSnapshotCache.shared.store(home, for: site)
                    }
                }
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
    }

    private static func loadHomeForPrefetch(
        _ environment: SharedAppEnvironment
    ) async throws -> HomeFeedSnapshot {
        let box = AsyncRaceBox<HomeFeedSnapshot>()
        let work = Task {
            do {
                box.resume(with: .success(try await environment.homeFeature().loadHome()))
            } catch {
                box.resume(with: .failure(error))
            }
        }
        let timer = Task {
            try? await Task.sleep(nanoseconds: 25_000_000_000)
            if Task.isCancelled { return }
            box.resume(with: .failure(CancellationError()))
            work.cancel()
        }
        defer { timer.cancel() }
        return try await withTaskCancellationHandler {
            try await box.value()
        } onCancel: {
            work.cancel()
            box.resume(with: .failure(CancellationError()))
        }
    }

    @StateObject private var homeTabBarVisibility = TabBarVisibilityController()
    @StateObject private var mineTabBarVisibility = TabBarVisibilityController()
    @StateObject private var searchTabBarVisibility = TabBarVisibilityController()
    @StateObject private var favoritesTabBarVisibility = TabBarVisibilityController()
    @StateObject private var historyTabBarVisibility = TabBarVisibilityController()
    @AppStorage(BottomTab.orderKey) private var tabOrderRaw = ""
    @AppStorage(BottomTab.hiddenKey) private var tabHiddenRaw: String?
    @AppStorage(BottomTab.showLabelsKey) private var showTabLabels = true
    @State private var selectedTab: BottomTab = .home

    private var visibleTabs: [BottomTab] {
        BottomTab.visibleTabs(orderRaw: tabOrderRaw, hiddenRaw: tabHiddenRaw)
    }
    @StateObject private var searchState = SearchFieldState()
    @State private var deepLinkedVideo: DeepLinkedVideo?
    /// Per-tab "pop to root" signal. Tapping ANY tab — including the
    /// currently selected one — bumps that tab's signal, which a hidden
    /// helper (PopToRootOnSignal) inside that tab observes and uses to
    /// pop the enclosing UINavigationController back to its root view
    /// controller. Pushed sub-pages (e.g. VideoDetailView) are deinit'd
    /// and their resources released; the tab's root view itself is NOT
    /// rebuilt.
    @State private var homeTabPopSignal = UUID()
    @State private var mineTabPopSignal = UUID()
    @State private var searchTabPopSignal = UUID()
    @State private var favoritesTabPopSignal = UUID()
    @State private var historyTabPopSignal = UUID()

    /// Binding wrapper around `selectedTab`. SwiftUI calls `.set` even
    /// when the user taps the already-selected tab, so we use this to
    /// detect every tab-tap and bump that tab's pop signal regardless
    /// of whether selection actually changed.
    private var tabSelection: Binding<BottomTab> {
        Binding(
            get: { selectedTab },
            set: { newValue in
                bumpPopSignal(for: newValue)
                selectedTab = newValue
            }
        )
    }

    private func bumpPopSignal(for tab: BottomTab) {
        switch tab {
        case .home:      homeTabPopSignal = UUID()
        case .mine:      mineTabPopSignal = UUID()
        case .favorites: favoritesTabPopSignal = UUID()
        case .history:   historyTabPopSignal = UUID()
        case .search:
            searchTabPopSignal = UUID()
        }
    }

    private func tabBarVisibility(for tab: BottomTab) -> TabBarVisibilityController {
        switch tab {
        case .home: return homeTabBarVisibility
        case .mine: return mineTabBarVisibility
        case .search: return searchTabBarVisibility
        case .favorites: return favoritesTabBarVisibility
        case .history: return historyTabBarVisibility
        }
    }

    private func tabPopSignal(for tab: BottomTab) -> UUID {
        switch tab {
        case .home: return homeTabPopSignal
        case .mine: return mineTabPopSignal
        case .search: return searchTabPopSignal
        case .favorites: return favoritesTabPopSignal
        case .history: return historyTabPopSignal
        }
    }

    @ViewBuilder
    private func tabContent(_ tab: BottomTab) -> some View {
        if let sharedEnvironment {
            tabContent(tab, environment: sharedEnvironment)
        } else {
            bootPlaceholder
        }
    }

    @ViewBuilder
    private func tabContent(_ tab: BottomTab, environment sharedEnvironment: SharedAppEnvironment) -> some View {
        switch tab {
        case .home:
            HomeView(environment: sharedEnvironment, site: activeSite, isLaunchSite: isLaunchSite)
        case .mine:
            MineView(environment: sharedEnvironment)
        case .search:
            SearchView(
                environment: sharedEnvironment,
                state: searchState
            )
        case .favorites:
            CompatibleNavigationStack {
                LocalLibraryView(
                    title: "收藏",
                    emptyMessage: "还没有收藏的影片",
                    kind: .favorites,
                    environment: sharedEnvironment,
                    hidesTabBar: false
                )
            }
        case .history:
            CompatibleNavigationStack {
                WatchHistoryView(environment: sharedEnvironment, hidesTabBar: false)
            }
        }
    }

    init() {
        CrashReporter.install()
        Self.configureImagePipeline()
        let launchSite = AppDomain.resolveLaunchSite()
        _activeSite = State(initialValue: launchSite)
        // Rescue timer starts in init on the main queue, not in
        // a view's onAppear: a root that never renders must
        // still surface the rescue card.
        _bootRescue = StateObject(wrappedValue: BootRescueState(launchSite: launchSite))
    }

    private var bootPlaceholder: some View {
        VStack(spacing: 12) {
            ProgressView()
            Text("正在打开 \(activeSite.displayName)…")
                .font(.headline)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(uiColor: .systemBackground))
    }

    private static func configureImagePipeline() {
        var config = ImagePipeline.Configuration.withDataCache(
            name: "com.github.kean.Nuke.Cache",
            sizeLimit: 100 * 1024 * 1024
        )
        let imageCache = ImageCache.shared
        imageCache.costLimit = 50 * 1024 * 1024
        imageCache.countLimit = 250
        config.imageCache = imageCache
        config.isDecompressionEnabled = true
        config.isTaskCoalescingEnabled = true
        ImagePipeline.shared = ImagePipeline(configuration: config)
    }

    var body: some Scene {
        WindowGroup {
            ZStack {
                if sharedEnvironment == nil {
                    bootPlaceholder
                } else {
                    rootView
                }
                if bootRescue.show {
                    bootRescueCard
                }
            }
                .preferredColorScheme(AppAppearance(rawValue: appearanceRaw)?.colorScheme)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                // Paint the entire scene, but let controls respect its safe areas.
                .background(Color(uiColor: .systemBackground).ignoresSafeArea())
                .environment(\.searchFeature, sharedEnvironment?.searchFeature())
                .onAppear {
                    AppLogger.log("app launched ios=\(UIDevice.current.systemVersion)")
                    startLaunchWatchdog()
                    startIdlePrefetch()
                    // Environment + download/watched configuration
                    // after the first frame, never on the boot path.
                    DispatchQueue.main.async {
                        if sharedEnvironment == nil {
                            sharedEnvironment = Self.makeEnvironment()
                        }
                        if let sharedEnvironment {
                            DownloadManager.shared.configure(environment: sharedEnvironment)
                            WatchedStateStore.shared.configure(environment: sharedEnvironment)
                        }
                    }
                }
                .onReceive(NotificationCenter.default.publisher(for: AppDomain.siteChangedNotification)) { _ in
                    // Switch sites in place: rebuild the environment and the
                    // whole view tree for the new site without restarting.
                    // Per-site cookies/history stay isolated in storage.
                    bootRescue.dismiss()
                    deepLinkedVideo = nil
                    searchState.launchRequest = nil
                    for controller in [homeTabBarVisibility, mineTabBarVisibility,
                                       searchTabBarVisibility, favoritesTabBarVisibility,
                                       historyTabBarVisibility] {
                        controller.forceVisible()
                    }
                    selectedTab = .home
                    isLaunchSite = false
                    activeSite = AppDomain.currentSite
                    sharedEnvironment = Self.makeEnvironment()
                    siteGeneration = UUID()
                    if let sharedEnvironment {
                        DownloadManager.shared.configure(environment: sharedEnvironment)
                        WatchedStateStore.shared.configure(environment: sharedEnvironment)
                    }
                    startIdlePrefetch()
                }
                .onReceive(NotificationCenter.default.publisher(for: AppDomain.pausePrefetchNotification)) { _ in
                    // Detail push/playback owns the bandwidth and
                    // main thread; idle site prefetch stands down.
                    prefetchTask?.cancel()
                    prefetchTask = nil
                }
                .onReceive(NotificationCenter.default.publisher(for: AppDomain.resumePrefetchNotification)) { _ in
                    startIdlePrefetch()
                }
                .onReceive(NotificationCenter.default.publisher(for: SearchNavigationCenter.requestNotification)) { notification in
                    if let keyword = notification.userInfo?[SearchNavigationCenter.keywordKey] as? String {
                        openSearch(keyword: keyword)
                    }
                }
                .onOpenURL { url in
                    handleDeepLink(url)
                }
                .sheet(item: $deepLinkedVideo) { item in
                    CompatibleNavigationStack {
                        if let sharedEnvironment {
                            VideoDetailView(
                                videoCode: item.videoCode,
                                videoFeature: sharedEnvironment.videoFeature(),
                                commentFeature: sharedEnvironment.commentFeature()
                            )
                        }
                    }
                    .environment(\.tabBarVisibility, nil)
                    .presentationDragIndicator(.visible)
                }
                .modifier(
                    CloudflareChallengePresenter(
                        cloudflareFeature: sharedEnvironment?.cloudflareFeature()
                    )
                )
        }
    }

    private var bootRescueCard: some View {
        VStack(spacing: 14) {
            Image(systemName: "wifi.exclamationmark")
                .font(.largeTitle)
                .foregroundStyle(.secondary)
            Text("\(activeSite.displayName) 首页没有打开")
                .font(.headline)
            Text("可以切换到其他站点，或稍等自动恢复。")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            ForEach(AppSite.allCases.filter { $0 != activeSite }.prefix(4)) { site in
                Button(site.displayName) {
                    bootRescue.dismiss()
                    AppDomain.applySite(site)
                }
                .buttonStyle(.borderedProminent)
            }
            Button("继续等待") { bootRescue.dismiss() }
                .buttonStyle(.bordered)
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(uiColor: .systemBackground))
    }

    @ViewBuilder
    private var rootView: some View {
        if #available(iOS 26.0, *) {
            // No .id(siteGeneration) on iOS 26: destroying and
            // recreating the whole scene tree on site switch
            // tore down the presenting host mid-presentation
            // (pure white, no tab bar). The UIKit container
            // swaps its tabs in place on contentGeneration.
            modernTabView
        } else {
            legacyTabView
                .id(siteGeneration)
        }
    }

    @available(iOS 26.0, *)
    private var modernTabView: some View {
        // UIKit tab container (Aidoku structure): the SwiftUI
        // Tab(role: .search) + TabView searchable route never
        // detached on device (search stayed inside the capsule
        // with its label and the field rendered on top, twice),
        // so the root is a real UITabBarController with fixed
        // main tabs plus a UISearchTab whose
        // automaticallyActivatesSearch morphs the separate round
        // button into the field above the keyboard and shrinks
        // it back into the bottom bar on confirm.
        UIKitTabBarContainer(
            contentGeneration: siteGeneration,
            visibleTabs: visibleTabs,
            showLabels: showTabLabels,
            selectedTab: selectedTab,
            interfaceStyle: interfaceStyle,
            searchState: searchState,
            visibilityControllers: [
                .home: homeTabBarVisibility,
                .mine: mineTabBarVisibility,
                .search: searchTabBarVisibility,
                .favorites: favoritesTabBarVisibility,
                .history: historyTabBarVisibility
            ],
            onSelect: { tab in
                if selectedTab != tab { selectedTab = tab }
            },
            makeContent: { tab in
                AnyView(
                    tabContent(tab)
                        .environment(\.tabBarVisibility, tabBarVisibility(for: tab))
                        .environment(\.searchFeature, sharedEnvironment?.searchFeature())
                        .tint(.red)
                )
            }
        )
        .ignoresSafeArea()
        .onChange(of: visibleTabs) { _, tabs in
            if selectedTab != .search && !tabs.contains(selectedTab) { selectedTab = .home }
        }
    }

    private var interfaceStyle: UIUserInterfaceStyle {
        switch AppAppearance(rawValue: appearanceRaw) ?? .system {
        case .system: return .unspecified
        case .light: return .light
        case .dark: return .dark
        }
    }

    private var legacyTabView: some View {
        TabView(selection: tabSelection) {
            ForEach(visibleTabs) { tab in
                tabContent(tab)
                    .environment(\.tabBarVisibility, tabBarVisibility(for: tab))
                    .popsToRootWhen(signal: tabPopSignal(for: tab))
                    .tabItem {
                        // Same Label type both states; see modernTabView.
                        Label(showTabLabels ? tab.title : "", systemImage: tab.systemImage)
                    }
                    .tag(tab)
            }
            tabContent(.search)
                .environment(\.tabBarVisibility, tabBarVisibility(for: .search))
                .tabItem {
                    Label(showTabLabels ? BottomTab.search.title : "", systemImage: BottomTab.search.systemImage)
                }
                .tag(BottomTab.search)
        }
        .background(
            TabBarLabelSync(
                showLabels: showTabLabels,
                titles: visibleTabs.map(\.title) + [BottomTab.search.title]
            )
        )
        .tint(.red)
        .onChange(of: visibleTabs) { _, tabs in
            if selectedTab != .search && !tabs.contains(selectedTab) { selectedTab = .home }
        }
    }

    private func handleDeepLink(_ url: URL) {
        if let videoCode = DeepLinkParser.videoCode(from: url) {
            deepLinkedVideo = DeepLinkedVideo(videoCode: videoCode)
            return
        }

        if let keyword = DeepLinkParser.searchKeyword(from: url) {
            openSearch(keyword: keyword)
        }
    }

    private func openSearch(keyword: String) {
        // Search is the fixed separate button, always available.
        searchState.launchRequest = SearchLaunchRequest(sectionKey: "keyword", sectionTitle: keyword, keyword: keyword)
        searchState.keyword = keyword
        selectedTab = .search
        searchState.activationRequest = UUID()
    }
}

private struct DeepLinkedVideo: Identifiable {
    let videoCode: String

    var id: String { videoCode }
}

private enum DeepLinkParser {
    static func videoCode(from url: URL) -> String? {
        if let queryVideoCode = URLComponents(url: url, resolvingAgainstBaseURL: false)?
            .queryItems?
            .first(where: { $0.name == "v" || $0.name == "video" || $0.name == "videoCode" })?
            .value?
            .trimmedNonEmpty {
            return queryVideoCode
        }

        let pathParts = url.pathComponents.filter { $0 != "/" }
        if let markerIndex = pathParts.firstIndex(where: { ["watch", "videos", "video"].contains($0.lowercased()) }),
           pathParts.indices.contains(markerIndex + 1) {
            return pathParts[markerIndex + 1].trimmedNonEmpty
        }

        if ["han1me", "hanimeviewer"].contains(url.scheme?.lowercased() ?? ""),
           let host = url.host?.trimmedNonEmpty {
            if host.allSatisfy({ $0.isNumber }) {
                return host
            }
            if ["watch", "videos", "video"].contains(host.lowercased()) {
                return pathParts.first?.trimmedNonEmpty
            }
        }

        return nil
    }

    static func searchKeyword(from url: URL) -> String? {
        URLComponents(url: url, resolvingAgainstBaseURL: false)?
            .queryItems?
            .first(where: { $0.name == "q" || $0.name == "keyword" || $0.name == "search" })?
            .value?
            .trimmedNonEmpty
    }
}

private extension String {
    var trimmedNonEmpty: String? {
        let trimmed = trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }
}

/// Keeps the UIKit tab bar items in sync with the 底栏文字显示 toggle the
/// moment it flips, without rebuilding the TabView (an `.id()` reset
/// would tear down every tab's navigation stack, including the settings
/// page the toggle lives on). SwiftUI alone does not reliably refresh
/// tab item titles in place, so after each SwiftUI update this nils or
/// restores the UITabBarItem titles directly; a nil title also lets the
/// system center the icon vertically instead of reserving title space.
private struct TabBarLabelSync: UIViewControllerRepresentable {
    let showLabels: Bool
    let titles: [String]

    final class Coordinator {
        /// Bumped on every update so delayed re-asserts from an older
        /// toggle state can never overwrite a newer one.
        var generation = 0
    }

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeUIViewController(context: Context) -> UIViewController {
        UIViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {
        context.coordinator.generation += 1
        let generation = context.coordinator.generation
        let coordinator = context.coordinator
        let showLabels = showLabels
        let titles = titles
        // Re-assert a few times instead of firing once: the first pass
        // runs after the current SwiftUI update cycle so the tab bar
        // items reflect the latest tab order/visibility first, and the
        // later passes cover the tab bar not being findable yet (or its
        // item count still settling) and SwiftUI re-syncing item titles
        // from the labels after our nil was applied, which would put
        // the text back or leave an empty title reserving space so the
        // icon stops centering. Turning labels off is the fragile
        // direction on device; turning them back on restores the
        // titles the same way.
        for delay in [0.0, 0.15, 0.4] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak uiViewController] in
                guard coordinator.generation == generation,
                      let uiViewController else { return }
                Self.apply(showLabels: showLabels, titles: titles, from: uiViewController)
            }
        }
    }

    private static func apply(showLabels: Bool, titles: [String], from viewController: UIViewController) {
        guard let tabBar = findTabBar(from: viewController),
              let items = tabBar.items,
              items.count >= titles.count else { return }
        // Titles cover the main capsule only; the trailing search
        // item (when present) keeps its system title untouched.
        for (item, title) in zip(items, titles) {
            item.title = showLabels ? title : nil
        }
    }

    private static func findTabBar(from viewController: UIViewController) -> UITabBar? {
        var node: UIViewController? = viewController
        while let current = node {
            if let tabBarController = current as? UITabBarController {
                return tabBarController.tabBar
            }
            if let tabBarController = current.tabBarController {
                return tabBarController.tabBar
            }
            node = current.parent
        }
        // Fallback: search down from the window root.
        guard let root = viewController.view.window?.rootViewController else { return nil }
        var queue = [root]
        var index = 0
        while index < queue.count {
            let current = queue[index]
            index += 1
            if let tabBarController = current as? UITabBarController {
                return tabBarController.tabBar
            }
            queue.append(contentsOf: current.children)
            if let presented = current.presentedViewController {
                queue.append(presented)
            }
        }
        return nil
    }
}

/// Tab bar controller that reports layout passes so the
/// coordinator can tell when the system has minimized the bar
/// (no public minimized-state API): minimizing shrinks the
/// bottom safe-area inset the bar reserves.
@available(iOS 26.0, *)
private final class MinimizingTabBarController: UITabBarController {
    var onLayout: (() -> Void)?
    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        onLayout?()
    }
}

/// Aidoku-structure tab container: a real UITabBarController whose
/// main tabs are fixed-placement UITabs (ordered/visibility/labels
/// driven from settings) and whose trailing tab is a UISearchTab
/// with automaticallyActivatesSearch. The system detaches the
/// search tab into its own round glass button, morphs it into the
/// search field above the keyboard on tap, shrinks the field into
/// the bottom bar (left pill + field + close) when the keyboard
/// resigns on confirm, minimizes on results scroll-down and
/// restores the full bar on cancel — all system animation, no
/// custom drawing. Each tab hosts its SwiftUI content (with its
/// own NavigationStack) inside a navigation controller whose bar
/// stays hidden, mirroring how the search page carries its
/// UISearchController on its navigation item.
@available(iOS 26.0, *)
private struct UIKitTabBarContainer: UIViewControllerRepresentable {
    /// Bumped on every site switch. The coordinator caches tab
    /// hosting controllers; without this it kept serving the
    /// previous site's root views after a switch (menu check
    /// on the new site, old site's data — or a torn-down white
    /// screen when the switch tore the presenting host).
    let contentGeneration: UUID
    let visibleTabs: [BottomTab]
    let showLabels: Bool
    let selectedTab: BottomTab
    let interfaceStyle: UIUserInterfaceStyle
    let searchState: SearchFieldState
    let visibilityControllers: [BottomTab: TabBarVisibilityController]
    let onSelect: (BottomTab) -> Void
    let makeContent: (BottomTab) -> AnyView

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeUIViewController(context: Context) -> UITabBarController {
        context.coordinator.update(with: self)
        return context.coordinator.tabBarController
    }

    func updateUIViewController(_ uiViewController: UITabBarController, context: Context) {
        context.coordinator.update(with: self)
    }

    final class Coordinator: NSObject, UITabBarControllerDelegate, UISearchBarDelegate {
        let tabBarController = MinimizingTabBarController()
        private var tabsByTab: [BottomTab: UITab] = [:]
        private var viewControllersByTab: [BottomTab: UIViewController] = [:]
        private var searchController: UISearchController?
        private var currentSelected: BottomTab = .home
        private var onSelect: ((BottomTab) -> Void)?
        private var makeContent: ((BottomTab) -> AnyView)?
        private var searchState: SearchFieldState?
        private var visibilityControllers: [BottomTab: TabBarVisibilityController] = [:]
        private var lastActivationRequest: UUID?
        /// Last selectedTab value seen from SwiftUI. Selection is
        /// only pushed into UIKit when this changes (a programmatic
        /// switch); re-applying it on every update stomped the
        /// user's own tab tap whenever typing/submitting in search
        /// re-rendered the app, bouncing back to the home tab as
        /// soon as the keyboard resigned.
        private var lastContainerSelectedTab: BottomTab?
        private var labelSyncGeneration = 0
        private var lastSyncedLabels: Bool?
        private var lastSyncedTitles: [String] = []
        private var didConfigure = false
        private var lastContentGeneration: UUID?
        /// Expanded bottom safe-area inset baseline; a drop of
        /// more than a few points means the bar minimized.
        private var expandedBottomInset: CGFloat = 0
        private var searchButtonHiddenForMinimize = false

        func update(with container: UIKitTabBarContainer) {
            onSelect = container.onSelect
            makeContent = container.makeContent
            searchState = container.searchState
            visibilityControllers = container.visibilityControllers
            if lastContentGeneration != container.contentGeneration {
                let isFirst = lastContentGeneration == nil
                lastContentGeneration = container.contentGeneration
                if !isFirst {
                    // Site switch: drop every cached tab hosting
                    // controller so tabs rebuild from the new
                    // makeContent (new site environment) instead
                    // of rendering the previous site.
                    tabsByTab.removeAll()
                    viewControllersByTab.removeAll()
                    searchController = nil
                    lastContainerSelectedTab = nil
                    currentSelected = container.selectedTab
                    // In-place tab swap must not inherit a hidden /
                    // faded / minimized bar from the old site.
                    tabBarController.tabBar.isHidden = false
                    tabBarController.tabBar.alpha = 1
                    tabBarController.tabBarMinimizeBehavior = .never
                    searchButtonHiddenForMinimize = false
                    expandedBottomInset = 0
                }
            }
            tabBarController.view.backgroundColor = .systemBackground
            if !didConfigure {
                didConfigure = true
                tabBarController.delegate = self
                tabBarController.mode = .tabBar
                tabBarController.tabBar.tintColor = .systemRed
                lastActivationRequest = container.searchState.activationRequest
                tabBarController.onLayout = { [weak self] in
                    self?.syncSearchButtonWithMinimize()
                }
            }
            tabBarController.overrideUserInterfaceStyle = container.interfaceStyle

            // Tab-bar hide/show requests from pushed pages drive the
            // real UIKit tab bar (the SwiftUI toolbar binding alone
            // cannot reach it from inside a hosting controller).
            for (tab, controller) in visibilityControllers {
                controller.onVisibilityChange = { [weak self] _, animated in
                    guard let self, self.currentSelected == tab else { return }
                    self.applyTabBarVisibility(animated: animated)
                }
            }

            let desiredTabs = container.visibleTabs.map { tabObject(for: $0) }
                + [tabObject(for: .search)]
            let currentTabs = tabBarController.tabs
            if currentTabs.count != desiredTabs.count
                || zip(currentTabs, desiredTabs).contains(where: { pair in pair.0 !== pair.1 }) {
                tabBarController.tabs = desiredTabs
            }
            for tab in container.visibleTabs {
                tabsByTab[tab]?.title = container.showLabels ? tab.title : ""
            }
            // Fallback: a container with no selected tab renders
            // blank; pin home (or the first tab) and force a
            // layout pass after this update settles.
            if tabBarController.selectedTab == nil {
                tabBarController.selectedTab = tabsByTab[.home] ?? desiredTabs.first
                if currentSelected != .home, tabsByTab[.home] != nil {
                    currentSelected = .home
                }
            }
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.tabBarController.view.setNeedsLayout()
                self.tabBarController.view.layoutIfNeeded()
            }

            // Only a changed SwiftUI selection is programmatic
            // (deep link, author search, site switch); an unchanged
            // one must not override the tab the user just tapped.
            if container.selectedTab != lastContainerSelectedTab {
                lastContainerSelectedTab = container.selectedTab
                currentSelected = container.selectedTab
                if let target = tabsByTab[container.selectedTab],
                   tabBarController.selectedTab !== target {
                    tabBarController.selectedTab = target
                }
            }
            // iOS 26: scrolling down shrinks the bar on every
            // tab (like search results), scrolling up expands.
            tabBarController.tabBarMinimizeBehavior = .onScrollDown
            applyTabBarVisibility(animated: false)
            syncSearchText()
            syncItemTitles(showLabels: container.showLabels,
                           titles: container.visibleTabs.map(\.title))

            if container.searchState.activationRequest != lastActivationRequest {
                lastActivationRequest = container.searchState.activationRequest
                DispatchQueue.main.async { [weak self] in
                    self?.activateSearch()
                }
            }
        }

        // MARK: Tab construction

        private func tabObject(for tab: BottomTab) -> UITab {
            if let existing = tabsByTab[tab] { return existing }
            _ = viewController(for: tab)
            let uiTab: UITab
            if tab == .search {
                let searchTab = UISearchTab { [weak self] _ in
                    self?.viewController(for: .search) ?? UIViewController()
                }
                // Tap on the detached round button morphs it into
                // the field above the keyboard, system-animated.
                searchTab.automaticallyActivatesSearch = true
                // Detached magnifier button on the right while
                // the bar is expanded; hidden only while the
                // bar is minimized (syncSearchButtonWithMinimize).
                searchTab.preferredPlacement = .automatic
                searchTab.allowsHiding = true
                uiTab = searchTab
            } else {
                let mainTab = UITab(
                    title: tab.title,
                    image: UIImage(systemName: tab.systemImage),
                    identifier: tab.rawValue
                ) { [weak self] _ in
                    self?.viewController(for: tab) ?? UIViewController()
                }
                mainTab.preferredPlacement = .fixed
                mainTab.allowsHiding = false
                uiTab = mainTab
            }
            tabsByTab[tab] = uiTab
            return uiTab
        }

        private func viewController(for tab: BottomTab) -> UIViewController {
            if let existing = viewControllersByTab[tab] { return existing }
            let hosting = UIHostingController(
                rootView: makeContent?(tab) ?? AnyView(EmptyView())
            )
            hosting.view.backgroundColor = .systemBackground
            if tab == .search {
                let controller = UISearchController(searchResultsController: nil)
                controller.obscuresBackgroundDuringPresentation = false
                controller.hidesNavigationBarDuringPresentation = true
                controller.searchBar.delegate = self
                controller.searchBar.placeholder = "搜索影片、标签或作者"
                controller.searchBar.returnKeyType = .search
                controller.searchBar.searchTextField.enablesReturnKeyAutomatically = false
                searchController = controller
                hosting.navigationItem.searchController = controller
                hosting.navigationItem.preferredSearchBarPlacement = .stacked
                hosting.navigationItem.hidesSearchBarWhenScrolling = false
                hosting.definesPresentationContext = true
            }
            let navigation = UINavigationController(rootViewController: hosting)
            navigation.setNavigationBarHidden(true, animated: false)
            navigation.view.backgroundColor = .systemBackground
            viewControllersByTab[tab] = navigation
            return navigation
        }

        /// Magnifier shows with the expanded bar and hides
        /// while minimized. UIKit exposes no minimized flag,
        /// so compare the bottom safe-area inset against the
        /// expanded baseline seen so far. Never toggle while
        /// search itself is selected/active (its field lives
        /// in the bar then) or while the bar is hidden by a
        /// pushed page.
        private func syncSearchButtonWithMinimize() {
            guard let searchTab = tabsByTab[.search] else { return }
            let inset = tabBarController.view.safeAreaInsets.bottom
            if inset > expandedBottomInset {
                expandedBottomInset = inset
            }
            guard currentSelected != .search,
                  searchController?.isActive != true,
                  !tabBarController.tabBar.isHidden,
                  expandedBottomInset > 0 else {
                if searchButtonHiddenForMinimize {
                    searchButtonHiddenForMinimize = false
                    searchTab.isHidden = false
                }
                return
            }
            let minimized = inset < expandedBottomInset - 8
            guard minimized != searchButtonHiddenForMinimize else { return }
            searchButtonHiddenForMinimize = minimized
            // UITab.Placement has no .hidden case (automatic/
            // default/optional/movable/pinned/fixed/sidebarOnly);
            // visibility itself is UITab.isHidden.
            searchTab.isHidden = minimized
        }

        // MARK: Selection

        // With the UITab API the selection callback is
        // didSelectTab (iOS 18+); the legacy didSelect
        // viewController callback is not delivered, which left
        // SwiftUI's selectedTab stuck on home while the user was
        // in search. Aidoku hooks didSelectTab the same way.
        func tabBarController(
            _ tabBarController: UITabBarController,
            didSelectTab selectedTab: UITab,
            previousTab: UITab?
        ) {
            guard let tab = tabsByTab.first(where: { $0.value === selectedTab })?.key
            else { return }
            handleSelection(tab, reselected: previousTab === selectedTab)
        }

        func tabBarController(
            _ tabBarController: UITabBarController,
            didSelect viewController: UIViewController
        ) {
            guard let tab = viewControllersByTab.first(where: { $0.value === viewController })?.key
            else { return }
            handleSelection(tab, reselected: tab == currentSelected)
        }

        private func handleSelection(_ tab: BottomTab, reselected: Bool) {
            currentSelected = tab
            tabBarController.tabBarMinimizeBehavior = .onScrollDown
            applyTabBarVisibility(animated: false)
            onSelect?(tab)
            guard reselected else { return }
            if tab == .search {
                // Re-tapping the detached button after cancelling
                // expands the field again.
                if searchController?.isActive != true {
                    activateSearch()
                }
            } else {
                popToRoot(tab)
            }
        }

        private func popToRoot(_ tab: BottomTab) {
            guard let root = viewControllersByTab[tab] else { return }
            // The SwiftUI NavigationStack's own navigation
            // controller is nested inside the hosting controller;
            // the outer wrapper (single child) is skipped.
            var queue = root.children
            var index = 0
            while index < queue.count {
                let current = queue[index]
                index += 1
                if let navigation = current as? UINavigationController,
                   navigation.viewControllers.count > 1 {
                    navigation.popToRootViewController(animated: true)
                    return
                }
                queue.append(contentsOf: current.children)
            }
        }

        // MARK: Search

        private func activateSearch() {
            guard currentSelected == .search,
                  let searchController,
                  !searchController.isActive else { return }
            searchController.isActive = true
            DispatchQueue.main.async {
                searchController.searchBar.becomeFirstResponder()
            }
        }

        private func syncSearchText() {
            guard let searchController, let searchState else { return }
            // Never write the field while an IME composition
            // (Chinese pinyin marked text) is in progress:
            // assigning searchBar.text cancels the composition
            // and the candidate bar flashes away leaving the
            // raw letters. Programmatic keyword changes only
            // arrive when not composing.
            guard searchController.searchBar.searchTextField.markedTextRange == nil
            else { return }
            if searchController.searchBar.text != searchState.keyword {
                searchController.searchBar.text = searchState.keyword
            }
        }

        /// Editing/submitting only happens on the search tab; pin
        /// the selection there so resigning the keyboard can never
        /// reveal a stale tab underneath the search presentation.
        private func syncSearchSelection() {
            if currentSelected != .search {
                currentSelected = .search
                tabBarController.tabBarMinimizeBehavior = .onScrollDown
                onSelect?(.search)
            }
            if let target = tabsByTab[.search],
               tabBarController.selectedTab !== target {
                tabBarController.selectedTab = target
            }
        }

        func searchBarTextDidBeginEditing(_ searchBar: UISearchBar) {
            syncSearchSelection()
        }

        func searchBar(_ searchBar: UISearchBar, textDidChange searchText: String) {
            // While composing (pinyin marked text), writing the
            // @Published keyword re-renders the whole app and
            // the container update writes back into the search
            // field, cancelling the composition — candidates
            // flash and vanish, leaving English letters. Only
            // committed text syncs; picking a candidate fires
            // textDidChange again with no marked range.
            guard searchBar.searchTextField.markedTextRange == nil else { return }
            if searchState?.keyword != searchText {
                searchState?.keyword = searchText
            }
        }

        func searchBarSearchButtonClicked(_ searchBar: UISearchBar) {
            let trimmed = (searchBar.text ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { return }
            searchState?.keyword = trimmed
            syncSearchSelection()
            searchState?.launchRequest = SearchLaunchRequest(
                sectionKey: "keyword",
                sectionTitle: trimmed,
                keyword: trimmed
            )
            // Confirming resigns the keyboard while the search
            // stays active, so the field shrinks into the bottom
            // bar and the search page shows results (Aidoku
            // behavior); never deactivate or switch tabs here.
            searchBar.resignFirstResponder()
        }

        func searchBarCancelButtonClicked(_ searchBar: UISearchBar) {
            // The system X deactivates search and restores the
            // full bar; keyword and results stay for re-entry.
            searchBar.resignFirstResponder()
        }

        // MARK: Tab bar visibility / labels

        private func applyTabBarVisibility(animated: Bool) {
            let hidden = visibilityControllers[currentSelected]?.visibility == .hidden
            let tabBar = tabBarController.tabBar
            guard tabBar.isHidden != hidden else { return }
            if hidden {
                if animated {
                    UIView.animate(withDuration: 0.25, animations: {
                        tabBar.alpha = 0
                    }, completion: { _ in
                        tabBar.isHidden = true
                        tabBar.alpha = 1
                    })
                } else {
                    tabBar.isHidden = true
                }
            } else {
                tabBar.isHidden = false
                if animated {
                    tabBar.alpha = 0
                    UIView.animate(withDuration: 0.3) {
                        tabBar.alpha = 1
                    }
                }
            }
        }

        /// Icon-only mode: nil item titles let the system center
        /// the icons vertically (an empty UITab title still
        /// reserves title space). Main capsule items only; the
        /// detached search button keeps its system item.
        private func syncItemTitles(showLabels: Bool, titles: [String]) {
            // Only on actual change: re-assigning tab item
            // titles on every container update (e.g. each
            // search keystroke) churns the tab bar under the
            // active search presentation.
            if lastSyncedLabels == showLabels, lastSyncedTitles == titles,
               let items = tabBarController.tabBar.items,
               items.count >= titles.count,
               zip(items, titles).allSatisfy({ pair in
                   pair.0.title == (showLabels ? pair.1 : nil)
               }) {
                return
            }
            lastSyncedLabels = showLabels
            lastSyncedTitles = titles
            labelSyncGeneration += 1
            let generation = labelSyncGeneration
            for delay in [0.0, 0.15, 0.4] {
                DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
                    guard let self, self.labelSyncGeneration == generation,
                          let items = self.tabBarController.tabBar.items,
                          items.count >= titles.count else { return }
                    for (item, title) in zip(items, titles) {
                        item.title = showLabels ? title : nil
                    }
                }
            }
        }
    }
}


/// Keep-alive for recent sites' shared environments: switching back
/// to one of the last three sites reuses its environment (HTTP
/// client, repositories, session store) instead of rebuilding it.
/// Keyed by site + resolved base/home URL, so a domain or mirror
/// change builds a fresh environment rather than reusing the old
/// domain's. Prefetch environments are built uncached so warming
/// the other seven sites never evicts a recently used one.
final class SiteEnvironmentCache: @unchecked Sendable {
    static let shared = SiteEnvironmentCache()

    private static let limit = 3
    private let lock = NSLock()
    private var environments: [String: SharedAppEnvironment] = [:]
    private var recency: [String] = []

    private func key(for site: AppSite) -> String {
        "\(site.rawValue)|\(AppDomain.baseURL(for: site))|\(AppDomain.homeURL(for: site))"
    }

    func environment(for site: AppSite) -> SharedAppEnvironment {
        let key = key(for: site)
        lock.lock()
        defer { lock.unlock() }
        if let cached = environments[key] {
            touch(key)
            return cached
        }
        let created = Self.makeEnvironment(for: site)
        environments[key] = created
        touch(key)
        return created
    }

    func prefetchEnvironment(for site: AppSite) -> SharedAppEnvironment {
        // Reuse a kept-alive environment when one exists; otherwise
        // build a throwaway so prefetch does not churn the cache.
        lock.lock()
        let cached = environments[key(for: site)]
        lock.unlock()
        if let cached {
            return cached
        }
        return Self.makeEnvironment(for: site)
    }

    private func touch(_ key: String) {
        recency.removeAll { $0 == key }
        recency.append(key)
        while recency.count > Self.limit {
            environments.removeValue(forKey: recency.removeFirst())
        }
    }

    private static func makeEnvironment(for site: AppSite) -> SharedAppEnvironment {
        SharedAppEnvironment(
            driverFactory: DatabaseDriverFactory(),
            preferencesStorage: IosPreferencesStorage(),
            baseUrl: AppDomain.baseURL(for: site),
            homeUrl: AppDomain.homeURL(for: site),
            siteIdRawValue: site.rawValue
        )
    }
}
