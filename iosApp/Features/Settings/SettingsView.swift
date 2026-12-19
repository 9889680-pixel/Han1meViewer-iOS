import SwiftUI
import Han1meShared

struct SettingsView: View {
    private let environment: SharedAppEnvironment

    @State private var selectedDomain = AppDomain.usesCustomMirror
        ? "custom:\(AppDomain.currentHomeURL)"
        : AppDomain.selectedPresetURL
    @State private var selectedSite = AppDomain.currentSite
    @State private var pendingSiteChange: PendingSiteChange?
    @State private var showCustomMirrorWarning = false
    @State private var showDomainSwitchConfirm = false

    // Preferences. Seeded with the REAL stored values in init() so the
    // controls render at their actual positions on first frame. Previously
    // these held hard-coded defaults and were overwritten by loadPreferences()
    // from .task AFTER `await refreshCacheSize()` — that late batch of ~9
    // @State writes landed inside the push transition window, which made
    // SwiftUI drop the push animation (and showed the sliders visibly jump
    // from default to real value).
    @State private var maxConcurrentDownloads: Int
    @State private var useBackupMediaCdn: Bool

    init(environment: SharedAppEnvironment) {
        self.environment = environment
        let prefs = environment.preferences()
        _maxConcurrentDownloads = State(initialValue: Int(prefs.maxConcurrentDownloads.get()))
        _useBackupMediaCdn = State(initialValue: prefs.useBackupMediaCdn.get())
    }

    var body: some View {
        List {
            uiSection
            downloadSettingsSection
            networkSettingsSection
        }
        .navigationTitle("网络")
        .hidesTabBarOnAppear()
        .alert("确认切换站点？", isPresented: domainSwitchBinding) {
            Button("取消", role: .cancel, action: cancelDomainSwitch)
            Button("切换", role: .destructive, action: confirmDomainSwitch)
        } message: {
            if let pendingSiteChange {
                Text("目标站点：") +
                    Text(verbatim: pendingSiteChange.displayURL) +
                    Text(verbatim: "\n") +
                    Text("确认后立即切换，不需要重启应用。")
            }
        }
        .alert("自定义镜像站警告", isPresented: $showCustomMirrorWarning) {
            Button("取消", role: .cancel, action: cancelDomainSwitch)
            Button("继续", role: .destructive) {
                showCustomMirrorWarning = false
                Task { @MainActor in
                    try? await Task.sleep(nanoseconds: 150_000_000)
                    if pendingSiteChange != nil {
                        showDomainSwitchConfirm = true
                    }
                }
            }
        } message: {
            Text("自定义镜像站不一定可用，也可能与主站存在差异。镜像站可读取登录凭据及 Cookie，请只使用可信地址。")
        }
    }

    // MARK: - Sections

    @ViewBuilder
    private var uiSection: some View {
        // The watched-badge / bottom-progress toggles moved to the
        // appearance page; this section only remains on iPad, where
        // the video card size entry lives.
        if VideoCardGridPreference.isAvailable {
            Section("界面") {
                NavigationLink {
                    VideoCardLayoutSettingsView()
                } label: {
                    SettingsNavigationRow(title: "视频卡片大小", systemImage: "square.grid.2x2")
                }
            }
        }
    }

    @ViewBuilder
    private var downloadSettingsSection: some View {
        Section("下载") {
            Stepper(value: $maxConcurrentDownloads, in: 1...5) {
                HStack {
                    Text("最大同时下载数")
                    Spacer()
                    Text("\(maxConcurrentDownloads)")
                        .foregroundStyle(.secondary)
                }
            }
            .onValueChange(of: maxConcurrentDownloads) { newValue in
                environment.preferences().maxConcurrentDownloads.set(value: Int32(newValue))
                DownloadManager.shared.notifyConcurrencySettingChanged()
            }
            Text("同时进行的下载任务数量上限，超出的会排队等待。")
                .font(.caption)
                .foregroundStyle(.secondary)
        }
    }

    @ViewBuilder
    private var networkSettingsSection: some View {
        Section {
            Picker("站点", selection: $selectedSite) {
                ForEach(AppSite.allCases) { site in
                    Text(verbatim: site.displayName).tag(site)
                }
            }
            .onValueChange(of: selectedSite) { newSite in
                guard newSite != AppDomain.currentSite else { return }
                // Site picker switches immediately unless
                // 外观 → 切站确认 is on. Domain / custom-mirror
                // changes below always keep their safety confirm.
                if AppDomain.siteSwitchConfirmationEnabled {
                    pendingSiteChange = .site(newSite)
                    showDomainSwitchConfirm = true
                } else {
                    AppDomain.applySite(newSite)
                }
            }

            Picker("站点域名", selection: $selectedDomain) {
                ForEach(AppDomain.options, id: \.url) { option in
                    (Text(verbatim: option.host) + Text(verbatim: " (") + Text(option.suffix) + Text(verbatim: ")"))
                        .tag(option.url)
                }
                if AppDomain.usesCustomMirror {
                    (Text(verbatim: AppDomain.displayHost(for: AppDomain.currentHomeURL)) +
                     Text(verbatim: " (") + Text("自定义") + Text(verbatim: ")"))
                        .tag("custom:\(AppDomain.currentHomeURL)")
                }
            }
            .onValueChange(of: selectedDomain) { newValue in
                requestDomainSwitch(to: newValue)
            }

            NavigationLink {
                CustomMirrorView(
                    initialConfiguration: CustomMirrorConfiguration(
                        enabled: AppDomain.usesCustomMirror,
                        homeURL: AppDomain.customMirrorSite,
                        appendPath: AppDomain.appendsCustomMirrorPath
                    ),
                    onSave: requestCustomMirrorSwitch
                )
            } label: {
                VStack(alignment: .leading, spacing: 3) {
                    SettingsNavigationRow(title: "自定义镜像站", systemImage: "network")
                    if AppDomain.usesCustomMirror {
                        Text(verbatim: AppDomain.customMirrorSite)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
            }
            // Backup media CDN rewrites Hanime-family media hosts only.
            if AppDomain.currentSite == .hanime1 {
                Toggle(isOn: $useBackupMediaCdn) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("使用备用媒体 CDN")
                        Text("主 CDN 无法访问时可开启。重新打开视频或刷新页面后生效。")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .onValueChange(of: useBackupMediaCdn) { newValue in
                    environment.preferences().useBackupMediaCdn.set(value: newValue)
                }
            }
        } header: {
            Text("网络")
        } footer: {
            Text("先选站点，再选该站点的域名。切换立即生效，不需要重启；各站点的登录、收藏与历史互不影响。主域名失效时可切备用域名。")
        }
    }

    private func requestDomainSwitch(to newDomain: String) {
        let currentSelection = AppDomain.usesCustomMirror
            ? "custom:\(AppDomain.currentHomeURL)"
            : AppDomain.selectedPresetURL
        guard newDomain != currentSelection else { return }
        selectedDomain = currentSelection
        pendingSiteChange = .preset(newDomain)
        showDomainSwitchConfirm = true
    }

    private func requestCustomMirrorSwitch(_ configuration: CustomMirrorConfiguration) {
        let current = CustomMirrorConfiguration(
            enabled: AppDomain.usesCustomMirror,
            homeURL: AppDomain.customMirrorSite,
            appendPath: AppDomain.appendsCustomMirrorPath
        )
        guard configuration != current else { return }
        pendingSiteChange = .custom(configuration)
        if configuration.enabled {
            showCustomMirrorWarning = true
            showDomainSwitchConfirm = false
        } else {
            showCustomMirrorWarning = false
            showDomainSwitchConfirm = true
        }
    }

    private func cancelDomainSwitch() {
        selectedSite = AppDomain.currentSite
        selectedDomain = AppDomain.usesCustomMirror
            ? "custom:\(AppDomain.currentHomeURL)"
            : AppDomain.selectedPresetURL
        pendingSiteChange = nil
        showCustomMirrorWarning = false
        showDomainSwitchConfirm = false
    }

    private func confirmDomainSwitch() {
        guard let pendingChange = pendingSiteChange else { return }
        switch pendingChange {
        case .site(let site):
            AppDomain.applySite(site)
        case .preset(let url):
            AppDomain.applyPreset(url)
        case .custom(let configuration):
            AppDomain.applyCustomMirror(
                url: configuration.homeURL,
                appendPath: configuration.appendPath,
                enabled: configuration.enabled
            )
        }
        UserDefaults.standard.synchronize()
        pendingSiteChange = nil
    }

    // MARK: - Helpers

    private var domainSwitchBinding: Binding<Bool> {
        Binding(
            get: { showDomainSwitchConfirm && pendingSiteChange != nil },
            set: { isPresented in
                if !isPresented {
                    cancelDomainSwitch()
                }
            }
        )
    }

}

private struct CustomMirrorView: View {
    let onSave: (CustomMirrorConfiguration) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var enabled: Bool
    @State private var draft: String
    @State private var appendPath: Bool
    @State private var validationMessage: String?
    @State private var testResult: CustomMirrorTestResult?
    @State private var isTesting = false
    @State private var testTask: Task<Void, Never>?

    init(
        initialConfiguration: CustomMirrorConfiguration,
        onSave: @escaping (CustomMirrorConfiguration) -> Void
    ) {
        self.onSave = onSave
        _enabled = State(initialValue: initialConfiguration.enabled)
        _draft = State(initialValue: initialConfiguration.homeURL)
        _appendPath = State(initialValue: initialConfiguration.appendPath)
    }

    var body: some View {
        Form {
            Section {
                Toggle("启用自定义镜像站", isOn: $enabled)

                TextField("例如 https://mirror.example.com/enter", text: $draft)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .keyboardType(.URL)
            } header: {
                Text("镜像站地址")
            } footer: {
                Text("请输入与主站结构相同、直达首页的 HTTPS 地址。支持根域名或 /enter 等首页路径；首页会按输入原样请求。")
            }

            Section("其他接口路径") {
                Picker("接口路径", selection: $appendPath) {
                    Text("跟随首页目录").tag(true)
                    Text("使用根域名").tag(false)
                }
                .pickerStyle(.inline)

                Text(appendPath
                     ? "例如：https://example.com/enter/search"
                     : "例如：https://example.com/search；首页仍按输入地址请求。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            if let validationMessage {
                Section {
                    Label(validationMessage, systemImage: "exclamationmark.triangle.fill")
                        .foregroundStyle(.red)
                }
            }

            Section {
                Button {
                    testConnection()
                } label: {
                    HStack {
                        Text("测试连接")
                        Spacer()
                        if isTesting { ProgressView() }
                    }
                }
                .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || isTesting)

                if let testResult {
                    Text(testResult.message)
                        .font(.caption)
                        .foregroundStyle(testResult.succeeded ? Color.green : Color.orange)
                }

                Button("保存并切换", action: save)
                    .frame(maxWidth: .infinity)
                    .disabled(enabled && draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .navigationTitle("自定义镜像站")
        .hidesTabBarOnAppear()
        .onDisappear {
            testTask?.cancel()
            testTask = nil
        }
    }

    private func save() {
        let normalized = AppDomain.normalizedCustomMirrorURL(from: draft)
        guard !enabled || normalized != nil else {
            validationMessage = String(localized: "请输入有效且直达首页的 HTTPS 地址。")
            return
        }
        onSave(CustomMirrorConfiguration(
            enabled: enabled,
            homeURL: normalized ?? "",
            appendPath: appendPath
        ))
        dismiss()
    }

    private func testConnection() {
        guard let normalized = AppDomain.normalizedCustomMirrorURL(from: draft) else {
            validationMessage = String(localized: "请输入有效且直达首页的 HTTPS 地址。")
            return
        }
        testTask?.cancel()
        validationMessage = nil
        testResult = nil
        isTesting = true
        let append = appendPath
        testTask = Task {
            let result = await CustomMirrorTester.test(homeURL: normalized, appendPath: append)
            guard !Task.isCancelled else { return }
            testResult = result
            isTesting = false
        }
    }
}

private struct CustomMirrorConfiguration: Equatable {
    let enabled: Bool
    let homeURL: String
    let appendPath: Bool
}

private enum PendingSiteChange {
    case site(AppSite)
    case preset(String)
    case custom(CustomMirrorConfiguration)

    var displayURL: String {
        switch self {
        case .site(let site): return site.displayName
        case .preset(let url): return url
        case .custom(let configuration):
            return configuration.enabled ? configuration.homeURL : AppDomain.selectedPresetURL
        }
    }
}

struct SettingsInfoRow: View {
    let title: LocalizedStringKey
    let value: String

    var body: some View {
        HStack {
            Text(title)
            Spacer()
            Text(value)
                .foregroundStyle(.secondary)
        }
    }
}

struct SettingsNavigationRow: View {
    let title: LocalizedStringKey
    let systemImage: String

    var body: some View {
        Label(title, systemImage: systemImage)
            .foregroundStyle(.primary)
    }
}
