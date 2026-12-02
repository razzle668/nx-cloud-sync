import SwiftUI
import shared

@main
struct iosApp: App {
    @ObservedObject private var host = LibretroHost.shared

    init() {
        IosLibretroHost.shared.register(host: LibretroHost.shared)
        GCControllerMonitor.shared.start()
    }

    var body: some Scene {
        WindowGroup {
            ZStack {
                ContentView()
                    .ignoresSafeArea(.all)

                if let active = host.activeSession {
                    IosGameScreenView(session: active) {
                        host.endCurrentSession()
                    }
                    .ignoresSafeArea(.all)
                    .transition(.opacity)
                }
            }
        }
    }
}
