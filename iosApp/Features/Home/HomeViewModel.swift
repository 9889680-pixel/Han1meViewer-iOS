import Combine
import Foundation
import Han1meShared
import Nuke

private struct HomeLoadTimeout: Error {}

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
    private let imagePrefetcher = ImagePrefetcher(destination: .memoryCache)
    private var loadTask: Task<Void, Never>?
    private var trailerTask: Task<Void, Never>?
    private var loadGeneration = 0
    private var didStartInitialRefresh = false

    init(homeFeature: HomeFeature, site: AppSite = AppDomain.currentSite) {
        self.homeFeature = homeFeature
        self.site = site
        // Snapshot-first: a cached home (kept alive for recent sites,
        // persisted for the rest) renders immediately on site switch;
        // loadIfNeeded then refreshes it in the background instead of
        // parking the switch on a spinner.
        if let cached = HomeSnapshotCache.shared.snapshot(for: site) {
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
        case .idle, .failed:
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

    private func loadHome(generation: Int) async {
        do {
            // Bounded overall: a retry must land on loaded or
            // failed, never spin forever behind a hung request
            // (per-request timeouts do not cover domain rotation
            // or a stalled Cloudflare retry).
            let snapshot = try await withThrowingTaskGroup(of: HomeFeedSnapshot.self) { group in
                group.addTask {
                    try await CloudflareRetryCenter.retryOnCloudflare {
                        try await self.homeFeature.loadHome()
                    }
                }
                group.addTask {
                    try await Task.sleep(nanoseconds: 60_000_000_000)
                    throw HomeLoadTimeout()
                }
                guard let first = try await group.next() else {
                    throw HomeLoadTimeout()
                }
                group.cancelAll()
                return first
            }
            guard !Task.isCancelled, generation == loadGeneration else { return }
            let home = HomeScreenSnapshot(snapshot, isAVSite: site != .hanime1)
            HomeSnapshotCache.shared.store(home, for: site)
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
            state = .failed(message: "首页加载超时，请重试。", isIPBlocked: false)
        } catch {
            guard !Task.isCancelled, generation == loadGeneration else { return }
            // Background refresh failure keeps the cached home; only
            // a load with nothing on screen surfaces the error (and
            // the Cloudflare verification entry that comes with it).
            if case .loaded = state { return }
            state = .failed(
                message: ErrorMessage.userFriendly(error),
                isIPBlocked: DomainErrorCode.isIPBlocked(error)
            )
        }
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

    init(_ snapshot: HomeFeedSnapshot, isAVSite: Bool = AppDomain.isAVSite) {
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
        videos = (0..<Int(snapshot.videoCount())).compactMap { index in
            guard let video = snapshot.videoAt(index: Int32(index)) else { return nil }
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


/// Per-site home snapshot cache: the last loaded home for every site
/// persists (UserDefaults JSON) so switching sites renders content
/// immediately and refreshes behind it; the three most recent sites
/// also stay resident in memory. Idle prefetch fills this for the
/// other sites, so a switch is normally a cache hit either way.
final class HomeSnapshotCache: @unchecked Sendable {
    static let shared = HomeSnapshotCache()

    /// A snapshot younger than this needs no background refresh on
    /// switch and is skipped by idle prefetch.
    static let freshInterval: TimeInterval = 10 * 60
    private static let memoryLimit = 3

    private struct Entry: Codable {
        let storedAt: Date
        let snapshot: HomeScreenSnapshot
    }

    private let lock = NSLock()
    private var memory: [AppSite: Entry] = [:]
    private var recency: [AppSite] = []

    private func defaultsKey(for site: AppSite) -> String {
        // 糖心Vlog switched from the third-party static index to the
        // official API: pre-switch snapshots carry old sections/ids
        // that no longer resolve, so they must never render again.
        site == .tangxin
            ? "home_snapshot_cache.\(site.rawValue).official-v4"
            : "home_snapshot_cache.\(site.rawValue)"
    }

    func snapshot(for site: AppSite) -> HomeScreenSnapshot? {
        entry(for: site)?.snapshot
    }

    func isFresh(for site: AppSite) -> Bool {
        guard let entry = entry(for: site) else { return false }
        return Date().timeIntervalSince(entry.storedAt) < Self.freshInterval
    }

    func store(_ snapshot: HomeScreenSnapshot, for site: AppSite) {
        let entry = Entry(storedAt: Date(), snapshot: snapshot)
        lock.lock()
        memory[site] = entry
        touchLocked(site)
        lock.unlock()
        if let data = try? JSONEncoder().encode(entry) {
            UserDefaults.standard.set(data, forKey: defaultsKey(for: site))
        }
    }

    private func entry(for site: AppSite) -> Entry? {
        lock.lock()
        if let cached = memory[site] {
            touchLocked(site)
            lock.unlock()
            return cached
        }
        lock.unlock()
        guard let data = UserDefaults.standard.data(forKey: defaultsKey(for: site)),
              let decoded = try? JSONDecoder().decode(Entry.self, from: data) else {
            return nil
        }
        lock.lock()
        memory[site] = decoded
        touchLocked(site)
        lock.unlock()
        return decoded
    }

    /// Caller must hold the lock. Keeps only the most recent sites
    /// resident; evicted snapshots remain on disk.
    private func touchLocked(_ site: AppSite) {
        recency.removeAll { $0 == site }
        recency.append(site)
        while recency.count > Self.memoryLimit {
            memory.removeValue(forKey: recency.removeFirst())
        }
    }
}
