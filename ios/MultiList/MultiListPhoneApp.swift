import SwiftUI

@main
struct MultiListPhoneApp: App {
    @State private var store = Store()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ListScreen()
                .environment(store)
        }
        .onChange(of: scenePhase) { _, phase in store.scenePhaseChanged(phase) }
    }
}
