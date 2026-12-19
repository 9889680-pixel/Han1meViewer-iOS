import SwiftUI
import UIKit
import Han1meShared

struct SearchView: View {
    // Keyword/launch state is shared with the UIKit search
    // controller in the tab container: typing and confirming in
    // the system search field write here, and this view renders
    // history/results. The field itself is not SwiftUI's.
    @ObservedObject private var state: SearchFieldState
    @State private var isLegacySearchPresented = false
    @StateObject private var viewModel: SearchViewModel
    private let videoFeature: VideoFeature
    private let commentFeature: CommentFeature

    init(
        environment: SharedAppEnvironment,
        state: SearchFieldState
    ) {
        self.videoFeature = environment.videoFeature()
        self.commentFeature = environment.commentFeature()
        _state = ObservedObject(wrappedValue: state)
        _viewModel = StateObject(wrappedValue: SearchViewModel(searchFeature: environment.searchFeature()))
    }

    var body: some View {
        CompatibleNavigationStack {
            VStack(spacing: 0) {
                RootLargeTitle(title: "搜索")
                content
            }
            .toolbar(.hidden, for: .navigationBar)
            .logScreen("Search")
            // No searchable here on iOS 26: the field is the
            // UIKit search controller in the tab container.
            // Legacy (<iOS 26, unreachable at the current
            // deployment target) still needs a field.
            .modifier(LegacySearchable(keyword: $state.keyword, isPresented: $isLegacySearchPresented))
            // Keyword-only search: no filter button/panel on any site.
            // Category browsing lives on the home page (rails' 更多 and
            // the 全部分类 grid), not in search.
            .onSubmit(of: .search) {
                let trimmed = state.keyword.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !trimmed.isEmpty else { return }
                // Keep search presented after submitting (Aidoku/iOS 26):
                // the keyboard dismisses and the field shrinks into the
                // bottom bar; scrolling results minimizes the bar (see
                // tabBarMinimizeBehavior in Han1meViewerApp), tapping
                // the field re-expands it, and the system X cancels
                // back to the full tab bar.
                viewModel.search(keyword: state.keyword)
            }
            .background(SearchTextFieldReturnKeyEnabler())
            .onAppear {
                if #available(iOS 26.0, *) {
                    // The search tab's automaticallyActivatesSearch
                    // expands the field; nothing to present here.
                } else {
                    DispatchQueue.main.async { isLegacySearchPresented = true }
                }
                // Settings can clear history while this tab retains its model.
                if case .idle = viewModel.state {
                    viewModel.loadHistory()
                }
                // Reopening search with an empty field must not
                // keep showing the last search's results.
                if state.keyword.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                   state.launchRequest == nil,
                   viewModel.hasActiveKeywordSearch {
                    viewModel.showHistory()
                }
                consumeLaunchRequestIfNeeded()
            }
            .onValueChange(of: state.launchRequest?.id) { _ in
                consumeLaunchRequestIfNeeded()
            }
            .onValueChange(of: state.keyword) { keyword in
                // Clearing the field (system X / deleting text)
                // drops stale results back to search history.
                if keyword.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                   state.launchRequest == nil,
                   viewModel.hasActiveKeywordSearch {
                    viewModel.showHistory()
                }
            }
            .onDisappear { isLegacySearchPresented = false }
        }
    }

    /// Search field for the legacy tab bar only; on iOS 26 the
    /// UIKit search controller owns presentation.
    private struct LegacySearchable: ViewModifier {
        @Binding var keyword: String
        @Binding var isPresented: Bool
        func body(content: Content) -> some View {
            if #available(iOS 26.0, *) {
                content
            } else {
                content.searchable(
                    text: $keyword,
                    isPresented: $isPresented,
                    placement: .automatic,
                    prompt: "搜索影片、标签或作者"
                )
            }
        }
    }

    @ViewBuilder
    private var content: some View {
        switch viewModel.state {
        case .idle:
            idleContent
        case .loading:
            VStack {
                Spacer()
                ProgressView()
                Spacer()
            }
        case .failed(let message):
            VStack(spacing: 12) {
                Image(systemName: "wifi.exclamationmark")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
                Text("搜索失败")
                    .font(.headline)
                Text(message)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                Button("重试") {
                    viewModel.search(keyword: state.keyword)
                }
                .buttonStyle(.borderedProminent)
                CloudflareVerifyButton(errorMessage: message)
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        case .loaded(let snapshot), .loadingMore(let snapshot):
            // Aidoku-style results: always a cover grid (no list mode),
            // paginated as cells appear.
            resultGrid(snapshot: snapshot)
        }
    }

    private var idleContent: some View {
        Group {
            if viewModel.history.isEmpty {
                VStack(spacing: 12) {
                    Image(systemName: "magnifyingglass")
                        .font(.system(size: 36, weight: .semibold))
                        .foregroundStyle(.secondary)
                    Text("暂无搜索历史")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Color(.systemBackground))
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        HStack {
                            Text("搜索历史")
                                .font(.title2.weight(.bold))
                            Spacer()
                            Button("清空") {
                                viewModel.clearHistory()
                            }
                            .font(.caption)
                        }

                        VStack(spacing: 0) {
                            ForEach(viewModel.history) { item in
                                Button {
                                    state.keyword = item.keyword
                                    viewModel.restoreFromHistory(item)
                                } label: {
                                    HStack {
                                        Image(systemName: "clock.arrow.circlepath")
                                            .foregroundStyle(.secondary)
                                        VStack(alignment: .leading, spacing: 3) {
                                            Text(item.title)
                                                .font(.body)
                                                .foregroundStyle(.primary)

                                            if item.hasKeyword && item.hasFilterSummary {
                                                Text(item.filterSummary)
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                            }
                                        }
                                        Spacer()
                                        Image(systemName: "chevron.right")
                                            .font(.caption.weight(.semibold))
                                            .foregroundStyle(.tertiary)
                                    }
                                    .padding(.vertical, 13)
                                }
                                if item.id != viewModel.history.last?.id {
                                    Divider()
                                        .padding(.leading, 28)
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 20)
                    .padding(.vertical, 18)
                }
                .scrollDismissesKeyboard(.immediately)
                .background(Color(.systemBackground))
            }
        }
    }

    private func consumeLaunchRequestIfNeeded() {
        guard let request = state.launchRequest else {
            return
        }
        state.launchRequest = nil
        if let requestKeyword = request.keyword {
            state.keyword = requestKeyword
            viewModel.search(keyword: requestKeyword, recordHistory: false)
        } else {
            // Home-section lists normally open via ArtistVideosView; keep
            // this path working for any section launch into the search tab.
            state.keyword = ""
            if !viewModel.openSectionRoute(request) {
                Task {
                    let catalog = await viewModel.loadCatalog()
                    viewModel.openHomeSection(request, catalog: catalog)
                }
            }
        }
    }

    private func resultGrid(snapshot: SearchScreenSnapshot) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                resultHeading
                if snapshot.results.isEmpty {
                    Text("没有找到结果。")
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                } else {
                    // Two columns on phone (16:9 covers; Aidoku's
                    // three portrait columns scaled to video), the
                    // iPad column preference still overrides.
                    VideoCardGrid(defaultColumns: Array(repeating: GridItem(.flexible(minimum: 0), spacing: 12), count: 2)) {
                        ForEach(snapshot.results) { video in
                            resultLink(video) {
                                SearchVideoCard(video: video, coverLayout: resultCoverLayout, plainGrid: true)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    searchFooter(snapshot: snapshot)
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        // Aidoku: scrolling search results dismisses the keyboard,
        // which is what lets the bottom bar shrink to its pill form.
        .scrollDismissesKeyboard(.immediately)
        .background(Color(.systemBackground))
        .refreshable { await viewModel.refresh() }
    }

    private var resultCoverLayout: VideoCoverLayout {
        // 16:9 landscape, except portrait-poster sites .
        AppDomain.currentSite.coverLayout
    }

    private var resultHeading: some View {
        HStack {
            Text("结果")
            Spacer()
            Button {
                state.keyword = ""
                viewModel.showHistory()
            } label: {
                Image(systemName: "clock.arrow.circlepath")
                    .font(.subheadline.weight(.semibold))
            }
            .buttonStyle(.plain)
            .accessibilityLabel("返回搜索历史")
            .foregroundStyle(.secondary)
        }
    }

    private func resultLink<Label: View>(
        _ video: SearchVideoRow,
        @ViewBuilder label: @escaping () -> Label
    ) -> some View {
        NavigationLink {
            VideoDetailView(
                videoCode: video.videoCode,
                videoFeature: videoFeature,
                commentFeature: commentFeature,
                preview: VideoDetailPreview(
                    videoCode: video.videoCode,
                    title: video.title,
                    coverUrl: video.coverUrl,
                    artist: video.artist,
                    views: video.views,
                    uploadTime: video.uploadTime
                )
            )
        } label: {
            label()
        }
        .onAppear {
            viewModel.loadMoreIfNeeded(currentItemID: video.id)
        }
    }

    @ViewBuilder
    private func searchFooter(snapshot: SearchScreenSnapshot) -> some View {
        PaginationFooterView(
            isLoadingMore: {
                if case .loadingMore = viewModel.state { return true }
                return false
            }(),
            hasNext: snapshot.hasNext,
            loadMoreError: snapshot.loadMoreError,
            isEmpty: snapshot.results.isEmpty,
            onRetry: {
                viewModel.loadMoreIfNeeded(currentItemID: snapshot.results.last?.id)
            }
        )
    }

}
