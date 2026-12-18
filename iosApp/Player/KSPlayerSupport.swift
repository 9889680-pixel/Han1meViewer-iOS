import Foundation
import KSPlayer
import UIKit

enum KSPlayerSafeArea {
    @MainActor
    static var windowInsets: UIEdgeInsets {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let activeScene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first
        let keyWindow = activeScene?.windows.first(where: \.isKeyWindow) ?? activeScene?.windows.first
        return keyWindow?.safeAreaInsets ?? .zero
    }
}

/// Caches the `KSOptions` instance across high-frequency SwiftUI body passes so
/// we don't allocate a fresh `KSOptions` or touch global `KSOptions.isAutoPlay`
/// at 60–120Hz during gestures and playback progress ticks.
@MainActor
final class KSPlayerOptionsCache {
    private struct Key: Equatable {
        let url: URL
        let resumeBucket: Int
        let autoPlay: Bool
        let playbackRate: Float
        let referer: String
        let userAgent: String?
        let preferFFmpegEngine: Bool
    }

    private var lastKey: Key?
    private var cachedOptions: KSOptions?

    func options(
        url: URL,
        resumeSeconds: TimeInterval,
        autoPlay: Bool,
        playbackRate: Float,
        referer: String,
        userAgent: String? = nil,
        preferFFmpegEngine: Bool = false
    ) -> KSOptions {
        // Engine choice is a KSOptions global read when the layer is
        // created; re-apply on every call so a cached options object
        // never leaks one site's engine into another.
        KSPlayerOptionsFactory.applyEnginePreference(preferFFmpegEngine: preferFFmpegEngine)
        let key = Key(
            url: url,
            resumeBucket: Int(resumeSeconds.rounded()),
            autoPlay: autoPlay,
            playbackRate: playbackRate,
            referer: referer,
            userAgent: userAgent,
            preferFFmpegEngine: preferFFmpegEngine
        )
        if key == lastKey, let cachedOptions {
            return cachedOptions
        }
        let created = KSPlayerOptionsFactory.make(
            resumeSeconds: resumeSeconds,
            autoPlay: autoPlay,
            playbackRate: playbackRate,
            referer: referer,
            userAgent: userAgent,
            preferFFmpegEngine: preferFFmpegEngine
        )
        lastKey = key
        cachedOptions = created
        return created
    }
}

enum KSPlayerDragKind: Equatable {
    case none
    case seek
    case brightness
    case volume
}

struct KSPlayerSeekFeedback: Equatable {
    let delta: TimeInterval
    let target: TimeInterval
    let total: TimeInterval
}

enum KSPlayerDisplayFormatter {
    static let playbackRates: [Float] = [0.5, 0.75, 1.0, 1.25, 1.5, 2.0]

    static func time(_ seconds: TimeInterval) -> String {
        guard seconds.isFinite, seconds >= 0 else { return "00:00" }
        let total = Int(seconds)
        let hours = total / 3600
        let minutes = (total % 3600) / 60
        let remainingSeconds = total % 60
        if hours > 0 {
            return String(format: "%d:%02d:%02d", hours, minutes, remainingSeconds)
        }
        return String(format: "%02d:%02d", minutes, remainingSeconds)
    }

    static func rate(_ rate: Float) -> String {
        if abs(rate - rate.rounded()) < 0.01 {
            return String(format: "%.0fx", rate)
        }
        return String(format: "%.2gx", rate)
    }
}

enum KSPlayerOptionsFactory {
    /// Same UA the shared network layer fetches pages with
    /// (`HanimeNetworkDefaults.DEFAULT_USER_AGENT`).
    static let siteUserAgent =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    /// AVToday's signed URLs are bound to the fetch UA, which the
    /// system engine (AppleCoreMedia UA, not customizable) can never
    /// present — it 403s first and only then falls back to FFmpeg,
    /// surfacing a permission error over the playing video. Go
    /// straight to FFmpeg for such sites; everyone else keeps the
    /// system engine first.
    static func applyEnginePreference(preferFFmpegEngine: Bool) {
        if preferFFmpegEngine {
            KSOptions.firstPlayerType = KSMEPlayer.self
            KSOptions.secondPlayerType = nil
        } else {
            KSOptions.firstPlayerType = KSAVPlayer.self
            KSOptions.secondPlayerType = KSMEPlayer.self
        }
    }

    static func make(
        resumeSeconds: TimeInterval,
        autoPlay: Bool,
        playbackRate: Float,
        referer: String,
        userAgent: String? = nil,
        preferFFmpegEngine: Bool = false
    ) -> KSOptions {
        applyEnginePreference(preferFFmpegEngine: preferFFmpegEngine)
        // KSPlayerLayer's initializer currently reads the global setting when
        // creating a layer, so update it before constructing the options.
        KSOptions.isAutoPlay = autoPlay
        let options = KSOptions()
        if let userAgent {
            // The stream URL's signature is bound to this exact UA
            // (AVToday). KSOptions defaults `user_agent` to "KSPlayer"
            // and FFmpeg emits it ahead of any appended header, so the
            // request would carry two User-Agent lines and the CDN
            // answers 403. Set the option itself and keep User-Agent
            // out of the appended headers so exactly one is sent.
            options.userAgent = userAgent
            options.appendHeader(["Referer": referer])
        } else {
            options.appendHeader([
                "User-Agent": siteUserAgent,
                "Referer": referer,
            ])
        }
        options.referer = referer
        options.isSeekedAutoPlay = true
        options.isAccurateSeek = false
        options.isSecondOpen = false
        options.preferredForwardBufferDuration = 12
        options.maxBufferDuration = 60
        options.startPlayRate = playbackRate
        if resumeSeconds > 1 {
            options.startPlayTime = resumeSeconds
        }
        return options
    }
}
