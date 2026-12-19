import Foundation
import SwiftUI

/// Multi-site registry. Each site owns its preset domains and its own
/// custom-mirror configuration; the selected site and per-site domain are
/// persisted separately so switching sites never disturbs another site's
/// domain, login cookies, or local data.
enum AppSite: String, CaseIterable, Identifiable {
    case hanime1
    case pornhub
    case tangxin
    case porn91 = "91porn"
    case avtoday
    case jable
    case tangtoutiao
    case missav
    case asmrhoney
    case wbbb

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .hanime1: return "Hanime1"
        case .pornhub: return "Pornhub"
        case .tangxin: return "糖心Vlog"
        case .porn91: return "91Porn"
        case .avtoday: return "AVToday"
        case .jable: return "Jable"
        case .tangtoutiao: return "汤头条"
        case .missav: return "MissAV"
        case .asmrhoney: return "ASMRHoney"
        case .wbbb: return "歪比巴卜"
        }
    }

    /// Preset domains in priority order: main first, then backups
    /// collected from the previously built sources for each site.
    var domainOptions: [(host: String, url: String, suffix: LocalizedStringKey)] {
        switch self {
        case .hanime1:
            return [
                ("hanime1.me", "https://hanime1.me", "默认"),
                ("hanime1.com", "https://hanime1.com", "备用"),
                ("hanimeone.me", "https://hanimeone.me", "备用"),
            ]
        case .pornhub:
            return [
                ("cn.pornhub.com", "https://cn.pornhub.com", "默认"),
                ("www.pornhub.com", "https://www.pornhub.com", "备用"),
                ("pornhub.com", "https://pornhub.com", "备用"),
            ]
        case .tangxin:
            // 糖心Vlog official API lines; the repository rotates on
            // failure and remembers the line that answered.
            return [
                ("api.0yhxyky2v099lb9.com", "https://api.0yhxyky2v099lb9.com", "默认线路"),
                ("w5r.ogrj4sml9o.com", "https://w5r.ogrj4sml9o.com", "线路2"),
                ("voi.w9xntvyv4y.com", "https://voi.w9xntvyv4y.com", "线路3"),
                ("vtd.mjjvv8hckz.com", "https://vtd.mjjvv8hckz.com", "线路4"),
                ("2uo.37qq1vajex.com", "https://2uo.37qq1vajex.com", "线路5"),
                ("jnd.hkcch70le4.com", "https://jnd.hkcch70le4.com", "线路6"),
                ("k0f.55txli9922.com", "https://k0f.55txli9922.com", "线路7"),
            ]
        case .porn91:
            // Only the main domain and its www host are verified site
            // mirrors; the *.91p52.com / *.btc620.com hosts in older
            // source manifests are media CDNs, not mirrors.
            return [
                ("91porn.com", "https://91porn.com", "默认"),
                ("www.91porn.com", "https://www.91porn.com", "备用"),
            ]
        case .avtoday:
            return [
                ("avtoday.io", "https://avtoday.io", "默认"),
            ]
        case .jable:
            return [
                ("jable.tv", "https://jable.tv", "默认"),
                ("fs1.app", "https://fs1.app", "备用"),
            ]
        case .tangtoutiao:
            // m.tangttiao.cc 301-redirects to the apex; kept as the
            // backup entry the shipped source used.
            return [
                ("tangttiao.cc", "https://tangttiao.cc", "默认"),
                ("m.tangttiao.cc", "https://m.tangttiao.cc", "备用"),
            ]
        case .missav:
            return [
                ("missav.fans", "https://missav.fans", "默认"),
                ("missav.media", "https://missav.media", "备用"),
                ("missav.mrst.one", "https://missav.mrst.one", "备用"),
            ]
        case .asmrhoney:
            // ASMRHoney: static JSON catalogue, single verified
            // domain (www does not answer).
            return [
                ("asmrhoney.com", "https://asmrhoney.com", "默认"),
            ]
        case .wbbb:
            // 歪比巴卜影视站；域名发布页为 歪比巴卜.com，换域名时
            // 走自定义镜像。
            return [
                ("wbbb1.com", "https://wbbb1.com", "默认"),
            ]
        }
    }

    var defaultBaseURL: String { domainOptions[0].url }

    /// Site logo shown in place of a missing artist avatar, so the
    /// author card never shows a blank circle.
    var logoURL: String {
        // 糖心Vlog API lines serve no favicon; use the web front's icon.
        if self == .tangxin {
            return "https://txxkl7s60j.com/favicon.png"
        }
        // MissAV's favicon is not a usable square logo; the site ships
        // a dedicated square logo asset.
        if self == .missav { return "https://missav.fans/missav/logo-square.png" }
        return defaultBaseURL + "/favicon.ico"
    }

    /// Web login path for sites that support account login; nil when the
    /// site has no account system.
    var loginPath: String? {
        switch self {
        case .hanime1: return "login"
        case .pornhub: return "login"
        case .tangxin: return nil
        case .porn91: return "login.php"
        case .avtoday: return nil
        case .jable, .tangtoutiao, .asmrhoney, .wbbb: return nil
        case .missav: return "cn/login"
        }
    }

    /// Login page host when it differs from the selected domain.
    /// Nil means the login page lives on the selected domain itself.
    var loginHostOverride: String? { nil }

    /// Covers are portrait posters on this site; cards use the portrait
    /// layout instead of cropping posters into 16:9. No current site
    /// needs it; the layout code stays for future portrait-cover sites.
    var usesPortraitCovers: Bool { self == .wbbb }

    /// Whether the site is expected to sit behind a Cloudflare challenge
    /// that needs the in-app WebView verification flow.
    var mayRequireCloudflareVerification: Bool {
        switch self {
        case .hanime1, .avtoday, .jable, .missav: return true
        case .pornhub, .tangxin, .porn91, .tangtoutiao, .asmrhoney, .wbbb: return false
        }
    }

    // MARK: - Per-site feature capabilities
    //
    // Slimmed feature set, uniform on all six sites: the only online
    // account function is login itself. Favorites are local (per site);
    // following, playlists, watch-later, online history and comment
    // posting are removed from the UI everywhere.

    /// Site has an account system the app can log into.
    var hasAccount: Bool { loginPath != nil }

    /// Favorites are stored locally (per site), never on the account.
    var usesLocalLibrary: Bool { true }

    var supportsFollowing: Bool { false }

    var supportsPlaylists: Bool { false }

    var supportsOnlineHistory: Bool { false }

    /// Detail page has a readable comment thread.
    var supportsComments: Bool {
        switch self {
        case .hanime1, .pornhub, .porn91: return true
        case .tangxin, .avtoday, .jable, .tangtoutiao, .missav, .asmrhoney, .wbbb: return false
        }
    }

    /// Comments are read-only on every site (login is the only online
    /// account function).
    var supportsCommentPosting: Bool { false }
}

/// Global appearance preference, persisted across sites and launches.
enum AppAppearance: String, CaseIterable {
    case system
    case light
    case dark

    static let storageKey = "app_appearance"

    var colorScheme: ColorScheme? {
        switch self {
        case .system: return nil
        case .light: return .light
        case .dark: return .dark
        }
    }
}

enum AppDomain {
    static let siteChangedNotification = Notification.Name("AppSiteChanged")
    /// Posted when a video detail page is entered / the last one
    /// is left, so idle home prefetch pauses during the push
    /// transition + playback and resumes afterwards.
    static let pausePrefetchNotification = Notification.Name("PauseIdlePrefetch")
    static let resumePrefetchNotification = Notification.Name("ResumeIdlePrefetch")

    private static var detailPageDepth = 0

    static func detailPageEntered() {
        detailPageDepth += 1
        if detailPageDepth == 1 {
            NotificationCenter.default.post(name: pausePrefetchNotification, object: nil)
        }
    }

    static func detailPageExited() {
        detailPageDepth = max(0, detailPageDepth - 1)
        if detailPageDepth == 0 {
            NotificationCenter.default.post(name: resumePrefetchNotification, object: nil)
        }
    }

    private static let currentSiteKey = "current_site"
    // Legacy Hanime1 keys, kept so existing installs migrate in place.
    static let preferenceKey = "domain_name"
    static let selectedBaseURLKey = "selectedBaseUrl"
    static let useCustomMirrorKey = "use_custom_mirror_site"
    static let customMirrorSiteKey = "custom_mirror_site"
    static let appendCustomMirrorPathKey = "append_custom_mirror_path"

    private static func key(_ base: String, for site: AppSite) -> String {
        site == .hanime1 ? base : "\(base).\(site.rawValue)"
    }

    static var currentSite: AppSite {
        // A stored raw value for a site that no longer exists falls
        // back to Hanime1 instead of leaving the app on a blank site;
        // the removed site's local data stays orphaned, not cleared.
        // 糖心VLOG standalone site was removed; land its users on
        // the main 糖心Vlog site instead of Hanime1.
        let stored = UserDefaults.standard.string(forKey: currentSiteKey) ?? ""
        if stored == "tangxinvlog" {
            return .tangxin
        }
        if let site = AppSite(rawValue: stored) {
            return site
        }
        // Removed site (tangxin2) or unknown values:
        // land on the last site that loaded, else Hanime1 — never
        // boot into a site that no longer exists.
        if let raw = UserDefaults.standard.string(forKey: lastSuccessfulSiteKey),
           let last = AppSite(rawValue: raw) {
            return last
        }
        return .hanime1
    }

    private static var pendingApplyWorkItem: DispatchWorkItem?

    /// Deferred by one menu/picker dismiss animation: with
    /// 切站确认 off, the three switch entries call this while the
    /// SwiftUI menu / Picker popover is still presented, and
    /// rebuilding the whole view tree synchronously tore down the
    /// presenting host mid-presentation (pure white screen, no
    /// tab bar). Writing defaults + posting the rebuild after
    /// ~0.35s lets the menu finish dismissing first; rapid
    /// re-picks coalesce to the last site. The confirm-alert
    /// path goes through the same deferral harmlessly.
    static func applySite(_ site: AppSite) {
        pendingApplyWorkItem?.cancel()
        let item = DispatchWorkItem {
            pendingApplyWorkItem = nil
            UserDefaults.standard.set(site.rawValue, forKey: currentSiteKey)
            // Mark the switch target pending until its home
            // loads (markSiteHomeLoaded clears it): if this
            // switch white-screens and the user force-quits, the
            // very next launch falls back instead of re-entering
            // the dead site. Previously the marker was only
            // written at launch, so the first restart re-entered
            // the dead site and only the second fell back.
            UserDefaults.standard.set(site.rawValue, forKey: launchHomePendingSiteKey)
            // No synchronize(): it flushes the whole defaults
            // domain on the main thread and can stall the switch /
            // first frame; the system persists asynchronously.
            NotificationCenter.default.post(name: siteChangedNotification, object: nil)
        }
        pendingApplyWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35, execute: item)
    }

    /// 外观 → 切站确认. Default off: picking a site switches
    /// immediately; on: the three switch entries (home menu,
    /// 我的 → 来源， 网络 → 站点） show the confirm alert first.
    /// Domain / custom-mirror safety confirms are unaffected.
    static let siteSwitchConfirmationKey = "site_switch_confirmation"

    static var siteSwitchConfirmationEnabled: Bool {
        UserDefaults.standard.bool(forKey: siteSwitchConfirmationKey)
    }

    // MARK: - Launch fallback (never boot into a dead site)
    //
    // applySite persists the new site before its home has loaded, so
    // a site whose home hangs or fails would otherwise be re-entered
    // on every launch (white screen, restart, white screen). Two
    // guards: a launch marker that only clears once the launch
    // site's home succeeds or fails cleanly — if the previous
    // launch died (freeze / force-quit) while that site was still
    // loading, this launch starts on the fallback site instead —
    // and HomeViewModel auto-falling back when the launch site's
    // first home load fails with nothing cached to show.

    private static let lastSuccessfulSiteKey = "last_successful_site"
    private static let launchHomePendingSiteKey = "launch_home_pending_site"
    private static var didResolveLaunchSite = false

    /// Site to build the first environment for. First call per
    /// process resolves the previous launch's marker; later calls
    /// (site switches) just return the current site.
    static func resolveLaunchSite() -> AppSite {
        guard !didResolveLaunchSite else { return currentSite }
        didResolveLaunchSite = true
        let defaults = UserDefaults.standard
        var site = currentSite
        if defaults.string(forKey: launchHomePendingSiteKey) == site.rawValue,
           let fallback = fallbackSite(excluding: site) {
            // Previous launch never got this site's home up.
            site = fallback
            defaults.set(site.rawValue, forKey: currentSiteKey)
        }
        // Persist the resolved site too: a stored removed-site
        // raw value (tangxin2) must not linger as
        // current_site behind the fallback.
        defaults.set(site.rawValue, forKey: currentSiteKey)
        defaults.set(site.rawValue, forKey: launchHomePendingSiteKey)
        scheduleLaunchWatchdog(launchSite: site)
        return site
    }

    /// Boot rescue that does not depend on any view rendering:
    /// the previous watchdog lived in the root view's onAppear,
    /// so a root that never produced a visible frame (blank
    /// container / covering sheet) never ran it and restart
    /// re-entered the dead site. Scheduled here, at launch-site
    /// resolution, on the main queue; fires at 4s and again at
    /// 10s if the launch home still has not marked itself
    /// visible and the user has not switched away manually.
    private static func scheduleLaunchWatchdog(launchSite: AppSite) {
        for delay in [4.0, 10.0] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                guard currentSite == launchSite,
                      visibleHomeSite != launchSite,
                      let fallback = fallbackSite(excluding: launchSite)
                else { return }
                applySite(fallback)
            }
        }
    }

    /// A site known to work: the last one whose home loaded, else
    /// Hanime1. Nil only when the excluded site is Hanime1 and no
    /// other site has ever loaded (nothing safer to fall back to).
    static func fallbackSite(excluding site: AppSite) -> AppSite? {
        if let raw = UserDefaults.standard.string(forKey: lastSuccessfulSiteKey),
           let last = AppSite(rawValue: raw), last != site {
            return last
        }
        return site == .hanime1 ? nil : .hanime1
    }

    /// Home rendered for `site` (fresh load or cached snapshot):
    /// remember it as the known-good fallback and clear the launch
    /// marker so the next launch trusts the current site again.
    static func markSiteHomeLoaded(_ site: AppSite) {
        let defaults = UserDefaults.standard
        defaults.set(site.rawValue, forKey: lastSuccessfulSiteKey)
        if defaults.string(forKey: launchHomePendingSiteKey) == site.rawValue {
            defaults.removeObject(forKey: launchHomePendingSiteKey)
        }
    }

    /// Home failed cleanly (error state reached, not a freeze):
    /// clear the launch marker so a manual retry / next launch is
    /// not treated as a dead-site boot.
    /// Site whose home has actually rendered a loaded/failed
    /// state this process. Set from HomeView's first visible
    /// frame only — never from view-model init or a load
    /// completing off-screen — so the launch watchdog can tell
    /// a rendered home from a white screen.
    private(set) static var visibleHomeSite: AppSite?

    static func markHomeVisible(_ site: AppSite) {
        visibleHomeSite = site
    }

    static func clearLaunchHomePending(for site: AppSite) {
        let defaults = UserDefaults.standard
        if defaults.string(forKey: launchHomePendingSiteKey) == site.rawValue {
            defaults.removeObject(forKey: launchHomePendingSiteKey)
        }
    }

    static var options: [(host: String, url: String, suffix: LocalizedStringKey)] {
        currentSite.domainOptions
    }

    static var defaultBaseURL: String { currentSite.defaultBaseURL }

    static var selectedPresetURL: String { selectedPresetURL(for: currentSite) }

    /// Per-site variants so idle prefetch / keep-alive environments for
    /// other sites resolve that site's own domain and mirror without
    /// touching the current-site selection.
    static func selectedPresetURL(for site: AppSite) -> String {
        let defaults = UserDefaults.standard
        let selected = defaults.string(forKey: key(selectedBaseURLKey, for: site))
            ?? (site == .hanime1 ? defaults.string(forKey: preferenceKey) : nil)
        return normalizedPresetURL(selected, for: site) ?? site.defaultBaseURL
    }

    static var customMirrorSite: String { customMirrorSite(for: currentSite) }

    static func customMirrorSite(for site: AppSite) -> String {
        let defaults = UserDefaults.standard
        if let stored = defaults.string(forKey: key(customMirrorSiteKey, for: site)),
           let normalized = normalizedCustomMirrorURL(from: stored) {
            return normalized
        }
        guard site == .hanime1,
              let legacy = defaults.string(forKey: preferenceKey),
              normalizedPresetURL(legacy, for: site) == nil else {
            return ""
        }
        return normalizedCustomMirrorURL(from: legacy) ?? ""
    }

    static var usesCustomMirror: Bool { usesCustomMirror(for: currentSite) }

    static func usesCustomMirror(for site: AppSite) -> Bool {
        let defaults = UserDefaults.standard
        if defaults.object(forKey: key(useCustomMirrorKey, for: site)) != nil {
            return defaults.bool(forKey: key(useCustomMirrorKey, for: site))
                && !customMirrorSite(for: site).isEmpty
        }
        return site == .hanime1 && !customMirrorSite(for: site).isEmpty
    }

    static var appendsCustomMirrorPath: Bool { appendsCustomMirrorPath(for: currentSite) }

    static func appendsCustomMirrorPath(for site: AppSite) -> Bool {
        let defaults = UserDefaults.standard
        guard defaults.object(forKey: key(appendCustomMirrorPathKey, for: site)) != nil else {
            return true
        }
        return defaults.bool(forKey: key(appendCustomMirrorPathKey, for: site))
    }

    static var currentHomeURL: String { homeURL(for: currentSite) }

    static func homeURL(for site: AppSite) -> String {
        usesCustomMirror(for: site) ? customMirrorSite(for: site) : selectedPresetURL(for: site)
    }

    static func baseURL(for site: AppSite) -> String {
        guard usesCustomMirror(for: site) else { return selectedPresetURL(for: site) }
        if appendsCustomMirrorPath(for: site) {
            return customMirrorSite(for: site)
        }
        return rootURL(from: customMirrorSite(for: site)) ?? selectedPresetURL(for: site)
    }

    /// Page the Cloudflare verification WebView should open. 91Porn's
    /// root is a static age-confirmation page (no cookie is set; the
    /// confirm link just navigates to index.php), so verifying there
    /// "passes" without ever reaching site content. Open the real
    /// index page instead; other sites verify on their home page.
    static var cloudflareChallengeURL: String {
        let home = currentHomeURL
        let root = home.hasSuffix("/") ? String(home.dropLast()) : home
        switch currentSite {
        case .porn91:
            return root + "/index.php"
        case .avtoday:
            // Only /search sits behind Cloudflare on AVToday; the home
            // page answers 200 and issues no cf_clearance, so verifying
            // there loaded normal content yet never completed. Open the
            // challenged search page itself so clearance is issued for
            // the path native search actually requests.
            return root + "/search?s="
        default:
            return home
        }
    }

    static var currentBaseURL: String { baseURL(for: currentSite) }

    static var currentHost: String {
        URLComponents(string: currentHomeURL)?.host?.lowercased() ?? defaultBaseURL
    }

    /// Referer sent with cover/avatar image requests: the current
    /// site's home URL (AVToday covers require it).
    static var imageRefererURL: String {
        let home = currentHomeURL
        return home.hasSuffix("/") ? home : home + "/"
    }

    /// AV-catalog presentation (AV home sections, no anime trailer
    /// rail) for every non-Hanime1 site.
    static var isAVSite: Bool {
        currentSite != .hanime1
    }

    static func cookieDomain(_ cookieDomain: String, matches host: String) -> Bool {
        let normalizedCookieDomain = cookieDomain
            .lowercased()
            .trimmingCharacters(in: CharacterSet(charactersIn: "."))
        let normalizedHost = host
            .lowercased()
            .trimmingCharacters(in: CharacterSet(charactersIn: "."))
        return !normalizedCookieDomain.isEmpty &&
            (normalizedHost == normalizedCookieDomain || normalizedHost.hasSuffix(".\(normalizedCookieDomain)"))
    }

    static func applyPreset(_ url: String) {
        guard let normalized = normalizedPresetURL(url, for: currentSite) else { return }
        let defaults = UserDefaults.standard
        defaults.set(normalized, forKey: key(preferenceKey, for: currentSite))
        defaults.set(normalized, forKey: key(selectedBaseURLKey, for: currentSite))
        defaults.set(false, forKey: key(useCustomMirrorKey, for: currentSite))
        defaults.synchronize()
        NotificationCenter.default.post(name: siteChangedNotification, object: nil)
    }

    static func applyCustomMirror(url: String, appendPath: Bool, enabled: Bool) {
        guard !enabled || normalizedCustomMirrorURL(from: url) != nil else { return }
        let defaults = UserDefaults.standard
        if let normalized = normalizedCustomMirrorURL(from: url) {
            defaults.set(normalized, forKey: key(customMirrorSiteKey, for: currentSite))
        } else if !enabled {
            defaults.set("", forKey: key(customMirrorSiteKey, for: currentSite))
        }
        defaults.set(appendPath, forKey: key(appendCustomMirrorPathKey, for: currentSite))
        defaults.set(enabled, forKey: key(useCustomMirrorKey, for: currentSite))
        defaults.set(selectedPresetURL, forKey: key(preferenceKey, for: currentSite))
        defaults.set(selectedPresetURL, forKey: key(selectedBaseURLKey, for: currentSite))
        defaults.synchronize()
        NotificationCenter.default.post(name: siteChangedNotification, object: nil)
    }

    static func isPreset(_ url: String) -> Bool {
        normalizedPresetURL(url, for: currentSite) != nil
    }

    static func displayHost(for url: String) -> String {
        URLComponents(string: url)?.host ?? url
    }

    static func normalizedCustomMirrorURL(from rawValue: String) -> String? {
        let trimmed = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              var components = URLComponents(string: trimmed),
              components.scheme?.lowercased() == "https",
              let host = components.host,
              !host.isEmpty,
              components.user == nil,
              components.password == nil,
              components.query == nil,
              components.fragment == nil else {
            return nil
        }
        components.scheme = "https"
        components.host = host.lowercased()
        if components.path.count > 1 {
            components.path = components.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            components.path = "/\(components.path)"
        } else {
            components.path = ""
        }
        return components.url?.absoluteString
    }

    static func apiBaseURL(homeURL: String, appendPath: Bool) -> String? {
        guard let normalized = normalizedCustomMirrorURL(from: homeURL) else { return nil }
        return appendPath ? normalized : rootURL(from: normalized)
    }

    static func appending(_ path: String, to baseURL: String) -> URL? {
        guard let base = URL(string: baseURL) else { return nil }
        return base.appendingPathComponent(path)
    }

    /// Web page URL for a video, per site code shape. Used for share /
    /// open-in-browser and as the Cloudflare verification target, so it
    /// must be the site's real detail URL, not Hanime1's /watch?v= shape
    /// copied onto every site.
    static func videoPageURL(code: String) -> URL? {
        if code.hasPrefix("http://") || code.hasPrefix("https://") {
            return URL(string: code)
        }
        if code.hasPrefix("/") {
            return URL(string: currentBaseURL + code)
        }
        let encoded = code.addingPercentEncoding(
            withAllowedCharacters: .urlPathAllowed
        ) ?? code
        switch currentSite {
        case .hanime1:
            guard let url = appending("watch", to: currentBaseURL),
                  var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
            parts.queryItems = [URLQueryItem(name: "v", value: code)]
            return parts.url
        case .pornhub:
            return URL(string: "\(currentBaseURL)/view_video.php?viewkey=\(encoded)")
        case .tangxin:
            // Official web front; detail ids are not web paths.
            return URL(string: "https://txxkl7s60j.com/#/home")
        case .porn91:
            // Code normally already is
            // "view_video.php?viewkey=..&c=..#vid=.."; a bare viewkey
            // (history/favorites from older builds) gets wrapped.
            if code.contains("view_video") {
                return URL(string: "\(currentBaseURL)/\(code.split(separator: "#").first.map(String.init) ?? code)")
            }
            return URL(string: "\(currentBaseURL)/view_video.php?viewkey=\(encoded)")
        case .avtoday:
            return URL(string: "\(currentBaseURL)/chs/video/\(encoded).html")
        case .jable:
            return URL(string: "\(currentBaseURL)/videos/\(encoded)/")
        case .tangtoutiao:
            return URL(string: "\(currentBaseURL)/video/\(encoded)/")
        case .missav:
            return URL(string: "\(currentBaseURL)/cn/\(encoded)")
        case .asmrhoney:
            // Audio tracks carry an "audio:" code prefix and share
            // the site's audio library page.
            if code.hasPrefix("audio:") {
                return URL(string: "\(currentBaseURL)/audio/")
            }
            return URL(string: "\(currentBaseURL)/clip/\(encoded)/")
        case .wbbb:
            // Episode codes are "<id>-<line>-<ep>".
            let id = code.split(separator: "-").first.map(String.init) ?? code
            return URL(string: "\(currentBaseURL)/voddetail/\(id).html")
        }
    }

    private static func normalizedPresetURL(_ rawValue: String?, for site: AppSite) -> String? {
        guard let rawValue else { return nil }
        let trimmed = rawValue.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        return site.domainOptions.first { $0.url == trimmed }?.url
    }

    private static func rootURL(from url: String) -> String? {
        guard var components = URLComponents(string: url), components.host != nil else { return nil }
        components.path = ""
        components.query = nil
        components.fragment = nil
        return components.url?.absoluteString
    }
}

/// Bottom tab bar customization (edited from the Mine page). Home and
/// Mine are fixed (always shown); search, favorites and local history
/// can be shown/hidden and everything can be reordered, max 5 tabs.
enum BottomTab: String, CaseIterable, Identifiable, Hashable {
    case home
    case favorites
    case history
    case mine
    case search

    var id: String { rawValue }

    var title: String {
        switch self {
        case .home: return "首页"
        case .favorites: return "收藏"
        case .history: return "历史"
        case .mine: return "我的"
        case .search: return "搜索"
        }
    }

    var systemImage: String {
        switch self {
        case .home: return "house.fill"
        case .favorites: return "heart.fill"
        case .history: return "clock.fill"
        case .mine: return "person.crop.circle.fill"
        case .search: return "magnifyingglass"
        }
    }

    var isFixed: Bool { self == .home || self == .mine }

    /// Search is not part of the main tab capsule: on iOS 26 it is the
    /// fixed separate round search-role button at the trailing end,
    /// outside bottom-bar ordering/visibility entirely.
    var isMainCapsuleTab: Bool { self != .search }
    static let mainCapsuleTabs: [BottomTab] = allCases.filter(\.isMainCapsuleTab)

    static let orderKey = "bottom_tab_order"
    static let hiddenKey = "bottom_tab_hidden"
    static let showLabelsKey = "bottom_tab_show_labels"
    /// Main-capsule cap (search's separate button does not count).
    static let maxVisible = 4
    static let defaultOrder: [BottomTab] = [.home, .history, .favorites, .mine]
    /// First-run default: history and favorites shown. A stored
    /// hidden list (user toggled) is respected as-is.
    static let defaultHidden: Set<BottomTab> = []

    static func parseOrder(_ raw: String) -> [BottomTab] {
        // Stored orders from before the separate search button may
        // contain .search; it no longer participates in ordering.
        var tabs = raw.split(separator: ",")
            .compactMap { BottomTab(rawValue: String($0)) }
            .filter(\.isMainCapsuleTab)
        for tab in defaultOrder where !tabs.contains(tab) { tabs.append(tab) }
        return tabs
    }

    static func parseHidden(_ raw: String?) -> Set<BottomTab> {
        guard let raw else { return defaultHidden }
        return Set(raw.split(separator: ",").compactMap { BottomTab(rawValue: String($0)) })
            .subtracting([.home, .mine, .search])
    }

    static func visibleTabs(orderRaw: String, hiddenRaw: String?) -> [BottomTab] {
        let hidden = parseHidden(hiddenRaw)
        return Array(parseOrder(orderRaw).filter { !hidden.contains($0) }.prefix(maxVisible))
    }
}
