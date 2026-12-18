import SwiftUI
import Han1meShared

/// Playback settings, reached from Mine → 播放 (same level as 外观）.
/// Moved verbatim out of SettingsView: same preference keys, defaults
/// and write-through logic, so existing values keep applying unchanged.
/// Settings no longer duplicates this section.
struct PlaybackSettingsView: View {
    private let environment: SharedAppEnvironment

    // Seeded with the REAL stored values in init() so controls render at
    // their actual positions on first frame (same as SettingsView).
    @State private var defaultVideoQuality: String
    @State private var videoLanguage: String
    @State private var longPressSpeed: Float
    @State private var allowResumePlayback: Bool
    @State private var forcePortraitFullscreenForVerticalVideos: Bool
    @State private var autoPlayOnEnter: Bool
    @State private var autoLowerQuality: Bool
    @State private var tapProgressBarToSeek: Bool
    @State private var doubleTapSeeking: Bool
    @State private var doubleTapSeekSeconds: Int
    @State private var reverseDoubleTapSeeking: Bool
    @State private var brightnessSwipeGesture: Bool
    @State private var volumeSwipeGesture: Bool

    init(environment: SharedAppEnvironment) {
        self.environment = environment
        let prefs = environment.preferences()
        _defaultVideoQuality = State(initialValue: prefs.defaultVideoQuality.get())
        _videoLanguage = State(initialValue: prefs.videoLanguage.get())
        _longPressSpeed = State(initialValue: prefs.longPressSpeedTimes.get())
        _allowResumePlayback = State(initialValue: prefs.allowResumePlayback.get())
        _forcePortraitFullscreenForVerticalVideos = State(initialValue: prefs.forcePortraitFullscreenForVerticalVideos.get())
        _autoPlayOnEnter = State(initialValue: prefs.autoPlayOnEnter.get())
        _autoLowerQuality = State(initialValue: prefs.autoLowerQuality.get())
        _tapProgressBarToSeek = State(initialValue: prefs.tapProgressBarToSeek.get())
        _doubleTapSeeking = State(initialValue: prefs.doubleTapSeeking.get())
        _doubleTapSeekSeconds = State(initialValue: Int(prefs.doubleTapSeekSeconds.get()))
        _reverseDoubleTapSeeking = State(initialValue: prefs.reverseDoubleTapSeeking.get())
        _brightnessSwipeGesture = State(initialValue: prefs.brightnessSwipeGesture.get())
        _volumeSwipeGesture = State(initialValue: prefs.volumeSwipeGesture.get())
    }

    var body: some View {
        List {
            playbackSettingsSection
        }
        .navigationTitle("播放")
        .hidesTabBarOnAppear()
    }

    @ViewBuilder
    private var playbackSettingsSection: some View {
        Section("播放设置") {
            Picker("默认画质", selection: $defaultVideoQuality) {
                Text("2160P").tag("2160P")
                Text("1440P").tag("1440P")
                Text("1080P").tag("1080P")
                Text("720P").tag("720P")
                Text("480P").tag("480P")
                Text("360P").tag("360P")
            }
            .onValueChange(of: defaultVideoQuality) { newValue in
                environment.preferences().defaultVideoQuality.set(value: newValue)
            }
            Text("作为画质上限：站点没有该档时自动选最接近的最高档，单档直接播放。")
                .font(.caption)
                .foregroundStyle(.secondary)

            // 字幕语言 is the Hanime1 user_lang cookie; other sites have no such setting, so don't show a
            // dead picker there.
            if AppDomain.currentSite == .hanime1 {
                Picker("字幕语言", selection: $videoLanguage) {
                    Text("繁体中文").tag("zht")
                    Text("简体中文").tag("zhs")
                }
                .onValueChange(of: videoLanguage) { newValue in
                    environment.preferences().videoLanguage.set(value: newValue)
                }
            }

            HStack {
                Text("长按倍速")
                Spacer()
                Text(String(format: "%.2fx", longPressSpeed))
                    .foregroundStyle(.secondary)
            }
            Slider(value: $longPressSpeed, in: 1.0...3.0, step: 0.25) {
                Text("长按倍速")
            } minimumValueLabel: {
                Text("1.0x")
                    .font(.caption)
            } maximumValueLabel: {
                Text("3.0x")
                    .font(.caption)
            }
            .onValueChange(of: longPressSpeed) { newValue in
                environment.preferences().longPressSpeedTimes.set(value: newValue)
            }
            Text("按住屏幕时切换到该倍速，松手恢复。")
                .font(.caption)
                .foregroundStyle(.secondary)

            Toggle("自动恢复播放进度", isOn: $allowResumePlayback)
                .onValueChange(of: allowResumePlayback) { newValue in
                    environment.preferences().allowResumePlayback.set(value: newValue)
                }

            Toggle("竖屏视频不强制横屏", isOn: $forcePortraitFullscreenForVerticalVideos)
                .onValueChange(of: forcePortraitFullscreenForVerticalVideos) { newValue in
                    environment.preferences().forcePortraitFullscreenForVerticalVideos.set(value: newValue)
                }
            Text("打开后，竖屏视频进入全屏时保持竖屏，不旋转设备；横屏视频不受影响。关闭则始终强制横屏。")
                .font(.caption)
                .foregroundStyle(.secondary)

            Toggle("打开视频时自动播放", isOn: $autoPlayOnEnter)
                .onValueChange(of: autoPlayOnEnter) { newValue in
                    environment.preferences().autoPlayOnEnter.set(value: newValue)
                }
            Text("关闭后，进入视频详情页不会自动开始播放，需要手动点击播放按钮。")
                .font(.caption)
                .foregroundStyle(.secondary)

            Toggle("网络较慢时自动降低画质", isOn: $autoLowerQuality)
                .onValueChange(of: autoLowerQuality) { newValue in
                    environment.preferences().autoLowerQuality.set(value: newValue)
                }
            Text("关闭时始终保留手动选择的画质；打开后，连续发生缓冲时会逐级降低画质。")
                .font(.caption)
                .foregroundStyle(.secondary)

            Toggle("点击进度条跳转", isOn: $tapProgressBarToSeek)
                .onValueChange(of: tapProgressBarToSeek) { newValue in
                    environment.preferences().tapProgressBarToSeek.set(value: newValue)
                }
            Text("关闭后仍可拖动滑块调整播放进度。")
                .font(.caption)
                .foregroundStyle(.secondary)

            Toggle("双击快进快退", isOn: $doubleTapSeeking)
                .onValueChange(of: doubleTapSeeking) { newValue in
                    environment.preferences().doubleTapSeeking.set(value: newValue)
                }
            Text("打开后双击中间播放或暂停，两侧快进或快退；关闭后全屏双击播放或暂停。")
                .font(.caption)
                .foregroundStyle(.secondary)

            Stepper(value: $doubleTapSeekSeconds, in: 5...60, step: 5) {
                HStack {
                    Text("快进快退秒数")
                    Spacer()
                    Text(String(format: String(localized: "%lld 秒"), doubleTapSeekSeconds))
                        .foregroundStyle(.secondary)
                }
            }
            .disabled(!doubleTapSeeking)
            .onValueChange(of: doubleTapSeekSeconds) { newValue in
                environment.preferences().doubleTapSeekSeconds.set(value: Int32(newValue))
            }

            Toggle("交换快进快退位置", isOn: $reverseDoubleTapSeeking)
                .disabled(!doubleTapSeeking)
                .onValueChange(of: reverseDoubleTapSeeking) { newValue in
                    environment.preferences().reverseDoubleTapSeeking.set(value: newValue)
                }
            Text("打开后左侧快进、右侧后退。")
                .font(.caption)
                .foregroundStyle(.secondary)

            Toggle("滑动调节亮度", isOn: $brightnessSwipeGesture)
                .onValueChange(of: brightnessSwipeGesture) { newValue in
                    environment.preferences().brightnessSwipeGesture.set(value: newValue)
                }

            Toggle("滑动调节音量", isOn: $volumeSwipeGesture)
                .onValueChange(of: volumeSwipeGesture) { newValue in
                    environment.preferences().volumeSwipeGesture.set(value: newValue)
                }
            Text("分别控制播放器左侧亮度手势和右侧音量手势。")
                .font(.caption)
                .foregroundStyle(.secondary)
        }
    }
}
