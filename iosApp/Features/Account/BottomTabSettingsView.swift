import SwiftUI
import Han1meShared

/// Appearance page opened from Mine: light/dark choice, home section
/// ordering, plus main-capsule tab ordering/visibility. Home and Mine
/// tabs are fixed; favorites and local history can be toggled. Search
/// is the fixed separate round button and is not listed here. Drag to
/// reorder; at most BottomTab.maxVisible main-capsule tabs show.
struct AppearanceSettingsView: View {
    private let environment: SharedAppEnvironment

    init(environment: SharedAppEnvironment) {
        self.environment = environment
    }

    @AppStorage(AppAppearance.storageKey) private var appearanceRaw = AppAppearance.system.rawValue
    @AppStorage(BottomTab.orderKey) private var orderRaw = ""
    @AppStorage(BottomTab.hiddenKey) private var hiddenRaw: String?
    @AppStorage(BottomTab.showLabelsKey) private var showTabLabels = true
    // Same UserDefaults keys the shared preferences store writes, so
    // card overlays reading them via @AppStorage update live.
    @AppStorage("show_played_indicator") private var showPlayedIndicator = true
    @AppStorage("show_bottom_progress") private var showBottomProgress = true
    @AppStorage(AppDomain.siteSwitchConfirmationKey) private var siteSwitchConfirmation = false
    @State private var editMode: EditMode = .active
    @State private var showHomeSectionOrder = false

    private var order: [BottomTab] { BottomTab.parseOrder(orderRaw) }
    private var hidden: Set<BottomTab> { BottomTab.parseHidden(hiddenRaw) }
    private var visibleCount: Int { order.filter { !hidden.contains($0) }.count }

    var body: some View {
        List {
            Section("外观") {
                Picker("外观", selection: $appearanceRaw) {
                    Text("跟随系统").tag(AppAppearance.system.rawValue)
                    Text("浅色").tag(AppAppearance.light.rawValue)
                    Text("深色").tag(AppAppearance.dark.rawValue)
                }
                .pickerStyle(.segmented)
            }

            Section {
                Toggle("显示已看标记", isOn: $showPlayedIndicator)
                Toggle("底部进度条", isOn: $showBottomProgress)
                Toggle("切站确认", isOn: $siteSwitchConfirmation)

                // Button + navigationDestination, not NavigationLink: this
                // list runs with editMode always active for the bottom-tab
                // reorder handles, and SwiftUI swallows NavigationLink taps
                // (and dims the row) while editing — the row looked disabled
                // and never pushed, on every site.
                Button {
                    showHomeSectionOrder = true
                } label: {
                    HStack {
                        SettingsNavigationRow(title: "首页栏目排序", systemImage: "list.number")
                        Spacer()
                        Image(systemName: "chevron.right")
                            .font(.footnote.weight(.semibold))
                            .foregroundStyle(.tertiary)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }

            Section {
                ForEach(order) { tab in
                    HStack(spacing: 12) {
                        Image(systemName: tab.systemImage)
                            .frame(width: 24)
                            .foregroundStyle(hidden.contains(tab) ? .secondary : .primary)
                        Text(tab.title)
                            .foregroundStyle(hidden.contains(tab) ? .secondary : .primary)
                        Spacer()
                        if tab.isFixed {
                            Text("固定")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        } else {
                            Toggle("", isOn: visibilityBinding(tab))
                                .labelsHidden()
                                .disabled(hidden.contains(tab) && visibleCount >= BottomTab.maxVisible)
                        }
                    }
                }
                .onMove { source, destination in
                    var tabs = order
                    tabs.move(fromOffsets: source, toOffset: destination)
                    orderRaw = tabs.map(\.rawValue).joined(separator: ",")
                }

                Toggle("底栏文字显示", isOn: $showTabLabels)
            } header: {
                Text("底栏排序")
            } footer: {
                Text("拖动排序，开关控制显示；首页和我的固定显示，主底栏最多 \(BottomTab.maxVisible) 个。搜索固定为右侧单独按钮，不参与排序。")
            }

            Section {
                Button("恢复默认") {
                    orderRaw = BottomTab.defaultOrder.map(\.rawValue).joined(separator: ",")
                    hiddenRaw = BottomTab.defaultHidden.map(\.rawValue).joined(separator: ",")
                }
            }
        }
        .navigationTitle("外观")
        .navigationBarTitleDisplayMode(.inline)
        .environment(\.editMode, $editMode)
        .navigationDestination(isPresented: $showHomeSectionOrder) {
            HomeSectionOrderView(searchFeature: environment.searchFeature(), homeFeature: environment.homeFeature())
        }
    }

    private func visibilityBinding(_ tab: BottomTab) -> Binding<Bool> {
        Binding(
            get: { !hidden.contains(tab) },
            set: { show in
                var next = hidden
                if show {
                    guard visibleCount < BottomTab.maxVisible else { return }
                    next.remove(tab)
                } else {
                    next.insert(tab)
                }
                hiddenRaw = next.map(\.rawValue).joined(separator: ",")
            }
        )
    }
}
