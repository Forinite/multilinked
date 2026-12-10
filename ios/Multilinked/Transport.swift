import Foundation
import CoreBluetooth

/// Bluetooth LE transport (the iOS counterpart of BleLink.kt on Android).
///
/// Google Nearby Connections does not exist on iOS, so every link on an iPhone is a BLE link:
///  - PERIPHERAL role: the iPhone advertises the Multilinked service and a GATT server with two
///    characteristics. Android phones (and iPhones with a larger device id) connect to it.
///      RX  = the other phone writes packets here   (write without response)
///      TX  = this phone sends packets here          (notifications)
///  - CENTRAL role: used only towards other iPhones. Of two iPhones, the one with the SMALLER
///    device id connects (same rule as the Android app). Android phones never advertise over BLE,
///    so an iPhone never has to connect to one.
///
/// Packets are the same bytes the Android app sends over Nearby. A packet bigger than one BLE
/// write is split into fragments: [flags][chunk]
///   flags bit0 = first fragment, bit1 = last fragment, bit2 = "close this link" (no data)
///
/// Everything runs on the main queue.

enum BLEConstants {
    // MUST stay identical to BleLink.kt on Android
    static let service = CBUUID(string: "7D2E0001-9C1B-4F5A-8E3D-5A1C0B7E0001")
    static let rx = CBUUID(string: "7D2E0010-9C1B-4F5A-8E3D-5A1C0B7E0001")
    static let tx = CBUUID(string: "7D2E0011-9C1B-4F5A-8E3D-5A1C0B7E0001")
    /// Advertised local name is "ML" + the 6-character device id
    static let namePrefix = "ML"
}

protocol TransportDelegate: AnyObject {
    func transportLog(_ msg: String)
    func transportMayConnect() -> Bool                 // searching, and there is room for another link
    func transportUp(_ ep: String)                     // link is usable: send your info packet now
    func transportPacket(_ ep: String, _ bytes: [UInt8])
    func transportClosed(_ ep: String)                 // only for links that were up
}

final class BLETransport: NSObject {
    weak var delegate: TransportDelegate?

    private var myId = ""
    private var wantSearch = false
    private var wantScan = true
    private var wantAdvertise = true
    private var targetId: String?                        // device id from a scanned QR code
    private var advertising = false
    private var scanning = false
    private var serviceAdded = false

    private var centralMgr: CBCentralManager?
    private var peripheralMgr: CBPeripheralManager?
    private var txChar: CBMutableCharacteristic?
    private var rxChar: CBMutableCharacteristic?

    private final class Msg {
        let frags: [Data]
        var next = 0
        init(_ frags: [Data]) { self.frags = frags }
    }

    private final class Link {
        let ep: String
        var peripheral: CBPeripheral?        // set when we are the central
        var remoteCentral: CBCentral?        // set when we are the peripheral
        var rx: CBCharacteristic?
        var tx: CBCharacteristic?
        var up = false
        var closed = false
        var msgs: [Msg] = []
        var asm = Data()
        var early: [[UInt8]] = []            // packets that arrive a moment before the link counts as up
        var closingSince: Date?
        let startedAt = Date()
        init(ep: String) { self.ep = ep }
    }

    private var links: [String: Link] = [:]
    private var closing: [Link] = []                     // peripheral-role links waiting to flush their CLOSE fragment
    private var cooldown: [String: Date] = [:]           // remote identifier -> do not retry before
    private var tickTimer: Timer?

    private func log(_ s: String) { delegate?.transportLog(s) }

    // ---------- lifecycle ----------

    /// Creating the managers is what makes iOS ask for Bluetooth permission.
    func prepare(myId: String) {
        self.myId = myId
        if centralMgr == nil { centralMgr = CBCentralManager(delegate: self, queue: .main) }
        if peripheralMgr == nil { peripheralMgr = CBPeripheralManager(delegate: self, queue: .main) }
        startTick()
    }

    /// A normal search scans and advertises. `target` limits scanning to the phone whose QR code was scanned.
    func startSearch(scan: Bool = true, advertise: Bool = true, target: String? = nil) {
        wantSearch = true
        wantScan = scan
        wantAdvertise = advertise
        targetId = target
        cooldown.removeAll()
        applySearch()
    }

    func stopSearch() {
        wantSearch = false
        applySearch()
    }

    func stopAll() {
        stopSearch()
        for l in Array(links.values) { closeLink(l, "session stopped", sendClose: true) }
    }

    func isLinked(_ ep: String) -> Bool { links[ep] != nil }
    func backlog(_ ep: String) -> Int { links[ep]?.msgs.count ?? 0 }

    func disconnect(_ ep: String) {
        if let l = links[ep] { closeLink(l, "closed by us", sendClose: true) }
    }

    private func applySearch() {
        // scanning (finds other iPhones)
        if let c = centralMgr, c.state == .poweredOn {
            if wantSearch && wantScan && !scanning {
                c.scanForPeripherals(withServices: [BLEConstants.service],
                                     options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
                scanning = true
                log("scanning for other iPhones")
            } else if !(wantSearch && wantScan) && scanning {
                c.stopScan()
                scanning = false
                log("scan stopped")
            }
        }
        // advertising (found by Androids and other iPhones)
        if let p = peripheralMgr, p.state == .poweredOn {
            if wantSearch && wantAdvertise && serviceAdded && !advertising {
                p.startAdvertising([
                    CBAdvertisementDataServiceUUIDsKey: [BLEConstants.service],
                    CBAdvertisementDataLocalNameKey: BLEConstants.namePrefix + myId
                ])
                advertising = true
                log("advertising as \(BLEConstants.namePrefix)\(myId)")
            } else if !(wantSearch && wantAdvertise) && advertising {
                p.stopAdvertising()
                advertising = false
                log("advertising stopped")
            }
        }
    }

    // ---------- send: fragment, queue, pump ----------

    func send(_ ep: String, _ bytes: [UInt8]) {
        guard let l = links[ep], l.up, !l.closed else { return }
        let chunk = max(1, maxPayload(l) - 1)
        var frags: [Data] = []
        var off = 0
        repeat {
            let n = min(chunk, bytes.count - off)
            var flags: UInt8 = 0
            if off == 0 { flags |= 1 }
            if off + n >= bytes.count { flags |= 2 }
            var f = Data([flags])
            f.append(contentsOf: bytes[off..<(off + n)])
            frags.append(f)
            off += n
        } while off < bytes.count
        l.msgs.append(Msg(frags))
        pump(l)
    }

    /// Largest single BLE write / notification this link can carry right now.
    private func maxPayload(_ l: Link) -> Int {
        if let p = l.peripheral { return max(20, p.maximumWriteValueLength(for: .withoutResponse)) }
        if let c = l.remoteCentral { return max(20, c.maximumUpdateValueLength) }
        return 20
    }

    private func writeOne(_ d: Data, on l: Link) -> Bool {
        if let p = l.peripheral, let rx = l.rx {
            if !p.canSendWriteWithoutResponse { return false }
            p.writeValue(d, for: rx, type: .withoutResponse)
            return true
        }
        if let c = l.remoteCentral, let tx = txChar, let pm = peripheralMgr {
            return pm.updateValue(d, for: tx, onSubscribedCentrals: [c])
        }
        return false
    }

    private func pump(_ l: Link) {
        while let m = l.msgs.first {
            guard writeOne(m.frags[m.next], on: l) else { return }     // not ready: a "ready" callback calls us again
            m.next += 1
            if m.next >= m.frags.count { l.msgs.removeFirst() }
        }
        if l.closingSince != nil { closing.removeAll { $0 === l } }    // CLOSE fragment is out
    }

    private func pumpAllPeripheralLinks() {
        for l in Array(links.values) where l.remoteCentral != nil { pump(l) }
        for l in closing { pump(l) }
    }

    // ---------- receive ----------

    private func receive(_ l: Link, _ v: Data) {
        guard !l.closed, !v.isEmpty else { return }
        let flags = v[v.startIndex]
        if flags & 4 != 0 { closeLink(l, "closed by the other phone", sendClose: false); return }
        if flags & 1 != 0 { l.asm.removeAll(keepingCapacity: true) }
        l.asm.append(v.dropFirst())
        if flags & 2 != 0 {
            let bytes = [UInt8](l.asm)
            l.asm.removeAll(keepingCapacity: true)
            if bytes.isEmpty { return }
            if l.up { delegate?.transportPacket(l.ep, bytes) } else { l.early.append(bytes) }
        }
    }

    // ---------- closing + housekeeping ----------

    private func closeLink(_ l: Link, _ why: String, sendClose: Bool) {
        if l.closed { return }
        l.closed = true
        links.removeValue(forKey: l.ep)
        let remoteId = l.peripheral?.identifier.uuidString ?? l.remoteCentral?.identifier.uuidString ?? ""
        if !remoteId.isEmpty { cooldown[remoteId] = Date().addingTimeInterval(10) }
        if let p = l.peripheral {
            centralMgr?.cancelPeripheralConnection(p)
        } else if l.remoteCentral != nil && sendClose && l.up {
            // A peripheral cannot hang up on a central, so ask it to (the Android and iOS central both honour this)
            l.msgs = [Msg([Data([4])])]
            l.closingSince = Date()
            closing.append(l)
            pump(l)
        }
        log("\(l.ep): \(why)")
        if l.up { delegate?.transportClosed(l.ep) }
    }

    private func startTick() {
        if tickTimer != nil { return }
        tickTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            guard let self = self else { return }
            let now = Date()
            for l in Array(self.links.values) where !l.up && l.peripheral != nil && now.timeIntervalSince(l.startedAt) > 12 {
                self.closeLink(l, "did not finish connecting in 12 s", sendClose: false)
            }
            self.closing.removeAll { (l: Link) -> Bool in
                if let t = l.closingSince, now.timeIntervalSince(t) > 3 { return true }
                return false
            }
        }
    }
}

// ---------- peripheral role ----------

extension BLETransport: CBPeripheralManagerDelegate {
    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        log("Bluetooth (advertiser) state: \(stateName(peripheral.state))")
        if peripheral.state == .poweredOn && !serviceAdded && txChar == nil { addService() }
        if peripheral.state != .poweredOn { advertising = false }
        applySearch()
    }

    private func addService() {
        let tx = CBMutableCharacteristic(type: BLEConstants.tx, properties: [.notify], value: nil, permissions: [.readable])
        let rx = CBMutableCharacteristic(type: BLEConstants.rx, properties: [.writeWithoutResponse, .write], value: nil, permissions: [.writeable])
        let svc = CBMutableService(type: BLEConstants.service, primary: true)
        svc.characteristics = [rx, tx]
        txChar = tx
        rxChar = rx
        peripheralMgr?.add(svc)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let e = error { log("could not add the Bluetooth service: \(e.localizedDescription)"); return }
        serviceAdded = true
        applySearch()
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        if let e = error { log("advertising FAILED: \(e.localizedDescription)"); advertising = false }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard characteristic.uuid == BLEConstants.tx else { return }
        let ep = "p:" + central.identifier.uuidString
        if links[ep] != nil { return }
        let l = Link(ep: ep)
        l.remoteCentral = central
        l.up = true
        links[ep] = l
        log("\(ep): phone connected to us (payload \(central.maximumUpdateValueLength) bytes)")
        delegate?.transportUp(ep)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        guard characteristic.uuid == BLEConstants.tx else { return }
        if let l = links["p:" + central.identifier.uuidString] { closeLink(l, "phone disconnected", sendClose: false) }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for r in requests where r.characteristic.uuid == BLEConstants.rx {
            if let v = r.value, let l = links["p:" + r.central.identifier.uuidString] { receive(l, v) }
        }
        if let first = requests.first { peripheral.respond(to: first, withResult: .success) }
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        pumpAllPeripheralLinks()
    }
}

// ---------- central role (towards other iPhones) ----------

extension BLETransport: CBCentralManagerDelegate, CBPeripheralDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        log("Bluetooth (scanner) state: \(stateName(central.state))")
        if central.state != .poweredOn { scanning = false }
        applySearch()
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard delegate?.transportMayConnect() == true else { return }
        guard let name = advertisementData[CBAdvertisementDataLocalNameKey] as? String,
              name.hasPrefix(BLEConstants.namePrefix) else { return }
        let theirId = String(name.dropFirst(BLEConstants.namePrefix.count))
        guard theirId != myId else { return }
        if let t = targetId {
            guard theirId == t else { return }                             // scanned a code: only that phone, whatever the ids
        } else {
            guard myId < theirId else { return }                           // the smaller id starts the connection
        }
        let ep = "b:" + peripheral.identifier.uuidString
        if links[ep] != nil { return }
        if let t = cooldown[peripheral.identifier.uuidString], t > Date() { return }
        if links.values.contains(where: { !$0.up && $0.peripheral != nil }) { return }   // one attempt at a time
        log("found iPhone \(name): connecting")
        let l = Link(ep: ep)
        l.peripheral = peripheral
        links[ep] = l
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([BLEConstants.service])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        if let l = links["b:" + peripheral.identifier.uuidString] {
            closeLink(l, "connect failed: \(error?.localizedDescription ?? "unknown")", sendClose: false)
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if let l = links["b:" + peripheral.identifier.uuidString] {
            closeLink(l, "disconnected", sendClose: false)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let l = links["b:" + peripheral.identifier.uuidString] else { return }
        guard error == nil, let svc = peripheral.services?.first(where: { $0.uuid == BLEConstants.service }) else {
            closeLink(l, "not a Multilinked phone (service missing)", sendClose: false)
            return
        }
        peripheral.discoverCharacteristics([BLEConstants.rx, BLEConstants.tx], for: svc)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard let l = links["b:" + peripheral.identifier.uuidString] else { return }
        let rx = service.characteristics?.first(where: { $0.uuid == BLEConstants.rx })
        let tx = service.characteristics?.first(where: { $0.uuid == BLEConstants.tx })
        guard error == nil, let rx = rx, let tx = tx else {
            closeLink(l, "characteristics missing", sendClose: false)
            return
        }
        l.rx = rx
        l.tx = tx
        peripheral.setNotifyValue(true, for: tx)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard let l = links["b:" + peripheral.identifier.uuidString], !l.up else { return }
        if error != nil || !characteristic.isNotifying {
            closeLink(l, "notifications refused", sendClose: false)
            return
        }
        l.up = true
        log("\(l.ep): link ready (payload \(maxPayload(l)) bytes)")
        delegate?.transportUp(l.ep)
        let early = l.early
        l.early.removeAll()
        for b in early { delegate?.transportPacket(l.ep, b) }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, characteristic.uuid == BLEConstants.tx,
              let l = links["b:" + peripheral.identifier.uuidString], let v = characteristic.value else { return }
        receive(l, v)
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        if let l = links["b:" + peripheral.identifier.uuidString] { pump(l) }
    }
}

private func stateName(_ s: CBManagerState) -> String {
    switch s {
    case .poweredOn: return "on"
    case .poweredOff: return "OFF"
    case .unauthorized: return "NOT ALLOWED (enable Bluetooth for Multilinked in Settings)"
    case .unsupported: return "unsupported"
    case .resetting: return "resetting"
    default: return "unknown"
    }
}
