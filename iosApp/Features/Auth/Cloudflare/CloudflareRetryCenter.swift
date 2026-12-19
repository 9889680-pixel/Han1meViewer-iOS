import Foundation

struct CloudflareChallengeFailure: LocalizedError {
    let reason: String
    var errorDescription: String? { reason }
}

private final class TimeoutFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false

    var isSet: Bool {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func set() {
        lock.lock()
        value = true
        lock.unlock()
    }
}

@MainActor
enum CloudflareRetryCenter {
    private static var waiters: [UUID: CheckedContinuation<Void, Error>] = [:]

    static var hasPendingReads: Bool { !waiters.isEmpty }

    /// A waiter must never park its caller forever: if the sheet
    /// fails to present, is dismissed without signalling, or the
    /// user walks away, the wait fails after this bound and the
    /// caller lands on its error state (verify button / retry)
    /// instead of spinning behind a sheet that is not there.
    private static let waitTimeoutSeconds: UInt64 = 85

    private static func waitForResolution(url: URL) async throws {
        let id = UUID()
        let timeoutTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: waitTimeoutSeconds * 1_000_000_000)
            guard !Task.isCancelled else { return }
            waiters.removeValue(forKey: id)?.resume(
                throwing: CloudflareChallengeFailure(
                    reason: String(localized: "Cloudflare 验证超时，请重试。")
                )
            )
        }
        defer { timeoutTask.cancel() }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                guard !Task.isCancelled else {
                    continuation.resume(throwing: CancellationError())
                    return
                }
                let needsPresentation = waiters.isEmpty
                waiters[id] = continuation
                if needsPresentation {
                    CloudflareChallengeCenter.requestChallenge(url: url)
                }
            }
        } onCancel: {
            Task { @MainActor in
                waiters.removeValue(forKey: id)?.resume(throwing: CancellationError())
            }
        }
    }

    static func signalResolved() {
        finishWaiters(with: .success(()))
    }

    static func signalFailed(reason: String) {
        finishWaiters(with: .failure(CloudflareChallengeFailure(reason: reason)))
    }

    private static func finishWaiters(with result: Result<Void, Error>) {
        let pending = waiters
        waiters.removeAll()
        for continuation in pending.values {
            continuation.resume(with: result)
        }
    }

    static func retryOnCloudflare<T>(
        challengeURL: URL? = nil,
        block: @escaping @MainActor () async throws -> T
    ) async throws -> T {
        try Task.checkCancellation()
        // Capture the site this read belongs to: if the user
        // switches sites while it is in flight, its challenge
        // must never present over the new site (91 -> AVToday
        // white screen: old site's CF sheet presented into the
        // torn-down tree).
        let siteAtStart = AppDomain.currentSite
        do {
            return try await block()
        } catch {
            try Task.checkCancellation()
            guard AppDomain.currentSite == siteAtStart else {
                throw CancellationError()
            }
            guard DomainErrorCode.isCloudflare(error),
                  let url = challengeURL ?? URL(string: AppDomain.cloudflareChallengeURL) else { throw error }
            try await waitForResolution(url: url)
        }

        try Task.checkCancellation()
        // Bound the post-verification retry: a still-blocked site can
        // otherwise leave the caller spinning through several 30s
        // request timeouts. On timeout (or another block) the error
        // propagates so the UI lands back on its error state with
        // the verify button, instead of loading forever.
        let timedOut = TimeoutFlag()
        let retryTask = Task { @MainActor in try await block() }
        let timeoutTask = Task {
            try? await Task.sleep(nanoseconds: 60_000_000_000)
            guard !Task.isCancelled else { return }
            timedOut.set()
            retryTask.cancel()
        }
        do {
            let result = try await retryTask.value
            timeoutTask.cancel()
            return result
        } catch {
            timeoutTask.cancel()
            if timedOut.isSet {
                throw CloudflareChallengeFailure(
                    reason: String(localized: "验证后仍无法加载，请重试或重新完成浏览器验证。")
                )
            }
            throw error
        }
    }
}
