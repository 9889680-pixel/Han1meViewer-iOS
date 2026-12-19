import SwiftUI
import AVFoundation
import Han1meShared

/// 糖心VLOG standalone site home: Douyin-style vertical feed.
/// Full-screen short-canvas videos, swipe up/down to switch, the
/// visible page autoplays and loops, tap toggles pause. Pages load
/// from the official short-canvas search (canvas=short) and each
/// page resolves its playback line through the detail endpoint.
struct VlogFeedView: View {
    @StateObject private var viewModel: VlogFeedViewModel
    @State private var currentIndex = 0

    init(environment: SharedAppEnvironment) {
        _viewModel = StateObject(wrappedValue: VlogFeedViewModel(
            searchFeature: environment.searchFeature(),
            videoFeature: environment.videoFeature()
        ))
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if viewModel.items.isEmpty {
                if let error = viewModel.errorMessage {
                    VStack(spacing: 12) {
                        Text("VLOG 加载失败")
                            .font(.headline)
                            .foregroundStyle(.white)
                        Text(error)
                            .font(.subheadline)
                            .foregroundStyle(.white.opacity(0.7))
                            .multilineTextAlignment(.center)
                        Button("重试") { viewModel.load() }
                            .buttonStyle(.borderedProminent)
                    }
                    .padding(24)
                } else {
                    ProgressView()
                        .tint(.white)
                }
            } else {
                // Official VLOG is a vertical PageView whose page is
                // the full body height. Page height must equal the
                // paging viewport (full screen, safe areas ignored);
                // sizing pages from the safe-area GeometryReader made
                // every page shorter than the viewport, so swipes
                // landed progressively misaligned.
                ScrollView(.vertical, showsIndicators: false) {
                    LazyVStack(spacing: 0) {
                        ForEach(Array(viewModel.items.enumerated()), id: \.element.videoCode) { index, item in
                            VlogFeedPage(
                                item: item,
                                isCurrent: index == currentIndex,
                                sourceURL: viewModel.sourceURLs[item.videoCode]
                            )
                            .id(index)
                            .onAppear {
                                if index >= viewModel.items.count - 4 {
                                    viewModel.loadMore()
                                }
                            }
                        }
                    }
                    .scrollTargetLayout()
                }
                .scrollTargetBehavior(.paging)
                .scrollPosition(id: Binding(
                    get: { currentIndex },
                    set: { if let value = $0 { currentIndex = value } }
                ))
                .ignoresSafeArea()
            }

            VStack {
                HStack {
                    Text("VLOG")
                        .font(.headline.weight(.bold))
                        .foregroundStyle(.white)
                        .shadow(radius: 4)
                    Spacer()
                    HomeSiteSwitchButton()
                }
                .padding(.horizontal, 16)
                .padding(.top, 8)
                Spacer()
            }
        }
        .task { viewModel.loadIfNeeded() }
        .onChange(of: currentIndex) { _, index in
            viewModel.prepareSources(around: index)
        }
    }
}

private struct VlogFeedPage: View {
    let item: SearchVideoRow
    let isCurrent: Bool
    let sourceURL: String?
    @State private var isPaused = false

    var body: some View {
        ZStack {
            if let coverUrl = item.coverUrl {
                CachedRemoteImage(urlString: coverUrl, contentMode: .fill)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .clipped()
            }
            if let sourceURL, let url = URL(string: sourceURL) {
                VlogPlayerView(url: url, isPlaying: isCurrent && !isPaused)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if isCurrent {
                ProgressView()
                    .tint(.white)
            }
            if isPaused, isCurrent {
                Image(systemName: "play.fill")
                    .font(.system(size: 56))
                    .foregroundStyle(.white.opacity(0.85))
                    .shadow(radius: 8)
            }
            VStack {
                Spacer()
                VStack(alignment: .leading, spacing: 6) {
                    if let artist = item.artist, !artist.isEmpty {
                        Text("@\(artist)")
                            .font(.subheadline.weight(.semibold))
                    }
                    Text(item.title)
                        .font(.subheadline)
                        .lineLimit(3)
                    HStack(spacing: 12) {
                        if let views = item.views, !views.isEmpty {
                            Label(views, systemImage: "play.circle")
                        }
                        if let duration = item.duration, !duration.isEmpty {
                            Label(duration, systemImage: "clock")
                        }
                    }
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.85))
                }
                .foregroundStyle(.white)
                .shadow(radius: 4)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 16)
                .padding(.bottom, 116)
            }
        }
        .containerRelativeFrame([.horizontal, .vertical])
        .background(Color.black)
        .clipped()
        .contentShape(Rectangle())
        .onTapGesture {
            if isCurrent { isPaused.toggle() }
        }
        .onChange(of: isCurrent) { _, current in
            if !current { isPaused = false }
        }
    }
}

/// One AVPlayer per mounted page; only the current page plays.
/// Loops at end like a short-video feed.
private struct VlogPlayerView: UIViewRepresentable {
    let url: URL
    let isPlaying: Bool

    func makeUIView(context: Context) -> PlayerLayerView {
        let view = PlayerLayerView()
        view.configure(url: url)
        view.setPlaying(isPlaying)
        return view
    }

    func updateUIView(_ view: PlayerLayerView, context: Context) {
        view.configure(url: url)
        view.setPlaying(isPlaying)
    }

    static func dismantleUIView(_ view: PlayerLayerView, coordinator: ()) {
        view.teardown()
    }

    final class PlayerLayerView: UIView {
        override static var layerClass: AnyClass { AVPlayerLayer.self }
        private var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
        private var player: AVPlayer?
        private var currentURL: URL?
        private var endObserver: NSObjectProtocol?
        private var sizeObservation: NSKeyValueObservation?

        func configure(url: URL) {
            guard currentURL != url else { return }
            currentURL = url
            teardownPlayer()
            var headers: [String: String] = [:]
            headers["Referer"] = AppDomain.imageRefererURL
            let asset = AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": headers])
            let player = AVPlayer(playerItem: AVPlayerItem(asset: asset))
            player.actionAtItemEnd = .none
            self.player = player
            playerLayer.player = player
            // Match the mobile-web VLOG page at real device size:
            // the page is the full screen. Portrait video fills
            // the whole screen (aspect-fill, slight crop), while
            // landscape video fits the full width and letterboxes
            // with black bars top/bottom. A single fixed gravity
            // made one of the two look wrong: aspect-fill zoomed
            // landscape video, aspect-fit left portrait video
            // short of full screen. Decide per video once its
            // presentation size is known.
            playerLayer.videoGravity = .resizeAspect
            playerLayer.backgroundColor = UIColor.black.cgColor
            sizeObservation = player.currentItem?.observe(
                \.presentationSize, options: [.initial, .new]
            ) { [weak self] item, _ in
                let size = item.presentationSize
                DispatchQueue.main.async { self?.updateGravity(for: size) }
            }
            endObserver = NotificationCenter.default.addObserver(
                forName: .AVPlayerItemDidPlayToEndTime,
                object: player.currentItem,
                queue: .main
            ) { [weak player] _ in
                player?.seek(to: .zero)
                player?.play()
            }
        }

        private func updateGravity(for size: CGSize) {
            guard size.width > 0, size.height > 0 else { return }
            let gravity: AVLayerVideoGravity =
                size.width < size.height ? .resizeAspectFill : .resizeAspect
            if playerLayer.videoGravity != gravity {
                playerLayer.videoGravity = gravity
            }
        }

        func setPlaying(_ playing: Bool) {
            if playing {
                try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
                try? AVAudioSession.sharedInstance().setActive(true)
                player?.play()
            } else {
                player?.pause()
            }
        }

        func teardown() {
            teardownPlayer()
            currentURL = nil
        }

        private func teardownPlayer() {
            sizeObservation?.invalidate()
            sizeObservation = nil
            if let endObserver {
                NotificationCenter.default.removeObserver(endObserver)
                self.endObserver = nil
            }
            player?.pause()
            player?.replaceCurrentItem(with: nil)
            player = nil
            playerLayer.player = nil
        }
    }
}

@MainActor
final class VlogFeedViewModel: ObservableObject {
    @Published private(set) var items: [SearchVideoRow] = []
    @Published private(set) var sourceURLs: [String: String] = [:]
    @Published private(set) var errorMessage: String?

    private let searchFeature: SearchFeature
    private let videoFeature: VideoFeature
    private var page: Int32 = 0
    private var hasNext = true
    private var isLoading = false
    private var resolving: Set<String> = []

    init(searchFeature: SearchFeature, videoFeature: VideoFeature) {
        self.searchFeature = searchFeature
        self.videoFeature = videoFeature
    }

    func loadIfNeeded() {
        if items.isEmpty { load() }
    }

    func load() {
        page = 0
        hasNext = true
        errorMessage = nil
        loadMore()
    }

    func loadMore() {
        guard !isLoading, hasNext else { return }
        isLoading = true
        let nextPage = page + 1
        let feature = searchFeature
        Task {
            do {
                let snapshot = try await feature.searchAdvanced(
                    keyword: "",
                    genre: "vlog",
                    sort: nil,
                    broad: false,
                    releaseDate: nil,
                    duration: nil,
                    tags: "",
                    brands: "",
                    filterSummary: "",
                    filterData: "",
                    page: nextPage,
                    recordHistory: false
                )
                let screen = SearchScreenSnapshot(snapshot)
                let known = Set(items.map(\.videoCode))
                items.append(contentsOf: screen.results.filter { !known.contains($0.videoCode) })
                page = nextPage
                hasNext = screen.hasNext
                errorMessage = nil
                prepareSources(around: 0)
            } catch {
                if items.isEmpty {
                    errorMessage = error.localizedDescription
                }
            }
            isLoading = false
        }
    }

    /// Resolve playback lines for the current page and the next one
    /// so swiping starts instantly.
    func prepareSources(around index: Int) {
        for offset in 0...1 {
            let target = index + offset
            guard items.indices.contains(target) else { continue }
            let code = items[target].videoCode
            guard sourceURLs[code] == nil, !resolving.contains(code) else { continue }
            resolving.insert(code)
            let feature = videoFeature
            Task {
                defer { resolving.remove(code) }
                if let snapshot = try? await feature.loadVideo(videoCode: code),
                   let url = snapshot.defaultSourceUrl {
                    sourceURLs[code] = url
                }
            }
        }
    }
}
