import SwiftUI
import Han1meShared

/// Advanced settings, reached from Mine → 高级 (same level as 外观/播放）.
/// Moved verbatim out of SettingsView: local-data clearing, cache,
/// diagnostics log and crash report, with the same clearing scope,
/// storage keys and defaults. Settings no longer duplicates these.
struct AdvancedSettingsView: View {
    private let environment: SharedAppEnvironment

    @State private var activeConfirmation: SettingsConfirmation?
    @State private var resultMessage: String?
    @State private var cacheSizeText = String(localized: "计算中…")
    @State private var crashReportSummary: String? = nil
    @AppStorage(AppLogger.enabledKey) private var diagnosticLoggingEnabled = true
    @State private var logSizeText = "—"

    init(environment: SharedAppEnvironment) {
        self.environment = environment
    }

    var body: some View {
        List {
            localDataSection
            cacheSection
            diagnosticsSection
            crashReportSection
        }
        .navigationTitle("高级")
        .hidesTabBarOnAppear()
        .confirmationDialog(
            activeConfirmation?.title ?? "",
            isPresented: confirmationBinding,
            titleVisibility: .visible
        ) {
            if let activeConfirmation {
                Button(activeConfirmation.actionTitle, role: .destructive) {
                    perform(activeConfirmation)
                }
            }
            Button("取消", role: .cancel) {
                activeConfirmation = nil
            }
        }
        .alert("已完成", isPresented: resultBinding) {
            Button("好", role: .cancel) {
                resultMessage = nil
            }
        } message: {
            Text(resultMessage ?? "")
        }
        .task {
            await refreshCacheSize()
            await refreshLogSize()
            crashReportSummary = await CrashReporter.latestReportSummaryAsync()
        }
    }

    private func refreshLogSize() async {
        let bytes = await AppLogger.totalSizeBytesAsync()
        logSizeText = ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file)
    }

    @ViewBuilder
    private var localDataSection: some View {
        Section {
            localDataActions
        } header: {
            Text("本地数据")
        } footer: {
            Text("这里只清除 iOS 本地数据，不会修改网站账号里的在线记录。")
        }
    }

    @ViewBuilder
    private var cacheSection: some View {
        Section {
            Button(role: .destructive) {
                Task {
                    await refreshCacheSize()
                }
                activeConfirmation = .clearCache
            } label: {
                Label("清除缓存（\(cacheSizeText)）", systemImage: "trash")
            }
        } header: {
            Text("缓存")
        } footer: {
            Text("缓存包含图片和网络临时文件；清除后不会退出登录，也不会删除历史记录。")
        }
    }

    @ViewBuilder
    private var diagnosticsSection: some View {
        Section {
            Toggle("记录诊断日志", isOn: $diagnosticLoggingEnabled)

            HStack {
                Text("日志大小")
                Spacer()
                Text(logSizeText)
                    .foregroundStyle(.secondary)
            }

            ShareLink(item: AppLogger.logsDirectory()) {
                SettingsNavigationRow(title: "导出 / 分享日志", systemImage: "square.and.arrow.up")
            }

            Button(role: .destructive) {
                Task {
                    await AppLogger.clearAsync()
                    await refreshLogSize()
                }
            } label: {
                Text("清除日志")
            }
        } header: {
            Text("诊断日志")
        } footer: {
            Text("记录页面跳转与关键操作，分享前请检查日志中的使用记录，日志按大小滚动并自动清理。日志文件也可在「文件」App → 我的 iPhone/iPad → PlayHub → Logs 中找到，遇到问题时可导出并附到 GitHub issue。")
        }
    }

    @ViewBuilder
    private var crashReportSection: some View {
        if let crashReportSummary {
            Section {
                SettingsInfoRow(title: "上次异常", value: crashReportSummary)
            } header: {
                Text("崩溃报告")
            } footer: {
                Text("如果应用上次异常退出，这里会显示最后记录的异常摘要，帮助定位上次异常退出。")
            }
        }
    }

    @ViewBuilder
    private var localDataActions: some View {
        Button(role: .destructive) {
            activeConfirmation = .clearSearchHistory
        } label: {
            Label("清除搜索历史", systemImage: "magnifyingglass")
        }

        Button(role: .destructive) {
            activeConfirmation = .clearWatchHistory
        } label: {
            Label("清除本地观看历史", systemImage: "clock")
        }
    }

    private var confirmationBinding: Binding<Bool> {
        Binding(
            get: { activeConfirmation != nil },
            set: { isPresented in
                if !isPresented {
                    activeConfirmation = nil
                }
            }
        )
    }

    private var resultBinding: Binding<Bool> {
        Binding(
            get: { resultMessage != nil },
            set: { isPresented in
                if !isPresented {
                    resultMessage = nil
                }
            }
        )
    }

    private func perform(_ confirmation: SettingsConfirmation) {
        switch confirmation {
        case .clearSearchHistory:
            let feature = environment.searchFeature()
            Task {
                await Task.detached(priority: .utility) { _ = feature.clearHistory() }.value
                resultMessage = String(localized: "搜索历史已清除。")
            }
        case .clearWatchHistory:
            let feature = environment.watchHistoryFeature()
            Task {
                await Task.detached(priority: .utility) { _ = feature.clear() }.value
                resultMessage = String(localized: "本地观看历史已清除。")
            }
        case .clearCache:
            let oldSize = cacheSizeText
            Task {
                await CacheStorage.clearAsync()
                await refreshCacheSize()
                resultMessage = String(localized: "已清除 \(oldSize) 缓存。")
            }
        }
        activeConfirmation = nil
    }

    private func refreshCacheSize() async {
        cacheSizeText = await CacheStorage.formattedSizeAsync()
    }
}

private enum SettingsConfirmation: Identifiable {
    case clearSearchHistory
    case clearWatchHistory
    case clearCache

    var id: String {
        switch self {
        case .clearSearchHistory:
            return "clearSearchHistory"
        case .clearWatchHistory:
            return "clearWatchHistory"
        case .clearCache:
            return "clearCache"
        }
    }

    var title: String {
        switch self {
        case .clearSearchHistory:
            return String(localized: "确定清除搜索历史？")
        case .clearWatchHistory:
            return String(localized: "确定清除本地观看历史？")
        case .clearCache:
            return String(localized: "确定清除缓存？")
        }
    }

    var actionTitle: String {
        switch self {
        case .clearSearchHistory:
            return String(localized: "清除搜索历史")
        case .clearWatchHistory:
            return String(localized: "清除本地观看历史")
        case .clearCache:
            return String(localized: "清除缓存")
        }
    }
}

