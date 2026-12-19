import SwiftUI

/// Shared state for the global tab-bar visibility, driven by pushed sub-pages
/// (e.g. video detail, settings) calling `acquireHidden(...)` / `release(...)`
/// on appear / disappear.
///
/// **Only used on iOS 17+.** On iPadOS 16 attaching
/// `.toolbar(visibility, for: .tabBar)` to the NavigationStack root content
/// causes severe layout corruption (overlapping nav bar with list rows /
/// section headers) and the page becomes unresponsive. iOS 16 therefore
/// falls back to the destination-level `.toolbar(.hidden, for: .tabBar)`
/// — correct visual outcome, just without the slide animation.
@MainActor
final class TabBarVisibilityController: ObservableObject {
    @Published var visibility: Visibility = .visible

    /// UIKit tab container hook: pushed pages flipping visibility
    /// also hide/show the real UITabBar, which the SwiftUI toolbar
    /// binding cannot reach from inside a hosting controller.
    var onVisibilityChange: ((Visibility, Bool) -> Void)?

    /// Reference count of pushed sub-pages currently asking the tab bar to
    /// stay hidden. Multiple-level pushes (e.g. detail → another detail) keep
    /// the tab bar hidden until the whole chain pops.
    private var hiddenRequesters: Int = 0

    func acquireHidden(animated: Bool = true) {
        hiddenRequesters += 1
        let target: Visibility = .hidden
        if animated {
            withAnimation(.easeInOut(duration: 0.25)) {
                visibility = target
            }
        } else {
            visibility = target
        }
        onVisibilityChange?(target, animated)
    }

    /// Site switch: drop every hidden request and show the bar.
    /// A pushed page from the old site may never fire its
    /// onDisappear release when the tree is swapped, leaving
    /// the new site with a permanently hidden tab bar.
    func forceVisible() {
        hiddenRequesters = 0
        visibility = .visible
        onVisibilityChange?(.visible, false)
    }

    func release(animated: Bool = true) {
        hiddenRequesters = max(0, hiddenRequesters - 1)
        guard hiddenRequesters == 0 else { return }
        let target: Visibility = .visible
        if animated {
            withAnimation(.easeInOut(duration: 0.3)) {
                visibility = target
            }
        } else {
            visibility = target
        }
        onVisibilityChange?(target, animated)
    }
}

extension View {
    /// Sub-page convenience: hide the tab bar on appear and restore it on
    /// disappear.
    ///
    /// On iOS 17+ this uses the shared `TabBarVisibilityController` so the
    /// flip happens via `withAnimation`, producing a slide.
    ///
    /// On iPadOS 16 the controller path causes a layout-corruption /
    /// unresponsive-page bug, so we fall back to the simpler destination
    /// `.toolbar(.hidden, for: .tabBar)` (no animation, but correct).
    @MainActor
    func hidesTabBarOnAppear(animated: Bool = true) -> some View {
        modifier(HidesTabBarModifier(hideAnimated: animated))
    }
}

/// Conditional tab-bar hiding: screens reused as bottom-tab roots pass
/// enabled=false so the tab bar stays visible.
struct TabBarHiding: ViewModifier {
    let enabled: Bool
    func body(content: Content) -> some View {
        if enabled {
            content.hidesTabBarOnAppear()
        } else {
            content
        }
    }
}

private struct HidesTabBarModifier: ViewModifier {
    /// Detail pushes pass false: the bar hides instantly instead
    /// of running its own slide animation inside the push
    /// transition (double layout). Restore stays animated.
    var hideAnimated: Bool = true
    @Environment(\.tabBarVisibility) private var injected: TabBarVisibilityController?
    @StateObject private var fallback = TabBarVisibilityController()
    @State private var didAcquireHidden = false

    private var controller: TabBarVisibilityController { injected ?? fallback }

    func body(content: Content) -> some View {
        if #available(iOS 17.0, *) {
            content
                // Animate BOTH directions. NavigationStack's push transition
                // does NOT carry a tab-bar slide for free, so we drive it
                // explicitly via withAnimation in the controller. Guard with
                // `didAcquireHidden` so a cancelled interactive back-swipe
                // (which re-fires `.onAppear` without `.onDisappear`) never
                // leaks `hiddenRequesters`.
                .onAppear {
                    guard !didAcquireHidden else { return }
                    didAcquireHidden = true
                    controller.acquireHidden(animated: hideAnimated)
                }
                .onDisappear {
                    guard didAcquireHidden else { return }
                    didAcquireHidden = false
                    controller.release(animated: true)
                }
        } else {
            // iPadOS 16: the controller-driven container approach corrupts
            // layout. Fall back to direct destination-level hide.
            content
                .toolbar(.hidden, for: .tabBar)
        }
    }
}

/// Optional environment slot for the shared TabBarVisibilityController.
///
/// Why optional + custom EnvironmentKey instead of @EnvironmentObject:
/// SwiftUI's @EnvironmentObject crashes with "missing EnvironmentObject"
/// in any view rendered without that object having been injected. On
/// iOS 26 beta, sheet/.fullScreenCover content does NOT automatically
/// inherit @EnvironmentObject from its presenting view — so views like
/// CompatibleNavigationStack that read this controller would crash when
/// used inside such modal content (observed via crash trace where
/// SheetBridge.preferencesDidChange → CompatibleNavigationStack.body
/// → EnvironmentObject.error()).
///
/// With this optional Environment slot, those views read via
/// @Environment(\.tabBarVisibility) + a private @StateObject fallback,
/// so they degrade gracefully to a per-instance controller when nothing
/// has been injected. The app root injects the real shared one via
/// `.environment(\.tabBarVisibility, ...)` for the main UI tree.
private struct TabBarVisibilityKey: EnvironmentKey {
    static let defaultValue: TabBarVisibilityController? = nil
}

extension EnvironmentValues {
    var tabBarVisibility: TabBarVisibilityController? {
        get { self[TabBarVisibilityKey.self] }
        set { self[TabBarVisibilityKey.self] = newValue }
    }
}
