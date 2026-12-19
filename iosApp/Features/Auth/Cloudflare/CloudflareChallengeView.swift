import SwiftUI
import UIKit
import WebKit
import Han1meShared

/// Presents `CloudflareChallengeView` modally on the topmost active
/// `UIViewController` instead of a root-level SwiftUI `.fullScreenCover`.
/// This ensures challenges triggered inside `.sheet` contexts (e.g.
/// `CommentRepliesView` or deep-linked `VideoDetailView`) still present
/// reliably and never wedge `CloudflareRetryCenter`.
@MainActor
private final class CloudflareTopMostPresenter: ObservableObject {
    /// Strong until finish: a weak host could dealloc while
    /// presented (site-switch teardown), leaving isPresenting
    /// stuck with nothing on screen.
    private var presentedHost: UIViewController?
    private var isPresenting = false
    private var retryWorkItem: DispatchWorkItem?
    private var watchdogWorkItem: DispatchWorkItem?
    private var presentationStartedAt: Date?
    private var siteChangeObserver: NSObjectProtocol?

    init() {
        // Site switch: any challenge sheet / pending retry from
        // the old site must not survive into the new site's tree
        // (91 -> AVToday pure white: the old CF host was torn
        // down with the old tree while waiters stayed parked).
        siteChangeObserver = NotificationCenter.default.addObserver(
            forName: AppDomain.siteChangedNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.cancelForSiteSwitch() }
        }
    }

    deinit {
        if let siteChangeObserver {
            NotificationCenter.default.removeObserver(siteChangeObserver)
        }
    }

    private func cancelForSiteSwitch() {
        let wasActive = isPresenting || presentedHost != nil || retryWorkItem != nil
        retryWorkItem?.cancel()
        retryWorkItem = nil
        watchdogWorkItem?.cancel()
        watchdogWorkItem = nil
        let host = presentedHost
        presentedHost = nil
        presentationStartedAt = nil
        isPresenting = false
        if let host, host.presentingViewController != nil, !host.isBeingDismissed {
            host.dismiss(animated: false)
        }
        if wasActive {
            CloudflareRetryCenter.signalFailed(
                reason: String(localized: "Cloudflare 验证已取消"))
        }
    }

    func present(url: URL, cloudflareFeature: CloudflareFeature) {
        if isPresenting {
            // A sheet is up (or a presentation retry is pending):
            // the new waiter resolves with that sheet. But a stuck
            // flag with no host and no pending retry would wedge
            // every later waiter forever — the caller spins with
            // no sheet and no error — so recover and present. Same
            // for a host that was handed to present() but never
            // actually appeared (presenting VC was mid-teardown
            // during a site-switch tree rebuild): after a grace
            // period with no presenting controller, reset.
            let hostNeverAppeared = presentedHost != nil
                && presentedHost?.presentingViewController == nil
                && presentedHost?.isBeingPresented == false
                && (presentationStartedAt.map { Date().timeIntervalSince($0) > 2 } ?? false)
            guard (presentedHost == nil && retryWorkItem == nil) || hostNeverAppeared else { return }
            presentedHost = nil
            presentationStartedAt = nil
            isPresenting = false
        }
        guard presentedHost == nil else { return }
        isPresenting = true
        attemptPresentation(url: url, cloudflareFeature: cloudflareFeature, remainingRetries: 6)
    }

    private func attemptPresentation(
        url: URL,
        cloudflareFeature: CloudflareFeature,
        remainingRetries: Int
    ) {
        guard let topVC = Self.topMostViewController() else {
            finish(outcome: .failed(String(localized: "Cloudflare 验证已取消")))
            return
        }
        if topVC.isBeingPresented || topVC.isBeingDismissed {
            if remainingRetries > 0 {
                let item = DispatchWorkItem { [weak self] in
                    self?.retryWorkItem = nil
                    self?.attemptPresentation(
                        url: url,
                        cloudflareFeature: cloudflareFeature,
                        remainingRetries: remainingRetries - 1
                    )
                }
                retryWorkItem?.cancel()
                retryWorkItem = item
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.15, execute: item)
            } else {
                finish(outcome: .failed(String(localized: "Cloudflare 验证已取消")))
            }
            return
        }

        var didFinish = false
        let complete: (ChallengeOutcome) -> Void = { [weak self] outcome in
            guard !didFinish else { return }
            didFinish = true
            self?.dismissAndFinish(outcome: outcome)
        }

        let view = CloudflareChallengeView(
            url: url,
            cloudflareFeature: cloudflareFeature,
            onResolved: { complete(.resolved) },
            onCancelled: { reason in complete(.failed(reason)) }
        )
        let host = UIHostingController(rootView: view)
        host.modalPresentationStyle = .fullScreen
        host.view.backgroundColor = .systemBackground
        presentedHost = host
        presentationStartedAt = Date()
        topVC.present(host, animated: true)
        // Watchdog: present() handed to a view controller that
        // is being torn down (site-switch tree rebuild) can
        // silently never appear, parking every waiter behind a
        // sheet that is not there. If the host has not appeared
        // within 2s, fail the waiters immediately so callers
        // land on their error state instead of hanging.
        watchdogWorkItem?.cancel()
        let watchdog = DispatchWorkItem { [weak self] in
            guard let self, self.isPresenting else { return }
            // Self-heal every stuck shape: host gone while the
            // flag says presenting, host never attached to a
            // window, or host presented by a torn-down parent.
            let host = self.presentedHost
            if host == nil
                || host?.view.window == nil
                || (host?.presentingViewController == nil && host?.isBeingPresented == false) {
                self.finish(outcome: .failed(String(localized: "Cloudflare 验证页面未能打开，请重试。")))
            }
        }
        watchdogWorkItem = watchdog
        DispatchQueue.main.asyncAfter(deadline: .now() + 2, execute: watchdog)
    }

    private func dismissAndFinish(outcome: ChallengeOutcome) {
        retryWorkItem?.cancel()
        retryWorkItem = nil
        watchdogWorkItem?.cancel()
        watchdogWorkItem = nil
        guard let host = presentedHost else {
            finish(outcome: outcome)
            return
        }
        presentedHost = nil
        if host.presentingViewController != nil && !host.isBeingDismissed {
            host.dismiss(animated: true) { [weak self] in
                self?.finish(outcome: outcome)
            }
        } else {
            finish(outcome: outcome)
        }
    }

    private func finish(outcome: ChallengeOutcome) {
        retryWorkItem?.cancel()
        retryWorkItem = nil
        watchdogWorkItem?.cancel()
        watchdogWorkItem = nil
        presentedHost = nil
        presentationStartedAt = nil
        isPresenting = false
        switch outcome {
        case .resolved:
            CloudflareRetryCenter.signalResolved()
        case .failed(let reason):
            CloudflareRetryCenter.signalFailed(reason: reason)
        }
    }

    private static func topMostViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let activeScene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first
        let keyWindow = activeScene?.windows.first(where: { $0.isKeyWindow }) ?? activeScene?.windows.first
        guard var top = keyWindow?.rootViewController else { return nil }
        while let next = top.presentedViewController, !next.isBeingDismissed {
            top = next
        }
        return top
    }
}

struct CloudflareChallengePresenter: ViewModifier {
    let cloudflareFeature: CloudflareFeature?

    @StateObject private var presenter = CloudflareTopMostPresenter()

    func body(content: Content) -> some View {
        content
            .onReceive(NotificationCenter.default.publisher(for: CloudflareChallengeCenter.requestNotification)) { notification in
                let url = (notification.userInfo?[CloudflareChallengeCenter.urlKey] as? URL)
                    ?? URL(string: AppDomain.cloudflareChallengeURL)
                guard let url else { return }
                guard let cloudflareFeature else { return }
                presenter.present(url: url, cloudflareFeature: cloudflareFeature)
            }
    }
}

private enum ChallengeOutcome {
    case resolved
    case failed(String)
}

private struct CloudflareChallengeView: View {
    let url: URL
    let cloudflareFeature: CloudflareFeature
    let onResolved: () -> Void
    let onCancelled: (String) -> Void

    @State private var status: ChallengeStatus = .loading
    @State private var didFinish = false

    var body: some View {
        CompatibleNavigationStack {
            VStack(spacing: 0) {
                CloudflareStatusBar(status: status)

                CloudflareWebView(
                    url: url,
                    cloudflareFeature: cloudflareFeature,
                    status: $status,
                    onResolved: {
                        guard !didFinish else { return }
                        didFinish = true
                        onResolved()
                    }
                )
            }
            .navigationTitle("Cloudflare")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button(isVerified ? "完成" : "取消") {
                        if isVerified {
                            finishChallenge()
                        } else {
                            cancelChallenge()
                        }
                    }
                }
            }
        }
        .onDisappear { cancelChallenge() }
    }

    private var isVerified: Bool {
        status == .importing || status == .resolved
    }

    @MainActor
    private func finishChallenge() {
        guard !didFinish else { return }
        didFinish = true
        onResolved()
    }

    @MainActor
    private func cancelChallenge() {
        guard !didFinish else { return }
        didFinish = true
        let reason: String
        if case .failed(let message) = status {
            reason = message
        } else {
            reason = String(localized: "Cloudflare 验证已取消")
        }
        onCancelled(reason)
    }
}

private enum ChallengeStatus: Equatable {
    case loading
    case waiting
    /// On a site gate page (e.g. 91Porn's age confirmation) that is
    /// neither a Cloudflare challenge nor real content yet.
    case gate
    case importing
    case resolved
    case failed(String)
}

private struct CloudflareStatusBar: View {
    let status: ChallengeStatus

    var body: some View {
        HStack(spacing: 8) {
            switch status {
            case .loading:
                ProgressView()
                Text("正在打开验证页面")
            case .waiting:
                Label("请在网页中完成验证", systemImage: "shield")
            case .gate:
                Label("请点页面中的年龄确认进入站点，进入后自动同步", systemImage: "shield")
            case .importing:
                ProgressView()
                Text("正在同步 Cloudflare Cookie")
            case .resolved:
                Label("Cloudflare 验证已同步", systemImage: "checkmark.shield.fill")
                    .foregroundStyle(.green)
            case .failed(let message):
                Label(message, systemImage: "exclamationmark.triangle")
                    .foregroundStyle(.orange)
            }
        }
        .font(.footnote)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(Color(.secondarySystemBackground))
    }
}

private struct CloudflareWebView: UIViewRepresentable {
    let url: URL
    let cloudflareFeature: CloudflareFeature
    @Binding var status: ChallengeStatus
    let onResolved: () -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(
            cloudflareFeature: cloudflareFeature,
            challengeURL: url,
            status: $status,
            onResolved: onResolved
        )
    }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()
        configuration.defaultWebpagePreferences.allowsContentJavaScript = true

        let webView = WKWebView(frame: .zero, configuration: configuration)
        if #available(iOS 26.0, *) {
            webView.scrollView.topEdgeEffect.style = .soft
        }
        webView.customUserAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
        webView.navigationDelegate = context.coordinator
        webView.allowsBackForwardNavigationGestures = true
        configuration.websiteDataStore.httpCookieStore.add(context.coordinator)

        context.coordinator.prepareAndLoad(url: url, in: webView)
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {}

    static func dismantleUIView(_ webView: WKWebView, coordinator: Coordinator) {
        webView.configuration.websiteDataStore.httpCookieStore.remove(coordinator)
        webView.navigationDelegate = nil
        coordinator.detachWebView()
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKHTTPCookieStoreObserver {
        private let cloudflareFeature: CloudflareFeature
        private let challengeHost: String
        private let status: Binding<ChallengeStatus>
        private let onResolved: () -> Void
        private weak var webView: WKWebView?

        private var isImporting = false
        private var didResolve = false
        private let importStateQueue = DispatchQueue(label: "com.han1me.cf-import-state")
        private var pendingCookiesChangedWorkItem: DispatchWorkItem?
        private var baselineClearanceValue: String?
        private var hasFinishedMainFrame = false
        private var mainFramePassedChallenge = false
        private var navigationGeneration = 0
        private var pollTimer: Timer?

        init(cloudflareFeature: CloudflareFeature, challengeURL: URL, status: Binding<ChallengeStatus>, onResolved: @escaping () -> Void) {
            self.cloudflareFeature = cloudflareFeature
            self.challengeHost = challengeURL.host?.lowercased() ?? ""
            self.status = status
            self.onResolved = onResolved
        }

        func prepareAndLoad(url: URL, in webView: WKWebView) {
            self.webView = webView
            status.wrappedValue = .loading
            webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self, weak webView] cookies in
                guard let self, let webView, !self.isResolved else { return }
                self.baselineClearanceValue = self.clearanceCookie(in: cookies)?.value
                webView.load(URLRequest(url: url))
            }
            startPolling()
        }

        private func startPolling() {
            pollTimer?.invalidate()
            let timer = Timer(timeInterval: 1.0, repeats: true) { [weak self] _ in
                guard let self, let webView = self.webView, !self.isResolved else { return }
                self.evaluateChallengeCompletion(in: webView)
            }
            pollTimer = timer
            RunLoop.main.add(timer, forMode: .common)
        }

        private func stopPolling() {
            pollTimer?.invalidate()
            pollTimer = nil
        }

        func detachWebView() {
            stopPolling()
            pendingCookiesChangedWorkItem?.cancel()
            pendingCookiesChangedWorkItem = nil
            webView = nil
        }

        // MARK: - WKHTTPCookieStoreObserver

        func cookiesDidChange(in cookieStore: WKHTTPCookieStore) {
            guard !isResolved else { return }

            pendingCookiesChangedWorkItem?.cancel()

            let workItem = DispatchWorkItem { [weak self, weak webView] in
                guard let self, let webView, !self.isResolved else { return }
                self.evaluateChallengeCompletion(in: webView)
            }
            pendingCookiesChangedWorkItem = workItem
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.0, execute: workItem)
        }

        // MARK: - WKNavigationDelegate

        func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
            navigationGeneration += 1
            pendingCookiesChangedWorkItem?.cancel()
            pendingCookiesChangedWorkItem = nil
            hasFinishedMainFrame = false
            mainFramePassedChallenge = false
            if status.wrappedValue != .importing {
                status.wrappedValue = .loading
            }
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationResponse: WKNavigationResponse,
            decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void
        ) {
            if navigationResponse.isForMainFrame {
                if let response = navigationResponse.response as? HTTPURLResponse {
                    let isSuccessStatus = (200..<300).contains(response.statusCode)
                    let hasMitigatedHeader = response.allHeaderFields.contains { key, value in
                        guard String(describing: key).lowercased() == "cf-mitigated" else { return false }
                        let normalized = String(describing: value).lowercased()
                        return normalized == "challenge" || normalized == "true"
                    }
                    let hostMatches = matchesChallengeHost(response.url?.host)
                    mainFramePassedChallenge = isSuccessStatus && !hasMitigatedHeader && hostMatches
                } else {
                    mainFramePassedChallenge = false
                }
            }
            decisionHandler(.allow)
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            guard !isResolved else { return }
            hasFinishedMainFrame = true
            if status.wrappedValue != .importing {
                status.wrappedValue = .waiting
            }
            evaluateChallengeCompletion(in: webView)
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            guard !Self.isBenignNavigationInterruption(error) else { return }
            status.wrappedValue = .failed(ErrorMessage.userFriendly(error))
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            guard !Self.isBenignNavigationInterruption(error) else { return }
            status.wrappedValue = .failed(ErrorMessage.userFriendly(error))
        }

        private func evaluateChallengeCompletion(in webView: WKWebView) {
            guard !isResolved, matchesChallengeHost(webView.url?.host) else { return }
            let expectedGeneration = navigationGeneration

            // Returns 'challenge' (still blocked), 'gate' (a site gate
            // page such as 91Porn's age confirmation — past Cloudflare
            // but not real content, so NOT a completed verification),
            // or 'content' (real site page reached).
            // Completion is content-based, not cookie-based: some
            // sites (AVToday search, MissAV, 91Porn index, Pornhub,
            // Tangxin, Tangtoutiao) serve normal pages without ever
            // issuing cf_clearance, and waiting for that cookie left
            // the sheet stuck on 正在打开验证页面 with 取消 showing
            // over real content. Real content = complete; cookies are
            // synced best-effort afterwards.
            let checkScript = """
            (() => {
                const title = (document.title || '').toLowerCase();
                if (title.includes('just a moment') || title.includes('attention required')) return 'challenge';
                const visible = el => {
                    if (!el) return false;
                    const style = window.getComputedStyle(el);
                    return style.display !== 'none' && style.visibility !== 'hidden' &&
                        el.getClientRects().length > 0;
                };
                const selectors = [
                    '#challenge-form',
                    '#challenge-stage',
                    '#challenge-running',
                    '#challenge-error-text'
                ];
                if (selectors.some(selector => visible(document.querySelector(selector)))) return 'challenge';
                if (typeof window._cf_chl_opt !== 'undefined') return 'challenge';
                const text = (document.body && document.body.innerText) || '';
                const gateMarkers = [
                    '我已年满18岁',
                    '我已满18岁',
                    'at least 18 years',
                    '否，我要离开'
                ];
                if (gateMarkers.some(marker => text.includes(marker)) &&
                    text.trim().length < 400) return 'gate';
                // An embedded Turnstile widget on an otherwise normal
                // page (e.g. a login form) is not a challenge page.
                if (text.trim().length > 20) return 'content';
                if (visible(document.querySelector('.cf-turnstile'))) return 'challenge';
                return 'unknown';
            })();
            """
            webView.evaluateJavaScript(checkScript) { [weak self, weak webView] result, _ in
                guard let self, let webView, !self.isResolved,
                      self.navigationGeneration == expectedGeneration,
                      self.matchesChallengeHost(webView.url?.host) else { return }
                switch result as? String {
                case "content":
                    self.importClearanceCookies(from: webView, expectedGeneration: expectedGeneration)
                case "unknown" where self.hasFinishedMainFrame && self.mainFramePassedChallenge:
                    // Main frame answered 2xx without cf-mitigated and
                    // no challenge markers: real page even if its text
                    // is short or JS read it early.
                    self.importClearanceCookies(from: webView, expectedGeneration: expectedGeneration)
                case "gate":
                    if self.status.wrappedValue != .importing {
                        self.status.wrappedValue = .gate
                    }
                default:
                    if self.status.wrappedValue != .importing {
                        self.status.wrappedValue = .waiting
                    }
                }
            }
        }

        private func importClearanceCookies(from webView: WKWebView, expectedGeneration: Int) {
            guard tryBeginImport() else {
                return
            }

            webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self] cookies in
                guard let self else { return }
                guard !self.isResolved,
                      self.navigationGeneration == expectedGeneration else {
                    self.finishImport()
                    return
                }

                // Content check already confirmed the page is real
                // site content (not a challenge, not a gate page):
                // that alone completes verification on every site.
                // cf_clearance is NOT required — several sites never
                // issue one on the verified path. Sync every cookie
                // for this site (root and www hosts) best-effort:
                // bot-management cookies (__cf_bm, _cfuvid, …) and
                // gate cookies travel along, and the shared layer
                // refuses to overwrite login/CSRF cookies. Then
                // auto-close so the original request retries.
                let siteCookies = cookies.filter { self.isSiteCookie($0) }
                let cookieJson = Self.encodeCookiesForImport(siteCookies)

                Task { @MainActor in
                    self.status.wrappedValue = .importing
                    if let cookieJson, !cookieJson.isEmpty {
                        _ = try? await self.cloudflareFeature.importChallengeCookiesJson(
                            cookieJson: cookieJson,
                            fallbackDomain: self.challengeHost
                        )
                    }
                    // Do not close on the first cookie snapshot: the
                    // clearance / bot-management cookies can land in
                    // the WebView store a beat after real content is
                    // already on screen, and closing before they sync
                    // sends the native retry out without them. Wait,
                    // re-read the store, and sync again if anything
                    // changed; only then resolve and auto-close.
                    try? await Task.sleep(nanoseconds: 800_000_000)
                    if let webView = self.webView,
                       self.navigationGeneration == expectedGeneration {
                        let latest = await withCheckedContinuation { continuation in
                            webView.configuration.websiteDataStore.httpCookieStore
                                .getAllCookies { continuation.resume(returning: $0) }
                        }
                        let latestJson = Self.encodeCookiesForImport(
                            latest.filter { self.isSiteCookie($0) }
                        )
                        if let latestJson, !latestJson.isEmpty, latestJson != cookieJson {
                            _ = try? await self.cloudflareFeature.importChallengeCookiesJson(
                                cookieJson: latestJson,
                                fallbackDomain: self.challengeHost
                            )
                        }
                    }
                    self.finishImport()
                    guard !self.isResolved,
                          self.navigationGeneration == expectedGeneration else { return }
                    self.stopPolling()
                    self.markResolved()
                    self.status.wrappedValue = .resolved
                    self.onResolved()
                }
            }
        }

        private func matchesChallengeHost(_ host: String?) -> Bool {
            guard let host, !challengeHost.isEmpty else { return false }
            return AppDomain.cookieDomain(challengeHost, matches: host)
        }

        private static func isBenignNavigationInterruption(_ error: Error) -> Bool {
            let nsError = error as NSError
            if nsError.domain == NSURLErrorDomain && nsError.code == NSURLErrorCancelled {
                return true
            }
            // WebKitErrorFrameLoadInterruptedByPolicyChange (102) happens on redirects.
            if nsError.domain == "WebKitErrorDomain" && nsError.code == 102 {
                return true
            }
            return false
        }

        /// Cookie belongs to the challenged site, counting the root
        /// host and its www sibling as the same site (clearance is
        /// often issued on one while native requests use the other).
        private func isSiteCookie(_ cookie: HTTPCookie) -> Bool {
            guard !challengeHost.isEmpty, !cookie.value.isEmpty else { return false }
            let now = Date()
            let hasNotExpired = cookie.expiresDate.map { $0 > now } ?? true
            guard hasNotExpired else { return false }
            if AppDomain.cookieDomain(cookie.domain, matches: challengeHost) {
                return true
            }
            let cookieHost = cookie.domain.lowercased()
                .trimmingCharacters(in: CharacterSet(charactersIn: "."))
            let stripWWW: (String) -> String = {
                $0.hasPrefix("www.") ? String($0.dropFirst(4)) : $0
            }
            return stripWWW(cookieHost) == stripWWW(challengeHost)
        }

        private func clearanceCookie(in cookies: [HTTPCookie]) -> HTTPCookie? {
            return cookies
                .filter { cookie in
                    cookie.name == "cf_clearance" && isSiteCookie(cookie)
                }
                .sorted { lhs, rhs in
                    (lhs.expiresDate ?? .distantFuture) > (rhs.expiresDate ?? .distantFuture)
                }
                .first
        }

        fileprivate static func encodeCookiesForImport(_ cookies: [HTTPCookie]) -> String? {
            let payload: [[String: Any]] = cookies.compactMap { cookie in
                guard !cookie.name.isEmpty, !cookie.value.isEmpty else {
                    return nil
                }
                var entry: [String: Any] = [
                    "name": cookie.name,
                    "value": cookie.value,
                ]
                if !cookie.domain.isEmpty {
                    entry["domain"] = cookie.domain
                }
                if !cookie.path.isEmpty {
                    entry["path"] = cookie.path
                }
                if let expiresDate = cookie.expiresDate {
                    entry["expiresAtEpochMillis"] = Int64(expiresDate.timeIntervalSince1970 * 1000)
                }
                entry["secure"] = cookie.isSecure
                entry["httpOnly"] = cookie.isHTTPOnly
                return entry
            }

            guard !payload.isEmpty, let data = try? JSONSerialization.data(withJSONObject: payload) else {
                return nil
            }
            return String(data: data, encoding: .utf8)
        }

        private var isResolved: Bool {
            importStateQueue.sync {
                didResolve
            }
        }

        private func tryBeginImport() -> Bool {
            importStateQueue.sync {
                guard !didResolve, !isImporting else {
                    return false
                }
                isImporting = true
                return true
            }
        }

        private func finishImport() {
            importStateQueue.sync {
                isImporting = false
            }
        }

        private func markResolved() {
            importStateQueue.sync {
                didResolve = true
                isImporting = false
            }
        }
    }
}
