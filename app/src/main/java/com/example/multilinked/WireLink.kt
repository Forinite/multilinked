package com.example.multilinked

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wi-Fi / hotspot and Bluetooth links between Android phones, next to Google Nearby.
 * The finding-and-connecting part is taken from the Network app, which is very good at it:
 *
 *  - Wi-Fi (same router or hotspot): every searching phone broadcasts a small UDP beacon every 3 s and listens for
 *    beacons. A phone that hears one dials the sender over TCP. If broadcasts are blocked (some routers and hotspots do),
 *    a TCP sweep of the local /24 finds the other phone instead. A multicast lock is held so phones do not drop beacons.
 *  - Bluetooth (classic RFCOMM, no Wi-Fi needed): phones that linked before and paired phones are dialled first, with no
 *    scan. Unpaired phones are found by a short Bluetooth scan (they must be "visible", see Settings).
 *  - Both sides always listen while a session runs; only a phone that is searching accepts a link (same rule as Nearby).
 *    The phone with the lower device id dials first, the other one only if that did not happen.
 *
 * To the rest of the app a link here looks exactly like a BLE link: same packets, same INFO / ACCEPT handshake
 * (see MainActivity), same "link up / packet / link closed" callbacks, all on the main thread.
 * Packets are framed as [length:2][bytes] (TCP and RFCOMM are streams). A frame of length 0 is a keep-alive.
 */
@SuppressLint("MissingPermission")
class WireLink(
    private val ctx: Context, private val handler: Handler, private val host: Host,
    private val tcpPort: Int = TCP, private val udpPort: Int = UDP          // only a test uses other ports
) {

    interface Host {
        fun wireLog(msg: String)
        fun wireAllows(name: String): Boolean             // name rules (blocked / only-link-with); called from background threads
        fun wireUp(ep: String)                            // link is usable: send your info packet now
        fun wirePacket(ep: String, bytes: ByteArray)
        fun wireClosed(ep: String)                        // only called for links that were up
        fun wireNearbyBusy(): Boolean                     // a Nearby connection is being set up: keep Bluetooth scans away
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("0b5c2f6e-8a31-4e0b-b7d4-3c9a61e5d2f8")   // Bluetooth service of this app
        const val TCP = 47641
        const val UDP = 47642
        private const val PREFIX = "wire:"
        private const val HELLO: Byte = 0
        private const val HELLO_WAIT_MS = 10_000L
        private const val SETTLE_MS = 800L          // lets a better duplicate connection win before a link is announced
        private const val DIAL_GAP_MS = 4_000L      // do not dial the same phone more often than this
        private const val PING_MS = 10_000L
        private const val SILENT_MS = 35_000L       // a link that says nothing for this long is dead
        private const val BT_SCAN_AFTER_MS = 8_000L // keep the Bluetooth scan away from the first seconds of a Nearby search
        private const val BT_SCAN_MS = 8_000L
    }

    private class Waker {
        private val s = Semaphore(0)
        fun sleep(ms: Long) { try { s.tryAcquire(ms, TimeUnit.MILLISECONDS); s.drainPermits() } catch (_: InterruptedException) {} }
        fun poke() { s.release() }
    }

    private class Conn(val sock: Closeable, inp: InputStream, out: OutputStream, val via: String, val outgoing: Boolean, val addr: String) {
        val din = DataInputStream(BufferedInputStream(inp, 8192))
        val dout = DataOutputStream(BufferedOutputStream(out, 8192))
        @Volatile var peerId = ""
        @Volatile var peerName = ""
        @Volatile var ep = ""
        @Volatile var rank = 0
        @Volatile var lastRx = SystemClock.elapsedRealtime()
        @Volatile var closed = false
        @Volatile var announced = false             // the app knows about this link
        val queued = AtomicInteger(0)
        val writer: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "wire-write").apply { isDaemon = true } }
        val early = ArrayList<ByteArray>()          // packets that arrive a moment before the link is announced (main thread only)
        fun close() {
            closed = true
            try { sock.close() } catch (_: Exception) {}
            writer.shutdownNow()
        }
    }

    // ---------- state ----------
    @Volatile private var alive = false
    @Volatile private var gen = 0
    private var myId = ""
    private var myName = ""
    @Volatile private var wantLinks = false          // a search is on: dial out and accept links
    @Volatile private var dialOut = true
    @Volatile private var advertise = true
    @Volatile private var onlyId: String? = null
    @Volatile private var searchStartedAt = 0L

    private val byEp = ConcurrentHashMap<String, Conn>()
    private val byPeer = ConcurrentHashMap<String, Conn>()      // one connection per phone, whichever way it came in
    private val lock = Any()
    private var serial = 0
    private val dialing = ConcurrentHashMap.newKeySet<String>()
    private val lastDial = ConcurrentHashMap<String, Long>()
    private val heard = ConcurrentHashMap.newKeySet<String>()

    private val beaconW = Waker()
    private val scanW = Waker()
    private val btW = Waker()

    @Volatile private var tcpServer: ServerSocket? = null
    @Volatile private var udpSock: DatagramSocket? = null
    @Volatile private var btServer: BluetoothServerSocket? = null
    private var btRx: BroadcastReceiver? = null
    private var mlock: WifiManager.MulticastLock? = null
    private var wlock: WifiManager.WifiLock? = null

    private val btSeen = ConcurrentHashMap<String, Long>()      // classic scan: address -> time heard
    private val btNext = ConcurrentHashMap<String, Long>()      // address -> earliest time to dial again
    private val btFails = ConcurrentHashMap<String, Int>()
    private val btActive = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var btLastScan = 0L

    // numbers for the log
    @Volatile private var tcpUp = false
    @Volatile private var udpUp = false
    @Volatile private var btUp = false
    @Volatile private var beacons = 0
    @Volatile private var lastBeacon = ""
    @Volatile private var scans = 0
    @Volatile private var paired = 0
    @Volatile private var btFound = 0
    @Volatile private var btTries = 0
    @Volatile private var lastError = ""

    private val prefs by lazy { ctx.getSharedPreferences("multilinked-wire", Context.MODE_PRIVATE) }

    // ---------- public ----------

    fun isWire(ep: String) = ep.startsWith(PREFIX)
    fun via(ep: String): String = byEp[ep]?.via ?: ""
    fun backlog(ep: String): Int = byEp[ep]?.queued?.get() ?: 0

    fun diag(): String =
        "Wi-Fi: TCP ${if (tcpUp) "ready" else "NOT listening"}, UDP ${if (udpUp) "ready" else "NOT listening"}, " +
        "beacons heard $beacons${if (lastBeacon.isNotEmpty()) " (last from $lastBeacon)" else ""}, sweeps $scans" +
        "  |  Bluetooth: ${if (btUp) "ready" else "NOT listening"}, paired $paired, scan saw $btFound, tries $btTries" +
        if (lastError.isNotEmpty()) "  |  $lastError" else ""

    /** A session starts: listen for links and get the Wi-Fi radio ready. Nothing is dialled until a search is on. */
    fun begin(id: String, name: String) {
        if (alive) return
        alive = true
        val g = ++gen
        myId = id; myName = name
        lastError = ""
        holdLocks()
        registerBtScan()
        bg("wire-tcp") { serveTcp(g) }
        bg("wire-udp") { listenUdp(g) }
        bg("wire-beacon") { beaconLoop(g) }
        bg("wire-sweep") { sweepLoop(g) }
        bg("wire-bt-in") { serveBt(g) }
        bg("wire-bt-out") { dialBtLoop(g) }
        bg("wire-watch") { watchLoop(g) }
        log("Wi-Fi and Bluetooth links ready (listening)")
    }

    /** The session ends: close everything. */
    fun stopAll() {
        if (!alive) return
        alive = false
        wantLinks = false
        try { tcpServer?.close() } catch (_: Exception) {}
        try { udpSock?.close() } catch (_: Exception) {}
        try { btServer?.close() } catch (_: Exception) {}
        tcpServer = null; udpSock = null; btServer = null
        for (c in byEp.values.toList()) c.close()
        byEp.clear(); byPeer.clear(); dialing.clear(); btActive.clear()
        btSeen.clear(); btNext.clear(); btFails.clear(); lastDial.clear(); heard.clear()
        try { btRx?.let { ctx.unregisterReceiver(it) } } catch (_: Exception) {}
        btRx = null
        try { if (mlock?.isHeld == true) mlock?.release() } catch (_: Exception) {}
        try { if (wlock?.isHeld == true) wlock?.release() } catch (_: Exception) {}
        mlock = null; wlock = null
        kick()
    }

    /**
     * Tells the links what the app is doing. [want] = a search is on. [dialOut] = this phone may start links (not while it
     * only shows its QR code). [advertise] = send beacons (not after scanning a code: then only the scanned phone is wanted,
     * [onlyId]).
     */
    fun setSearch(want: Boolean, dialOut: Boolean, advertise: Boolean, onlyId: String?) {
        val was = wantLinks
        this.dialOut = dialOut; this.advertise = advertise; this.onlyId = onlyId
        wantLinks = want && alive
        if (wantLinks && !was) {
            searchStartedAt = SystemClock.elapsedRealtime()
            lastDial.clear(); btNext.clear(); btFails.clear(); heard.clear(); btLastScan = 0L
            log("searching over Wi-Fi and Bluetooth${if (onlyId != null) " for scanned device $onlyId" else ""}${if (!dialOut) " (waiting to be found)" else ""}")
            kick()
        } else if (!wantLinks && was) {
            log("stopped searching over Wi-Fi and Bluetooth")
        }
    }

    /** Send one packet. Returns false if there is no such link. */
    fun send(ep: String, bytes: ByteArray): Boolean {
        val c = byEp[ep] ?: return false
        if (!c.announced || c.closed || bytes.size > 65535) return false
        c.queued.incrementAndGet()
        try {
            c.writer.execute {
                try { write(c, bytes) }
                catch (e: Exception) { if (!c.closed) log("${c.via}: write failed (${e.message}), closing the link"); c.close() }
                finally { c.queued.decrementAndGet() }
            }
        } catch (_: RejectedExecutionException) { c.queued.decrementAndGet(); return false }
        return true
    }

    fun disconnect(ep: String) { byEp[ep]?.close() }

    /** Forget "try again later" delays and look again right away. */
    fun kick() { beaconW.poke(); scanW.poke(); btW.poke() }

    // ---------- helpers ----------

    private fun alive(g: Int) = alive && gen == g
    private fun log(msg: String) { handler.post { host.wireLog(msg) } }
    private fun bg(name: String, f: () -> Unit) {
        Thread({ try { f() } catch (_: Throwable) {} }, name).apply { isDaemon = true }.start()
    }
    private fun pause(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) {} }

    @Suppress("DEPRECATION")
    private fun holdLocks() {
        try {
            val wm = ctx.applicationContext.getSystemService(WifiManager::class.java) ?: return
            if (mlock == null) mlock = wm.createMulticastLock("multilinked-beacons").apply { setReferenceCounted(false); acquire() }
            if (wlock == null) wlock = wm.createWifiLock(
                if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "multilinked-link").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { log("Wi-Fi: could not hold the multicast / Wi-Fi locks: ${e.message}") }
    }

    // ---------- one connection (any transport) ----------

    private fun session(s: Socket, outgoing: Boolean, addr: String) {
        try { s.tcpNoDelay = true; s.keepAlive = true } catch (_: Exception) {}
        val c = try { Conn(s, s.getInputStream(), s.getOutputStream(), "Wi-Fi", outgoing, addr) }
                catch (_: Exception) { try { s.close() } catch (_: Exception) {}; return }
        runConn(c)
    }

    private fun btSession(s: BluetoothSocket, outgoing: Boolean, addr: String) {
        val c = try { Conn(s, s.inputStream, s.outputStream, "Bluetooth", outgoing, addr) }
                catch (_: Exception) { try { s.close() } catch (_: Exception) {}; return }
        runConn(c)
    }

    private fun helloBytes(): ByteArray {
        val t = "$myId|$myName".toByteArray(Charsets.UTF_8)
        return ByteArray(1 + t.size).also { it[0] = HELLO; System.arraycopy(t, 0, it, 1, t.size) }
    }

    private fun write(c: Conn, b: ByteArray) {
        synchronized(c.dout) { c.dout.writeShort(b.size); c.dout.write(b); c.dout.flush() }
    }

    /** Blocks until the connection ends, so call it from its own thread. */
    private fun runConn(c: Conn) {
        handler.postDelayed({ if (c.peerId.isEmpty() && !c.closed) c.close() }, HELLO_WAIT_MS)   // must say hello
        try {
            write(c, helloBytes())
            while (!c.closed) {
                val len = c.din.readUnsignedShort()
                val buf = ByteArray(len)
                c.din.readFully(buf)
                c.lastRx = SystemClock.elapsedRealtime()
                if (len == 0) continue                                  // keep-alive
                if (c.peerId.isEmpty()) {
                    if (buf[0] != HELLO || !onHello(c, buf)) break
                } else {
                    handler.post { deliver(c, buf) }
                }
            }
        } catch (_: Exception) {
        } finally { ended(c) }
    }

    /** The other phone said who it is. Returns false to close the connection. */
    private fun onHello(c: Conn, buf: ByteArray): Boolean {
        val p = String(buf, 1, buf.size - 1, Charsets.UTF_8).split("|", limit = 2)
        if (p.size < 2 || p[0].isEmpty()) return false
        val id = p[0]; val name = p[1]
        if (id == myId) return false
        if (!wantLinks) return false                                    // not searching: same as Nearby, no link (quiet on purpose)
        val only = onlyId
        if (only != null && id != only) return false
        if (!host.wireAllows(name)) { log("${c.via}: $name/$id is not allowed by the name rules"); return false }

        // Two phones can dial each other at the same moment. Both must keep the SAME connection, so the choice is the same
        // on both sides: the one started by the lower device id, then Wi-Fi over Bluetooth (the rule the Network app uses).
        val rank = (if (c.outgoing == (myId < id)) 2 else 0) + (if (c.via == "Wi-Fi") 1 else 0)
        synchronized(lock) {
            val old = byPeer[id]
            if (old != null && !old.closed) {
                if (rank <= old.rank || old.announced) { log("${c.via}: second connection with $name/$id dropped (keeping the ${old.via} one)"); return false }
                byPeer[id] = c
                old.close()
            } else byPeer[id] = c
            c.peerId = id; c.peerName = name; c.rank = rank
            c.ep = "$PREFIX$id#${++serial}"
            byEp[c.ep] = c
        }
        log("${c.via}: hello from $name/$id (${if (c.outgoing) "I dialled" else "they dialled"})")
        // the best possible connection can be announced at once; the others wait a moment in case a better duplicate arrives
        handler.postDelayed({ announce(c) }, if (rank >= 3) 0L else SETTLE_MS)
        return true
    }

    private fun announce(c: Conn) {
        if (c.closed || byEp[c.ep] !== c || byPeer[c.peerId] !== c) return
        c.announced = true
        if (c.via == "Bluetooth") { btFails.remove(c.addr); rememberBt(c.addr) }
        host.wireUp(c.ep)
        if (c.closed) return
        val early = ArrayList(c.early)
        c.early.clear()
        for (b in early) host.wirePacket(c.ep, b)
    }

    private fun deliver(c: Conn, bytes: ByteArray) {
        if (c.closed) return
        if (c.announced) host.wirePacket(c.ep, bytes) else c.early.add(bytes)
    }

    private fun ended(c: Conn) {
        val wasUp = c.announced
        c.close()
        if (c.ep.isNotEmpty()) byEp.remove(c.ep, c)
        if (c.peerId.isNotEmpty()) { byPeer.remove(c.peerId, c); lastDial[c.peerId] = SystemClock.elapsedRealtime() }
        if (wasUp) {
            log("${c.via}: link with ${c.peerName} closed")
            handler.post { host.wireClosed(c.ep) }
        }
    }

    /** Pings every link and closes the ones that went silent (a Wi-Fi drop does not always close the socket). */
    private fun watchLoop(g: Int) {
        while (alive(g)) {
            pause(PING_MS)
            val now = SystemClock.elapsedRealtime()
            for (c in byEp.values.toList()) {
                if (c.closed) continue
                if (now - c.lastRx > SILENT_MS) { log("${c.via}: link with ${c.peerName} went silent, closing it"); c.close(); continue }
                try {
                    c.writer.execute { try { write(c, ByteArray(0)) } catch (_: Exception) { c.close() } }
                } catch (_: RejectedExecutionException) {}
            }
        }
    }

    // ---------- Wi-Fi: TCP server, UDP beacons, sweep ----------

    private fun serveTcp(g: Int) {
        while (alive(g)) {
            val ss = ServerSocket()
            try {
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(tcpPort))
                tcpServer = ss; tcpUp = true
                log("Wi-Fi: listening on TCP $tcpPort")
                while (alive(g)) {
                    val s = ss.accept()
                    bg("wire-in") { session(s, false, s.inetAddress?.hostAddress ?: "?") }
                }
            } catch (e: Exception) {
                if (alive(g)) { lastError = "TCP $tcpPort: ${e.message}"; log("Wi-Fi: $lastError (retrying)") }
            } finally {
                tcpUp = false
                try { ss.close() } catch (_: Exception) {}
            }
            if (alive(g)) pause(5000)
        }
    }

    private fun broadcastTargets(): Set<InetAddress> {
        val t = LinkedHashSet<InetAddress>()
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                if (ni.isUp && !ni.isLoopback) ni.interfaceAddresses.forEach { ia -> ia.broadcast?.let { t.add(it) } }
            }
        } catch (_: Exception) {}
        try { t.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
        return t
    }

    private fun beaconLoop(g: Int) {
        var sock: DatagramSocket? = null
        try {
            while (alive(g)) {
                if (wantLinks && advertise) {
                    try {
                        if (sock == null) sock = DatagramSocket().apply { broadcast = true }
                        val b = "MLW1|$myId|$tcpPort|$myName".toByteArray(Charsets.UTF_8)
                        for (a in broadcastTargets()) try { sock.send(DatagramPacket(b, b.size, a, udpPort)) } catch (_: Exception) {}
                    } catch (_: Exception) {}
                }
                beaconW.sleep(3000)
            }
        } finally { try { sock?.close() } catch (_: Exception) {} }
    }

    private fun listenUdp(g: Int) {
        while (alive(g)) {
            val s = DatagramSocket(null)
            try {
                s.reuseAddress = true
                s.bind(InetSocketAddress(udpPort))
                udpSock = s; udpUp = true
                log("Wi-Fi: listening for beacons on UDP $udpPort")
                val buf = ByteArray(1024)
                while (alive(g)) {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    try { onBeacon(p) } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                if (alive(g)) { lastError = "UDP $udpPort: ${e.message}"; log("Wi-Fi: $lastError (retrying)") }
            } finally {
                udpUp = false
                try { s.close() } catch (_: Exception) {}
            }
            if (alive(g)) pause(5000)
        }
    }

    private fun onBeacon(p: DatagramPacket) {
        val parts = String(p.data, 0, p.length, Charsets.UTF_8).split("|", limit = 4)
        if (parts.size < 4 || parts[0] != "MLW1") return
        val id = parts[1]
        val port = parts[2].toIntOrNull() ?: TCP
        val name = parts[3]
        if (id == myId) return
        val ip = p.address?.hostAddress ?: return
        beacons++; lastBeacon = ip
        if (heard.add(id)) log("Wi-Fi: heard $name/$id at $ip")
        if (!wantLinks || !dialOut) return
        val only = onlyId
        if (only != null && id != only) return
        if (!host.wireAllows(name) || byPeer.containsKey(id)) return
        if (SystemClock.elapsedRealtime() - (lastDial[id] ?: 0L) < DIAL_GAP_MS) return
        if (!dialing.add(id)) return
        bg("wire-dial") {
            try {
                if (myId > id) pause(2000)                      // the lower id dials first; the other only if that did not happen
                if (wantLinks && dialOut && !byPeer.containsKey(id)) {
                    lastDial[id] = SystemClock.elapsedRealtime()
                    dialWifi(ip, port, "heard its beacon")
                }
            } finally { dialing.remove(id) }
        }
    }

    /** Blocks until the connection ends. */
    private fun dialWifi(ip: String, port: Int, why: String) {
        val s = Socket()
        try { s.connect(InetSocketAddress(ip, port), 3000) }
        catch (e: Exception) { try { s.close() } catch (_: Exception) {}; log("Wi-Fi: could not reach $ip ($why): ${e.message ?: e.javaClass.simpleName}"); return }
        log("Wi-Fi: connected to $ip ($why)")
        session(s, true, ip)
    }

    /**
     * Fallback when broadcasts are blocked (some routers and hotspots): try the TCP port on every address of the local /24.
     * Only one side has to succeed.
     */
    private fun sweepLoop(g: Int) {
        while (alive(g)) {
            if (wantLinks && dialOut) {
                val since = SystemClock.elapsedRealtime() - searchStartedAt
                if (since < 3000) { scanW.sleep(3000 - since); continue }        // beacons are quicker: give them a head start
                if (byPeer.isEmpty()) { try { sweep(g) } catch (_: Exception) {}; scans++ }
                scanW.sleep(10_000)
            } else scanW.sleep(5000)
        }
    }

    private fun sweep(g: Int) {
        val mine = HashSet<String>(); val prefixes = LinkedHashSet<String>()
        NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
            val n = ni.name.lowercase()
            if (ni.isUp && !ni.isLoopback && !n.startsWith("rmnet") && !n.startsWith("ccmni") && !n.startsWith("tun") && !n.startsWith("ppp") && !n.startsWith("dummy"))
                ni.interfaceAddresses.forEach { ia ->
                    val a = ia.address
                    if (a is Inet4Address && a.isSiteLocalAddress) { mine.add(a.hostAddress!!); prefixes.add(a.hostAddress!!.substringBeforeLast('.') + ".") }
                }
        }
        if (prefixes.isEmpty()) return
        val taken = byPeer.values.map { it.addr }.toSet()
        val pool = Executors.newFixedThreadPool(48) { r -> Thread(r, "wire-sweep-pool").apply { isDaemon = true } }
        for (pre in prefixes.take(4)) for (i in 1..254) {
            val ip = pre + i
            if (ip in mine || ip in taken) continue
            pool.execute {
                if (!alive(g) || !wantLinks) return@execute
                try {
                    val s = Socket()
                    s.connect(InetSocketAddress(ip, TCP), 400)
                    log("Wi-Fi: sweep reached $ip")
                    bg("wire-sweep-link") { session(s, true, ip) }
                } catch (_: Exception) {}
            }
        }
        pool.shutdown()
        pool.awaitTermination(40, TimeUnit.SECONDS)
    }

    // ---------- Bluetooth: RFCOMM server, scan, dialling ----------

    private fun adapter(): BluetoothAdapter? = try { ctx.getSystemService(BluetoothManager::class.java)?.adapter } catch (_: Exception) { null }
    private fun btOn() = try { adapter()?.isEnabled == true } catch (_: SecurityException) { false }
    private fun btAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val ok = listOf(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN)
            .all { ctx.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (!ok) lastError = "Bluetooth permission (Nearby devices) not granted"
        return ok
    }

    private fun majorOf(d: BluetoothDevice): Int? = try { d.bluetoothClass?.majorDeviceClass } catch (_: Exception) { null }

    /** Found in a scan: skip headphones, watches, cars, mice... Phones and computers (and devices that do not say what they are) are worth a try. */
    private fun plausible(d: BluetoothDevice): Boolean {
        val major = majorOf(d) ?: return true
        return major == BluetoothClass.Device.Major.PHONE || major == BluetoothClass.Device.Major.COMPUTER ||
            major == BluetoothClass.Device.Major.UNCATEGORIZED || major == BluetoothClass.Device.Major.MISC
    }

    /** Paired devices: try everything except audio, input devices, wearables and the like. */
    private fun useful(d: BluetoothDevice): Boolean {
        val major = majorOf(d) ?: return true
        return major != BluetoothClass.Device.Major.AUDIO_VIDEO && major != BluetoothClass.Device.Major.PERIPHERAL &&
            major != BluetoothClass.Device.Major.WEARABLE && major != BluetoothClass.Device.Major.HEALTH &&
            major != BluetoothClass.Device.Major.IMAGING
    }

    private fun goodBt(): Set<String> = prefs.getStringSet("btgood", null) ?: emptySet()
    private fun rememberBt(addr: String) {
        val s = LinkedHashSet<String>(goodBt())
        s.remove(addr); s.add(addr)
        while (s.size > 8) s.remove(s.first())
        prefs.edit().putStringSet("btgood", s).apply()
    }

    private fun registerBtScan() {
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action != BluetoothDevice.ACTION_FOUND) return
                val d = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                         else @Suppress("DEPRECATION") i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)) ?: return
                if (!plausible(d)) return
                if (btSeen.put(d.address, SystemClock.elapsedRealtime()) == null) {
                    btFound++
                    val nm = try { d.name } catch (_: Exception) { null } ?: "(no name)"
                    log("Bluetooth: scan saw $nm [${d.address}]")
                }
            }
        }
        btRx = rx
        try { ContextCompat.registerReceiver(ctx, rx, IntentFilter(BluetoothDevice.ACTION_FOUND), ContextCompat.RECEIVER_EXPORTED) } catch (_: Exception) {}
    }

    private fun serveBt(g: Int) {
        while (alive(g)) {
            if (!btOn() || !btAllowed()) { btUp = false; pause(5000); continue }
            val ss = try { adapter()?.listenUsingInsecureRfcommWithServiceRecord("Multilinked", SERVICE) }
                     catch (e: Exception) { lastError = "Bluetooth listen: ${e.message}"; null }
            if (ss == null) { pause(5000); continue }
            btServer = ss; btUp = true
            log("Bluetooth: listening")
            try {
                while (alive(g)) {
                    val s = ss.accept()
                    bg("wire-bt-link") {
                        val a = try { s.remoteDevice.address } catch (_: Exception) { "?" }
                        if (!btActive.add(a)) { try { s.close() } catch (_: Exception) {}; return@bg }
                        try { btSession(s, false, a) } finally { btActive.remove(a); btNext[a] = SystemClock.elapsedRealtime() + 8000 }
                    }
                }
            } catch (e: Exception) {
                if (alive(g)) log("Bluetooth: listening stopped: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                btUp = false
                try { ss.close() } catch (_: Exception) {}
            }
            if (alive(g)) pause(3000)
        }
    }

    private fun dialBtLoop(g: Int) {
        while (alive(g)) {
            try {
                if (wantLinks && dialOut && byPeer.isEmpty() && btOn() && btAllowed()) btRound(g)
            } catch (e: Throwable) { lastError = "Bluetooth dial: ${e.message}" }
            btW.sleep(if (wantLinks) 3000 else 10_000)
        }
    }

    private fun btCanGo(g: Int) = alive(g) && wantLinks && dialOut && byPeer.isEmpty()

    private fun btRound(g: Int) {
        val ad = adapter() ?: return
        val bonded = ad.bondedDevices ?: emptySet()
        paired = bonded.size
        val good = goodBt()
        // 1. phones that linked before, 2. other paired phones: no scan needed for either
        val cands = LinkedHashMap<String, BluetoothDevice>()
        bonded.filter { it.address in good }.forEach { cands[it.address] = it }
        bonded.filter { useful(it) }.forEach { if (!cands.containsKey(it.address)) cands[it.address] = it }
        dialAll(g, cands.values.take(6))

        // 3. unpaired phones that are visible: a short scan, but not in the first seconds (Nearby is setting up then)
        val now = SystemClock.elapsedRealtime()
        if (btCanGo(g) && now - searchStartedAt >= BT_SCAN_AFTER_MS && now - btLastScan >= 20_000 && !host.wireNearbyBusy()) {
            btLastScan = now
            try {
                if (ad.isDiscovering) ad.cancelDiscovery()
                ad.startDiscovery()
                var waited = 0L
                while (waited < BT_SCAN_MS && btCanGo(g)) { pause(500); waited += 500 }
            } finally { try { ad.cancelDiscovery() } catch (_: Exception) {} }
            val t = SystemClock.elapsedRealtime()
            val found = btSeen.entries.filter { t - it.value < 2 * 60_000 && !cands.containsKey(it.key) }
                .mapNotNull { e -> try { ad.getRemoteDevice(e.key) } catch (_: Exception) { null } }
            dialAll(g, found.take(6))
        }
    }

    private fun dialAll(g: Int, list: Collection<BluetoothDevice>) {
        for (d in list) {
            if (!btCanGo(g)) return
            val a = d.address
            if (a in btActive || SystemClock.elapsedRealtime() < (btNext[a] ?: 0L)) continue
            btDial(d)
        }
    }

    private fun btDial(d: BluetoothDevice) {
        val a = d.address
        if (!btActive.add(a)) return
        btTries++
        val who = try { d.name } catch (_: Exception) { null } ?: a
        var handedOver = false
        try {
            adapter()?.cancelDiscovery()
            val s = d.createInsecureRfcommSocketToServiceRecord(SERVICE)
            try { s.connect() } catch (e: Exception) { try { s.close() } catch (_: Exception) {}; throw e }   // fails fast if that phone does not run Multilinked
            log("Bluetooth: connected to $who")
            handedOver = true
            bg("wire-bt-link") {
                try { btSession(s, true, a) } finally { btActive.remove(a); btNext[a] = SystemClock.elapsedRealtime() + 8000 }
            }
        } catch (e: Exception) {
            val n = (btFails[a] ?: 0) + 1
            btFails[a] = n
            btNext[a] = SystemClock.elapsedRealtime() + minOf(20_000L, 5_000L * n)            // back off: 5 s, 10 s ... max 20 s
            if (n <= 2 || n % 5 == 0) log("Bluetooth: could not connect to $who (try $n): ${e.message ?: e.javaClass.simpleName}")
        } finally { if (!handedOver) btActive.remove(a) }
    }
}
