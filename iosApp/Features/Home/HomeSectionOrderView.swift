import SwiftUI
import Han1meShared

/// Pushed sub-page of SettingsView that lets the user reorder AND hide
/// home-page category sections. State is split across two NSUserDefaults
/// keys (HomeView reads both via @AppStorage and applies them on the next
/// render — the change is live the moment the user backs out):
///
/// - The order key lists keys of VISIBLE sections, in user-preferred
///   order. Empty = use the order the server returned for visible
///   sections. Keys are stored per site (HomeSectionStorage); Hanime1
///   keeps its legacy comma-separated format, other sites separate with
///   newlines because their section keys embed display titles.
/// - The hidden key lists HIDDEN sections. On Hanime1 it defaults to
///   `aiGenerated` so a fresh install hides AI-generated anime out of
///   the box; other sites hide nothing by default.
///
/// The section list itself is per site: Hanime1's fixed keys, or the
/// current site's real home sections (fetched rails + category entries)
/// from the shared site catalog.
///
/// UX: the page shows two big sections, "已显示" on top and "已隐藏" on
/// the bottom. Within each section, drag the right-side reorder handle
/// to change order. To MOVE a row between sections, swipe the row left
/// (trailing edge) and tap the revealed action button:
///
///   - In 已显示: swipe → "隐藏" → row moves to 已隐藏 (appended)
///   - In 已隐藏: swipe → "显示" → row moves to 已显示 (appended)
///
/// We previously tried .draggable + .dropDestination and the older
/// .onDrag + .onInsert combos for cross-section drag. Both were either
/// silently swallowed by .onMove (the new combo) or fragile (the old
/// one didn't reliably trigger when paired with edit-mode reorder
/// handles). Swipe actions don't fight any other gesture and match the
/// platform-standard idiom users already know from Mail / Messages.
struct HomeSectionOrderView: View {
    private let searchFeature: SearchFeature
    private let homeFeature: HomeFeature

    @AppStorage(HomeSectionStorage.current.orderKey) private var visibleRaw: String = ""
    @AppStorage(HomeSectionStorage.current.hiddenKey) private var hiddenRaw: String = ""

    @State private var visibleItems: [SectionItem] = []
    @State private var hiddenItems: [SectionItem] = []
    /// The current site's sections in home order; nil while loading.
    @State private var siteSections: [SectionItem]?
    @State private var loadFailed = false

    init(searchFeature: SearchFeature, homeFeature: HomeFeature) {
        self.searchFeature = searchFeature
        self.homeFeature = homeFeature
    }

    /// All known home-section keys, in the upstream HTML's natural order.
    /// Mirrors `KsoupHtmlParser.HOME_SECTION_MAPPINGS`. Keys present here
    /// but absent from saved state are treated as visible-by-default
    /// (except those listed in `defaultHiddenKeys`).
    private static let baseSectionKeys: [String] = [
        "latestRelease",
        "latestHanime",
        "ecchiAnime",
        "shortEpisodeAnime",
        "motionAnime",
        "threeDCG",
        "twoPointFiveDAnime",
        "twoDAnime",
        "aiGenerated",
        "mmd",
        "cosplay",
        "watchingNow",
    ]

    private var allSections: [SectionItem] {
        siteSections ?? []
    }

    private var allSectionKeys: [String] {
        allSections.map(\.key)
    }

    /// Sections hidden by default on a fresh install (also the destination
    /// when the user taps "重置"). Only Hanime1 hides one by default.
    private var defaultHiddenKeys: Set<String> {
        AppDomain.currentSite == .hanime1 ? ["aiGenerated"] : []
    }

    private struct SectionItem: Identifiable, Equatable {
        let key: String
        let title: String
        var id: String { key }

        init(key: String, title: String? = nil) {
            self.key = key
            self.title = title ?? HomeSectionRow.localizedTitle(for: key)
        }
    }

    var body: some View {
        Group {
            if loadFailed {
                VStack(spacing: 12) {
                    Text("栏目加载失败")
                        .font(.headline)
                    Button("重试") {
                        loadFailed = false
                        Task { await loadSections() }
                    }
                    .buttonStyle(.borderedProminent)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if siteSections == nil {
                ProgressView()
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                sectionList
            }
        }
        .navigationTitle("首页栏目排序")
        .hidesTabBarOnAppear()
        .task {
            await loadSections()
        }
    }

    private var sectionList: some View {
        List {
            Section {
                if visibleItems.isEmpty {
                    Text("无可显示栏目")
                        .foregroundStyle(.secondary)
                        .font(.subheadline)
                }
                ForEach(visibleItems) { item in
                    Text(item.title)
                        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                            Button {
                                hide(item.key)
                            } label: {
                                Label("隐藏", systemImage: "eye.slash")
                            }
                            .tint(.gray)
                        }
                }
                .onMove(perform: moveVisibleItems)
            } header: {
                Text("已显示")
            } footer: {
                Text("长按一行可在本组内拖动调整顺序;向左滑动一行可在两组之间移动。")
                    .font(.caption)
            }

            Section {
                if hiddenItems.isEmpty {
                    Text("无隐藏栏目")
                        .foregroundStyle(.secondary)
                        .font(.subheadline)
                }
                ForEach(hiddenItems) { item in
                    Text(item.title)
                        .foregroundStyle(.secondary)
                        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                            Button {
                                show(item.key)
                            } label: {
                                Label("显示", systemImage: "eye")
                            }
                            .tint(.accentColor)
                        }
                }
                .onMove(perform: moveHiddenItems)
            } header: {
                Text("已隐藏")
            }
        }
        // NOTE: do NOT force editMode to .active here. With editMode
        // active, SwiftUI reserves the trailing edge for the reorder
        // handle and silently disables `.swipeActions`, so the user
        // can't swipe to hide/show. iOS 15+ supports `.onMove` without
        // edit mode — the user long-presses any row, gets a haptic,
        // and drags to reorder within the section. Swipe-left then
        // works as expected for the cross-section move.
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button("重置") {
                    resetToDefaults()
                }
                .foregroundStyle(.primary)
            }
        }
    }

    /// Default order is scraped from each site's actual homepage:
    /// Hanime1 sections come from the loaded home snapshot (its parser
    /// already follows homepage HTML order), other sites from the
    /// shared catalog's homepage link order. The built-in tables are
    /// only a fallback when scraping fails.
    private func loadSections() async {
        guard siteSections == nil else { return }
        if AppDomain.currentSite == .hanime1 {
            if let snapshot = try? await homeFeature.loadHome() {
                var sections = (0..<snapshot.homeSectionCount()).compactMap { index -> SectionItem? in
                    guard let section = snapshot.homeSectionAt(index: index) else { return nil }
                    return SectionItem(key: section.key)
                }
                // Trailers load as a second phase and are not in the
                // snapshot; keep the rail orderable at the end.
                if !AppDomain.isAVSite, !sections.contains(where: { $0.key == "newAnimeTrailer" }) {
                    sections.append(SectionItem(key: "newAnimeTrailer"))
                }
                if sections.count >= 2 {
                    siteSections = sections
                    loadOrder()
                    return
                }
            }
            let keys = AppDomain.isAVSite
                ? Self.baseSectionKeys
                : Self.baseSectionKeys + ["newAnimeTrailer"]
            siteSections = keys.map { SectionItem(key: $0) }
            loadOrder()
            return
        }
        guard let snapshot = try? await searchFeature.siteCatalog() else {
            loadFailed = true
            return
        }
        siteSections = (0..<snapshot.homeSectionCount()).compactMap { index in
            guard let option = snapshot.homeSectionAt(index: index) else { return nil }
            return SectionItem(key: option.value, title: option.title)
        }
        loadOrder()
    }

    // MARK: - Loading / persistence

    private func loadOrder() {
        let savedHidden = parse(hiddenRaw)
        let savedVisible = parse(visibleRaw)

        var seen = Set<String>()
        var hidden: [SectionItem] = []
        var visible: [SectionItem] = []

        // uniquingKeysWith, not uniqueKeysWithValues: a site catalog with a
        // duplicated section key must not crash this page on open.
        let byKey = Dictionary(allSections.map { ($0.key, $0) }, uniquingKeysWith: { first, _ in first })
        // Hidden first so existing saved hidden keys win over saved visible
        // (defensive: a key shouldn't appear in both lists, but be explicit).
        for key in savedHidden where !seen.contains(key) {
            if let section = byKey[key] { hidden.append(section) }
            seen.insert(key)
        }
        for key in savedVisible where !seen.contains(key) {
            if let section = byKey[key] { visible.append(section) }
            seen.insert(key)
        }
        // Any key never seen — newly added to the parser since last save —
        // goes to visible by default (unless it's in the defaults-hidden
        // list).
        for section in allSections where !seen.contains(section.key) {
            seen.insert(section.key)
            if defaultHiddenKeys.contains(section.key) {
                hidden.append(section)
            } else {
                visible.append(section)
            }
        }

        visibleItems = visible
        hiddenItems = hidden
    }

    private func parse(_ raw: String) -> [String] {
        let known = Set(allSectionKeys)
        return raw.split(separator: HomeSectionStorage.current.separator)
            .map(String.init)
            .filter { known.contains($0) }
    }

    private func save() {
        let separator = String(HomeSectionStorage.current.separator)
        visibleRaw = visibleItems.map(\.key).joined(separator: separator)
        hiddenRaw = hiddenItems.map(\.key).joined(separator: separator)
    }

    // MARK: - Mutations

    private func moveVisibleItems(from source: IndexSet, to destination: Int) {
        visibleItems.move(fromOffsets: source, toOffset: destination)
        save()
    }

    private func moveHiddenItems(from source: IndexSet, to destination: Int) {
        hiddenItems.move(fromOffsets: source, toOffset: destination)
        save()
    }

    private func hide(_ key: String) {
        guard let i = visibleItems.firstIndex(where: { $0.key == key }) else { return }
        // Wrap BOTH the source removal and the destination insert in a
        // single withAnimation transaction. If the remove is left outside
        // the block, that side mutates synchronously (row pops out without
        // animation) while only the destination animates, producing the
        // jarring "snap then slide" the user reported. save() stays outside
        // — it's just persistence and doesn't need an animation context.
        withAnimation(Self.moveAnimation) {
            let item = visibleItems.remove(at: i)
            hiddenItems.append(item)
        }
        save()
    }

    private func show(_ key: String) {
        guard let i = hiddenItems.firstIndex(where: { $0.key == key }) else { return }
        withAnimation(Self.moveAnimation) {
            let item = hiddenItems.remove(at: i)
            visibleItems.append(item)
        }
        save()
    }

    /// Spring tuned to feel close to iOS list defaults — short response so
    /// the row commits quickly after the user dismisses the swipe action,
    /// high damping so it settles without a visible bounce.
    private static let moveAnimation: Animation =
        .spring(response: 0.35, dampingFraction: 0.85)

    private func resetToDefaults() {
        visibleItems = allSections.filter { !defaultHiddenKeys.contains($0.key) }
        hiddenItems = allSections.filter { defaultHiddenKeys.contains($0.key) }
        save()
    }
}

/// Per-site home-section order/hidden storage. Site switching rebuilds
/// the view tree in place, so `current` must be resolved per access
/// rather than cached at first use.
///
/// Hanime1 keeps its legacy keys and comma separator (fixed section keys,
/// existing installs keep their order). Every other site gets its own keys and a
/// newline separator, because its section keys embed display titles that
/// may contain commas. The hidden default is seeded into UserDefaults so
/// @AppStorage can use a plain empty default on every site.
struct HomeSectionStorage {
    static var current: HomeSectionStorage {
        HomeSectionStorage(site: AppDomain.currentSite, isAVSite: AppDomain.isAVSite)
    }
    let orderKey: String
    let hiddenKey: String
    let separator: Character

    init(site: AppSite, isAVSite: Bool, defaults: UserDefaults = .standard) {
        switch (site, isAVSite) {
        case (.hanime1, false):
            orderKey = "home_section_order_main"
            hiddenKey = "home_section_hidden_main"
            separator = ","
            Self.seed(
                defaults,
                orderKey: orderKey, hiddenKey: hiddenKey,
                legacyOrder: "home_section_order", legacyHidden: "home_section_hidden",
                defaultHidden: "aiGenerated"
            )
        default:
            // 糖心Vlog official-API switch: old section keys/order
            // belong to the retired third-party index; start fresh
            // so official sections + VLOG surface in site order.
            let suffix = site == .tangxin ? ".official-v4" : ""
            orderKey = "home_section_order.\(site.rawValue)\(suffix)"
            hiddenKey = "home_section_hidden.\(site.rawValue)\(suffix)"
            separator = "\n"
            Self.seed(
                defaults,
                orderKey: orderKey, hiddenKey: hiddenKey,
                legacyOrder: nil, legacyHidden: nil,
                defaultHidden: ""
            )
        }
    }

    private static func seed(
        _ defaults: UserDefaults,
        orderKey: String,
        hiddenKey: String,
        legacyOrder: String?,
        legacyHidden: String?,
        defaultHidden: String
    ) {
        if defaults.object(forKey: orderKey) == nil {
            defaults.set(legacyOrder.flatMap { defaults.string(forKey: $0) } ?? "", forKey: orderKey)
        }
        if defaults.object(forKey: hiddenKey) == nil {
            defaults.set(
                legacyHidden.flatMap { defaults.string(forKey: $0) } ?? defaultHidden,
                forKey: hiddenKey
            )
        }
    }
}
