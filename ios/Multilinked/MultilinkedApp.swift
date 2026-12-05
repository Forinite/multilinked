import SwiftUI

@main
struct MultilinkedApp: App {
    @StateObject private var mesh = Mesh()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(mesh)
        }
    }
}
