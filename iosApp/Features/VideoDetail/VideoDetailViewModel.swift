import Foundation
import Han1meShared

@MainActor
final class VideoDetailViewModel: ObservableObject {
    enum State {
        case idle
        case loading
        case loaded(VideoDetailScreenSnapshot)
        case failed(String)
    }

    @Published private(set) var state: State = .idle
    @Published var actionMessage: VideoActionMessage?

    private let videoFeature: VideoFeature
    private var loadedVideoCode: String?
    private var loadingVideoCode: String?
    private var loadTask: Task<Void, Never>?
    private var lastSavedPlaybackMillis: Int64?
    private let playbackPersistQueue = DispatchQueue(label: "com.han1me.watch-history-persist")

    init(videoFeature: VideoFeature) {
        self.videoFeature = videoFeature
    }

    deinit {
        loadTask?.cancel()
    }

    func loadIfNeeded(videoCode: String) {
        if loadedVideoCode == videoCode, case .loaded = state { return }
        if loadingVideoCode == videoCode, case .loading = state { return }
        load(videoCode: videoCode)
    }

    func load(videoCode: String) {
        loadTask?.cancel()
        loadedVideoCode = nil
        lastSavedPlaybackMillis = nil
        loadingVideoCode = videoCode
        state = .loading
        loadTask = Task { [weak self] in
            await self?.loadVideo(videoCode: videoCode)
        }
    }

    func refresh(videoCode: String) async {
        loadTask?.cancel()
        let keepExistingLoaded: Bool
        if case .loaded = state, loadedVideoCode == videoCode {
            keepExistingLoaded = true
        } else {
            keepExistingLoaded = false
            loadedVideoCode = nil
            lastSavedPlaybackMillis = nil
        }
        loadingVideoCode = videoCode
        await loadVideo(videoCode: videoCode, preserveLoadedOnFailure: keepExistingLoaded)
    }

    private func loadVideo(videoCode: String, preserveLoadedOnFailure: Bool = false) async {
        // Press-prefetch hit: the card press already fetched this
        // detail, so land loaded with no second request. In-flight
        // prefetch is awaited instead of duplicated.
        if !preserveLoadedOnFailure,
           let prefetched = await VideoDetailPrefetchCache.shared
               .consume(site: AppDomain.currentSite, videoCode: videoCode) {
            guard !Task.isCancelled, loadingVideoCode == videoCode else { return }
            loadedVideoCode = videoCode
            lastSavedPlaybackMillis = prefetched.playbackPositionMillis
            state = .loaded(prefetched.updatingFavorite(
                isFavorite: LocalLibraryStore.shared.contains(
                    kind: .favorites, videoCode: videoCode)))
            return
        }
        defer {
            if loadingVideoCode == videoCode {
                loadingVideoCode = nil
            }
        }

        do {
            let snapshot = try await CloudflareRetryCenter.retryOnCloudflare(challengeURL: AppDomain.videoPageURL(code: videoCode)) {
                try await self.videoFeature.loadVideo(videoCode: videoCode)
            }
            guard !Task.isCancelled, loadingVideoCode == videoCode else { return }
            loadedVideoCode = videoCode
            lastSavedPlaybackMillis = snapshot.playbackPositionMillis
            var screenSnapshot = VideoDetailScreenSnapshot(snapshot)
            // Favorites are local on every site; the on-device library
            // is the source of truth, not the account state.
            screenSnapshot = screenSnapshot
                .updatingFavorite(isFavorite: LocalLibraryStore.shared.contains(kind: .favorites, videoCode: videoCode))
            state = .loaded(screenSnapshot)
        } catch is CancellationError {
            return
        } catch {
            guard !Task.isCancelled, loadingVideoCode == videoCode else { return }
            AppLogger.log("video load failed v=\(videoCode): errorCode=\((error as NSError).code)")
            let message = ErrorMessage.userFriendly(error)
            if preserveLoadedOnFailure, case .loaded = state {
                actionMessage = VideoActionMessage(message: message, kind: .failure)
            } else {
                state = .failed(message)
            }
        }
    }

    func recordPlaybackPosition(seconds: TimeInterval, force: Bool = false) {
        guard case .loaded(let snapshot) = state else { return }
        let millis = Int64(max(0, seconds) * 1000)
        if !force, millis > 0, let last = lastSavedPlaybackMillis, abs(millis - last) < 5_000 {
            return
        }
        lastSavedPlaybackMillis = millis
        // This operation only updates history through the thread-safe SQLDelight native driver.
        nonisolated(unsafe) let feature = videoFeature
        let code = snapshot.videoCode
        playbackPersistQueue.async {
            feature.recordPlaybackPosition(
                videoCode: code,
                playbackPositionMillis: millis
            )
        }
    }

    func showActionMessage(_ message: String, kind: VideoActionMessage.Kind = .info) {
        actionMessage = VideoActionMessage(message: message, kind: kind)
    }

    func toggleFavorite(snapshot: VideoDetailScreenSnapshot) {
        let nextValue = LocalLibraryStore.shared.toggle(
            kind: .favorites,
            videoCode: snapshot.videoCode,
            title: snapshot.title,
            coverUrl: snapshot.coverUrl
        )
        updateLoadedSnapshot { $0.updatingFavorite(isFavorite: nextValue) }
        let key = nextValue ? "video.action.favorite.added" : "video.action.favorite.removed"
        let symbol = nextValue ? "heart.fill" : "heart.slash.fill"
        showActionMessage(NSLocalizedString(key, comment: ""), kind: .success(systemImage: symbol))
    }

    /// Favorite toggle before the detail snapshot lands, driven by the
    /// card data carried into the page. The loaded snapshot re-reads
    /// membership from the same store, so the state carries over.
    @discardableResult
    func toggleFavorite(preview: VideoDetailPreview) -> Bool {
        let nextValue = LocalLibraryStore.shared.toggle(
            kind: .favorites,
            videoCode: preview.videoCode,
            title: preview.title,
            coverUrl: preview.coverUrl
        )
        let key = nextValue ? "video.action.favorite.added" : "video.action.favorite.removed"
        let symbol = nextValue ? "heart.fill" : "heart.slash.fill"
        showActionMessage(NSLocalizedString(key, comment: ""), kind: .success(systemImage: symbol))
        return nextValue
    }

    private func updateLoadedSnapshot(_ transform: (VideoDetailScreenSnapshot) -> VideoDetailScreenSnapshot) {
        guard case .loaded(let snapshot) = state else { return }
        state = .loaded(transform(snapshot))
    }
}

struct VideoActionMessage: Identifiable {
    let id = UUID()
    let message: String
    let kind: Kind

    enum Kind {
        case success(systemImage: String?)
        case failure
        case info
    }

    var systemImage: String {
        switch kind {
        case .success(let symbol): return symbol ?? "checkmark"
        case .failure: return "xmark"
        case .info: return "info.circle.fill"
        }
    }
}

/// Detail prefetch started on card press (not a gesture: the
/// NavigationLink button style reports the press, so navigation
/// is never swallowed). Keyed by site + code, short TTL, small
/// cap; a failed prefetch is dropped and the detail page loads
/// normally (including the Cloudflare retry path, which prefetch
/// deliberately does not trigger).
@MainActor
final class VideoDetailPrefetchCache {
    static let shared = VideoDetailPrefetchCache()

    private struct Entry {
        var task: Task<VideoDetailScreenSnapshot?, Never>
        var snapshot: VideoDetailScreenSnapshot?
        var date: Date
    }

    private var entries: [String: Entry] = [:]
    private var order: [String] = []
    private static let ttl: TimeInterval = 120
    private static let cap = 12

    private func key(site: AppSite, videoCode: String) -> String {
        "\(site.rawValue)|\(videoCode)"
    }

    func prefetch(site: AppSite, videoCode: String, feature: VideoFeature) {
        let key = key(site: site, videoCode: videoCode)
        prune()
        if entries[key] != nil { return }
        let task = Task<VideoDetailScreenSnapshot?, Never> { [weak self] in
            guard let raw = try? await feature.loadVideo(videoCode: videoCode)
            else {
                self?.entries.removeValue(forKey: key)
                self?.order.removeAll { $0 == key }
                return nil
            }
            let screen = VideoDetailScreenSnapshot(raw)
            if var entry = self?.entries[key] {
                entry.snapshot = screen
                entry.date = Date()
                self?.entries[key] = entry
            }
            return screen
        }
        entries[key] = Entry(task: task, snapshot: nil, date: Date())
        order.append(key)
        while order.count > Self.cap {
            entries.removeValue(forKey: order.removeFirst())
        }
    }

    /// Fresh prefetched snapshot, awaiting the in-flight prefetch
    /// when the press beat the page by only a moment.
    func consume(site: AppSite, videoCode: String) async -> VideoDetailScreenSnapshot? {
        let key = key(site: site, videoCode: videoCode)
        guard let entry = entries[key],
              Date().timeIntervalSince(entry.date) < Self.ttl else {
            entries.removeValue(forKey: key)
            order.removeAll { $0 == key }
            return nil
        }
        if let snapshot = entry.snapshot {
            return snapshot.playbackSources.isEmpty ? nil : snapshot
        }
        // Never wait on an in-flight prefetch forever: a stalled
        // detail request (e.g. 糖心 token splash race) would leave
        // the page on the preview spinner with no error and no
        // retry. Give it a short grace period, then drop it and
        // let the normal load path run.
        let result = await withTaskGroup(of: VideoDetailScreenSnapshot??.self) { group in
            group.addTask { await entry.task.value }
            group.addTask {
                try? await Task.sleep(nanoseconds: 8_000_000_000)
                return nil
            }
            var first: VideoDetailScreenSnapshot??
            for await value in group {
                first = value
                break
            }
            group.cancelAll()
            return first ?? nil
        }
        guard let result, !result.playbackSources.isEmpty else {
            entry.task.cancel()
            entries.removeValue(forKey: key)
            order.removeAll { $0 == key }
            return nil
        }
        return result
    }

    private func prune() {
        let now = Date()
        order = order.filter { key in
            guard let entry = entries[key],
                  now.timeIntervalSince(entry.date) < Self.ttl else {
                entries.removeValue(forKey: key)
                return false
            }
            return true
        }
    }
}
