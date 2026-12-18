import Foundation
import Han1meShared

struct SearchOptionCatalog: Sendable {
    let genres: [SearchFilterOption]
    let sortOptions: [SearchFilterOption]
    let durations: [SearchFilterOption]
    let releaseDates: [SearchFilterOption]
    let brands: [SearchFilterOption]
    let tagSections: [SearchTagSection]
    /// Home sections in home order (name = title, searchKey = section key).
    /// Only populated for non-Hanime1 sites, from the shared site catalog;
    /// drives 首页栏目排序. Hanime1 uses its fixed section keys instead.
    let homeSections: [SearchFilterOption]

    static let empty = SearchOptionCatalog(
        genres: [],
        sortOptions: [],
        durations: [],
        releaseDates: [],
        brands: [],
        tagSections: [],
        homeSections: []
    )

    private init(
        genres: [SearchFilterOption],
        sortOptions: [SearchFilterOption],
        durations: [SearchFilterOption],
        releaseDates: [SearchFilterOption],
        brands: [SearchFilterOption],
        tagSections: [SearchTagSection],
        homeSections: [SearchFilterOption] = []
    ) {
        self.genres = genres
        self.sortOptions = sortOptions
        self.durations = durations
        self.releaseDates = releaseDates
        self.brands = brands
        self.tagSections = tagSections
        self.homeSections = homeSections
    }

    /// Per-site catalog from the shared layer: categories/sorts/durations/
    /// dates come from the site's own tables, and a dimension the site
    /// does not have stays empty so the filter sheet hides it (no shared
    /// Hanime1 genre_av/品牌/标签 lists on other sites).
    init(siteCatalog snapshot: SiteCatalogSnapshot) {
        func options(
            count: Int32,
            at: (Int32) -> SiteCatalogOptionSnapshot?
        ) -> [SearchFilterOption] {
            let mapped = (0..<count).compactMap { index -> SearchFilterOption? in
                guard let option = at(index) else { return nil }
                return SearchFilterOption(lang: nil, name: option.title, searchKey: option.value)
            }
            guard !mapped.isEmpty else { return [] }
            return [SearchFilterOption(lang: nil, name: "全部", searchKey: nil)] + mapped
        }
        genres = options(count: snapshot.categoryCount()) { snapshot.categoryAt(index: $0) }
        sortOptions = options(count: snapshot.sortCount()) { snapshot.sortAt(index: $0) }
        durations = options(count: snapshot.durationCount()) { snapshot.durationAt(index: $0) }
        releaseDates = options(count: snapshot.releaseDateCount()) { snapshot.releaseDateAt(index: $0) }
        brands = []
        tagSections = []
        homeSections = (0..<snapshot.homeSectionCount()).compactMap { index in
            guard let option = snapshot.homeSectionAt(index: index) else { return nil }
            return SearchFilterOption(lang: nil, name: option.title, searchKey: option.value)
        }
    }

    var isLoaded: Bool {
        !genres.isEmpty || !sortOptions.isEmpty || !durations.isEmpty || !releaseDates.isEmpty || !brands.isEmpty || !tagSections.isEmpty
    }

    init(bundle: Bundle = .main) {
        self.init(isAVSite: AppDomain.isAVSite, bundle: bundle)
    }

    init(isAVSite: Bool, bundle: Bundle = .main) {
        genres = SearchOptionCatalog.loadArray(isAVSite ? "genre_av" : "genre", bundle: bundle)
        sortOptions = SearchOptionCatalog.loadArray("sort_option", bundle: bundle)
        durations = SearchOptionCatalog.loadArray("duration", bundle: bundle)
        releaseDates = SearchOptionCatalog.loadArray("release_date", bundle: bundle)
        brands = SearchOptionCatalog.loadArray("brands", bundle: bundle)
        tagSections = SearchOptionCatalog.loadTagSections(bundle: bundle)
        homeSections = []
    }

    func resolveGenre(_ key: String) -> SearchFilterOption {
        genres.firstSearchKey(key) ?? SearchFilterOption(lang: nil, name: key, searchKey: key)
    }

    func resolveSort(_ key: String) -> SearchFilterOption {
        sortOptions.firstSearchKey(key) ?? SearchFilterOption(lang: nil, name: key, searchKey: key)
    }

    func resolveDuration(_ key: String) -> SearchFilterOption {
        durations.firstSearchKey(key) ?? SearchFilterOption(lang: nil, name: key, searchKey: key)
    }

    func resolveReleaseDate(_ key: String) -> SearchFilterOption {
        releaseDates.firstSearchKey(key) ?? SearchFilterOption(lang: nil, name: key, searchKey: key)
    }

    func resolveBrand(_ key: String) -> SearchFilterOption {
        brands.firstSearchKey(key) ?? SearchFilterOption(lang: nil, name: key, searchKey: key)
    }

    func resolveTag(_ key: String) -> SearchFilterOption {
        for section in tagSections {
            if let match = section.options.firstSearchKey(key) {
                return match
            }
        }
        return SearchFilterOption(lang: nil, name: key, searchKey: key)
    }

    private static func loadArray(_ name: String, bundle: Bundle) -> [SearchFilterOption] {
        guard let url = resourceURL(name, bundle: bundle),
              let data = try? Data(contentsOf: url),
              let options = try? JSONDecoder().decode([SearchFilterOption].self, from: data) else {
            return []
        }
        return options
    }

    private static func loadTagSections(bundle: Bundle) -> [SearchTagSection] {
        guard let url = resourceURL("tags", bundle: bundle),
              let data = try? Data(contentsOf: url),
              let rawSections = try? JSONDecoder().decode([String: [SearchFilterOption]].self, from: data) else {
            return []
        }

        return tagSectionOrder.compactMap { key, title in
            guard let options = rawSections[key], !options.isEmpty else {
                return nil
            }
            return SearchTagSection(key: key, title: title, options: options)
        }
    }

    private static func resourceURL(_ name: String, bundle: Bundle) -> URL? {
        bundle.url(forResource: name, withExtension: "json", subdirectory: "SearchOptions")
            ?? bundle.url(forResource: name, withExtension: "json")
    }

    private static let tagSectionOrder: [(String, String)] = [
        ("video_attributes", "影片属性"),
        ("character_relationships", "人物关系"),
        ("characteristics", "角色设定"),
        ("appearance_and_figure", "外貌身材"),
        ("story_plot", "故事剧情"),
        ("story_location", "情景场所"),
        ("sex_positions", "性交体位"),
    ]
}

struct SearchTagSection: Identifiable, Sendable {
    let key: String
    let title: String
    let options: [SearchFilterOption]

    var id: String { key }
}

struct SearchFilterOption: Decodable, Hashable, Identifiable, Sendable {
    let lang: SearchOptionLanguage?
    let name: String?
    let searchKey: String?

    private static let preferredLanguage: String = Locale.preferredLanguages.first?.lowercased() ?? ""

    var id: String {
        searchKey ?? displayName
    }

    static func == (lhs: SearchFilterOption, rhs: SearchFilterOption) -> Bool {
        if let lhsKey = lhs.searchKey, let rhsKey = rhs.searchKey {
            return lhsKey == rhsKey
        }
        return lhs.id == rhs.id
    }

    func hash(into hasher: inout Hasher) {
        hasher.combine(searchKey ?? id)
    }

    var displayName: String {
        if let lang {
            let locale = Self.preferredLanguage
            if locale.hasPrefix("zh-hans") || locale.contains("cn") {
                return lang.zhHans ?? lang.zhHant ?? lang.en ?? name ?? searchKey ?? ""
            }
            if locale.hasPrefix("en") {
                return lang.en ?? lang.zhHant ?? lang.zhHans ?? name ?? searchKey ?? ""
            }
            return lang.zhHant ?? lang.zhHans ?? lang.en ?? name ?? searchKey ?? ""
        }
        return name ?? searchKey ?? ""
    }

    private enum CodingKeys: String, CodingKey {
        case lang
        case name
        case searchKey = "search_key"
    }
}

struct SearchOptionLanguage: Decodable, Hashable, Sendable {
    let zhHans: String?
    let zhHant: String?
    let en: String?

    private enum CodingKeys: String, CodingKey {
        case zhHans = "zh-rCN"
        case zhHant = "zh-rTW"
        case en
    }
}

struct SearchFilterState: Equatable {
    var genre: SearchFilterOption?
    var sort: SearchFilterOption?
    var duration: SearchFilterOption?
    var releaseDate: SearchFilterOption?
    var broad = false
    var tags: Set<SearchFilterOption> = []
    var brands: Set<SearchFilterOption> = []

    var activeCount: Int {
        var count = 0
        if genre?.searchKey?.isEmpty == false, genre?.searchKey != "全部" { count += 1 }
        if sort?.searchKey?.isEmpty == false { count += 1 }
        if duration?.searchKey?.isEmpty == false { count += 1 }
        if releaseDate?.searchKey?.isEmpty == false { count += 1 }
        if !tags.isEmpty { count += tags.count }
        if !brands.isEmpty { count += brands.count }
        if broad { count += 1 }
        return count
    }

    var isHanimeOnly: Bool {
        genre?.searchKey == "\u{88CF}\u{756A}"
    }

    var hasActiveFilters: Bool {
        activeCount > 0
    }

    var selectedTagKeys: [String] {
        tags.compactMap(\.searchKey).filter { !$0.isEmpty }.sorted()
    }

    var selectedBrandKeys: [String] {
        brands.compactMap(\.searchKey).filter { !$0.isEmpty }.sorted()
    }

    var summaryItems: [String] {
        var items: [String] = []
        if let genre, let key = genre.searchKey, !key.isEmpty, key != "全部" {
            items.append(String(format: String(localized: "search.summary.genre"), genre.displayName))
        }
        if let sort, sort.searchKey?.isEmpty == false {
            items.append(String(format: String(localized: "search.summary.sort"), sort.displayName))
        }
        if let releaseDate, releaseDate.searchKey?.isEmpty == false {
            items.append(String(format: String(localized: "search.summary.release_date"), releaseDate.displayName))
        }
        if let duration, duration.searchKey?.isEmpty == false {
            items.append(String(format: String(localized: "search.summary.duration"), duration.displayName))
        }
        if !tags.isEmpty {
            // Show the actual tag names (joined), not just a count, so the
            // search summary / history reads e.g. "标签: 巨乳, 制服" instead
            // of "标签: 2".
            let names = tags.map(\.displayName).filter { !$0.isEmpty }.sorted()
            if !names.isEmpty {
                items.append(String(format: String(localized: "search.summary.tags"), names.joined(separator: ", ")))
            }
        }
        if !brands.isEmpty {
            let names = brands.map(\.displayName).filter { !$0.isEmpty }.sorted()
            if !names.isEmpty {
                items.append(String(format: String(localized: "search.summary.brands"), names.joined(separator: ", ")))
            }
        }
        if broad {
            items.append(String(localized: "search.summary.broad"))
        }
        return items
    }

    mutating func reset() {
        genre = nil
        sort = nil
        duration = nil
        releaseDate = nil
        broad = false
        tags = []
        brands = []
    }
}

extension SearchFilterState {
    /// Detail-tag list route (e.g. Pornhub
    /// /video?c=…). Rides the genre channel the
    /// site repositories already route on; display name stays the tag
    /// text so summaries/history don't show the raw path.
    static func tagRoute(_ route: String, title: String) -> SearchFilterState {
        var state = SearchFilterState()
        state.genre = SearchFilterOption(lang: nil, name: title, searchKey: route)
        return state
    }

    static func homeSection(key: String, catalog: SearchOptionCatalog) -> SearchFilterState {
        var state = SearchFilterState()
        // Multi-site sections encode "display title|genre value".
        if let separator = key.firstIndex(of: "|") {
            let genreValue = String(key[key.index(after: separator)...])
            if genreValue.hasPrefix("sort:") {
                // Sort entry (e.g. Pornhub 最高分|sort:tr): a sort, not a genre.
                state.sort = catalog.resolveSort(String(genreValue.dropFirst("sort:".count)))
            } else if genreValue == "featured" {
                state.sort = catalog.resolveSort("mr")
            } else if !genreValue.isEmpty {
                state.genre = catalog.resolveGenre(genreValue)
            }
            return state
        }
        if AppDomain.isAVSite {
            switch key {
            case "latestRelease":
                state.sort = catalog.resolveSort("最新上市")
            case "latestHanime":
                state.sort = catalog.resolveSort("最新上傳")
            case "watchingNow":
                state.sort = catalog.resolveSort("他們在看")
            case "ecchiAnime":
                state.genre = catalog.resolveGenre("日本AV")
            case "shortEpisodeAnime":
                state.genre = catalog.resolveGenre("素人業餘")
                state.sort = catalog.resolveSort("最新上傳")
            case "motionAnime":
                state.genre = catalog.resolveGenre("高清無碼")
                state.sort = catalog.resolveSort("最新上傳")
            case "threeDCG":
                state.genre = catalog.resolveGenre("AI解碼")
                state.sort = catalog.resolveSort("最新上傳")
            case "twoPointFiveDAnime":
                state.genre = catalog.resolveGenre("國產AV")
                state.sort = catalog.resolveSort("最新上傳")
            case "twoDAnime":
                state.genre = catalog.resolveGenre("國產素人")
                state.sort = catalog.resolveSort("最新上傳")
            case "aiGenerated":
                state.tags = [catalog.resolveTag("中文字幕")]
                state.sort = catalog.resolveSort("最新上傳")
            case "mmd":
                state.sort = catalog.resolveSort("本日排行")
            case "cosplay":
                state.sort = catalog.resolveSort("本月排行")
            default:
                break
            }
            return state
        }
        switch key {
        case "latestRelease":
            state.sort = catalog.resolveSort("最新上市")
        case "latestHanime":
            state.sort = catalog.resolveSort("最新上傳")
        case "watchingNow":
            state.sort = catalog.resolveSort("他們在看")
        case "ecchiAnime":
            state.genre = catalog.resolveGenre("裏番")
        case "shortEpisodeAnime":
            state.genre = catalog.resolveGenre("泡麵番")
        case "motionAnime":
            state.genre = catalog.resolveGenre("Motion Anime")
        case "threeDCG":
            state.genre = catalog.resolveGenre("3DCG")
        case "twoPointFiveDAnime":
            state.genre = catalog.resolveGenre("2.5D")
        case "twoDAnime":
            state.genre = catalog.resolveGenre("2D動畫")
        case "aiGenerated":
            state.genre = catalog.resolveGenre("AI生成")
        case "mmd":
            state.genre = catalog.resolveGenre("MMD")
        case "cosplay":
            state.genre = catalog.resolveGenre("Cosplay")
        case "newAnimeTrailer":
            state.genre = catalog.resolveGenre("新番預告")
        default:
            break
        }
        return state
    }
}

private extension [SearchFilterOption] {
    func firstSearchKey(_ searchKey: String) -> SearchFilterOption? {
        first { $0.searchKey == searchKey }
    }
}
