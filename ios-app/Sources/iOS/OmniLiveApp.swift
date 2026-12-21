#if os(iOS)
import SwiftUI

@main
struct OmniLiveApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
                .preferredColorScheme(.dark)
        }
    }
}
#endif
