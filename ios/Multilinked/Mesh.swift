import Foundation
import SwiftUI
import UIKit

/// multilinked: offline chain-relay LIVE voice (one speaker, everyone else listens).
/// This is a Swift port of the logic in the Android MainActivity.kt and speaks the same packets,
/// so iPhones and Androids can sit in the same chain.
///
/// LINKS (group logic): every phone carries a group id. Two phones in the same group never link
/// (that link would close a loop). Linking two groups merges them; a dropped link gives each side a
/// fresh group id. So the network is always a tree.
///
/// AUDIO (tree routing): each broadcast is first flooded for 0.4 s, each phone then picks ONE parent
/// (fewest hops) and sends PRUNE to its other neighbours, and forwards audio only to neighbours that
/// have not pruned it. If the parent drops or no new frames arrive for 0.8 s the phone sends GRAFT
/// and picks a parent again.

struct DeviceRow: Identifiable {
    let id: String
    let name: String
    let devId: String
    let role: String
    let active: Bool
}

extension Array where Element == UInt8 {
    mutating func appendInt32(_ v: Int32) {
        let u = UInt32(bitPattern: v)
        append(contentsOf: [UInt8(u >> 24), UInt8((u >> 16) & 0xFF), UInt8((u >> 8) & 0xFF), UInt8(u & 0xFF)])
    }
    func int32(at i: Int) -> Int32 {
        let u = (UInt32(self[i]) << 24) | (UInt32(self[i + 1]) << 16) | (UInt32(self[i + 2]) << 8) | UInt32(self[i + 3])
        return Int32(bitPattern: u)
    }
}

final class Mesh: NSObject, ObservableObject, TransportDelegate {

    // ---------- what the screens show ----------
    @Published var running = false
    @Published var searching = false
    @Published var broadcasting = false
    @Published var isSpeaker = false
    @Published var statusText = "Not running"
    @Published var eventText = ""
    @Published var linkCount = 0
    @Published var sources: [DeviceRow] = []
    @Published var recipients: [DeviceRow] = []
    @Published var sourcesNote = "Start a session to see devices."
    @Published var recipientsNote = "Start a session to see devices."
    @Published var logVersion = 0
    @Published var nameField = ""
    @Published var blockedField = ""
    @Published var allowedField = ""
    @Published var banner: String? = nil
    @Published var showingCode = false                     // my QR code is on screen

    // ---------- QR linking ----------
    private let qrSeconds = 60.0                           // longer than a search: the other person has to scan
    private var qrTarget: String?                          // device id from the code I scanned
    private var qrTargetIos = false
    private var afterStart: (() -> Void)?                  // QR action waiting for the session to start

    // ---------- identity + settings ----------
    let myId = String(UUID().uuidString.lowercased().prefix(6))   // 6 hex characters, same shape as on Android
    private var groupId: String
    private var myName = ""
    private var allowed = Set<String>()
    private var blocked = Set<String>()
    private let defaults = UserDefaults.standard
    let logEmail = "obefortune2@gmail.com"

    // ---------- links ----------
    private let transport = BLETransport()
    private var neighbors: [String: String] = [:]          // endpoint -> device name
    private var linkOrder: [String] = []                   // endpoints in the order they linked
    private var idOf: [String: String] = [:]               // endpoint -> device id
    private var pending: [String: String] = [:]
    private var pendingSince: [String: Int] = [:]
    private var groupAtConnect: [String: String] = [:]
    private var loopLinks = Set<String>()
    private final class BleState { var gotInfo = false; var sentAccept = false; var gotAccept = false; var name = "" }
    private var bleStates: [String: BleState] = [:]
    private let searchSeconds = 30.0
    private let maxLinks = 5

    // packet types (same numbers as Android)
    private let tAudio: UInt8 = 1
    private let tPrune: UInt8 = 2
    private let tGraft: UInt8 = 3
    private let tHello: UInt8 = 4
    private let tGroup: UInt8 = 5
    private let tInfo: UInt8 = 6
    private let tAccept: UInt8 = 7

    // audio: 480 samples (60 ms) -> 480 mu-law bytes on the wire
    private let frameSamples = 480
    private let hopsOffset = 9

    // tree settings
    private let decideAfterMs = 400
    private let healAfterMs = 800
    private let maxInFlight = 4
    private var dropped = 0

    private final class StreamState {
        let sid: Int32
        var startedAt: Int
        var bestHops: [String: Int] = [:]
        var order: [String: Int] = [:]
        var pruned = Set<String>()
        var parent: String?
        var decided = false
        var isRoot = false
        var lastNewFrameAt: Int
        var lastGraftAt = 0
        init(sid: Int32, startedAt: Int) { self.sid = sid; self.startedAt = startedAt; self.lastNewFrameAt = startedAt }
    }
    private var streams: [Int32: StreamState] = [:]
    private var rootState: StreamState?
    private var lastSeq: [Int32: Int32] = [:]

    // statistics
    private final class LinkStats { var sent = 0; var skipped = 0; var dropped = 0 }
    private var txStats: [String: LinkStats] = [:]
    private var rxNew: [String: Int] = [:]
    private var rxDup: [String: Int] = [:]
    private var rxFrames = 0, rxGaps = 0, rxStale = 0
    private var rxMaxGap = 0
    private var gapSid: Int32 = 0
    private var gapLastAt = 0
    private var tickCount = 0

    // audio
    private let audio = AudioIO()
    private var trackSid: Int32 = 0
    private var trackActive = false
    private var lastPlayAt = 0
    private var framesPlayed = 0
    private var playbackOverflow = 0

    // timers
    private var tickTimer: Timer?
    private var watchTimer: Timer?
    private var searchTimer: Timer?

    // log
    private(set) var logLines: [String] = []
    private let timeFmt: DateFormatter = {
        let f = DateFormatter(); f.dateFormat = "HH:mm:ss.SSS"; return f
    }()
    private lazy var logFileURL: URL = {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("multilinked.log")
    }()

    // ---------- init ----------

    override init() {
        groupId = ""
        super.init()
        groupId = myId
        var n = defaults.string(forKey: "name") ?? ""
        if n.trimmingCharacters(in: .whitespaces).isEmpty {
            n = String((0..<3).map { _ in "ABCDEFGHIJKLMNOPQRSTUVWXYZ".randomElement()! })
            defaults.set(n, forKey: "name")
        }
        nameField = n
        blockedField = defaults.string(forKey: "blocked") ?? ""
        allowedField = defaults.string(forKey: "allowed") ?? ""
        transport.delegate = self
        loadPreviousLog()
        let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"
        log("App opened. \(UIDevice.current.model), iOS \(UIDevice.current.systemVersion), device id \(myId). Build: \(v) (group links + tree routing, Bluetooth LE)")
    }

    func saveSettings() {
        let n = nameField.trimmingCharacters(in: .whitespaces)
        defaults.set(n.isEmpty ? "?" : n, forKey: "name")
        defaults.set(blockedField, forKey: "blocked")
        defaults.set(allowedField, forKey: "allowed")
    }

    private func parseNames(_ text: String) -> Set<String> {
        Set(text.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces).lowercased() }.filter { !$0.isEmpty })
    }

    private func whyNotAllowed(_ name: String) -> String? {
        let n = name.trimmingCharacters(in: .whitespaces).lowercased()
        if blocked.contains(n) { return "blocked in your settings" }
        if !allowed.isEmpty && !allowed.contains(n) { return "not in my only-link-with list" }
        return nil
    }

    // ---------- small helpers ----------

    private func nowMs() -> Int { Int(ProcessInfo.processInfo.systemUptime * 1000) }
    private func hex(_ sid: Int32) -> String { String(UInt32(bitPattern: sid), radix: 16) }

    private func label(_ ep: String) -> String {
        let n = neighbors[ep] ?? pending[ep] ?? String(ep.prefix(4))
        if let id = idOf[ep] { return "\(n)/\(id)" }
        return n
    }

    private func linkList() -> String {
        linkOrder.isEmpty ? "none" : linkOrder.map { label($0) }.joined(separator: ", ")
    }

    // ---------- buttons ----------

    func setRole(speaker: Bool) {
        if running { banner = "Stop the session to switch between speak and listen"; return }
        isSpeaker = speaker
        refreshLists()
    }

    func toggleSession() {
        if running { stopSession(); return }
        afterStart = nil
        requestStart()
    }

    private func requestStart() {
        if isSpeaker && !AudioIO.micGranted {
            AudioIO.requestMic { [weak self] _ in self?.startSession() }   // starts anyway; the mic button explains if it was refused
        } else {
            startSession()
        }
    }

    func toggleSearch() {
        if searching { stopSearch("stopped by you") } else { startSearch() }
    }

    func toggleMic() {
        if broadcasting { stopBroadcast() } else { startBroadcast() }
    }

    // ---------- session + search ----------

    private func startSession() {
        saveSettings()
        let n = nameField.trimmingCharacters(in: .whitespaces)
        myName = n.isEmpty ? "?" : n
        allowed = parseNames(allowedField)
        blocked = parseNames(blockedField)
        running = true
        groupId = myId
        dropped = 0
        tickCount = 0
        UIApplication.shared.isIdleTimerDisabled = true
        if let e = AudioIO.configureSession() { log("audio session problem: \(e)") }
        log("SESSION start: name \"\(myName)\"/\(myId), group \(groupId), role \(isSpeaker ? "SPEAKER" : "listener"), only-link-with \(allowed.isEmpty ? "anyone" : allowed.sorted().joined(separator: ",")), blocked \(blocked.isEmpty ? "nobody" : blocked.sorted().joined(separator: ","))")
        transport.prepare(myId: myId)
        updateStatus()
        tickTimer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in self?.onTick() }
        watchTimer = Timer.scheduledTimer(withTimeInterval: 0.4, repeats: true) { [weak self] _ in self?.onWatch() }
        let qrAction = afterStart
        afterStart = nil
        if let a = qrAction { a() } else { startSearch() }
    }

    private func stopSession() {
        stopBroadcast()
        stopSearch("session stopped")
        tickTimer?.invalidate(); tickTimer = nil
        watchTimer?.invalidate(); watchTimer = nil
        stopTrack()
        running = false                       // set first so closing links are not logged as problems
        transport.stopAll()
        neighbors.removeAll(); linkOrder.removeAll(); idOf.removeAll()
        pending.removeAll(); pendingSince.removeAll(); groupAtConnect.removeAll()
        loopLinks.removeAll(); bleStates.removeAll()
        txStats.removeAll(); streams.removeAll(); rootState = nil
        rxNew.removeAll(); rxDup.removeAll()
        groupId = myId
        UIApplication.shared.isIdleTimerDisabled = false
        log("SESSION stopped")
        statusText = "Not running"
        linkCount = 0
        refreshLists()
    }

    private func startSearch() {
        guard running, !searching else { return }
        searching = true
        // A normal search does everything. Showing a code: be findable only. Scanned a code: look for that phone
        // (an Android cannot be connected to from here, so advertise and let it connect to us).
        let qr = showingCode || qrTarget != nil
        let seconds = qr ? qrSeconds : searchSeconds
        let mode = showingCode ? ", showing my QR code" : (qrTarget.map { ", looking for scanned device \($0)" } ?? "")
        log("SEARCH start as group \(groupId)\(mode) (auto-stops at first new link or after \(Int(seconds)) s)")
        transport.startSearch(scan: !showingCode && (qrTarget == nil || qrTargetIos),
                              advertise: qrTarget == nil || !qrTargetIos,
                              target: qrTarget)
        searchTimer?.invalidate()
        searchTimer = Timer.scheduledTimer(withTimeInterval: seconds, repeats: false) { [weak self] _ in
            guard let self = self else { return }
            if self.qrTarget != nil { self.banner = "Could not connect. Keep the code open on the other phone and scan again." }
            self.stopSearch("timed out")
        }
        updateStatus()
    }

    private func stopSearch(_ reason: String) {
        guard searching else { return }
        searching = false
        searchTimer?.invalidate(); searchTimer = nil
        transport.stopSearch()
        showingCode = false
        qrTarget = nil
        log("SEARCH stop: \(reason)")
        updateStatus()
    }

    private func updateStatus() {
        if running {
            let n = neighbors.count
            var parts = ["\(n) link\(n == 1 ? "" : "s")", searching ? "Searching" : "Idle", "group \(groupId)"]
            if dropped > 0 { parts.append("\(dropped) dropped") }
            statusText = parts.joined(separator: "  ·  ")
        }
        linkCount = neighbors.count
        refreshLists()
    }

    private func onTick() {
        guard running else { return }
        updateStatus()
        clearStalePending()
        tickCount += 1
        if tickCount % 3 == 0 { logStats() }
    }

    // watches for a stream that stopped arriving while we expected it
    private func onWatch() {
        guard running else { return }
        let now = nowMs()
        for st in Array(streams.values) {
            if st.isRoot || !st.decided || st.parent == nil { continue }
            let quiet = now - st.lastNewFrameAt
            if quiet >= healAfterMs && now - st.lastGraftAt > 1500 { heal(st, "no new frames for \(quiet) ms") }
        }
        if trackActive && now - lastPlayAt > 1500 {
            stopTrack()
            addLine("[speaker stopped]")
        }
    }

    private func clearStalePending() {
        let now = nowMs()
        for (id, since) in pendingSince where now - since > 15000 {
            pendingSince.removeValue(forKey: id)
            log("connection attempt with \(label(id)) never finished after 15 s: cleared")
            pending.removeValue(forKey: id)
            groupAtConnect.removeValue(forKey: id)
            transport.disconnect(id)
        }
    }

    // ---------- QR linking ----------

    var myCode: String { "ML1|i|\(myId)|\(myName)" }
    var shownName: String { myName }

    // runs the action now, or after starting a session
    private func inSession(_ action: @escaping () -> Void) {
        if running { action() } else { afterStart = action; requestStart() }
    }

    func showMyCode() {
        inSession { [weak self] in
            guard let self = self else { return }
            if self.neighbors.count >= self.maxLinks { self.banner = "This phone already has \(self.maxLinks) links."; return }
            self.stopSearch("showing my QR code")
            self.showingCode = true
            self.startSearch()
        }
    }

    func codeClosed() {
        if showingCode { stopSearch("code closed") }
        showingCode = false
    }

    func handleScanned(_ text: String) {
        let p = text.split(separator: "|", maxSplits: 3, omittingEmptySubsequences: false).map(String.init)
        guard p.count == 4, p[0] == "ML1" else { banner = "That is not a Multilinked code."; return }
        let (ios, id, name) = (p[1] == "i", p[2], p[3])
        if id == myId { return }
        if !running { allowed = parseNames(allowedField); blocked = parseNames(blockedField) }   // the check reads the settings
        if let why = whyNotAllowed(name) { banner = "Cannot link with \(name): \(why)."; return }
        inSession { [weak self] in
            guard let self = self else { return }
            if self.neighbors.count >= self.maxLinks { self.banner = "This phone already has \(self.maxLinks) links."; return }
            if self.neighbors.keys.contains(where: { self.idOf[$0] == id }) { self.banner = "Already linked with \(name)."; return }
            self.stopSearch("scanned a QR code")
            self.qrTarget = id
            self.qrTargetIos = ios
            self.startSearch()
            self.addLine("[connecting to \(name)...]")
        }
    }

    // ---------- groups (keeps the network a tree) ----------

    private func sendRaw(_ ep: String, _ bytes: [UInt8]) { transport.send(ep, bytes) }

    private func sendTextPacket(_ ep: String, _ type: UInt8, _ text: String) {
        let b = Array(text.utf8.prefix(255))
        sendRaw(ep, [type, UInt8(b.count)] + b)
    }

    private func readText(_ bytes: [UInt8]) -> String {
        guard bytes.count >= 2 else { return "" }
        let end = min(bytes.count, 2 + Int(bytes[1]))
        return String(decoding: bytes[2..<end], as: UTF8.self)
    }

    private func setGroup(_ g: String, _ why: String, except: String?) {
        if g == groupId { return }
        log("GROUP \(groupId) -> \(g) (\(why))")
        groupId = g
        for ep in linkOrder where ep != except { sendTextPacket(ep, tGroup, g) }
        updateStatus()
    }

    // Right after linking: compare the groups the two phones had when they linked.
    private func handleHello(_ from: String, _ theirGroup: String) {
        let mine = groupAtConnect[from] ?? groupId
        log("HELLO from \(label(from)): their group \(theirGroup), my group when we linked \(mine), my group now \(groupId)")
        if theirGroup == mine {
            loopLinks.insert(from)
            log("LOOP: \(label(from)) was already in my group, so this link makes a loop. Closing it.")
            if myId > (idOf[from] ?? "") { transport.disconnect(from) }
        } else if theirGroup < groupId {
            setGroup(theirGroup, "merged with \(label(from))", except: from)
        }
    }

    private func handleGroup(_ from: String, _ g: String) {
        if g != groupId { setGroup(g, "told by \(label(from))", except: from) }
    }

    // ---------- link handshake (INFO, then ACCEPT) ----------

    func transportLog(_ msg: String) { log("BLE: \(msg)") }

    func transportMayConnect() -> Bool {
        running && searching && neighbors.count + bleStates.count < maxLinks
    }

    func transportUp(_ ep: String) {
        guard running else { transport.disconnect(ep); return }
        bleStates[ep] = BleState()
        pendingSince[ep] = nowMs()
        sendTextPacket(ep, tInfo, "\(myId)|\(groupId)|\(myName)")
    }

    func transportPacket(_ ep: String, _ bytes: [UInt8]) { dispatchPacket(ep, bytes) }

    func transportClosed(_ ep: String) {
        bleStates.removeValue(forKey: ep)
        pending.removeValue(forKey: ep)
        pendingSince.removeValue(forKey: ep)
        onDisconnected(ep)
    }

    private func reject(_ ep: String, _ who: String, _ why: String) {
        log("link with \(who): REJECTED (\(why))")
        transport.disconnect(ep)
    }

    private func handleInfo(_ ep: String, _ text: String) {
        guard let st = bleStates[ep], !st.gotInfo else { return }
        let parts = text.split(separator: "|", maxSplits: 2, omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 3 else { reject(ep, "\"\(text)\"", "unreadable info"); return }
        let (id, group, name) = (parts[0], parts[1], parts[2])
        idOf[ep] = id
        let who = "\"\(name)\"/\(id) (group \(group))"
        if let t = qrTarget, id != t { reject(ep, who, "not the scanned device"); return }
        if qrTarget != nil && group == groupId { banner = "\(name) is already in your chain." }
        if let why = whyNotAllowed(name) { reject(ep, who, why); return }
        if group == groupId { reject(ep, who, "same group as mine, would make a loop"); return }
        if neighbors.count >= maxLinks { reject(ep, who, "I already have \(maxLinks) links"); return }
        if neighbors.keys.contains(where: { $0 != ep && idOf[$0] == id }) { reject(ep, who, "already linked with that device"); return }
        log("link with \(who) initiated: accepting (my group \(groupId))")
        st.gotInfo = true
        st.name = name
        pending[ep] = name
        groupAtConnect[ep] = groupId           // remembered before any hello can arrive
        sendRaw(ep, [tAccept])
        st.sentAccept = true
        maybeFinish(ep)
    }

    private func handleAccept(_ ep: String) {
        guard let st = bleStates[ep] else { return }
        st.gotAccept = true
        maybeFinish(ep)
    }

    private func maybeFinish(_ ep: String) {
        guard let st = bleStates[ep], st.gotInfo, st.sentAccept, st.gotAccept else { return }
        bleStates.removeValue(forKey: ep)
        pending.removeValue(forKey: ep)
        pendingSince.removeValue(forKey: ep)
        linkUp(ep, st.name)
        updateStatus()
    }

    private func linkUp(_ ep: String, _ name: String) {
        neighbors[ep] = name
        linkOrder.append(ep)
        addLine("[linked with \(label(ep))] (now \(neighbors.count) link\(neighbors.count == 1 ? "" : "s"))")
        sendTextPacket(ep, tHello, groupAtConnect[ep] ?? groupId)
        // A new neighbour during a live stream: tell it not to send us that stream
        let now = nowMs()
        for st in streams.values where !st.isRoot && st.parent != nil && now - st.lastNewFrameAt < 5000 {
            sendStreamControl(ep, tPrune, st.sid)
        }
        stopSearch("linked with \(label(ep))")
    }

    private func onDisconnected(_ ep: String) {
        guard running else { return }
        let lab = label(ep)
        let name = neighbors.removeValue(forKey: ep)
        linkOrder.removeAll { $0 == ep }
        groupAtConnect.removeValue(forKey: ep)
        if name != nil {
            addLine("[link with \(lab) dropped] (now \(neighbors.count) link\(neighbors.count == 1 ? "" : "s"))")
            for st in Array(streams.values) {
                st.pruned.remove(ep)
                if !st.isRoot && st.parent == ep { heal(st, "parent \(lab) dropped") }
            }
            if loopLinks.remove(ep) != nil {
                log("that was a redundant loop link: the network is still one group")
            } else {
                // The network just split in two. This side gets its own group id so the halves can rejoin later.
                let fresh = "\(myId)\(String(Int.random(in: 0..<256), radix: 16))"
                setGroup(fresh, "link with \(lab) dropped, my side needs its own group", except: nil)
            }
        } else {
            log("closed link to \(lab) (it was not fully linked)")
        }
        updateStatus()
    }

    // ---------- packets ----------
    // audio: [type 1][streamId 4][frame number 4][hops 1][nameLen 1][name][mu-law audio]
    // prune/graft: [type 1][streamId 4]
    // hello/group/info: [type 1][length 1][text]
    // accept: [type 1]

    private func dispatchPacket(_ ep: String, _ bytes: [UInt8]) {
        guard let type = bytes.first else { return }
        switch type {
        case tAudio: handleAudio(bytes, from: ep)
        case tPrune, tGraft: handleStreamControl(bytes, from: ep)
        case tHello: handleHello(ep, readText(bytes))
        case tGroup: handleGroup(ep, readText(bytes))
        case tInfo: handleInfo(ep, readText(bytes))
        case tAccept: handleAccept(ep)
        default: break
        }
    }

    private func encode(sid: Int32, seq: Int32, hops: Int, sender: String, audio: [UInt8]) -> [UInt8] {
        let nameBytes = Array(sender.utf8.prefix(30))
        var p: [UInt8] = [tAudio]
        p.appendInt32(sid)
        p.appendInt32(seq)
        p.append(UInt8(min(hops, 255)))
        p.append(UInt8(nameBytes.count))
        p.append(contentsOf: nameBytes)
        p.append(contentsOf: audio)
        return p
    }

    private func sendStreamControl(_ ep: String, _ type: UInt8, _ sid: Int32) {
        var b: [UInt8] = [type]
        b.appendInt32(sid)
        sendRaw(ep, b)
    }

    private func stateFor(_ sid: Int32) -> StreamState {
        if let s = streams[sid] { return s }
        let st = StreamState(sid: sid, startedAt: nowMs())
        streams[sid] = st
        if streams.count > 3,
           let victim = streams.values.filter({ $0 !== st && !$0.isRoot }).min(by: { $0.startedAt < $1.startedAt }) {
            streams.removeValue(forKey: victim.sid)
        }
        return st
    }

    private func handleStreamControl(_ bytes: [UInt8], from: String) {
        guard bytes.count >= 5 else { return }
        let type = bytes[0]
        let sid = bytes.int32(at: 1)
        let st = stateFor(sid)
        if type == tPrune {
            st.pruned.insert(from)
            log("PRUNE from \(label(from)) for stream \(hex(sid)): I will not send it to them")
        } else {
            st.pruned.remove(from)
            log("GRAFT from \(label(from)) for stream \(hex(sid)): I will send it to them again")
        }
        refreshLists()
    }

    // Choose the neighbour that delivered the stream in the fewest hops as the one parent
    private func decideParent(_ st: StreamState) {
        let candidates = st.bestHops.keys.filter { neighbors[$0] != nil }
        guard let parent = candidates.min(by: { a, b in
            let ka = (st.bestHops[a] ?? 99, st.order[a] ?? 99)
            let kb = (st.bestHops[b] ?? 99, st.order[b] ?? 99)
            return ka < kb
        }) else { return }
        st.parent = parent
        st.decided = true
        let others = linkOrder.filter { $0 != parent }
        for ep in others { sendStreamControl(ep, tPrune, st.sid) }
        let heard = st.bestHops.map { "\(label($0.key))=\($0.value)" }.sorted().joined(separator: ", ")
        log("TREE stream \(hex(st.sid)): parent \(label(parent)) (heard hop counts: \(heard)); told \(others.count) other neighbour(s) not to send it to me: \(others.isEmpty ? "-" : others.map { label($0) }.joined(separator: ", "))")
        refreshLists()
    }

    // Lost the parent: ask every neighbour to send the stream again, then choose again
    private func heal(_ st: StreamState, _ why: String) {
        let now = nowMs()
        log("HEAL stream \(hex(st.sid)): \(why). Asking \(neighbors.count) neighbour(s) to send it to me again")
        st.parent = nil
        st.decided = false
        st.bestHops.removeAll()
        st.order.removeAll()
        st.startedAt = now
        st.lastGraftAt = now
        st.lastNewFrameAt = now
        for ep in linkOrder { sendStreamControl(ep, tGraft, st.sid) }
        refreshLists()
    }

    // The relay rule, per audio frame: forward it onward (only to neighbours that want it), then play it
    private func handleAudio(_ bytes: [UInt8], from: String) {
        guard bytes.count >= 11 else { return }
        let sid = bytes.int32(at: 1)
        let seq = bytes.int32(at: 5)
        let hops = Int(bytes[9])
        let nameLen = Int(bytes[10])
        guard bytes.count >= 11 + nameLen else { return }
        let sender = String(decoding: bytes[11..<(11 + nameLen)], as: UTF8.self)
        let pcm = Array(bytes[(11 + nameLen)...])

        let st = stateFor(sid)
        if st.isRoot { rxStale += 1; return }            // our own stream coming back to us

        let now = nowMs()
        let recvHops = hops + 1
        let prev = st.bestHops[from]
        if prev == nil { st.order[from] = st.order.count }
        if prev == nil || recvHops < prev! { st.bestHops[from] = recvHops }
        if !st.decided && now - st.startedAt >= decideAfterMs { decideParent(st) }

        // Only accept frames newer than the last one: drops duplicates (loops) and late frames
        let last = lastSeq[sid]
        if let last = last, seq <= last {
            rxStale += 1
            rxDup[from, default: 0] += 1
            return
        }
        if let last = last {
            if Int(seq) > Int(last) + 1 { rxGaps += Int(seq) - Int(last) - 1 }
        } else {
            log("new stream \(hex(sid)) from \(sender) via \(label(from)), \(recvHops) hop(s)")
        }
        lastSeq[sid] = seq
        rxFrames += 1
        rxNew[from, default: 0] += 1
        st.lastNewFrameAt = now

        if sid == gapSid && gapLastAt != 0 {
            let g = now - gapLastAt
            if g > rxMaxGap { rxMaxGap = g }
        }
        gapSid = sid
        gapLastAt = now

        var forward = bytes
        forward[hopsOffset] = UInt8(min(hops + 1, 255))
        forwardAudio(forward, except: from, st: st)

        if !isSpeaker { play(sid: sid, sender: sender, hops: recvHops, audio: pcm) }
    }

    // Send to every neighbour except one and except those that pruned us, but never let a slow link build up a backlog
    private func forwardAudio(_ packet: [UInt8], except: String?, st: StreamState?) {
        for ep in linkOrder {
            if ep == except { continue }
            let ls: LinkStats
            if let existing = txStats[ep] { ls = existing } else { ls = LinkStats(); txStats[ep] = ls }
            if let st = st, st.pruned.contains(ep) { ls.skipped += 1; continue }
            if transport.backlog(ep) >= maxInFlight { dropped += 1; ls.dropped += 1; continue }   // link is behind: drop
            ls.sent += 1
            transport.send(ep, packet)
        }
    }

    // ---------- mu-law (G.711): 16-bit sample <-> 8-bit ----------

    private func muLawEncode(_ sample: Int) -> UInt8 {
        var s = sample
        let sign = s < 0 ? 0x80 : 0
        if s < 0 { s = -s }
        if s > 32635 { s = 32635 }
        s += 0x84
        var exponent = 7
        var mask = 0x4000
        while exponent > 0 && (s & mask) == 0 { exponent -= 1; mask >>= 1 }
        let mantissa = (s >> (exponent + 3)) & 0x0F
        return UInt8(truncatingIfNeeded: ~(sign | (exponent << 4) | mantissa))
    }

    private func muLawDecode(_ b: UInt8) -> Int {
        let u = Int(~b)
        let exponent = (u >> 4) & 0x07
        let mantissa = u & 0x0F
        let sample = (((mantissa << 3) + 0x84) << exponent) - 0x84
        return (u & 0x80) != 0 ? -sample : sample
    }

    // ---------- speaker: mic -> frames ----------

    private func startBroadcast() {
        guard running, isSpeaker, !broadcasting else { return }
        guard AudioIO.micGranted else {
            AudioIO.requestMic { [weak self] granted in
                if granted { self?.startBroadcast() } else {
                    self?.banner = "Microphone permission needed. Allow it in Settings > Multilinked."
                    self?.log("microphone permission DENIED")
                }
            }
            return
        }
        let sid = Int32.random(in: Int32.min...Int32.max)
        lastSeq[sid] = Int32.max                    // ignore our own frames if they loop back to us
        let root = stateFor(sid)
        root.isRoot = true
        root.decided = true
        rootState = root
        var seq: Int32 = 0
        do {
            try audio.startCapture { [weak self] samples in
                DispatchQueue.main.async {
                    guard let self = self, self.broadcasting else { return }
                    let pcm = samples.map { self.muLawEncode(Int($0)) }
                    let packet = self.encode(sid: sid, seq: seq, hops: 0, sender: self.myName, audio: pcm)
                    seq &+= 1
                    self.forwardAudio(packet, except: nil, st: root)
                }
            }
        } catch {
            banner = "Could not open the microphone"
            log("microphone could not be opened: \(error.localizedDescription)")
            streams.removeValue(forKey: sid)
            rootState = nil
            return
        }
        broadcasting = true
        addLine("[you are broadcasting, stream \(hex(sid)), group \(groupId), linked to: \(linkList())]\(searching ? " (note: still searching)" : "")")
    }

    private func stopBroadcast() {
        guard broadcasting else { return }
        broadcasting = false
        audio.stopCapture()
        addLine("[broadcast stopped]")
    }

    // ---------- listener: frames -> speaker ----------

    private func startTrack(sid: Int32, sender: String, hops: Int) {
        stopTrack()
        do { try audio.startPlayback() } catch { log("speaker could not be opened: \(error.localizedDescription)"); return }
        trackSid = sid
        trackActive = true
        framesPlayed = 0
        playbackOverflow = 0
        addLine("\(sender) is speaking (\(hops) hop\(hops == 1 ? "" : "s"))")
    }

    private func play(sid: Int32, sender: String, hops: Int, audio pcm: [UInt8]) {
        if !trackActive || sid != trackSid { startTrack(sid: sid, sender: sender, hops: hops) }
        guard trackActive else { return }
        let samples = pcm.map { Float(muLawDecode($0)) / 32768.0 }
        if !audio.enqueue(samples) { playbackOverflow += 1 }
        framesPlayed += 1
        if framesPlayed == 3 { log("playback started") }
        lastPlayAt = nowMs()
    }

    private func stopTrack() {
        if trackActive { audio.stopPlayback() }
        trackActive = false
    }

    // ---------- keeping the screen up to date ----------

    // the stream this phone is currently part of (its own broadcast, or the latest one heard)
    private func currentStream() -> StreamState? {
        if broadcasting { return rootState }
        let now = nowMs()
        guard let st = streams.values.filter({ !$0.isRoot }).max(by: { $0.lastNewFrameAt < $1.lastNewFrameAt }) else { return nil }
        return now - st.lastNewFrameAt < 20000 ? st : nil
    }

    private func row(_ ep: String, _ active: Bool, _ role: String) -> DeviceRow {
        DeviceRow(id: ep, name: neighbors[ep] ?? "?", devId: idOf[ep] ?? "", role: role, active: active)
    }

    private func refreshLists() {
        if !running {
            sources = []; recipients = []
            sourcesNote = "Start a session to see devices."
            recipientsNote = "Start a session to see devices."
            return
        }
        let st = currentStream()
        var src: [DeviceRow] = []
        var rec: [DeviceRow] = []
        var srcNote = ""
        var recNote = ""

        if isSpeaker {
            srcNote = "You are the speaker."
        } else if let st = st {
            if let p = st.parent, neighbors[p] != nil { src = [row(p, true, "Source")] }
            else { srcNote = "Choosing a source..." }
        } else {
            srcNote = "Waiting for a speaker."
        }

        if neighbors.isEmpty {
            recNote = "No linked devices yet. Press search on both phones."
        } else if let st = st {
            let r = linkOrder.filter { $0 != st.parent && !st.pruned.contains($0) }
            if r.isEmpty { recNote = "Nobody is listening through you." }
            rec = r.map { row($0, true, "Listening") }
        } else {
            recNote = "Linked devices. Their roles show once audio starts."
            rec = linkOrder.map { row($0, false, "Linked") }
        }
        sources = src; recipients = rec
        sourcesNote = srcNote; recipientsNote = recNote
    }

    private func addLine(_ line: String) {
        eventText = line
        log(line)
        refreshLists()
    }

    // ---------- logging ----------

    func log(_ msg: String) {
        let line = "\(timeFmt.string(from: Date())) \(msg)"
        logLines.append(line)
        if logLines.count > 4000 { logLines.removeFirst() }
        if let data = (line + "\n").data(using: .utf8) {
            if let h = try? FileHandle(forWritingTo: logFileURL) {
                h.seekToEndOfFile(); h.write(data); try? h.close()
            } else {
                try? data.write(to: logFileURL)
            }
        }
        logVersion += 1
    }

    private func loadPreviousLog() {
        guard let text = try? String(contentsOf: logFileURL, encoding: .utf8) else { return }
        if text.utf8.count > 500_000 { try? FileManager.default.removeItem(at: logFileURL); return }
        let prev = text.split(separator: "\n").suffix(300).map(String.init)
        if !prev.isEmpty {
            logLines.append("---- previous run (last \(prev.count) lines) ----")
            logLines.append(contentsOf: prev)
            logLines.append("---- new run ----")
        }
    }

    func clearLog() {
        logLines.removeAll()
        try? "".write(to: logFileURL, atomically: true, encoding: .utf8)
        logVersion += 1
    }

    func logHeader() -> String {
        "multilinked log from \"\(nameField)\"/\(myId) (\(UIDevice.current.model), iOS \(UIDevice.current.systemVersion))\n"
    }

    /// Writes the whole log to a text file and returns it, ready to share.
    func exportLogFile() -> URL {
        let tag = nameField.filter { $0.isLetter || $0.isNumber }
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("multilinked-log-\(tag.isEmpty ? "phone" : tag).txt")
        try? (logHeader() + logLines.joined(separator: "\n") + "\n").write(to: url, atomically: true, encoding: .utf8)
        return url
    }

    func logText() -> String { logHeader() + logLines.joined(separator: "\n") }

    private func logStats() {
        var parts: [String] = []
        for (ep, st) in txStats where st.sent + st.dropped + st.skipped > 0 {
            parts.append("to \(label(ep)): sent \(st.sent), skipped(pruned) \(st.skipped), dropped \(st.dropped)")
        }
        txStats.removeAll()
        if rxFrames + rxGaps + rxStale > 0 {
            let keys = Set(rxNew.keys).union(rxDup.keys)
            let by = keys.map { "\(label($0)) \(rxNew[$0] ?? 0) new/\(rxDup[$0] ?? 0) dup" }.sorted().joined(separator: ", ")
            parts.append("received \(rxFrames) new frames (\(rxGaps) missing, \(rxStale) duplicate/late) by neighbour: \(by); longest gap between new frames \(rxMaxGap)ms")
            rxFrames = 0; rxGaps = 0; rxStale = 0; rxMaxGap = 0
            rxNew.removeAll(); rxDup.removeAll()
        }
        if trackActive {
            parts.append("playback: \(audio.bufferedFrames) frame(s) buffered, frames lost to a full buffer \(playbackOverflow)")
        }
        if !parts.isEmpty { log("STATS group \(groupId) links[\(linkList())] " + parts.joined(separator: " | ")) }
    }
}
