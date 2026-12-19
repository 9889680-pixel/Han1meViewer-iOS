import SwiftUI
import WebKit
import Han1meShared

struct MineView: View {
    private let environment: SharedAppEnvironment
    private let webLoginFeature: WebLoginFeature

    @StateObject private var viewModel: MineViewModel
    @State private var activeAlert: MineAlert?
    @State private var selectedSite = AppDomain.currentSite

    init(environment: SharedAppEnvironment) {
        self.environment = environment
        let webLoginFeature = environment.webLoginFeature()
        self.webLoginFeature = webLoginFeature
        _viewModel = StateObject(
            wrappedValue: MineViewModel(
                webLoginFeature: webLoginFeature,
                homeFeature: environment.homeFeature()
            )
        )
    }

    var body: some View {
        CompatibleNavigationStack {
            VStack(spacing: 0) {
                RootLargeTitle(title: "我的")
                List {
                Section {
                    if viewModel.isLoggedIn {
                        // Logged-in (or cached-as-logged-in): tapping the
                        // card logs out. The background check runs silently;
                        // only a small trailing spinner / re-login hint
                        // appears inside the card.
                        Button {
                            activeAlert = .confirmLogout
                        } label: {
                            MineAccountRow(
                                isLoggedIn: true,
                                isChecking: viewModel.isCheckingLogin,
                                needsReLogin: viewModel.needsReLogin,
                                profile: viewModel.profile
                            )
                        }
                        .buttonStyle(.plain)
                        .disabled(viewModel.isCheckingLogin)
                    } else if AppDomain.currentSite.loginPath == nil {
                        MineAccountRow(
                            isLoggedIn: false,
                            isChecking: false,
                            needsReLogin: false,
                            profile: viewModel.profile,
                            noLoginSite: true
                        )
                    } else {
                        NavigationLink {
                            LoginView(
                                webLoginFeature: webLoginFeature,
                                onLoginSuccess: {
                                    viewModel.markLoggedIn()
                                    activeAlert = .loginSuccess
                                }
                            )
                        } label: {
                            MineAccountRow(
                                isLoggedIn: false,
                                isChecking: viewModel.isCheckingLogin,
                                needsReLogin: viewModel.needsReLogin,
                                profile: viewModel.profile
                            )
                        }
                    }
                }

                // Final layout, uniform on all sites. Card 1: appearance,
                // site switcher, local favorites, local history, downloads.
                // Card 2: playback, network (the former Settings page),
                // advanced. No watch-later, playlists or online history;
                // login above is the only online account function.
                Section {
                    NavigationLink {
                        AppearanceSettingsView(environment: environment)
                    } label: {
                        MineMenuRow(title: "外观", systemImage: "circle.lefthalf.filled")
                    }
                    // Copy of the network page site switcher: same
                    // picker, same applySite path. Switches
                    // immediately unless 外观 → 切站确认 is on.
                    // The network page row stays as well.
                    Picker(selection: $selectedSite) {
                        ForEach(AppSite.allCases) { site in
                            Text(verbatim: site.displayName).tag(site)
                        }
                    } label: {
                        Label("来源", systemImage: "globe")
                            .foregroundStyle(.primary)
                    }
                    .onValueChange(of: selectedSite) { newSite in
                        guard newSite != AppDomain.currentSite else { return }
                        if AppDomain.siteSwitchConfirmationEnabled {
                            activeAlert = .confirmSiteSwitch(newSite)
                        } else {
                            AppDomain.applySite(newSite)
                        }
                    }
                    NavigationLink {
                        LocalLibraryView(
                            title: String(localized: "收藏"),
                            emptyMessage: String(localized: "暂无收藏影片"),
                            kind: .favorites,
                            environment: environment
                        )
                    } label: {
                        MineMenuRow(title: "收藏", systemImage: "heart")
                    }
                    NavigationLink {
                        WatchHistoryView(environment: environment)
                    } label: {
                        MineMenuRow(title: "历史", systemImage: "clock")
                    }
                    NavigationLink {
                        DownloadsView(environment: environment)
                    } label: {
                        MineMenuRow(title: "下载", systemImage: "arrow.down.circle")
                    }
                }

                Section {
                    NavigationLink {
                        PlaybackSettingsView(environment: environment)
                    } label: {
                        MineMenuRow(title: "播放", systemImage: "play.circle")
                    }
                    NavigationLink {
                        SettingsView(environment: environment)
                    } label: {
                        MineMenuRow(title: "网络", systemImage: "network")
                    }
                    NavigationLink {
                        AdvancedSettingsView(environment: environment)
                    } label: {
                        MineMenuRow(title: "高级", systemImage: "wrench.and.screwdriver")
                    }
                }

                // Only show the generic error banner for errors that the
                // account card isn't already surfacing (the card shows its
                // own "请重新登录" hint when needsReLogin is set).
                if let message = viewModel.errorMessage, !viewModel.needsReLogin {
                    Section {
                        Label(message, systemImage: "exclamationmark.triangle")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                        CloudflareVerifyButton(errorMessage: message)
                        Button("重试") { viewModel.refreshLoginState(force: true) }
                            .disabled(viewModel.isCheckingLogin)
                    }
                }
            }
            }
            .background(Color(.systemGroupedBackground))
            .toolbar(.hidden, for: .navigationBar)
            .logScreen("Mine")
            .task {
                viewModel.refreshLoginState()
            }
            .alert(item: $activeAlert) { alert in
                switch alert {
                case .loginSuccess:
                    return Alert(
                        title: Text("登录成功"),
                        message: Text("已同步网页登录状态。"),
                        dismissButton: .default(Text("好"))
                    )
                case .confirmLogout:
                    return Alert(
                        title: Text("退出登录"),
                        message: Text("确定要清除当前登录状态吗？"),
                        primaryButton: .destructive(Text("退出登录")) {
                            logout()
                        },
                        secondaryButton: .cancel(Text("取消"))
                    )
                case .loggedOut:
                    return Alert(
                        title: Text("已退出登录"),
                        message: Text("本地登录状态已清除。"),
                        dismissButton: .default(Text("好"))
                    )
                case .confirmSiteSwitch(let site):
                    return Alert(
                        title: Text("确认切换站点？"),
                        message: Text("目标站点：") +
                            Text(verbatim: site.displayName) +
                            Text(verbatim: "\n") +
                            Text("确认后立即切换，不需要重启应用。"),
                        primaryButton: .destructive(Text("切换")) {
                            AppDomain.applySite(site)
                            UserDefaults.standard.synchronize()
                        },
                        secondaryButton: .cancel(Text("取消")) {
                            selectedSite = AppDomain.currentSite
                        }
                    )
                case .notMigrated(let title):
                    return Alert(
                        title: Text(title),
                        message: Text("这个功能还没有迁移到 iOS，后续会按优先级接入真实实现。"),
                        dismissButton: .default(Text("好"))
                    )
                }
            }
        }
        .onDisappear {
            viewModel.cancelSessionRefresh()
        }
    }

    private func logout() {
        viewModel.logout(
            clearWebViewCookies: clearWebViewCookies,
            onSuccess: {
                environment.clearCachedCurrentUserId()
                activeAlert = .loggedOut
            }
        )
    }

    private func clearWebViewCookies() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            clearHanimeWebViewCookies {
                continuation.resume()
            }
        }
    }

    private func clearHanimeWebViewCookies(completion: @escaping () -> Void) {
        let dataStore = WKWebsiteDataStore.default()
        let cookieStore = dataStore.httpCookieStore
        let currentHost = AppDomain.currentHost
        cookieStore.getAllCookies { cookies in
            let hanimeCookies = cookies.filter { cookie in
                AppDomain.cookieDomain(cookie.domain, matches: currentHost)
            }

            guard !hanimeCookies.isEmpty else {
                completion()
                return
            }

            let group = DispatchGroup()
            hanimeCookies.forEach { cookie in
                group.enter()
                cookieStore.delete(cookie) {
                    group.leave()
                }
            }
            group.notify(queue: .main) {
                completion()
            }
        }
    }
}

private enum MineAlert: Identifiable {
    case loginSuccess
    case confirmLogout
    case loggedOut
    case confirmSiteSwitch(AppSite)
    case notMigrated(String)

    var id: String {
        switch self {
        case .loginSuccess:
            return "loginSuccess"
        case .confirmLogout:
            return "confirmLogout"
        case .loggedOut:
            return "loggedOut"
        case .confirmSiteSwitch(let site):
            return "confirmSiteSwitch-\(site.rawValue)"
        case .notMigrated(let title):
            return "notMigrated-\(title)"
        }
    }
}

private struct MineAccountRow: View {
    let isLoggedIn: Bool
    let isChecking: Bool
    let needsReLogin: Bool
    let profile: MineProfileSnapshot
    var noLoginSite: Bool = false

    var body: some View {
        HStack(spacing: 12) {
            avatar
                .frame(width: 42, height: 42)
                .clipShape(Circle())

            VStack(alignment: .leading, spacing: 3) {
                Text(displayName)
                    .foregroundStyle(.primary)
                Text(subtitle)
                    .font(.footnote)
                    .foregroundStyle(needsReLogin ? Color.red : Color.secondary)
            }

            Spacer()

            // Background-check indicator lives inside the card on the right,
            // so the login verification never blocks or reshuffles the UI.
            if isChecking {
                ProgressView()
                    .controlSize(.small)
            }
        }
        .padding(.vertical, 2)
    }

    private var subtitle: String {
        if noLoginSite {
            return "本站无账号系统，浏览播放不受影响"
        }
        if needsReLogin {
            return String(localized: "登录已失效，请重新登录")
        }
        if isLoggedIn {
            return String(localized: "mine.login.logout_hint")
        }
        return String(localized: "mine.login.web_hint")
    }

    private var displayName: String {
        if noLoginSite {
            return "本站无需登录"
        }
        guard isLoggedIn else {
            return String(localized: "mine.account.login")
        }
        return profile.username?.isEmpty == false ? profile.username! : String(localized: "mine.account.logged_in")
    }

    @ViewBuilder
    private var avatar: some View {
        if isLoggedIn, let avatarUrl = profile.avatarUrl, !avatarUrl.isEmpty {
            CachedRemoteImage(urlString: avatarUrl, resizeWidth: 42)
        } else {
            ZStack {
                // Logged-in placeholder uses the neutral primary tint
                // (black/white adaptive) rather than the accent colour.
                Circle()
                    .fill(isLoggedIn ? Color.primary.opacity(0.08) : Color.accentColor.opacity(0.12))
                Image(systemName: isLoggedIn ? "person.crop.circle.fill" : "person.crop.circle.badge.checkmark")
                    .foregroundStyle(isLoggedIn ? Color.primary : Color.accentColor)
                    .imageScale(.large)
            }
        }
    }
}

private struct MineMenuRow: View {
    let title: LocalizedStringKey
    let systemImage: String

    var body: some View {
        Label(title, systemImage: systemImage)
            .foregroundStyle(.primary)
    }
}
