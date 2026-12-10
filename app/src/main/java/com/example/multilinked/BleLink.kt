package com.example.multilinked

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Bluetooth LE link to iPhones (Google Nearby Connections does not exist on iOS).
 *
 * Android is always the BLE CENTRAL here: it scans for the Multilinked service that iPhones
 * advertise, connects, and talks over two characteristics:
 *   RX  (phone -> iPhone)  write-without-response
 *   TX  (iPhone -> phone)  notifications
 * Android phones never advertise over BLE, so two Androids keep linking through Nearby only.
 *
 * The packets are the same bytes the Nearby links carry. A packet bigger than one BLE write is
 * split into fragments: [flags][chunk], flags bit0 = first fragment, bit1 = last fragment,
 * bit2 = "close this link" (a fragment with no data).
 *
 * Everything the host sees happens on the main thread (the handler passed in).
 */
@SuppressLint("MissingPermission")
class BleLink(private val ctx: Context, private val handler: Handler, private val host: Host) {

    interface Host {
        fun bleLog(msg: String)
        fun bleMayConnect(): Boolean                      // searching, and there is room for another link
        fun bleSeen(name: String?)                        // an iPhone is advertising nearby (for the Nearby screen)
        fun bleWants(name: String?): Boolean              // false = not the phone whose QR code was scanned
        fun bleUp(ep: String)                             // link is usable: send your info packet now
        fun blePacket(ep: String, bytes: ByteArray)
        fun bleClosed(ep: String)                         // only called for links that were up
    }

    companion object {
        // MUST stay identical in the iOS app (BLEConstants in Transport.swift)
        val SERVICE: UUID = UUID.fromString("7D2E0001-9C1B-4F5A-8E3D-5A1C0B7E0001")
        val RX: UUID = UUID.fromString("7D2E0010-9C1B-4F5A-8E3D-5A1C0B7E0001")
        val TX: UUID = UUID.fromString("7D2E0011-9C1B-4F5A-8E3D-5A1C0B7E0001")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val PREFIX = "ble:"
        private const val WANT_MTU = 247
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val COOLDOWN_MS = 10_000L
    }

    private class Msg(val frags: ArrayList<ByteArray>) { var next = 0 }

    private class Link(val ep: String, val device: BluetoothDevice) {
        var gatt: BluetoothGatt? = null
        var rx: BluetoothGattCharacteristic? = null
        var tx: BluetoothGattCharacteristic? = null
        var mtu = 23
        var mtuDone = false
        var up = false
        var closed = false
        var writing = false
        var writeAt = 0L
        val startedAt = SystemClock.elapsedRealtime()
        val msgs = ArrayDeque<Msg>()
        val asm = ByteArrayOutputStream()
        val early = ArrayList<ByteArray>()      // packets that arrive a moment before the link counts as up
    }

    private val links = HashMap<String, Link>()
    private val cooldownUntil = HashMap<String, Long>()    // device address -> time before which we do not retry
    private var scanning = false
    private var ticking = false

    fun isBle(ep: String) = ep.startsWith(PREFIX)

    /** Number of whole packets still waiting to be sent on this link. */
    fun backlog(ep: String): Int = links[ep]?.msgs?.size ?: 0

    // ---------- scanning ----------

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device
            val name = result.scanRecord?.deviceName          // iPhones advertise "ML" + device id
            handler.post { found(dev, name) }
        }
        override fun onScanFailed(errorCode: Int) {
            handler.post { host.bleLog("scan FAILED, code $errorCode (iPhone links unavailable, Android links are not affected)") }
        }
    }

    /** A new search may retry phones that recently failed or closed. */
    fun clearCooldown() = cooldownUntil.clear()

    fun startSearch() {
        if (scanning) return
        try {
            val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            if (adapter == null || !adapter.isEnabled) { host.bleLog("Bluetooth is off: not looking for iPhones"); return }
            val scanner = adapter.bluetoothLeScanner ?: run { host.bleLog("no BLE scanner on this phone"); return }
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(listOf(filter), settings, scanCb)
            scanning = true
            host.bleLog("scanning for iPhones")
        } catch (e: Exception) {
            host.bleLog("could not start scan: ${e.message} (Android links are not affected)")
        }
    }

    fun stopSearch() {
        if (!scanning) return
        scanning = false
        try {
            val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            adapter?.bluetoothLeScanner?.stopScan(scanCb)
        } catch (_: Exception) {}
        host.bleLog("scan stopped")
    }

    fun stopAll() {
        stopSearch()
        for (l in links.values.toList()) close(l, "session stopped")
    }

    private fun found(dev: BluetoothDevice, name: String?) {
        val ep = PREFIX + dev.address
        host.bleSeen(name)
        if (links.containsKey(ep)) return
        if ((cooldownUntil[dev.address] ?: 0L) > SystemClock.elapsedRealtime()) return
        if (!host.bleMayConnect() || !host.bleWants(name)) return
        // one connection attempt at a time: simultaneous connects are unreliable on many phones
        if (links.values.any { !it.up }) return
        host.bleLog("found an iPhone ($ep): connecting")
        val l = Link(ep, dev)
        links[ep] = l
        startTick()
        try {
            l.gatt = dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            close(l, "connect failed: ${e.message}")
        }
    }

    // ---------- GATT callbacks (binder threads: hop to the main thread first) ----------

    private fun linkOf(g: BluetoothGatt): Link? = links[PREFIX + g.device.address]

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                val l = linkOf(g) ?: run { try { g.close() } catch (_: Exception) {}; return@post }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}
                    handler.postDelayed({
                        if (!l.closed && !l.mtuDone) {
                            if (!g.requestMtu(WANT_MTU)) { l.mtuDone = true; g.discoverServices() }
                        }
                    }, 300)
                    // if the phone never answers the MTU request, carry on with the default size
                    handler.postDelayed({
                        if (!l.closed && !l.mtuDone) {
                            host.bleLog("no MTU answer from ${l.ep}: using the small default (audio may stutter)")
                            l.mtuDone = true
                            g.discoverServices()
                        }
                    }, 3000)
                } else {
                    close(l, if (newState == BluetoothProfile.STATE_DISCONNECTED) "disconnected (status $status)" else "connect failed (status $status)")
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                val l = linkOf(g) ?: return@post
                if (l.mtuDone) return@post
                l.mtuDone = true
                l.mtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
                host.bleLog("${l.ep}: MTU ${l.mtu}")
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                val l = linkOf(g) ?: return@post
                val svc = g.getService(SERVICE)
                val rx = svc?.getCharacteristic(RX)
                val tx = svc?.getCharacteristic(TX)
                if (status != BluetoothGatt.GATT_SUCCESS || rx == null || tx == null) {
                    close(l, "not a Multilinked phone (service missing)")
                    return@post
                }
                l.rx = rx; l.tx = tx
                g.setCharacteristicNotification(tx, true)
                val d = tx.getDescriptor(CCCD)
                if (d == null) { close(l, "notification descriptor missing"); return@post }
                val ok = if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(d) }
                }
                if (!ok) close(l, "could not enable notifications")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            handler.post {
                val l = linkOf(g) ?: return@post
                if (l.up || l.closed) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) { close(l, "notifications refused (status $status)"); return@post }
                l.up = true
                host.bleLog("${l.ep}: link ready (MTU ${l.mtu})")
                host.bleUp(l.ep)
                val early = ArrayList(l.early)
                l.early.clear()
                for (b in early) host.blePacket(l.ep, b)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                val l = linkOf(g) ?: return@post
                l.writing = false
                val m = l.msgs.firstOrNull()
                if (m != null) {
                    if (status != BluetoothGatt.GATT_SUCCESS) l.msgs.removeFirst()      // drop the half-sent packet
                    else { m.next++; if (m.next >= m.frags.size) l.msgs.removeFirst() }
                }
                pump(l)
            }
        }

        // API 33+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handler.post { linkOf(g)?.let { receive(it, value) } }
        }

        // API 32 and below
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            handler.post { linkOf(g)?.let { receive(it, v) } }
        }
    }

    // ---------- receive: reassemble fragments ----------

    private fun receive(l: Link, v: ByteArray) {
        if (v.isEmpty() || l.closed) return
        val flags = v[0].toInt()
        // bit2 = "please hang up": an iPhone acting as BLE peripheral cannot disconnect a central itself
        if (flags and 4 != 0) { close(l, "closed by the iPhone"); return }
        if (flags and 1 != 0) l.asm.reset()
        l.asm.write(v, 1, v.size - 1)
        if (flags and 2 != 0) {
            val bytes = l.asm.toByteArray()
            l.asm.reset()
            if (bytes.isEmpty()) return
            if (l.up) host.blePacket(l.ep, bytes) else l.early.add(bytes)
        }
    }

    // ---------- send: fragment, queue, write one fragment at a time ----------

    fun send(ep: String, bytes: ByteArray): Boolean {
        val l = links[ep] ?: return false
        if (!l.up || l.closed) return false
        val chunk = maxOf(1, l.mtu - 3 - 1)
        val frags = ArrayList<ByteArray>()
        var off = 0
        do {
            val n = minOf(chunk, bytes.size - off)
            val f = ByteArray(n + 1)
            var flags = 0
            if (off == 0) flags = flags or 1
            if (off + n >= bytes.size) flags = flags or 2
            f[0] = flags.toByte()
            System.arraycopy(bytes, off, f, 1, n)
            frags.add(f)
            off += n
        } while (off < bytes.size)
        l.msgs.addLast(Msg(frags))
        pump(l)
        return true
    }

    private fun pump(l: Link) {
        if (l.writing || l.closed || !l.up) return
        val m = l.msgs.firstOrNull() ?: return
        if (writeFragment(l, m.frags[m.next])) {
            l.writing = true
            l.writeAt = SystemClock.elapsedRealtime()
        } else {
            handler.postDelayed({ pump(l) }, 8)          // the stack was busy: try again shortly
        }
    }

    private fun writeFragment(l: Link, data: ByteArray): Boolean {
        val g = l.gatt ?: return false
        val c = l.rx ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    c.value = data
                    g.writeCharacteristic(c)
                }
            }
        } catch (_: Exception) { false }
    }

    // ---------- closing + housekeeping ----------

    fun disconnect(ep: String) {
        links[ep]?.let { close(it, "closed by us") }
    }

    private fun close(l: Link, why: String) {
        if (l.closed) return
        l.closed = true
        links.remove(l.ep)
        cooldownUntil[l.device.address] = SystemClock.elapsedRealtime() + COOLDOWN_MS
        l.msgs.clear()
        try { l.gatt?.disconnect() } catch (_: Exception) {}
        try { l.gatt?.close() } catch (_: Exception) {}
        host.bleLog("${l.ep}: $why")
        if (l.up) host.bleClosed(l.ep)
    }

    private fun startTick() {
        if (ticking) return
        ticking = true
        handler.postDelayed(object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                for (l in links.values.toList()) {
                    when {
                        !l.up && now - l.startedAt > CONNECT_TIMEOUT_MS -> close(l, "did not finish connecting in ${CONNECT_TIMEOUT_MS / 1000} s")
                        l.writing && now - l.writeAt > 1500 -> {         // a write never reported back: unstick the queue
                            l.writing = false
                            l.msgs.clear()
                            pump(l)
                        }
                    }
                }
                if (links.isEmpty()) ticking = false else handler.postDelayed(this, 1000)
            }
        }, 1000)
    }
}
