import Foundation
import SwiftUI
import Han1meShared

/// Local favorites / watch-later for sites whose account write actions are
/// not available in the app (including sites with no account system at
/// all). Stored per site so switching sites never mixes lists; no login is
/// involved and nothing leaves the device.
enum LocalLibraryKind: String, Codable {
    case favorites
    case watchLater
}

struct LocalLibraryItem: Codable, Identifiable, Equatable {
    let videoCode: String
    let title: String
    let coverUrl: String?
    let addedAtEpochMillis: Int64

    var id: String { videoCode }
}

@MainActor
final class LocalLibraryStore: ObservableObject {
    static let shared = LocalLibraryStore()

    @Published private(set) var revision = 0

    private struct Library: Codable {
        var favorites: [LocalLibraryItem] = []
        var watchLater: [LocalLibraryItem] = []
    }

    private var cache: [String: Library] = [:]

    private init() {}

    func items(kind: LocalLibraryKind, site: AppSite = AppDomain.currentSite) -> [LocalLibraryItem] {
        let library = load(site: site)
        switch kind {
        case .favorites: return library.favorites
        case .watchLater: return library.watchLater
        }
    }

    func contains(kind: LocalLibraryKind, videoCode: String, site: AppSite = AppDomain.currentSite) -> Bool {
        items(kind: kind, site: site).contains { $0.videoCode == videoCode }
    }

    /// Returns the new membership state.
    @discardableResult
    func toggle(
        kind: LocalLibraryKind,
        videoCode: String,
        title: String,
        coverUrl: String?,
        site: AppSite = AppDomain.currentSite
    ) -> Bool {
        var library = load(site: site)
        let nowMember: Bool
        switch kind {
        case .favorites:
            nowMember = Self.toggle(&library.favorites, videoCode: videoCode, title: title, coverUrl: coverUrl)
        case .watchLater:
            nowMember = Self.toggle(&library.watchLater, videoCode: videoCode, title: title, coverUrl: coverUrl)
        }
        cache[site.rawValue] = library
        save(library, site: site)
        revision += 1
        return nowMember
    }

    func remove(kind: LocalLibraryKind, videoCode: String, site: AppSite = AppDomain.currentSite) {
        var library = load(site: site)
        switch kind {
        case .favorites: library.favorites.removeAll { $0.videoCode == videoCode }
        case .watchLater: library.watchLater.removeAll { $0.videoCode == videoCode }
        }
        cache[site.rawValue] = library
        save(library, site: site)
        revision += 1
    }

    private static func toggle(
        _ items: inout [LocalLibraryItem],
        videoCode: String,
        title: String,
        coverUrl: String?
    ) -> Bool {
        if items.contains(where: { $0.videoCode == videoCode }) {
            items.removeAll { $0.videoCode == videoCode }
            return false
        }
        items.insert(
            LocalLibraryItem(
                videoCode: videoCode,
                title: title,
                coverUrl: coverUrl,
                addedAtEpochMillis: Int64(Date().timeIntervalSince1970 * 1000)
            ),
            at: 0
        )
        return true
    }

    private func load(site: AppSite) -> Library {
        if let cached = cache[site.rawValue] { return cached }
        let library = (try? Data(contentsOf: fileURL(site: site)))
            .flatMap { try? JSONDecoder().decode(Library.self, from: $0) } ?? Library()
        cache[site.rawValue] = library
        return library
    }

    private func save(_ library: Library, site: AppSite) {
        guard let data = try? JSONEncoder().encode(library) else { return }
        let url = fileURL(site: site)
        try? FileManager.default.createDirectory(
            at: url.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try? data.write(to: url, options: .atomic)
    }

    private func fileURL(site: AppSite) -> URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("LocalLibrary", isDirectory: true)
            .appendingPathComponent("\(site.rawValue).json")
    }
}

/// List screen for local favorites / watch-later. Mirrors the account list
/// screens but reads the on-device library; swipe removes an entry.
struct LocalLibraryView: View {
    let title: String
    let emptyMessage: String
    let kind: LocalLibraryKind
    /// False when shown as a bottom-tab root (tab bar must stay).
    var hidesTabBar = true
    private let videoFeature: VideoFeature
    private let commentFeature: CommentFeature
    @ObservedObject private var store = LocalLibraryStore.shared

    init(title: String, emptyMessage: String, kind: LocalLibraryKind, environment: SharedAppEnvironment, hidesTabBar: Bool = true) {
        self.title = title
        self.emptyMessage = emptyMessage
        self.kind = kind
        self.hidesTabBar = hidesTabBar
        self.videoFeature = environment.videoFeature()
        self.commentFeature = environment.commentFeature()
    }

    var body: some View {
        VStack(spacing: 0) {
            if !hidesTabBar {
                RootLargeTitle(title: title)
            }
            Group {
            let items = store.items(kind: kind)
            if items.isEmpty {
                VStack(spacing: 12) {
                    Image(systemName: kind == .favorites ? "heart.slash" : "clock.badge.xmark")
                        .font(.largeTitle)
                        .foregroundStyle(.secondary)
                    Text(emptyMessage)
                        .foregroundStyle(.secondary)
                    Text("保存在本机，不需要登录")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                List {
                    ForEach(items) { item in
                        NavigationLink {
                            VideoDetailView(
                                videoCode: item.videoCode,
                                videoFeature: videoFeature,
                                commentFeature: commentFeature,
                                preview: VideoDetailPreview(
                                    videoCode: item.videoCode,
                                    title: item.title,
                                    coverUrl: item.coverUrl
                                )
                            )
                        } label: {
                            HStack(spacing: 12) {
                                CachedRemoteImage(urlString: item.coverUrl, resizeWidth: 96)
                                    .frame(width: 96, height: 54)
                                    .clipShape(RoundedRectangle(cornerRadius: 6))
                                Text(item.title)
                                    .lineLimit(2)
                                    .font(.subheadline)
                            }
                            .padding(.vertical, 4)
                        }
                        .swipeActions(edge: .trailing) {
                            Button(role: .destructive) {
                                store.remove(kind: kind, videoCode: item.videoCode)
                            } label: {
                                Label("移除", systemImage: "trash")
                            }
                        }
                    }
                }
                .listStyle(.insetGrouped)
            }
            }
        }
        .navigationTitle(hidesTabBar ? title : "")
        .toolbar(hidesTabBar ? .visible : .hidden, for: .navigationBar)
        .modifier(TabBarHiding(enabled: hidesTabBar))
    }
}
