import SwiftUI
import Han1meShared

enum VideoCoverLayout: Equatable {
    case landscape
    case hanimePortrait

    var aspectRatio: CGFloat {
        switch self {
        case .landscape: 16.0 / 9.0
        case .hanimePortrait: 268.0 / 394.0
        }
    }
}

extension AppSite {
    /// Card cover ratio for this site: 16:9 everywhere except sites
    /// whose covers are portrait posters , which keep the
    /// portrait ratio instead of being cropped into 16:9.
    var coverLayout: VideoCoverLayout {
        usesPortraitCovers ? .hanimePortrait : .landscape
    }
}

struct VideoCardCover<Overlay: View>: View {
    let urlString: String?
    let resizeWidth: CGFloat
    let layout: VideoCoverLayout
    let cornerRadius: CGFloat
    private let overlay: Overlay

    init(
        urlString: String?,
        resizeWidth: CGFloat,
        layout: VideoCoverLayout,
        cornerRadius: CGFloat = 10,
        @ViewBuilder overlay: () -> Overlay
    ) {
        self.urlString = urlString
        self.resizeWidth = resizeWidth
        self.layout = layout
        self.cornerRadius = cornerRadius
        self.overlay = overlay()
    }

    var body: some View {
        // The clear spacer owns the size: a fixed aspect ratio derived from
        // the proposed width. Putting the image in an overlay keeps its
        // intrinsic size (portrait posters on some sites, landscape thumbs
        // on others) from stretching the card; fill + clip crops it to the
        // same ratio on every site.
        Color.clear
            .aspectRatio(layout.aspectRatio, contentMode: .fit)
            .overlay {
                CachedRemoteImage(urlString: urlString, resizeWidth: resizeWidth)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .overlay {
                // ZStack so callers can layer the watched overlay beside
                // their metadata gradient without layout ambiguity.
                ZStack {
                    overlay
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
    }
}

extension VideoCardCover where Overlay == EmptyView {
    init(
        urlString: String?,
        resizeWidth: CGFloat,
        layout: VideoCoverLayout,
        cornerRadius: CGFloat = 10
    ) {
        self.init(
            urlString: urlString,
            resizeWidth: resizeWidth,
            layout: layout,
            cornerRadius: cornerRadius,
            overlay: { EmptyView() }
        )
    }
}

enum VideoCardSurfaceMetrics {
    static let padding: CGFloat = 8
}

private struct VideoCardSurfaceModifier: ViewModifier {
    private static let cardBackground = Color(uiColor: UIColor { traits in
        traits.userInterfaceStyle == .dark
            ? .secondarySystemBackground
            : .systemBackground
    })

    func body(content: Content) -> some View {
        content
            .padding(VideoCardSurfaceMetrics.padding)
            .background(Self.cardBackground)
            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
    }
}

extension View {
    func videoCardSurface() -> some View {
        modifier(VideoCardSurfaceModifier())
    }
}

/// Local watch state for card overlays, fed from the per-site watch
/// history (video code -> saved playback position in milliseconds).
/// Configured next to DownloadManager in the app entry and re-configured
/// on every site switch, so the map always matches the current site.
@MainActor
final class WatchedStateStore: ObservableObject {
    static let shared = WatchedStateStore()

    @Published private(set) var positionsByVideoCode: [String: Int64] = [:]

    private var feature: WatchHistoryFeature?
    private var lastReloadAt: Date = .distantPast
    private var reloadTask: Task<Void, Never>?

    private init() {}

    func configure(environment: SharedAppEnvironment) {
        feature = environment.watchHistoryFeature()
        positionsByVideoCode = [:]
        lastReloadAt = .distantPast
        reload()
    }

    /// Cards call this on appear; throttled so scrolling a long list
    /// does not hit the database per card, while returning from a
    /// detail page (seconds later) still picks up the new progress.
    func reloadIfStale() {
        guard Date().timeIntervalSince(lastReloadAt) > 2 else { return }
        reload()
    }

    private func reload() {
        guard let feature else { return }
        lastReloadAt = Date()
        reloadTask?.cancel()
        reloadTask = Task { [weak self] in
            let positions = await Task.detached(priority: .utility) {
                let snapshot = feature.loadRecent(limit: 1000)
                var map: [String: Int64] = [:]
                for index in 0..<Int(snapshot.itemCount()) {
                    guard let item = snapshot.itemAt(index: Int32(index)) else { continue }
                    map[item.videoCode] = item.playbackPositionMillis
                }
                return map
            }.value
            guard !Task.isCancelled, let self else { return }
            if positions != positionsByVideoCode {
                positionsByVideoCode = positions
            }
        }
    }
}

/// Watched badge + bottom progress bar for video card covers, driven by
/// the two interface preferences. The preference keys are the same
/// UserDefaults keys the settings toggles write through the shared
/// preferences store, so @AppStorage makes toggling apply live to
/// already-loaded lists. History stores only the playback position, so
/// the progress fraction uses the card's own duration text when it
/// parses ("12:34", "1:02:03", "12分34秒"); without a parseable
/// duration only the badge shows.
struct VideoWatchedOverlay: View {
    let videoCode: String
    let duration: String?

    @AppStorage("show_played_indicator") private var showPlayedIndicator = true
    @AppStorage("show_bottom_progress") private var showBottomProgress = true
    @ObservedObject private var store = WatchedStateStore.shared

    var body: some View {
        let positionMillis = store.positionsByVideoCode[videoCode]
        ZStack(alignment: .topLeading) {
            Color.clear
            if showPlayedIndicator, positionMillis != nil {
                Text("已看")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 6)
                    .padding(.vertical, 2)
                    .background(.black.opacity(0.65), in: Capsule())
                    .padding(6)
            }
            if showBottomProgress, let fraction = progressFraction(positionMillis: positionMillis) {
                VStack(spacing: 0) {
                    Spacer()
                    GeometryReader { geometry in
                        ZStack(alignment: .leading) {
                            Rectangle()
                                .fill(.white.opacity(0.35))
                            Rectangle()
                                .fill(.red)
                                .frame(width: geometry.size.width * fraction)
                        }
                    }
                    .frame(height: 3)
                }
            }
        }
        .allowsHitTesting(false)
        .onAppear { store.reloadIfStale() }
    }

    private func progressFraction(positionMillis: Int64?) -> CGFloat? {
        guard let positionMillis, positionMillis > 0,
              let totalSeconds = Self.parseDurationSeconds(duration),
              totalSeconds > 0 else { return nil }
        let fraction = Double(positionMillis) / 1000.0 / totalSeconds
        guard fraction > 0.01 else { return nil }
        return CGFloat(min(fraction, 1))
    }

    static func parseDurationSeconds(_ duration: String?) -> Double? {
        guard let duration else { return nil }
        let text = duration.trimmingCharacters(in: .whitespaces)
        if text.contains(":") {
            let parts = text.split(separator: ":")
            guard parts.count == 2 || parts.count == 3 else { return nil }
            var seconds = 0.0
            for part in parts {
                guard let value = Double(part.trimmingCharacters(in: .whitespaces)) else { return nil }
                seconds = seconds * 60 + value
            }
            return seconds
        }
        // "12分34秒" / "1小时2分" style durations some sites emit.
        var total = 0.0
        var matched = false
        let units: [(String, Double)] = [("小时", 3600), ("分", 60), ("秒", 1)]
        var rest = Substring(text)
        for (unit, multiplier) in units {
            guard let range = rest.range(of: unit) else { continue }
            let numberText = rest[..<range.lowerBound].trimmingCharacters(in: .whitespaces)
            guard let value = Double(numberText) else { return nil }
            total += value * multiplier
            matched = true
            rest = rest[range.upperBound...]
        }
        return matched ? total : nil
    }
}
