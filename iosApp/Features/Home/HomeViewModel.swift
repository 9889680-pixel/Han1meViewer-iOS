import Combine
import Foundation
import Han1meShared
import Nuke

private struct HomeLoadTimeout: Error {}

private struct HomeLoadEmpty: LocalizedError {
    var errorDescription: String? { "首页没有返回任何栏目，请重试或切换站点。" }
}

/// Resume-once race box: the first of work / timeout / cancellation
/// wins and the caller proceeds immediately. Unlike a task group —
/// which waits for every child even after cancelling, so a load
/// that ignores cancellation (stalled Kotlin/Ktor request, parked
/// Cloudflare waiter) held the home on its loading state past the
/// timeout indefinitely — a hung child here is simply abandoned
/// (its late result is dropped by the generation guard).
final class AsyncRaceBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<T, Error>?
    private var result: Result<T, Error>?

    func resume(with result: Result<T, Error>) {
        lock.lock()
        if self.result != nil {
            lock.unlock()
            return
        }
        self.result = result
        let continuation = self.continuation
        self.continuation = nil
        lock.unlock()
        continuation?.resume(with: result)
    }

    func value() async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            lock.lock()
            if let result {
                lock.unlock()
                continuation.resume(with: result)
            } else {
                self.continuation = continuation
                lock.unlock()
            }
        }
    }
}

@MainActor
final class HomeViewModel: ObservableObject {
    enum State {
        case idle
        case loading
        case loaded(HomeScreenSnapshot)
        case failed(message: String, isIPBlocked: Bool)
    }

    @Published private(set) var state: State = .idle
    /// Bumped on every successful home load so lazy category shelves
    /// rebuild (and retry failed/empty loads) after a refresh instead
    /// of keeping their previous blank state under the same identity.
    @Published private(set) var loadCount = 0

    private let homeFeature: HomeFeature
    private let site: AppSite
    /// True only for the site the app launched into: if its first
    /// home load fails with no cached snapshot to show, fall back
    /// to a known-good site instead of booting into a dead home.
    /// A manual switch never auto-falls-back; it shows the error
    /// state with retry / switch entries.
    private let isLaunchSite: Bool
    private var didLaunchFallback = false
    private let imagePrefetcher = ImagePrefetcher(destination: .memoryCache)
    private var loadTask: Task<Void, Never>?
    private var trailerTask: Task<Void, Never>?
    private var loadGeneration = 0
    private var didStartInitialRefresh = false

    init(
        homeFeature: HomeFeature,
        site: AppSite = AppDomain.currentSite,
        isLaunchSite: Bool = false
    ) {
        self.homeFeature = homeFeature
        self.site = site
        self.isLaunchSite = isLaunchSite
        // Memory snapshot only in init: decoding the persisted
        // snapshot synchronously here blocked the first frame
        // (bloated UserDefaults blobs made boot white for 10s+).
        // loadIfNeeded loads the persisted snapshot in the
        // background and renders it when it lands.
        if let cached = HomeSnapshotCache.shared.memorySnapshot(for: site),
           cached.hasContent {
            state = .loaded(cached)
        }
    }

    deinit {
        loadTask?.cancel()
        trailerTask?.cancel()
        imagePrefetcher.stopPrefetching()
    }

    func loadIfNeeded() {
        switch state {
        case .idle:
            didStartInitialRefresh = true
            state = .loading
            let generation = beginLoad()
            let site = self.site
            HomeSnapshotCache.shared.loadPersisted(for: site) { [weak self] cached in
                guard let self, generation == self.loadGeneration,
                      AppDomain.currentSite == site else { return }
                if let cached, cached.hasContent {
                    self.state = .loaded(cached)
                    if !HomeSnapshotCache.shared.isFresh(for: site) {
                        self.loadTask = Task { [weak self] in
                            await self?.loadHome(generation: generation)
                        }
                    }
                } else {
                    self.loadTask = Task { [weak self] in
                        await self?.loadHome(generation: generation)
                    }
                }
            }
        case .failed:
            didStartInitialRefresh = true
            load()
        case .loading:
            return
        case .loaded:
            // Cached snapshot already on screen: refresh behind it
            // once per appearance instance, never blanking to a
            // spinner. Fresh snapshots (just prefetched / loaded)
            // skip the redundant request.
            guard !didStartInitialRefresh else { return }
            didStartInitialRefresh = true
            guard !HomeSnapshotCache.shared.isFresh(for: site) else { return }
            let generation = beginLoad()
            loadTask = Task { [weak self] in
                await self?.loadHome(generation: generation)
            }
        }
    }

    func load() {
        let generation = beginLoad()
        if case .loaded = state {
            // Keep the cached home visible while retrying behind it.
        } else {
            state = .loading
        }
        loadTask = Task { [weak self] in
            await self?.loadHome(generation: generation)
        }
    }

    func refresh() async {
        let generation = beginLoad()
        await loadHome(generation: generation)
    }

    private func beginLoad() -> Int {
        loadTask?.cancel()
        trailerTask?.cancel()
        loadGeneration += 1
        return loadGeneration
    }

    /// Overall home-load bound. Per-request timeouts do not cover
    /// domain/token rotation or a stalled Cloudflare retry, so the
    /// load races this deadline and lands on loaded or failed —
    /// never an endless spinner. While a Cloudflare verification
    /// sheet is up the deadline stretches (the user is actively
    /// unblocking the load), capped so a parked waiter still ends.
    private static let loadTimeoutSeconds: UInt64 = 60
    private static let loadTimeoutCapSeconds: UInt64 = 90

    private func loadHomeWithTimeout() async throws -> HomeFeedSnapshot {
        let homeFeature = self.homeFeature
        let box = AsyncRaceBox<HomeFeedSnapshot>()
        let work = Task { @MainActor in
            do {
                // No auto-presented Cloudflare sheet from the home
                // load: a challenge sheet presented during boot /
                // site-switch tree rebuild can cover the whole
                // screen blank (pure white, no tab bar, restart
                // re-enters and re-presents). A CF-blocked home
                // lands on the failed state instead, which carries
                // the manual verify button and the switch menu.
                let snapshot = try await homeFeature.loadHome()
                box.resume(with: .success(snapshot))
            } catch {
                box.resume(with: .failure(error))
            }
        }
        let timer = Task {
            var waited: UInt64 = 0
            while waited < Self.loadTimeoutSeconds
                || (waited < Self.loadTimeoutCapSeconds
                    && CloudflareRetryCenter.hasPendingReads) {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                if Task.isCancelled { return }
                waited += 1
            }
            box.resume(with: .failure(HomeLoadTimeout()))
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

    private func loadHome(generation: Int) async {
        do {
            let snapshot = try await loadHomeWithTimeout()
            // Late result for a site the user already switched
            // away from: discard it instead of rendering or
            // caching another site's home under this one.
            guard !Task.isCancelled, generation == loadGeneration,
                  AppDomain.currentSite == site else { return }
            let home = HomeScreenSnapshot(snapshot, isAVSite: site != .hanime1, site: site)
            // Entry-only sections (lazy category shelves with no
            // videos yet) are not content: a home with no section
            // carrying videos is a parse/rotation failure, not a
            // page. Surface the error state instead of a blank
            // loaded scroll view, and never cache it.
            guard home.hasContent else { throw HomeLoadEmpty() }
            HomeSnapshotCache.shared.store(home, for: site)
            // Pending marker clears in HomeView once this state
            // is actually on screen, not when the load returns.
            loadCount += 1
            state = .loaded(home)
            prefetchInitialCovers(for: home)
            if !AppDomain.isAVSite, !home.sections.contains(where: { $0.key == Self.trailerKey }) {
                startTrailerLoad(generation: generation)
            }
        } catch is CancellationError {
            // Never park on .idle: the view renders it as a spinner
            // with no retry. A cancelled current load lands on the
            // failed state (retry button / reload on reappear) —
            // unless a cached snapshot is already on screen, which
            // stays up instead of being replaced by an error page.
            if generation == loadGeneration, case .loading = state {
                state = .failed(message: "加载已取消，请重试。", isIPBlocked: false)
            }
            return
        } catch is HomeLoadTimeout {
            guard generation == loadGeneration else { return }
            if case .loaded = state { return }
            if launchFallbackIfNeeded() { return }
            AppDomain.clearLaunchHomePending(for: site)
            state = .failed(message: "首页加载超时，请重试或切换站点。", isIPBlocked: false)
        } catch {
            guard !Task.isCancelled, generation == loadGeneration else { return }
            // Background refresh failure keeps the cached home; only
            // a load with nothing on screen surfaces the error (and
            // the Cloudflare verification entry that comes with it).
            if case .loaded = state { return }
            if launchFallbackIfNeeded() { return }
            AppDomain.clearLaunchHomePending(for: site)
            state = .failed(
                message: ErrorMessage.userFriendly(error),
                isIPBlocked: DomainErrorCode.isIPBlocked(error)
            )
        }
    }

    /// Launch site's first home load failed with nothing cached:
    /// switch once to a known-good site rather than leaving the
    /// app on a dead home every launch. The fallback load is a
    /// manual-switch load (isLaunchSite false there), so if it
    /// also fails it shows its error state instead of ping-ponging.
    private func launchFallbackIfNeeded() -> Bool {
        guard isLaunchSite, !didLaunchFallback,
              AppDomain.currentSite == site,
              let fallback = AppDomain.fallbackSite(excluding: site) else {
            return false
        }
        didLaunchFallback = true
        AppDomain.clearLaunchHomePending(for: site)
        AppDomain.applySite(fallback)
        return true
    }

    private static let trailerKey = "newAnimeTrailer"

    private static var trailersHidden: Bool {
        let hidden = UserDefaults.standard.string(forKey: HomeSectionStorage.current.hiddenKey) ?? "aiGenerated"
        return hidden.split(separator: ",").contains(Substring(trailerKey))
    }

    private func prefetchInitialCovers(for home: HomeScreenSnapshot) {
        var requests: [ImageRequest] = []
        for banner in home.banners.prefix(3) {
            if let bannerUrl = banner.imageUrl.flatMap(URL.init(string:)) {
                requests.append(RemoteImageRequestFactory.request(url: bannerUrl, resizeWidth: 440))
            }
        }
        let defaultCoverWidth = VideoCardLayoutMetrics.defaultHomeCoverWidth
        for section in home.sections.prefix(3) {
            for video in section.videos.prefix(6) {
                if let url = video.coverUrl.flatMap(URL.init(string:)) {
                    requests.append(RemoteImageRequestFactory.request(url: url, resizeWidth: defaultCoverWidth))
                }
            }
        }
        guard !requests.isEmpty else { return }
        imagePrefetcher.startPrefetching(with: requests)
    }

    private func startTrailerLoad(generation: Int) {
        let homeFeature = self.homeFeature
        trailerTask = Task { [weak self, homeFeature] in
            // A hidden rail costs no search request. If the user unhides it in
            // Settings, finish this phase without requiring a homepage refresh.
            let changes = NotificationCenter.default.notifications(named: UserDefaults.didChangeNotification)
            if Self.trailersHidden {
                for await _ in changes {
                    if Task.isCancelled { return }
                    if !Self.trailersHidden { break }
                }
            }
            guard !Task.isCancelled, let trailer = try? await homeFeature.loadTrailers() else { return }
            guard !Task.isCancelled, let self, generation == self.loadGeneration,
                  AppDomain.currentSite == self.site,
                  case .loaded(var home) = self.state, let row = HomeSectionRow(trailer) else { return }
            home.sections.append(row)
            HomeSnapshotCache.shared.store(home, for: self.site)
            self.state = .loaded(home)
        }
    }
}

struct HomeScreenSnapshot: Equatable, Codable {
    let banners: [HomeBannerRow]
    var sections: [HomeSectionRow]
    /// Owning site raw value, recorded at creation so the cache
    /// can reject a snapshot that landed under another site's
    /// key. Optional only so pre-existing persisted snapshots
    /// still decode — those are evicted on read, never rendered.
    var siteRawValue: String?

    /// Real content = at least one section carrying videos.
    /// Entry-only sections (lazy shelves) alone render blank.
    var hasContent: Bool {
        sections.contains { !$0.videos.isEmpty }
    }

    init(_ snapshot: HomeFeedSnapshot, isAVSite: Bool = AppDomain.isAVSite, site: AppSite = AppDomain.currentSite) {
        siteRawValue = site.rawValue
        banners = (0..<Int(snapshot.bannerCount())).compactMap { index in
            guard let banner = snapshot.bannerAt(index: Int32(index)) else { return nil }
            return HomeBannerRow(
                title: banner.title,
                description: banner.subtitle,
                imageUrl: banner.imageUrl,
                videoCode: banner.videoCode
            )
        }

        let sectionCount = Int(snapshot.homeSectionCount())
        var seenKeys = Set<String>()
        sections = (0..<sectionCount).compactMap { sectionIndex -> HomeSectionRow? in
            guard let section = snapshot.homeSectionAt(index: Int32(sectionIndex)) else {
                return nil
            }

            guard let row = HomeSectionRow(section, isAVSite: isAVSite), seenKeys.insert(row.key).inserted else {
                return nil
            }
            return row
        }
    }
}

struct HomeBannerRow: Identifiable, Equatable, Codable {
    var id: String { videoCode ?? imageUrl ?? title }
    let title: String
    let description: String?
    let imageUrl: String?
    let videoCode: String?

    var canOpenVideo: Bool {
        videoCode?.isEmpty == false
    }
}

struct HomeSectionRow: Identifiable, Equatable, Codable {
    let key: String
    let title: String
    let videos: [HomeVideoRow]

    var id: String { key }

    init?(_ snapshot: HomeSectionSnapshot, isAVSite: Bool = AppDomain.isAVSite) {
        key = snapshot.key
        title = Self.localizedTitle(for: snapshot.key, isAVSite: isAVSite)
        // Dedupe by video code: duplicate Identifiable ids in a
        // ForEach rail are undefined SwiftUI behaviour.
        var seenCodes = Set<String>()
        videos = (0..<Int(snapshot.videoCount())).compactMap { index in
            guard let video = snapshot.videoAt(index: Int32(index)),
                  seenCodes.insert(video.videoCode).inserted else { return nil }
            return HomeVideoRow(
                videoCode: video.videoCode,
                title: video.title,
                coverUrl: video.coverUrl,
                duration: video.duration,
                views: video.views,
                uploadTime: video.uploadTime,
                artist: video.artist,
                reviews: video.reviews
            )
        }
        guard !videos.isEmpty || key.contains("|") else { return nil }
    }

    static func localizedTitle(for key: String, isAVSite: Bool = AppDomain.isAVSite) -> String {
        if isAVSite {
            switch key {
            case "ecchiAnime":
                return String(localized: "home.section.av.latest_av")
            case "shortEpisodeAnime":
                return String(localized: "home.section.av.amateur")
            case "motionAnime":
                return String(localized: "home.section.av.uncensored")
            case "threeDCG":
                return String(localized: "home.section.av.ai_decensored")
            case "twoPointFiveDAnime":
                return String(localized: "home.section.av.chinese_av")
            case "twoDAnime":
                return String(localized: "home.section.av.chinese_amateur")
            case "aiGenerated":
                return String(localized: "home.section.av.chinese_subtitle")
            case "mmd":
                return String(localized: "home.section.av.today_ranking")
            case "cosplay":
                return String(localized: "home.section.av.monthly_ranking")
            default:
                break
            }
        }
        switch key {
        case "latestRelease":
            return String(localized: "home.section.latest_release")
        case "latestHanime":
            return String(localized: "home.section.latest_hanime")
        case "ecchiAnime":
            return String(localized: "home.section.ecchi_anime")
        case "shortEpisodeAnime":
            return String(localized: "home.section.short_episode_anime")
        case "motionAnime":
            return String(localized: "home.section.motion_anime")
        case "threeDCG":
            return String(localized: "home.section.three_d_cg")
        case "twoPointFiveDAnime":
            return String(localized: "home.section.two_point_five_d")
        case "twoDAnime":
            return String(localized: "home.section.two_d")
        case "aiGenerated":
            return String(localized: "home.section.ai_generated")
        case "mmd":
            return String(localized: "home.section.mmd")
        case "cosplay":
            return String(localized: "home.section.cosplay")
        case "watchingNow":
            return String(localized: "home.section.watching_now")
        case "newAnimeTrailer":
            return String(localized: "home.section.new_anime_trailer")
        default:
            // Multi-site sections encode "display title|genre value".
            return key.split(separator: "|", maxSplits: 1).first.map(String.init) ?? key
        }
    }
}

struct HomeVideoRow: Identifiable, Equatable, Codable {
    let videoCode: String
    let title: String
    let coverUrl: String?
    let duration: String?
    let views: String?
    let uploadTime: String?
    let artist: String?
    let reviews: String?

    var id: String { videoCode }

    var footerMetadata: String {
        [reviews, uploadTime]
            .compactMap { value in
                guard let value, !value.isEmpty else { return nil }
                return value
            }
            .joined(separator: " · ")
    }
}


/// Per-site home snapshot cache: the last loaded home for every
/// site persists as a Caches file (never UserDefaults — bloated
/// defaults blobs blocked boot) so switching renders content
/// immediately and refreshes behind it; the three most recent
/// sites also stay resident in memory. Encode/decode run on a
/// background queue; nothing here touches the main thread.
final class HomeSnapshotCache: @unchecked Sendable {
    static let shared = HomeSnapshotCache()

    /// A snapshot younger than this needs no background refresh on
    /// switch and is skipped by idle prefetch.
    static let freshInterval: TimeInterval = 10 * 60
    private static let memoryLimit = 3
    /// Per-site persisted cap. Larger homes stay memory-only.
    private static let maxPersistedBytes = 512 * 1024
    private static let maxSections = 64
    private static let maxVideos = 8192
    private static let maxAge: TimeInterval = 30 * 24 * 60 * 60

    private struct Entry: Codable {
        let storedAt: Date
        let snapshot: HomeScreenSnapshot
    }

    private let lock = NSLock()
    private var memory: [AppSite: Entry] = [:]
    private var recency: [AppSite] = []
    private let ioQueue = DispatchQueue(
        label: "home-snapshot-cache.io", qos: .utility)
    private var didPurgeLegacyDefaults = false

    private func fileURL(for site: AppSite) -> URL? {
        guard let caches = FileManager.default.urls(
            for: .cachesDirectory, in: .userDomainMask).first else {
            return nil
        }
        let name = site == .tangxin
            ? "home-snapshot-\(site.rawValue)-official-v4.json"
            : "home-snapshot-\(site.rawValue).json"
        return caches.appendingPathComponent("home-snapshots", isDirectory: true)
            .appendingPathComponent(name)
    }

    /// Legacy snapshots lived in UserDefaults; deleting those
    /// (potentially multi-MB) blobs is itself slow, so purge
    /// them once, off the main thread.
    private func purgeLegacyDefaultsIfNeeded() {
        lock.lock()
        let needed = !didPurgeLegacyDefaults
        didPurgeLegacyDefaults = true
        lock.unlock()
        guard needed else { return }
        ioQueue.async {
            for site in AppSite.allCases {
                let key = site == .tangxin
                    ? "home_snapshot_cache.\(site.rawValue).official-v4"
                    : "home_snapshot_cache.\(site.rawValue)"
                UserDefaults.standard.removeObject(forKey: key)
            }
        }
    }

    /// Memory-only, safe on the main thread.
    func memorySnapshot(for site: AppSite) -> HomeScreenSnapshot? {
        purgeLegacyDefaultsIfNeeded()
        lock.lock()
        defer { lock.unlock() }
        guard let cached = memory[site] else { return nil }
        if isSane(cached, for: site) {
            touchLocked(site)
            return cached.snapshot
        }
        memory.removeValue(forKey: site)
        recency.removeAll { $0 == site }
        return nil
    }

    func isFresh(for site: AppSite) -> Bool {
        lock.lock()
        let storedAt = memory[site]?.storedAt
        lock.unlock()
        if let storedAt {
            return Date().timeIntervalSince(storedAt) < Self.freshInterval
        }
        guard let url = fileURL(for: site),
              let modified = try? FileManager.default
                .attributesOfItem(atPath: url.path)[.modificationDate] as? Date
        else { return false }
        return Date().timeIntervalSince(modified) < Self.freshInterval
    }

    /// Background decode of the persisted snapshot; completion
    /// runs on the main queue. Oversized / insane entries are
    /// evicted unread so no launch decodes them again.
    func loadPersisted(
        for site: AppSite,
        completion: @escaping (HomeScreenSnapshot?) -> Void
    ) {
        purgeLegacyDefaultsIfNeeded()
        if let cached = memorySnapshot(for: site) {
            completion(cached)
            return
        }
        guard let url = fileURL(for: site) else {
            completion(nil)
            return
        }
        ioQueue.async { [weak self] in
            var result: HomeScreenSnapshot?
            if let size = (try? FileManager.default
                .attributesOfItem(atPath: url.path)[.size] as? Int) ?? nil,
               size <= Self.maxPersistedBytes,
               let data = try? Data(contentsOf: url),
               let decoded = try? JSONDecoder().decode(Entry.self, from: data),
               let self, self.isSane(decoded, for: site) {
                self.lock.lock()
                self.memory[site] = decoded
                self.touchLocked(site)
                self.lock.unlock()
                result = decoded.snapshot
            } else {
                try? FileManager.default.removeItem(at: url)
            }
            DispatchQueue.main.async { completion(result) }
        }
    }

    private var pendingWrites: [AppSite: DispatchWorkItem] = [:]

    func store(_ snapshot: HomeScreenSnapshot, for site: AppSite) {
        guard snapshot.hasContent, snapshot.siteRawValue == site.rawValue else { return }
        purgeLegacyDefaultsIfNeeded()
        let entry = Entry(storedAt: Date(), snapshot: snapshot)
        lock.lock()
        // Incremental: an unchanged home (refresh returning the
        // same sections, trailer re-store) only bumps freshness;
        // no re-encode, no file rewrite.
        let unchanged = memory[site]?.snapshot == snapshot
        memory[site] = entry
        touchLocked(site)
        lock.unlock()
        guard !unchanged, let url = fileURL(for: site) else { return }
        // Debounce persists: load + trailer append + refresh can
        // store several times in a burst; only the last snapshot
        // is encoded and written.
        lock.lock()
        pendingWrites[site]?.cancel()
        let work = DispatchWorkItem {
            guard let data = try? JSONEncoder().encode(entry),
                  data.count <= Self.maxPersistedBytes else { return }
            try? FileManager.default.createDirectory(
                at: url.deletingLastPathComponent(),
                withIntermediateDirectories: true)
            try? data.write(to: url, options: .atomic)
        }
        pendingWrites[site] = work
        lock.unlock()
        ioQueue.asyncAfter(deadline: .now() + 2, execute: work)
    }

    private func isSane(_ entry: Entry, for site: AppSite) -> Bool {
        let age = Date().timeIntervalSince(entry.storedAt)
        guard age >= -60, age <= Self.maxAge else { return false }
        guard entry.snapshot.siteRawValue == site.rawValue,
              entry.snapshot.hasContent else { return false }
        let sections = entry.snapshot.sections
        guard sections.count <= Self.maxSections else { return false }
        var keys = Set<String>()
        var videoCount = 0
        for section in sections {
            guard !section.key.isEmpty, section.key.count <= 200,
                  section.title.count <= 200,
                  section.videos.count <= 200,
                  keys.insert(section.key).inserted else { return false }
            var codes = Set<String>()
            for video in section.videos {
                guard !video.videoCode.isEmpty, video.videoCode.count <= 500,
                      video.title.count <= 1000,
                      codes.insert(video.videoCode).inserted else { return false }
                if let cover = video.coverUrl, !cover.isEmpty {
                    guard cover.count <= 2000,
                          cover.hasPrefix("https://") || cover.hasPrefix("http://")
                    else { return false }
                }
            }
            videoCount += section.videos.count
            guard videoCount <= Self.maxVideos else { return false }
        }
        return true
    }

    /// Caller must hold the lock.
    private func touchLocked(_ site: AppSite) {
        recency.removeAll { $0 == site }
        recency.append(site)
        while recency.count > Self.memoryLimit {
            memory.removeValue(forKey: recency.removeFirst())
        }
    }
}
