import SwiftUI
import UIKit

// ---------- colours (same palette as the Android app) ----------

extension Color {
    init(hex: UInt32) {
        self.init(.sRGB,
                  red: Double((hex >> 16) & 0xFF) / 255,
                  green: Double((hex >> 8) & 0xFF) / 255,
                  blue: Double(hex & 0xFF) / 255,
                  opacity: 1)
    }
}

enum Theme {
    static let bg = Color(hex: 0xF5F7FB)
    static let text = Color(hex: 0x0F1B33)
    static let muted = Color(hex: 0x64748B)
    static let border = Color(hex: 0xE2E8F0)
    static let accent = Color(hex: 0x2563EB)
    static let accentSoft = Color(hex: 0xE8F0FE)
    static let track = Color(hex: 0xE9EDF4)
    static let field = Color(hex: 0xF8FAFC)
    static let danger = Color(hex: 0xDC2626)
    static let success = Color(hex: 0x16A34A)
    static let warn = Color(hex: 0xD97706)
    static let inactive = Color(hex: 0xA3AEC2)
}

// ---------- root ----------

struct ContentView: View {
    @EnvironmentObject var mesh: Mesh

    var body: some View {
        TabView {
            HomeView()
                .tabItem { Label("Home", systemImage: "house.fill") }
            SettingsView()
                .tabItem { Label("Settings", systemImage: "gearshape.fill") }
        }
        .tint(Theme.accent)
        .alert("Multilinked", isPresented: Binding(get: { mesh.banner != nil }, set: { if !$0 { mesh.banner = nil } })) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(mesh.banner ?? "")
        }
    }
}

// ---------- small building blocks ----------

struct LogoView: View {
    var body: some View {
        Canvas { ctx, size in
            let w = size.width, h = size.height
            let a = CGPoint(x: w * 0.22, y: h * 0.5)
            let b = CGPoint(x: w * 0.55, y: h * 0.28)
            let c = CGPoint(x: w * 0.82, y: h * 0.72)
            var line = Path()
            line.move(to: a); line.addLine(to: b); line.addLine(to: c)
            ctx.stroke(line, with: .color(Theme.accent), lineWidth: w * 0.05)
            let ring = Path(ellipseIn: CGRect(x: a.x - w * 0.2, y: a.y - w * 0.2, width: w * 0.4, height: w * 0.4))
            ctx.stroke(ring, with: .color(Theme.accent.opacity(0.35)), lineWidth: w * 0.04)
            for p in [a, b, c] {
                let r = w * 0.1
                ctx.fill(Path(ellipseIn: CGRect(x: p.x - r, y: p.y - r, width: r * 2, height: r * 2)), with: .color(Theme.accent))
            }
        }
        .frame(width: 38, height: 38)
    }
}

struct PageHeader: View {
    let title: String
    let subtitle: String
    var withLogo = false
    var chip = ""                       // this phone's name, shown on the home screen
    var body: some View {
        HStack(spacing: 12) {
            if withLogo { LogoView() }
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.system(size: 26, weight: .bold)).foregroundColor(Theme.text)
                Text(subtitle).font(.system(size: 13)).foregroundColor(Theme.muted)
            }
            Spacer()
            if !chip.isEmpty {
                Text(chip)
                    .font(.system(size: 12, weight: .medium)).foregroundColor(Theme.accent).lineLimit(1)
                    .padding(.horizontal, 10).padding(.vertical, 4)
                    .background(Capsule().fill(Theme.accent.opacity(0.1)))
                    .accessibilityLabel("Your name is \(chip)")
            }
        }
    }
}

struct Card<Content: View>: View {
    let content: Content
    init(@ViewBuilder content: () -> Content) { self.content = content() }
    var body: some View {
        VStack(alignment: .leading, spacing: 0) { content }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.white)
            .clipShape(RoundedRectangle(cornerRadius: 20))
            .overlay(RoundedRectangle(cornerRadius: 20).stroke(Theme.border, lineWidth: 1))
    }
}

struct CircleButton: View {
    let icon: String
    let caption: String
    let fill: Color
    let tint: Color
    let captionColor: Color
    var enabled = true
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            VStack(spacing: 6) {
                ZStack {
                    Circle().fill(fill).frame(width: 48, height: 48)
                    Image(systemName: icon).font(.system(size: 18, weight: .medium)).foregroundColor(tint)
                }
                Text(caption).font(.system(size: 12, weight: .semibold)).foregroundColor(captionColor)
            }
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.4)
    }
}

struct DeviceRowView: View {
    let row: DeviceRow
    var body: some View {
        HStack(spacing: 12) {
            Text(row.name.trimmingCharacters(in: .whitespaces).prefix(1).uppercased())
                .font(.system(size: 15, weight: .medium))
                .foregroundColor(row.active ? Theme.accent : Theme.muted)
                .frame(width: 34, height: 34)
                .background(Circle().fill(row.active ? Theme.accentSoft : Theme.track))
            VStack(alignment: .leading, spacing: 1) {
                Text(row.name).font(.system(size: 15, weight: .semibold)).foregroundColor(row.active ? Theme.text : Theme.muted)
                if !row.devId.isEmpty { Text(row.devId).font(.system(size: 11)).foregroundColor(Theme.muted) }
            }
            Spacer()
            Text(row.role)
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(row.active ? Theme.accent : Theme.muted)
                .padding(.horizontal, 10).padding(.vertical, 4)
                .background(Capsule().fill(row.active ? Theme.accentSoft : Theme.track))
        }
        .padding(.horizontal, 12).padding(.vertical, 10)
        .background(RoundedRectangle(cornerRadius: 14).fill(Theme.bg))
    }
}

struct DevicesCard: View {
    let title: String
    let subtitle: String
    let rows: [DeviceRow]
    let note: String
    var body: some View {
        Card {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.system(size: 17, weight: .bold)).foregroundColor(Theme.text)
                    Text(subtitle).font(.system(size: 12)).foregroundColor(Theme.muted)
                }
                Spacer()
                Text("\(rows.count)")
                    .font(.system(size: 13, weight: .semibold)).foregroundColor(Theme.accent)
                    .padding(.horizontal, 10).padding(.vertical, 4)
                    .background(Capsule().fill(Theme.accentSoft))
            }
            VStack(spacing: 8) {
                ForEach(rows) { DeviceRowView(row: $0) }
                if !note.isEmpty {
                    Text(note).font(.system(size: 13)).foregroundColor(Theme.muted)
                        .multilineTextAlignment(.center).frame(maxWidth: .infinity).padding(.vertical, 14)
                }
            }
            .padding(.top, 12)
        }
    }
}

// ---------- home ----------

struct HomeView: View {
    @EnvironmentObject var mesh: Mesh
    @State private var showScanner = false
    @State private var scanned: String?

    private var dotColor: Color {
        if !mesh.running { return Theme.inactive }
        if mesh.linkCount > 0 { return Theme.success }
        if mesh.searching { return Theme.warn }
        return Theme.accent
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 0) {
                PageHeader(title: "multilinked", subtitle: "Offline live voice relay", withLogo: true,
                           chip: mesh.nameField.trimmingCharacters(in: .whitespaces))

                // speak / listen segmented control (locked while a session runs)
                HStack(spacing: 2) {
                    segment("Speak", active: mesh.isSpeaker) { mesh.setRole(speaker: true) }
                    segment("Listen", active: !mesh.isSpeaker) { mesh.setRole(speaker: false) }
                }
                .padding(4)
                .background(RoundedRectangle(cornerRadius: 16).fill(Theme.track))
                .opacity(mesh.running ? 0.65 : 1)
                .padding(.top, 22)

                // session bar: [start] [mic or note] [search]
                HStack {
                    CircleButton(icon: mesh.running ? "stop.fill" : "play.fill",
                                 caption: mesh.running ? "Stop" : "Start",
                                 fill: mesh.running ? Theme.danger : Theme.accent, tint: .white,
                                 captionColor: mesh.running ? Theme.danger : Theme.accent) { mesh.toggleSession() }
                        .frame(width: 72)
                    Spacer()
                    if mesh.isSpeaker {
                        CircleButton(icon: mesh.broadcasting ? "mic.fill" : "mic.slash.fill",
                                     caption: !mesh.running ? "Mic" : (mesh.broadcasting ? "Live" : "Go live"),
                                     fill: mesh.broadcasting ? Theme.danger : Theme.accentSoft,
                                     tint: mesh.broadcasting ? .white : Theme.accent,
                                     captionColor: mesh.broadcasting ? Theme.danger : (mesh.running ? Theme.accent : Theme.muted),
                                     enabled: mesh.running) { mesh.toggleMic() }
                    } else {
                        Text(mesh.running ? "Listening" : "Tap start")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundColor(mesh.running ? Theme.text : Theme.muted)
                    }
                    Spacer()
                    CircleButton(icon: "magnifyingglass",
                                 caption: mesh.searching ? "Searching" : "Search",
                                 fill: mesh.searching ? Theme.accent : Theme.accentSoft,
                                 tint: mesh.searching ? .white : Theme.accent,
                                 captionColor: mesh.searching ? Theme.accent : Theme.muted,
                                 enabled: mesh.running) { mesh.toggleSearch() }
                        .frame(width: 72)
                }
                .padding(.horizontal, 16).padding(.vertical, 16)
                .background(RoundedRectangle(cornerRadius: 28).fill(Color.white))
                .overlay(RoundedRectangle(cornerRadius: 28).stroke(Theme.border, lineWidth: 1))
                .padding(.top, 14)

                // link by QR code: show mine, or scan someone else's
                HStack(spacing: 8) {
                    qrButton("qrcode", "My code") { mesh.showMyCode() }
                    qrButton("qrcode.viewfinder", "Scan code") { showScanner = true }
                }
                .padding(.top, 10)

                // status chip + latest event
                HStack(spacing: 8) {
                    Circle().fill(dotColor).frame(width: 8, height: 8)
                    Text(mesh.statusText).font(.system(size: 12, weight: .semibold)).foregroundColor(Theme.muted)
                }
                .padding(.horizontal, 14).padding(.vertical, 7)
                .background(Capsule().fill(Color.white))
                .overlay(Capsule().stroke(Theme.border, lineWidth: 1))
                .padding(.top, 14)

                Text(mesh.eventText).font(.system(size: 12)).foregroundColor(Theme.muted)
                    .multilineTextAlignment(.center).padding(.top, 8)

                DevicesCard(title: "Sources", subtitle: "Where your audio comes from",
                            rows: mesh.sources, note: mesh.sourcesNote)
                    .padding(.top, 18)
                DevicesCard(title: "Recipients", subtitle: "Phones listening through you",
                            rows: mesh.recipients, note: mesh.recipientsNote)
                    .padding(.top, 12)
            }
            .padding(20)
        }
        .background(Theme.bg.ignoresSafeArea())
        // the scanned text is handled after the sheet has closed, so an alert can be shown
        .sheet(isPresented: $showScanner, onDismiss: {
            if let code = scanned { scanned = nil; mesh.handleScanned(code) }
        }) {
            ScannerSheet { code in scanned = code; showScanner = false }
        }
        .sheet(isPresented: $mesh.showingCode, onDismiss: { mesh.codeClosed() }) {
            MyCodeSheet().environmentObject(mesh)
        }
    }

    private func qrButton(_ icon: String, _ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Image(systemName: icon).font(.system(size: 16)).foregroundColor(Theme.accent)
                Text(title).font(.system(size: 13, weight: .semibold)).foregroundColor(Theme.text)
            }
            .frame(maxWidth: .infinity, minHeight: 44)
            .background(RoundedRectangle(cornerRadius: 14).fill(Color.white))
            .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.border, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }

    private func segment(_ title: String, active: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 15, weight: .semibold))
                .foregroundColor(active ? Theme.text : Theme.muted)
                .frame(maxWidth: .infinity).padding(.vertical, 12)
                .background(RoundedRectangle(cornerRadius: 12).fill(active ? Color.white : Color.clear)
                    .shadow(color: active ? Color.black.opacity(0.08) : .clear, radius: 2, y: 1))
        }
        .buttonStyle(.plain)
    }
}

// ---------- settings ----------

struct SettingsView: View {
    @EnvironmentObject var mesh: Mesh
    @State private var showLogs = false
    @State private var savedNote = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                PageHeader(title: "Settings", subtitle: "Changes apply the next time you start a session")

                Card {
                    field("Your name", text: $mesh.nameField, placeholder: "Your name",
                          helper: "This is what other phones see. A random 3-letter name was picked for you.")
                }
                .padding(.top, 20)

                Card {
                    field("Never connect to these names", text: $mesh.blockedField, placeholder: "e.g. KIM, TEO",
                          helper: "Separate names with commas. Blocking a name blocks every phone using it.")
                    Divider().padding(.vertical, 12)
                    field("Only link with (for testing)", text: $mesh.allowedField, placeholder: "Empty = anyone",
                          helper: "If you fill this in, this phone links only with these names. Handy for building a chain in one room.")
                }
                .padding(.top, 14)

                Button {
                    mesh.saveSettings()
                    savedNote = true
                } label: {
                    Text(savedNote ? "Saved. Applies the next time you start a session." : "Save settings")
                        .font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                        .frame(maxWidth: .infinity).padding(.vertical, 14)
                        .background(RoundedRectangle(cornerRadius: 14).fill(Theme.accent))
                }
                .padding(.top, 20)

                Button { showLogs = true } label: {
                    Text("Show logs")
                        .font(.system(size: 16, weight: .semibold)).foregroundColor(Theme.accent)
                        .frame(maxWidth: .infinity).padding(.vertical, 14)
                        .background(RoundedRectangle(cornerRadius: 14).fill(Theme.accentSoft))
                }
                .padding(.top, 10)

                HStack(spacing: 10) {
                    LogoView().scaleEffect(0.75).frame(width: 32, height: 32)
                    VStack(alignment: .leading, spacing: 1) {
                        Text("Multilinked").font(.system(size: 13, weight: .semibold)).foregroundColor(Theme.text)
                        Text("Version \(version)  ·  Offline live voice relay").font(.system(size: 12)).foregroundColor(Theme.muted)
                    }
                }
                .frame(maxWidth: .infinity).padding(.top, 28)
            }
            .padding(20)
        }
        .background(Theme.bg.ignoresSafeArea())
        .scrollDismissesKeyboard(.interactively)
        .sheet(isPresented: $showLogs) { LogView().environmentObject(mesh) }
    }

    private var version: String { Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "" }

    private func field(_ label: String, text: Binding<String>, placeholder: String, helper: String) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(label).font(.system(size: 13, weight: .semibold)).foregroundColor(Theme.text)
            TextField(placeholder, text: text)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .padding(12)
                .background(RoundedRectangle(cornerRadius: 12).fill(Theme.field))
                .overlay(RoundedRectangle(cornerRadius: 12).stroke(Theme.border, lineWidth: 1))
                .onChange(of: text.wrappedValue) { _ in savedNote = false }
            Text(helper).font(.system(size: 12)).foregroundColor(Theme.muted)
        }
    }
}

// ---------- logs ----------

struct LogView: View {
    @EnvironmentObject var mesh: Mesh
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var fileURL: URL?

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Text("Logs").font(.system(size: 22, weight: .bold)).foregroundColor(Theme.text)
                Spacer()
                Button("Back") { dismiss() }
            }
            HStack(spacing: 8) {
                pill("Clear") { mesh.clearLog(); refresh() }
                if let url = mailURL { Link(destination: url) { pillLabel("Email", filled: true) } }
                if let f = fileURL { ShareLink(item: f) { pillLabel("File", filled: false) } }
                ShareLink(item: mesh.logText()) { pillLabel("Text", filled: false) }
            }
            ScrollViewReader { proxy in
                ScrollView {
                    Text(text)
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(Theme.text)
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(12)
                    Color.clear.frame(height: 1).id("end")
                }
                .background(RoundedRectangle(cornerRadius: 16).fill(Color.white))
                .overlay(RoundedRectangle(cornerRadius: 16).stroke(Theme.border, lineWidth: 1))
                .onChange(of: text) { _ in proxy.scrollTo("end", anchor: .bottom) }
            }
        }
        .padding(16)
        .background(Theme.bg.ignoresSafeArea())
        .onAppear { refresh() }
        .onChange(of: mesh.logVersion) { _ in refresh() }
    }

    private func refresh() {
        text = mesh.logLines.joined(separator: "\n") + "\n"
        fileURL = mesh.exportLogFile()
    }

    // mailto links cannot carry attachments or long bodies: this opens a draft with the end of the log. Use File for all of it.
    private var mailURL: URL? {
        var c = URLComponents()
        c.scheme = "mailto"
        c.path = mesh.logEmail
        c.queryItems = [
            URLQueryItem(name: "subject", value: "multilinked log \(mesh.nameField) (iPhone)"),
            URLQueryItem(name: "body", value: String(mesh.logText().suffix(1500)))
        ]
        return c.url
    }

    private func pill(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) { pillLabel(title, filled: false) }
    }

    private func pillLabel(_ title: String, filled: Bool) -> some View {
        Text(title)
            .font(.system(size: 15, weight: .semibold))
            .foregroundColor(filled ? .white : Theme.accent)
            .frame(maxWidth: .infinity).padding(.vertical, 12)
            .background(RoundedRectangle(cornerRadius: 14).fill(filled ? Theme.accent : Theme.accentSoft))
    }
}
