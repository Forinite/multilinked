package com.example.multilinked

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.Context
import android.content.res.ColorStateList
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.animation.LinearInterpolator
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * multilinked: offline chain-relay LIVE voice (one speaker, everyone else listens).
 *
 * LINKS (group logic): every phone carries a group id. Two phones in the same group never
 * link (that link would close a loop). Linking two groups merges them; a dropped link gives
 * each side a fresh group id. So the network is always a tree.
 *
 * AUDIO (tree routing): each broadcast is first flooded for 0.4 s, each phone then picks ONE
 * parent (fewest hops) and sends PRUNE to its other neighbours, and forwards audio only to
 * neighbours that have not pruned it. If the parent drops or no new frames arrive for 0.8 s
 * the phone sends GRAFT and picks a parent again.
 *
 * QR LINKING: one phone shows a code ("ML1|a|id|name"), the other scans it and links only to
 * that phone, over the same Nearby / BLE links as a normal search.
 *
 * NEARBY: while the app is open it stays visible to other phones. The Nearby screen lists them and sends a
 * connect request, which the other person accepts or declines. A search still links automatically.
 *
 * SCREENS (dark theme, designed in Penpot): Home (speak/listen switch, big start / live button,
 * stop / search / my code / scan tiles, "Your chain" card: source, you, recipients),
 * Nearby (devices around, searching or not) and Settings (name, visibility, name lists, logs).
 */
class MainActivity : Activity() {

    private val serviceId = "com.example.multilinked"
    private val logEmail = "obefortune2@gmail.com"
    private val myId = UUID.randomUUID().toString().take(6)
    private var groupId = myId                                // changes as groups merge / split
    private lateinit var client: ConnectionsClient
    private lateinit var ble: BleLink                          // Bluetooth LE link to iPhones (Nearby does not exist on iOS)
    private var bleEnabled = true                              // Settings switch "iPhone support"
    private lateinit var wire: WireLink                        // Wi-Fi / hotspot and Bluetooth links to Android phones (next to Nearby)
    private var wireEnabled = true                             // Settings switch "Wi-Fi & Bluetooth links"
    @Volatile private var nearbyBusy = false                   // a Nearby connection is being set up (read by the Bluetooth scan)
    private class Handshake { var gotInfo = false; var sentAccept = false; var gotAccept = false; var name = "" }
    private val handshakes = HashMap<String, Handshake>()      // BLE / Wi-Fi / Bluetooth links that are connected but not yet fully linked

    private val neighbors = mutableMapOf<String, String>()    // endpointId -> device name
    private val idOf = HashMap<String, String>()              // endpointId -> device id (for logs)
    private val pending = mutableMapOf<String, String>()      // endpointId -> device name (connecting)
    private val pendingSince = mutableMapOf<String, Long>()
    private val groupAtConnect = HashMap<String, String>()    // endpointId -> my group when the link was made
    private val loopLinks = HashSet<String>()                 // links being closed because they made a loop
    private var running = false
    private var searching = false
    private var myName = ""
    private var allowed = setOf<String>()                     // "only link with" (empty = anyone)
    private var blocked = setOf<String>()                     // names never to link with
    private var isSpeaker = false
    private val searchSeconds = 30
    private val maxLinks = 5

    // QR linking
    private val qrSeconds = 60                                // longer than a search: the other person has to scan
    private var qrHosting = false                             // my code is on screen
    private var qrTarget: String? = null                      // device id from the code I scanned
    private var qrTargetIos = false
    private var qrDialog: Dialog? = null
    private var afterStart: (() -> Unit)? = null              // QR / connect action waiting for the session to start

    // Nearby screen and visibility
    private var visibleToOthers = true                        // Settings switch "Visible to nearby phones"
    private var foreground = false
    private var advertised: String? = null                    // the name being advertised now (null = not advertising)
    private var discovering = false
    private val seen = LinkedHashMap<String, Adv>()           // endpointId -> advertisement
    private val seenIphones = LinkedHashMap<String, Long>()   // iPhone device id -> last time heard
    private val manualRequests = HashSet<String>()            // links asked for by a person, who may take a while to answer
    private val requestDialogs = HashMap<String, Dialog>()
    private val manualWaitMs = 30_000L
    private val lastTry = HashMap<String, Long>()             // endpointId -> when a search last tried it
    private val retryMs = 4_000L
    private val fallbackMs = 8_000L                           // a phone that is NOT the one that should start a link starts it itself after this long
    private val seenAt = HashMap<String, Long>()              // endpointId -> when a search first saw it

    // packet types
    private val tAudio = 1
    private val tPrune = 2
    private val tGraft = 3
    private val tHello = 4                                    // "my group is X" (sent right after linking)
    private val tGroup = 5                                    // "the group is now X" (passed through the tree)
    private val tInfo = 6                                     // BLE / Wi-Fi / Bluetooth links: "id|group|name" (replaces the Nearby advertisement)
    private val tAccept = 7                                   // BLE / Wi-Fi / Bluetooth links: "I accept this link" (replaces Nearby's accept step)

    // audio: 480 samples (60 ms) -> 480 mu-law bytes on the wire, 960 bytes of PCM16 locally
    private val sampleRate = 8000
    private val frameSamples = 480
    private val pcmFrameBytes = frameSamples * 2
    private val prebufferFrames = 3

    // tree settings
    private val decideAfterMs = 400L      // how long to flood before choosing a parent
    private val healAfterMs = 800L        // silence that makes a phone look for a new parent

    // send queue limit per link
    private val maxInFlight = 4
    private val inFlight = HashMap<Long, Pair<String, Long>>()  // payloadId -> (endpoint, time sent)
    private var dropped = 0

    // per-stream tree state
    private class StreamState(val sid: Int, var startedAt: Long) {
        val bestHops = HashMap<String, Int>()     // neighbour -> fewest hops it delivered
        val order = HashMap<String, Int>()        // neighbour -> order of first delivery
        val pruned = HashSet<String>()            // neighbours that asked us NOT to send this stream
        var parent: String? = null
        var decided = false
        var isRoot = false                        // true on the speaker for its own stream
        var lastNewFrameAt = startedAt
        var lastGraftAt = 0L
    }
    private val streams = HashMap<Int, StreamState>()
    private var rootState: StreamState? = null

    // statistics, summarised in the log every ~6 s
    private class LinkStats {
        var sent = 0; var skipped = 0; var dropped = 0; var done = 0; var failed = 0
        var sumMs = 0L; var maxMs = 0L
    }
    private val txStats = HashMap<String, LinkStats>()
    private val rxNew = HashMap<String, Int>()
    private val rxDup = HashMap<String, Int>()
    private var rxFrames = 0
    private var rxGaps = 0
    private var rxStale = 0
    private var rxMaxGap = 0L
    private var gapSid = 0
    private var gapLastAt = 0L
    private var tickCount = 0

    @Volatile private var broadcasting = false

    private val lastSeq = HashMap<Int, Int>()                 // streamId -> newest frame number seen
    private var track: AudioTrack? = null
    private var curSid = 0
    private var framesQueued = 0
    private var framesWritten = 0L
    private var playbackOverflow = 0
    private var trackStarted = false
    private val handler = Handler(Looper.getMainLooper())

    private val endRunnable = Runnable {
        if (track != null) { stopTrack(); addLine("[speaker stopped]") }
    }
    private val searchTimeout = Runnable {
        if (qrTarget != null) toast("Could not connect. Keep Multilinked open on the other phone and try again.")
        stopSearch("timed out")
    }
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            updateStatus()
            clearStalePending()
            tickCount++
            if (tickCount % 3 == 0) logStats()
            handler.postDelayed(this, 2000)
        }
    }
    // watches for a stream that stopped arriving while we expected it
    private val watch = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            for (st in streams.values.toList()) {
                if (st.isRoot || !st.decided || st.parent == null) continue
                val quiet = now - st.lastNewFrameAt
                if (quiet >= healAfterMs && now - st.lastGraftAt > 1500) {
                    heal(st, "no new frames for $quiet ms")
                }
            }
            handler.postDelayed(this, 400)
        }
    }

    // log
    private val logLines = ArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val logFile by lazy { File(filesDir, "multilinked.log") }
    private var logVisible = false

    // settings storage
    private val prefs by lazy { getSharedPreferences("multilinked", Context.MODE_PRIVATE) }
    private var savedName = ""

    // colours (dark theme, matches the Penpot design)
    private val cBg = Color.parseColor("#0B0F17")
    private val cSurface = Color.parseColor("#131A25")
    private val cRaised = Color.parseColor("#1B2432")
    private val cLine = Color.parseColor("#263143")
    private val cText = Color.parseColor("#EEF2F8")
    private val cMuted = Color.parseColor("#8B96AA")
    private val cFaint = Color.parseColor("#5B6679")
    private val cMint = Color.parseColor("#3DDC97")           // accent: links, actions
    private val cMintSoft = Color.parseColor("#173A2E")
    private val cMintInk = Color.parseColor("#06281B")        // text and icons on mint
    private val cLive = Color.parseColor("#FF4D5E")           // live microphone, stop, errors
    private val cLiveSoft = Color.parseColor("#3D1820")
    private val cAmber = Color.parseColor("#FFB547")          // the phone audio comes from, searching
    private val cAmberSoft = Color.parseColor("#3B2C12")

    // views
    private lateinit var appView: LinearLayout
    private lateinit var homePage: ScrollView
    private lateinit var settingsPage: ScrollView
    private lateinit var devicesPage: ScrollView
    private lateinit var logPanel: LinearLayout
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var speakSeg: Segment
    private lateinit var listenSeg: Segment
    private lateinit var heroButton: FrameLayout
    private lateinit var heroIcon: IconView
    private lateinit var heroWave: WaveView
    private lateinit var heroRings: List<View>
    private lateinit var livePill: View
    private lateinit var heroTitle: TextView
    private lateinit var heroSub: TextView
    private lateinit var statusView: TextView
    private lateinit var statusDot: View
    private lateinit var eventView: TextView
    private lateinit var stopTile: Tile
    private lateinit var searchTile: Tile
    private lateinit var codeTile: Tile
    private lateinit var scanTile: Tile
    private lateinit var chainBox: LinearLayout
    private lateinit var nameInput: EditText
    private lateinit var blockedInput: EditText
    private lateinit var allowedInput: EditText
    private lateinit var navHome: NavItem
    private lateinit var navNearby: NavItem
    private lateinit var navSettings: NavItem
    private lateinit var devicesBox: LinearLayout
    private lateinit var devicesCount: TextView
    private lateinit var visiblePill: LinearLayout
    private lateinit var visibleDot: View
    private lateinit var visibleText: TextView
    private lateinit var nameChip: TextView
    private lateinit var nameAvatar: TextView
    private var devicesShown = false
    private var devicesDrawn = ""                             // what the list shows now, to avoid needless redraws
    private var settingsShown = false
    private var pulse: ValueAnimator? = null                  // rings breathing while live or hearing audio

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float) = v * resources.displayMetrics.density

    // ---------- small UI helpers ----------

    private val fontMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val fontBold: Typeface = Typeface.create("sans-serif", Typeface.BOLD)

    private fun withAlpha(color: Int, a: Float): Int =
        Color.argb((a * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    private fun rounded(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun circle(fill: Int, strokeColor: Int = 0, strokeDp: Float = 0f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokeDp > 0f) setStroke(dpf(strokeDp).toInt().coerceAtLeast(1), strokeColor)
        }

    // touch feedback on top of any rounded background
    private fun ripple(content: GradientDrawable, radiusDp: Int): Drawable {
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(radiusDp).toFloat() }
        return RippleDrawable(ColorStateList.valueOf(0x26FFFFFF), content, mask)
    }

    private fun rippleOval(content: GradientDrawable): Drawable {
        val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, mask)
    }

    // "bold" means a clean medium weight; use heading() for titles
    private fun tv(text: String, sp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sp
            setTextColor(color)
            if (bold) typeface = fontMedium
        }

    private fun heading(text: String, sp: Float, color: Int): TextView =
        tv(text, sp, color).apply { typeface = fontBold }

    private fun lp(w: Int, h: Int, top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h).apply { topMargin = dp(top); bottomMargin = dp(bottom) }

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(24), dp(20), dp(28))
    }

    private fun initial(name: String): String =
        name.trim().take(1).uppercase(Locale.getDefault()).ifEmpty { "?" }

    // round initial, used for every phone
    private fun avatar(name: String, fg: Int, bg: Int, sp: Float): TextView =
        tv(initial(name), sp, fg).apply {
            typeface = fontBold
            gravity = Gravity.CENTER
            background = circle(bg)
        }

    private fun chip(text: String, fg: Int, bg: Int): TextView =
        tv(text, 11f, fg, true).apply {
            background = rounded(bg, 12)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }

    private fun styledButton(text: String, fill: Int, textColor: Int, stroke: Int = 0): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(textColor)
            typeface = fontBold
            background = ripple(rounded(fill, 16, stroke, if (stroke != 0) 1 else 0), 16)
            stateListAnimator = null
            minHeight = dp(52)
            minimumHeight = dp(52)
            minWidth = 0
            minimumWidth = 0
            textSize = 15f
        }

    // icon + label button (Logs screen)
    private fun pillButton(kind: Int, label: String, fg: Int, fill: Int, stroke: Int, radiusDp: Int, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = ripple(rounded(fill, radiusDp, stroke, if (stroke != 0) 1 else 0), radiusDp)
            setPadding(dp(14), 0, dp(14), 0)
            contentDescription = label
            setOnClickListener { onClick() }
            addView(IconView(context, kind, fg), LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) })
            addView(tv(label, 14f, fg, true))
        }

    private fun styledEdit(text: String, hint: String): EditText =
        EditText(this).apply {
            setText(text)
            this.hint = hint
            setHintTextColor(cFaint)
            setSingleLine()
            textSize = 15f
            setTextColor(cText)
            background = rounded(cBg, 12, cLine, 1)
            minHeight = dp(48)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

    // dark rounded surface used by every card and settings group
    private fun surface(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(cSurface, 20, cLine, 1)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun divider(): View = View(this).apply { setBackgroundColor(cLine) }

    private fun sectionLabel(text: String): TextView =
        tv(text.uppercase(Locale.getDefault()), 11f, cFaint, true).apply { letterSpacing = 0.08f }

    // big title (+ optional subtitle) at the top of a page
    private fun pageHeader(title: String, subtitle: String): View {
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(heading(title, 28f, cText).apply { letterSpacing = -0.01f })
        if (subtitle.isNotEmpty()) texts.addView(tv(subtitle, 13f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 4))
        return texts
    }

    // small rounded square holding an icon (settings rows)
    private fun iconBox(kind: Int, tint: Int): FrameLayout = FrameLayout(this).apply {
        background = rounded(cRaised, 10)
        addView(IconView(context, kind, tint), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
    }

    // icon + label, input and helper text inside a settings group
    private fun addField(parent: LinearLayout, kind: Int, label: String, input: EditText, helper: String, first: Boolean) {
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(IconView(this, kind, cMuted), LinearLayout.LayoutParams(dp(16), dp(16)).apply { rightMargin = dp(8) })
        head.addView(tv(label, 14f, cText, true))
        parent.addView(head, lp(MATCH_PARENT, WRAP_CONTENT, top = if (first) 0 else 16))
        parent.addView(input, lp(MATCH_PARENT, WRAP_CONTENT, top = 10))
        parent.addView(tv(helper, 12f, cMuted).apply { setLineSpacing(dpf(2f), 1f) }, lp(WRAP_CONTENT, WRAP_CONTENT, top = 8))
    }

    // a settings row with a switch on the right; the whole row toggles it
    private fun switchRow(parent: LinearLayout, kind: Int, title: String, sub: String, isOn: () -> Boolean, toggle: () -> Unit) {
        val sw = SwitchView(this, cMint, cLine, cMintInk, cMuted).apply { on = isOn() }
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            contentDescription = title
            setOnClickListener { toggle(); sw.on = isOn() }
        }
        r.addView(iconBox(kind, cMint), LinearLayout.LayoutParams(dp(36), dp(36)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(tv(title, 14f, cText, true))
        texts.addView(tv(sub, 12f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        r.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12); rightMargin = dp(12) })
        r.addView(sw, LinearLayout.LayoutParams(dp(48), dp(28)))
        parent.addView(r)
    }

    // a settings row that does something when tapped
    private fun actionRow(parent: LinearLayout, kind: Int, title: String, sub: String, onClick: () -> Unit) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            contentDescription = title
            setOnClickListener { onClick() }
        }
        r.addView(iconBox(kind, cMint), LinearLayout.LayoutParams(dp(36), dp(36)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(tv(title, 14f, cText, true))
        texts.addView(tv(sub, 12f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        r.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12); rightMargin = dp(12) })
        r.addView(IconView(this, ICON_CHEVRON, cMuted), LinearLayout.LayoutParams(dp(20), dp(20)))
        parent.addView(r)
    }

    // Unpaired phones can only be found over Bluetooth while the other phone is visible. Android asks the person to allow it.
    private fun askBluetoothVisible() {
        try {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300))
        } catch (e: Exception) {
            log("could not ask for Bluetooth visibility: ${e.message}")
            Toast.makeText(this, "Could not open the Bluetooth visibility request.", Toast.LENGTH_LONG).show()
        }
    }

    // speak / listen halves of the role switch
    private class Segment(val cell: LinearLayout, val icon: IconView, val label: TextView, val kind: Int)

    private fun segment(kind: Int, label: String, onClick: () -> Unit): Segment {
        val icon = IconView(this, kind, cMuted)
        val text = tv(label, 15f, cMuted, true)
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            contentDescription = label
            setOnClickListener { onClick() }
            addView(icon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(8) })
            addView(text)
        }
        return Segment(cell, icon, text, kind)
    }

    // the four square buttons under the status line
    private class Tile(val cell: LinearLayout, val icon: IconView, val label: TextView)

    private fun tile(kind: Int, label: String, onClick: () -> Unit): Tile {
        val icon = IconView(this, kind, cText)
        val text = tv(label, 12f, cText, true).apply { gravity = Gravity.CENTER; setSingleLine() }
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            contentDescription = label
            setOnClickListener { onClick() }
            addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(text, lp(WRAP_CONTENT, WRAP_CONTENT, top = 8))
        }
        return Tile(cell, icon, text)
    }

    private fun paintTile(t: Tile, kind: Int, label: String, state: Int) {
        t.cell.background = when (state) {
            TILE_DANGER -> ripple(rounded(cLiveSoft, 18), 18)
            TILE_ACTIVE -> ripple(rounded(cMint, 18), 18)
            TILE_OFF -> rounded(cSurface, 18, cLine, 1)
            else -> ripple(rounded(cSurface, 18, cLine, 1), 18)
        }
        val col = when (state) { TILE_DANGER -> cLive; TILE_ACTIVE -> cMintInk; TILE_OFF -> cFaint; else -> cText }
        t.icon.set(kind, col)
        t.label.text = label
        t.label.setTextColor(col)
        t.cell.isEnabled = state != TILE_OFF
        t.cell.contentDescription = label
    }

    // one bottom-navigation entry: icon on a pill, label underneath
    private class NavItem(
        val cell: LinearLayout, val pill: FrameLayout, val icon: IconView,
        val label: TextView, val kind: Int
    )

    private fun navItem(kind: Int, label: String, onClick: () -> Unit): NavItem {
        val icon = IconView(this, kind, cMuted)
        val pill = FrameLayout(this)
        pill.addView(icon, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        val text = tv(label, 11f, cMuted, true).apply { gravity = Gravity.CENTER }
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(10), 0, dp(10))
            contentDescription = label
            setOnClickListener { onClick() }
        }
        cell.addView(pill, LinearLayout.LayoutParams(dp(60), dp(30)))
        cell.addView(text, lp(WRAP_CONTENT, WRAP_CONTENT, top = 4))
        return NavItem(cell, pill, icon, text, kind)
    }

    private fun paintNav(item: NavItem, active: Boolean) {
        item.pill.background = if (active) rounded(cMintSoft, 15) else null
        item.icon.set(item.kind, if (active) cMint else cMuted)
        item.label.setTextColor(if (active) cMint else cMuted)
    }

    // status bar matches the page, navigation bar matches the bottom menu; light icons on both
    private fun styleSystemBars() {
        window.statusBarColor = cBg
        window.navigationBarColor = cSurface
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility and
            (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR).inv()
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }

    // ---------- screens ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        client = Nearby.getConnectionsClient(this)
        ble = BleLink(this, handler, bleHost)
        wire = WireLink(this, handler, wireHost)
        loadSettings()
        bleEnabled = prefs.getBoolean("ble", true)
        wireEnabled = prefs.getBoolean("wire", true)
        visibleToOthers = prefs.getBoolean("visible", true)
        buildUi()
        loadPreviousLog()
        log("App opened. ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), Google Play services ${playServicesVersion()}, device id $myId. Build: design v2 (group links + tree routing + iPhone BLE link ${if (bleEnabled) "ON" else "OFF"} + Wi-Fi/Bluetooth links ${if (wireEnabled) "ON" else "OFF"})")
        refreshButtons()
    }

    private fun buildUi() {
        styleSystemBars()

        // ===== home page =====
        val homeCol = column()

        // header: logo + wordmark, your name on the right (opens Settings)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            contentDescription = "Multilinked logo"
        }, LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(10) })
        header.addView(heading("multilinked", 20f, cText), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        nameAvatar = avatar(savedName, cMint, cMintSoft, 12f)
        nameChip = tv(savedName, 13f, cText, true).apply {
            maxWidth = dp(90)
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        }
        val nameBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ripple(rounded(cSurface, 18, cLine, 1), 18)
            setPadding(dp(4), dp(4), dp(12), dp(4))
            contentDescription = "Your name. Opens settings"
            setOnClickListener { showPage(PAGE_SETTINGS) }
            addView(nameAvatar, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) })
            addView(nameChip)
        }
        header.addView(nameBox, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        homeCol.addView(header)

        // speak / listen switch (locked while a session runs)
        speakSeg = segment(ICON_MIC, "Speak") { setRole(true) }
        listenSeg = segment(ICON_HEADPHONES, "Listen") { setRole(false) }
        val roleBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(cSurface, 14, cLine, 1)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        roleBox.addView(speakSeg.cell, LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(2) })
        roleBox.addView(listenSeg.cell, LinearLayout.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(2) })
        homeCol.addView(roleBox, lp(MATCH_PARENT, WRAP_CONTENT, top = 20))

        // hero: one big round button inside two signal rings.
        // Not running: start. Speaking: go live / mute. Listening: shows that audio is arriving.
        val hero = FrameLayout(this).apply { clipChildren = false }
        heroRings = listOf(216, 178).map { d ->
            View(this).also { hero.addView(it, FrameLayout.LayoutParams(dp(d), dp(d), Gravity.CENTER)) }
        }
        heroIcon = IconView(this, ICON_PLAY, cMintInk)
        heroWave = WaveView(this, cMint).apply { visibility = View.GONE }
        heroButton = FrameLayout(this).apply {
            setOnClickListener { onHeroTap() }
            addView(heroIcon, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER))
            addView(heroWave, FrameLayout.LayoutParams(dp(46), dp(22), Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM).apply { bottomMargin = dp(30) })
        }
        hero.addView(heroButton, FrameLayout.LayoutParams(dp(140), dp(140), Gravity.CENTER))
        livePill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.WHITE, 11)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            visibility = View.GONE
            addView(View(context).apply { background = circle(cLive) }, LinearLayout.LayoutParams(dp(6), dp(6)).apply { rightMargin = dp(5) })
            addView(tv("LIVE", 11f, cLive).apply { typeface = fontBold; letterSpacing = 0.1f })
        }
        // centred, then pushed down by half the button (70 dp) so it sits on the button's lower edge
        hero.addView(livePill, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER).apply { topMargin = dp(70) })
        homeCol.addView(hero, lp(MATCH_PARENT, dp(232), top = 8))

        heroTitle = heading("Start a session", 24f, cText).apply { gravity = Gravity.CENTER }
        heroSub = tv("", 13f, cMuted).apply { gravity = Gravity.CENTER }
        homeCol.addView(heroTitle, lp(MATCH_PARENT, WRAP_CONTENT, top = 4))
        homeCol.addView(heroSub, lp(MATCH_PARENT, WRAP_CONTENT, top = 4))

        // status chip (dot + one line) and the latest event underneath
        statusDot = View(this).apply { background = circle(cFaint) }
        statusView = tv("Not running", 12f, cText, true).apply { gravity = Gravity.CENTER; maxWidth = dp(270) }
        val statusChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cSurface, 16, cLine, 1)
            setPadding(dp(12), dp(7), dp(14), dp(7))
        }
        statusChip.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(8) })
        statusChip.addView(statusView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val statusWrap = LinearLayout(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
        statusWrap.addView(statusChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        homeCol.addView(statusWrap, lp(MATCH_PARENT, WRAP_CONTENT, top = 18))

        eventView = tv("", 12f, cFaint).apply { gravity = Gravity.CENTER }
        homeCol.addView(eventView, lp(MATCH_PARENT, WRAP_CONTENT, top = 8))

        // stop, search, show my code, scan a code
        stopTile = tile(ICON_STOP, "Stop") { if (running) stopSession() }
        searchTile = tile(ICON_SEARCH, "Search") {
            if (running) { if (searching) stopSearch("stopped by you") else startSearch() }
        }
        codeTile = tile(ICON_QR, "My code") { showMyCode() }
        scanTile = tile(ICON_SCAN, "Scan") { openScanner() }
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((i, t) in listOf(stopTile, searchTile, codeTile, scanTile).withIndex())
            tiles.addView(t.cell, LinearLayout.LayoutParams(0, dp(76), 1f).apply { if (i > 0) leftMargin = dp(8) })
        homeCol.addView(tiles, lp(MATCH_PARENT, WRAP_CONTENT, top = 14))

        // your chain: where audio comes from, you, and the phones that get it through you
        val chainCard = surface().apply {
            background = rounded(cSurface, 22, cLine, 1)
            setPadding(dp(18), dp(16), dp(18), dp(18))
        }
        chainCard.addView(heading("Your chain", 16f, cText))
        chainCard.addView(tv("Direct links only", 12f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        chainBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chainCard.addView(chainBox, lp(MATCH_PARENT, WRAP_CONTENT, top = 8))
        homeCol.addView(chainCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 16))

        homePage = ScrollView(this).apply { addView(homeCol); isVerticalScrollBarEnabled = false }

        // ===== nearby devices page =====
        val dCol = column()
        dCol.addView(pageHeader("Nearby", "Phones with Multilinked open"))
        visibleDot = View(this)
        visibleText = tv("", 12f, cMint, true)
        visiblePill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(14), dp(7))
            contentDescription = "Visibility. Opens settings"
            setOnClickListener { showPage(PAGE_SETTINGS) }
            addView(visibleDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(8) })
            addView(visibleText)
        }
        dCol.addView(visiblePill, lp(WRAP_CONTENT, WRAP_CONTENT, top = 16))

        // "looking around" card with a small radar
        val radar = FrameLayout(this)
        radar.addView(View(this).apply { background = circle(Color.TRANSPARENT, withAlpha(cMint, 0.25f), 1f) },
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
        radar.addView(View(this).apply { background = circle(Color.TRANSPARENT, withAlpha(cMint, 0.5f), 1.5f) },
            FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        radar.addView(View(this).apply { background = circle(cMint) }, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
        val scanCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cSurface, 18, cLine, 1)
            setPadding(dp(12), dp(10), dp(16), dp(10))
        }
        scanCard.addView(radar, LinearLayout.LayoutParams(dp(48), dp(48)))
        val scanTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scanTexts.addView(tv("Looking around…", 14f, cText, true))
        devicesCount = tv("", 12f, cMuted)
        scanTexts.addView(devicesCount, lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        scanCard.addView(scanTexts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        dCol.addView(scanCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 16))

        dCol.addView(sectionLabel("Devices"), lp(WRAP_CONTENT, WRAP_CONTENT, top = 22))
        devicesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        dCol.addView(devicesBox, lp(MATCH_PARENT, WRAP_CONTENT, top = 10))
        dCol.addView(tv("iPhones appear here only while they are searching.", 12f, cFaint).apply { gravity = Gravity.CENTER },
            lp(MATCH_PARENT, WRAP_CONTENT, top = 12))
        devicesPage = ScrollView(this).apply { addView(dCol); visibility = View.GONE; isVerticalScrollBarEnabled = false }

        // ===== settings page =====
        val sCol = column()
        sCol.addView(pageHeader("Settings", "Changes apply the next time you start a session"))

        sCol.addView(sectionLabel("Profile"), lp(WRAP_CONTENT, WRAP_CONTENT, top = 22))
        val profileCard = surface()
        nameInput = styledEdit(savedName, "Your name")
        addField(profileCard, ICON_USER, "Your name", nameInput,
            "This is what other phones see. A random 3-letter name was picked for you.", true)
        sCol.addView(profileCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 8))

        sCol.addView(sectionLabel("Linking"), lp(WRAP_CONTENT, WRAP_CONTENT, top = 22))
        val linkCard = surface()
        blockedInput = styledEdit(prefs.getString("blocked", "") ?: "", "e.g. KIM, TEO")
        addField(linkCard, ICON_BAN, "Never connect to these names", blockedInput,
            "Separate names with commas. Blocking a name blocks every phone using it.", true)
        linkCard.addView(divider(), lp(MATCH_PARENT, dp(1), top = 16))
        allowedInput = styledEdit(prefs.getString("allowed", "") ?: "", "Empty = anyone")
        addField(linkCard, ICON_FILTER, "Only link with (for testing)", allowedInput,
            "If you fill this in, this phone links only with these names. Handy for building a chain in one room.", false)
        sCol.addView(linkCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 8))

        sCol.addView(sectionLabel("Connectivity"), lp(WRAP_CONTENT, WRAP_CONTENT, top = 22))
        val connCard = surface().apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
        switchRow(connCard, ICON_BLUETOOTH, "iPhone support", "Bluetooth LE links to iPhones", { bleEnabled }) {
            bleEnabled = !bleEnabled
            prefs.edit().putBoolean("ble", bleEnabled).apply()
            Toast.makeText(this, "Applies the next time you search. Android-to-Android links are not affected.", Toast.LENGTH_LONG).show()
        }
        connCard.addView(divider(), lp(MATCH_PARENT, dp(1)))
        switchRow(connCard, ICON_BLUETOOTH, "Wi-Fi & Bluetooth links", "Also link over the same Wi-Fi / hotspot, or Bluetooth", { wireEnabled }) {
            wireEnabled = !wireEnabled
            prefs.edit().putBoolean("wire", wireEnabled).apply()
            Toast.makeText(this, "Applies the next time you start a session. Nearby links are not affected.", Toast.LENGTH_LONG).show()
        }
        connCard.addView(divider(), lp(MATCH_PARENT, dp(1)))
        actionRow(connCard, ICON_BLUETOOTH, "Bluetooth visibility", "Let unpaired phones find this one for 5 minutes") { askBluetoothVisible() }
        connCard.addView(divider(), lp(MATCH_PARENT, dp(1)))
        switchRow(connCard, ICON_EYE, "Visible to nearby phones", "Shown on other phones' Nearby lists", { visibleToOthers }) {
            visibleToOthers = !visibleToOthers
            prefs.edit().putBoolean("visible", visibleToOthers).apply()
            syncRadios()
            paintVisible()
        }
        sCol.addView(connCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 8))

        val saveBtn = styledButton("Save settings", cMint, cMintInk)
        saveBtn.setOnClickListener {
            saveSettings()
            loadRules()
            nameChip.text = savedName
            nameAvatar.text = initial(savedName)
            syncRadios()
            Toast.makeText(this, "Saved. Name lists apply the next time you start a session.", Toast.LENGTH_LONG).show()
        }
        sCol.addView(saveBtn, lp(MATCH_PARENT, WRAP_CONTENT, top = 22))

        // logs row
        val logsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ripple(rounded(cSurface, 16, cLine, 1), 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            contentDescription = "Show logs"
            setOnClickListener { showLogs(true) }
        }
        logsRow.addView(iconBox(ICON_LOG, cText), LinearLayout.LayoutParams(dp(36), dp(36)))
        val logsTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        logsTexts.addView(tv("Logs", 14f, cText, true))
        logsTexts.addView(tv("View, email or share the session log", 12f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        logsRow.addView(logsTexts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        logsRow.addView(IconView(this, ICON_CHEVRON, cMuted), LinearLayout.LayoutParams(dp(20), dp(20)))
        sCol.addView(logsRow, lp(MATCH_PARENT, WRAP_CONTENT, top = 12))

        // about
        val about = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        about.addView(ImageView(this).apply { setImageResource(R.drawable.ic_logo) },
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(10) })
        val aboutText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        aboutText.addView(tv("Multilinked", 13f, cText, true))
        val ver = appVersion()
        aboutText.addView(tv(if (ver.isEmpty()) "Offline live voice relay" else "Version $ver  ·  Offline live voice relay", 11f, cMuted))
        about.addView(aboutText)
        val aboutWrap = LinearLayout(this).apply { gravity = Gravity.CENTER }
        aboutWrap.addView(about)
        sCol.addView(aboutWrap, lp(MATCH_PARENT, WRAP_CONTENT, top = 28))

        settingsPage = ScrollView(this).apply { addView(sCol); visibility = View.GONE; isVerticalScrollBarEnabled = false }

        // ===== bottom navigation: home, nearby and settings =====
        navHome = navItem(ICON_HOME, "Home") { showPage(PAGE_HOME) }
        navNearby = navItem(ICON_NEARBY, "Nearby") { showPage(PAGE_NEARBY) }
        navSettings = navItem(ICON_SETTINGS, "Settings") { showPage(PAGE_SETTINGS) }
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(cSurface)
        }
        navRow.addView(navHome.cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        navRow.addView(navNearby.cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        navRow.addView(navSettings.cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val nav = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        nav.addView(divider(), LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
        nav.addView(navRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val content = FrameLayout(this)
        content.addView(homePage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        content.addView(devicesPage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        content.addView(settingsPage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        appView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
        }
        appView.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        appView.addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // ===== log screen =====
        logPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
            setPadding(dp(16), dp(20), dp(16), dp(16))
            visibility = View.GONE
        }
        val logTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = FrameLayout(this).apply {
            background = ripple(rounded(cSurface, 20, cLine, 1), 20)
            contentDescription = "Back"
            setOnClickListener { showLogs(false) }
            addView(IconView(context, ICON_BACK, cText), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }
        logTop.addView(backBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
        logTop.addView(heading("Logs", 24f, cText), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        val clearBtn = pillButton(ICON_TRASH, "Clear", cLive, cSurface, cLine, 20) {
            logLines.clear()
            try { logFile.writeText("") } catch (_: Exception) {}
            logText.text = ""
        }
        logTop.addView(clearBtn, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)))
        logPanel.addView(logTop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val logActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        logActions.addView(pillButton(ICON_MAIL, "Email", cMintInk, cMint, 0, 14) { emailLog() },
            LinearLayout.LayoutParams(0, dp(44), 1f))
        logActions.addView(pillButton(ICON_FILE, "File", cText, cSurface, cLine, 14) { shareLogFile() },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(8) })
        logActions.addView(pillButton(ICON_SHARE, "Text", cText, cSurface, cLine, 14) { shareLog() },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(8) })
        logPanel.addView(logActions, lp(MATCH_PARENT, WRAP_CONTENT, top = 16))

        logText = TextView(this).apply {
            textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(cText); setTextIsSelectable(true)
            setLineSpacing(dpf(3f), 1f)
        }
        logScroll = ScrollView(this).apply { addView(logText) }
        val logCard = surface().apply { background = rounded(cSurface, 18, cLine, 1); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        logCard.addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        logPanel.addView(logCard, lp(MATCH_PARENT, 0, top = 16).apply { weight = 1f })

        val root = FrameLayout(this)
        root.setBackgroundColor(cBg)
        root.addView(appView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(logPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
        showPage(PAGE_HOME)
    }

    private fun showPage(page: Int) {
        settingsShown = page == PAGE_SETTINGS
        devicesShown = page == PAGE_NEARBY
        homePage.visibility = if (page == PAGE_HOME) View.VISIBLE else View.GONE
        devicesPage.visibility = if (devicesShown) View.VISIBLE else View.GONE
        settingsPage.visibility = if (settingsShown) View.VISIBLE else View.GONE
        paintNav(navHome, page == PAGE_HOME)
        paintNav(navNearby, devicesShown)
        paintNav(navSettings, settingsShown)
        paintVisible()
        handler.removeCallbacks(devicesTick)
        if (devicesShown) loadRules()
        syncRadios()
        if (devicesShown) { devicesDrawn = ""; devicesTick.run() }
    }

    // the "Visible to nearby phones" pill on the Nearby page
    private fun paintVisible() {
        if (!::visiblePill.isInitialized) return
        visiblePill.background = ripple(rounded(if (visibleToOthers) cMintSoft else cSurface, 16, cLine, if (visibleToOthers) 0 else 1), 16)
        visibleDot.background = circle(if (visibleToOthers) cMint else cFaint)
        visibleText.text = if (visibleToOthers) "Visible to nearby phones" else "Hidden from nearby phones"
        visibleText.setTextColor(if (visibleToOthers) cMint else cMuted)
    }

    // the big round button
    private fun onHeroTap() {
        when {
            !running -> { afterStart = null; requestPermsThenStart() }
            isSpeaker -> if (broadcasting) stopBroadcast() else startBroadcast()
        }
    }

    private fun setRole(speaker: Boolean) {
        if (running) {
            Toast.makeText(this, "Stop the session to switch between speak and listen", Toast.LENGTH_SHORT).show()
            return
        }
        isSpeaker = speaker
        refreshButtons()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            logVisible -> showLogs(false)
            settingsShown || devicesShown -> showPage(PAGE_HOME)
            else -> super.onBackPressed()
        }
    }

    override fun onPause() {
        saveSettings()
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        loadRules()
        syncRadios()
        if (devicesShown) { handler.removeCallbacks(devicesTick); devicesTick.run() }
        refreshHero()                                   // restarts the ring animation if audio is flowing
    }

    override fun onStop() {
        foreground = false
        handler.removeCallbacks(devicesTick)
        if (::heroRings.isInitialized) setPulse(false)  // no animation while nobody can see it
        syncRadios()
        super.onStop()
    }

    override fun onDestroy() {
        if (running) stopSession()
        foreground = false
        syncRadios()
        client.stopAllEndpoints()
        super.onDestroy()
    }

    // ---------- settings ----------

    private fun generateName(): String = (1..3).map { ('A'..'Z').random() }.joinToString("")

    private fun loadSettings() {
        savedName = prefs.getString("name", null)?.takeIf { it.isNotBlank() }
            ?: generateName().also { prefs.edit().putString("name", it).apply() }
    }

    private fun saveSettings() {
        if (!::nameInput.isInitialized) return
        val n = nameInput.text.toString().trim()
        if (n.isNotEmpty()) savedName = n
        prefs.edit()
            .putString("name", savedName)
            .putString("blocked", blockedInput.text.toString())
            .putString("allowed", allowedInput.text.toString())
            .apply()
    }

    private fun loadRules() {
        if (!::allowedInput.isInitialized) return
        blocked = parseNames(blockedInput.text.toString())
        allowed = parseNames(allowedInput.text.toString())
    }

    private fun parseNames(text: String): Set<String> =
        text.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    // why a phone with this name must not be linked with (null = fine)
    private fun whyNotAllowed(name: String): String? {
        val n = name.trim().lowercase()
        return when {
            blocked.contains(n) -> "blocked in your settings"
            allowed.isNotEmpty() && !allowed.contains(n) -> "not in my only-link-with list"
            else -> null
        }
    }

    // ---------- keeping the screen up to date ----------

    private fun styleSegment(s: Segment, active: Boolean) {
        s.cell.background = if (active) rounded(if (running) cRaised else cMintSoft, 11) else null
        val col = when {
            active && running -> cText
            active -> cMint
            running -> cFaint
            else -> cMuted
        }
        s.icon.set(s.kind, col)
        s.label.setTextColor(col)
    }

    private fun refreshStatusDot() {
        if (!::statusDot.isInitialized) return
        val c = when {
            !running -> cFaint
            neighbors.isNotEmpty() -> cMint
            searching -> cAmber
            else -> cMuted
        }
        statusDot.background = circle(c)
    }

    private fun refreshButtons() {
        if (!::stopTile.isInitialized) return
        // role switch: the chosen half is filled, both are dimmed while a session runs
        styleSegment(speakSeg, isSpeaker)
        styleSegment(listenSeg, !isSpeaker)

        paintTile(stopTile, ICON_STOP, "Stop", if (running) TILE_DANGER else TILE_OFF)
        paintTile(searchTile, ICON_SEARCH, if (searching) "Searching" else "Search",
            when { !running -> TILE_OFF; searching -> TILE_ACTIVE; else -> TILE_ON })
        paintTile(codeTile, ICON_QR, "My code", TILE_ON)
        paintTile(scanTile, ICON_SCAN, "Scan", TILE_ON)

        refreshStatusDot()
        refreshLists()
    }

    // the stream this phone is currently part of (its own broadcast, or the latest one heard)
    private fun currentStream(): StreamState? {
        if (broadcasting) return rootState
        val now = SystemClock.elapsedRealtime()
        val st = streams.values.filter { !it.isRoot }.maxByOrNull { it.lastNewFrameAt } ?: return null
        return if (now - st.lastNewFrameAt < 20000) st else null
    }

    // big round button, its rings, and the two lines under it
    private fun refreshHero() {
        if (!::heroButton.isInitialized) return
        val st = if (running && !isSpeaker) currentStream() else null
        val mode = when {
            !running -> HERO_IDLE
            isSpeaker && broadcasting -> HERO_LIVE
            isSpeaker -> HERO_READY
            else -> HERO_LISTEN
        }
        val hearing = mode == HERO_LISTEN && st != null
        val n = neighbors.size
        val links = "$n link${if (n == 1) "" else "s"}"

        val ringColor = if (mode == HERO_LIVE) cLive else cMint
        val ringAlpha = when {
            mode == HERO_LIVE -> floatArrayOf(0.35f, 0.6f)
            hearing -> floatArrayOf(0.25f, 0.5f)
            else -> floatArrayOf(0.12f, 0.22f)
        }
        heroRings.forEachIndexed { i, v -> v.background = circle(Color.TRANSPARENT, withAlpha(ringColor, ringAlpha[i]), 1.5f) }

        heroButton.background = when (mode) {
            HERO_IDLE -> rippleOval(circle(cMint))
            HERO_LIVE -> rippleOval(circle(cLive))
            HERO_READY -> rippleOval(circle(cRaised, cMint, 2f))
            else -> circle(cMintSoft, withAlpha(cMint, 0.6f), 1.5f)
        }
        heroButton.isClickable = mode != HERO_LISTEN
        heroButton.contentDescription = when (mode) {
            HERO_IDLE -> "Start the session"
            HERO_LIVE -> "Mute the microphone"
            HERO_READY -> "Go live"
            else -> "Listening"
        }
        heroIcon.set(
            when (mode) { HERO_IDLE -> ICON_PLAY; HERO_LISTEN -> ICON_HEADPHONES; else -> ICON_MIC },
            when (mode) { HERO_IDLE -> cMintInk; HERO_LIVE -> Color.WHITE; else -> cMint }
        )
        heroIcon.translationY = if (mode == HERO_LISTEN) -dpf(12f) else 0f
        heroWave.visibility = if (mode == HERO_LISTEN) View.VISIBLE else View.GONE
        heroWave.active = hearing
        livePill.visibility = if (mode == HERO_LIVE) View.VISIBLE else View.GONE

        when (mode) {
            HERO_IDLE -> {
                heroTitle.text = "Start a session"
                heroSub.text = if (isSpeaker) "You will speak. Others relay your voice." else "You will listen and pass the audio on."
            }
            HERO_LIVE -> { heroTitle.text = "You're live"; heroSub.text = "$links  ·  tap to mute" }
            HERO_READY -> { heroTitle.text = "Tap to go live"; heroSub.text = "Muted  ·  $links" }
            else -> {
                heroTitle.text = "Listening"
                val parent = st?.parent?.let { neighbors[it] }
                heroSub.text = when {
                    st == null -> "Waiting for a speaker  ·  $links"
                    parent == null -> "Choosing a source…"
                    else -> {
                        val relay = neighbors.keys.count { it != st.parent && !st.pruned.contains(it) }
                        "Receiving from $parent  ·  relaying to $relay"
                    }
                }
            }
        }
        setPulse(mode == HERO_LIVE || hearing)
    }

    // the rings breathe (and the sound bars move) while audio is going out or coming in
    private fun setPulse(on: Boolean) {
        if (on == (pulse != null)) return
        pulse?.cancel()
        pulse = null
        for (v in heroRings) { v.scaleX = 1f; v.scaleY = 1f }
        heroWave.phase = 0f
        if (!on) return
        pulse = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                val k = (sin(f * 2.0 * Math.PI).toFloat() + 1f) / 2f
                val outer = 0.95f + 0.07f * k
                val inner = 0.97f + 0.05f * (1f - k)
                heroRings[0].scaleX = outer; heroRings[0].scaleY = outer
                heroRings[1].scaleX = inner; heroRings[1].scaleY = inner
                heroWave.phase = f
            }
            start()
        }
    }

    // friendly empty state, centred inside a card
    private fun note(text: String): TextView =
        tv(text, 13f, cMuted).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(12), dp(8), dp(12)) }

    private fun emptyState(kind: Int, text: String): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(10), 0, dp(4))
        }
        val bubble = FrameLayout(this).apply {
            background = circle(cRaised)
            addView(IconView(context, kind, cFaint), FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        }
        box.addView(bubble, LinearLayout.LayoutParams(dp(48), dp(48)))
        box.addView(tv(text, 13f, cMuted).apply { gravity = Gravity.CENTER }, lp(MATCH_PARENT, WRAP_CONTENT, top = 12))
        return box
    }

    // "SOURCE" / "RECIPIENTS" label with an optional counter on the right
    private fun chainLabel(text: String, count: Int?): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        r.addView(sectionLabel(text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (count != null) r.addView(tv(count.toString(), 11f, cMint).apply {
            typeface = fontBold
            gravity = Gravity.CENTER
            background = rounded(cMintSoft, 10)
            setPadding(dp(9), dp(2), dp(9), dp(2))
        })
        r.layoutParams = lp(MATCH_PARENT, WRAP_CONTENT, top = 14, bottom = 8)
        return r
    }

    // short vertical line between the rows of the chain
    private fun connector(): View = View(this).apply {
        setBackgroundColor(cLine)
        layoutParams = LinearLayout.LayoutParams(dp(2), dp(10)).apply { gravity = Gravity.CENTER_HORIZONTAL }
    }

    private fun youNode(text: String, live: Boolean): View {
        val fg = if (live) cLive else cMint
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(if (live) cLiveSoft else cMintSoft, 12)
            setPadding(dp(14), dp(11), dp(14), dp(11))
        }
        r.addView(View(this).apply { background = circle(fg) }, LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(10) })
        r.addView(tv(text, 14f, fg, true))
        r.layoutParams = lp(MATCH_PARENT, WRAP_CONTENT)
        return r
    }

    // one linked phone: initial avatar, name + id, and a small role chip
    private fun deviceRow(ep: String, tone: Int, role: String, first: Boolean): View {
        val name = neighbors[ep] ?: "?"
        val (fg, bg) = when (tone) {
            TONE_AMBER -> cAmber to cAmberSoft
            TONE_MINT -> cMint to cMintSoft
            else -> cMuted to cLine
        }
        val rowView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cRaised, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        rowView.addView(avatar(name, fg, bg, 15f), LinearLayout.LayoutParams(dp(36), dp(36)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(tv(name, 15f, if (tone == TONE_DIM) cMuted else cText, true))
        val id = idOf[ep] ?: ""
        if (id.isNotEmpty()) texts.addView(tv(id, 11f, cFaint))
        rowView.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        rowView.addView(chip(role, fg, bg), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        rowView.layoutParams = lp(MATCH_PARENT, WRAP_CONTENT, top = if (first) 0 else 8)
        return rowView
    }

    // Your chain: where this phone's audio comes from, this phone, and the phones that get audio through it
    private fun refreshLists() {
        refreshHero()
        if (!::chainBox.isInitialized) return
        chainBox.removeAllViews()
        if (!running) {
            chainBox.addView(emptyState(ICON_LINK, "Start a session to see your links."))
            return
        }
        val st = currentStream()

        // Source
        if (isSpeaker) {
            chainBox.addView(chainLabel("Source", null))
            chainBox.addView(youNode(if (broadcasting) "You  ·  speaking" else "You  ·  speaker, muted", broadcasting))
        } else {
            val p = st?.parent
            val hasSource = p != null && neighbors.containsKey(p)
            chainBox.addView(chainLabel("Source", if (hasSource) 1 else 0))
            when {
                st == null -> chainBox.addView(note("Waiting for a speaker."))
                hasSource -> chainBox.addView(deviceRow(p!!, TONE_AMBER, "Source", true))
                else -> chainBox.addView(note("Choosing a source..."))
            }
            chainBox.addView(connector())
            chainBox.addView(youNode("You  ·  listening", false))
        }
        chainBox.addView(connector())

        // Recipients
        if (neighbors.isEmpty()) {
            chainBox.addView(chainLabel("Recipients", 0))
            chainBox.addView(note("No linked devices yet. Press search on both phones."))
        } else if (st != null) {
            val rec = neighbors.keys.filter { it != st.parent && !st.pruned.contains(it) }
            chainBox.addView(chainLabel("Recipients", rec.size))
            if (rec.isEmpty()) chainBox.addView(note("Nobody is listening through you."))
            for ((i, ep) in rec.withIndex()) chainBox.addView(deviceRow(ep, TONE_MINT, "Listening", i == 0))
        } else {
            chainBox.addView(chainLabel("Recipients", neighbors.size))
            for ((i, ep) in neighbors.keys.withIndex()) chainBox.addView(deviceRow(ep, TONE_DIM, "Linked", i == 0))
            chainBox.addView(tv("Their roles show once audio starts.", 12f, cFaint).apply { gravity = Gravity.CENTER },
                lp(MATCH_PARENT, WRAP_CONTENT, top = 10))
        }
    }

    // ---------- logging ----------

    private fun log(msg: String) {
        val line = "${timeFmt.format(Date())} $msg"
        logLines.add(line)
        if (logLines.size > 4000) logLines.removeAt(0)
        try { logFile.appendText(line + "\n") } catch (_: Exception) {}
        if (logVisible) {
            logText.append(styledLog(line))
            logText.append("\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun loadPreviousLog() {
        try {
            if (logFile.exists()) {
                if (logFile.length() > 500_000) { logFile.delete(); return }
                val prev = logFile.readLines().takeLast(300)
                if (prev.isNotEmpty()) {
                    logLines.add("---- previous run (last ${prev.size} lines) ----")
                    logLines.addAll(prev)
                    logLines.add("---- new run ----")
                }
            }
        } catch (_: Exception) {}
    }

    private fun showLogs(show: Boolean) {
        logVisible = show
        appView.visibility = if (show) View.GONE else View.VISIBLE
        logPanel.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            val all = SpannableStringBuilder()
            for (line in logLines) all.append(styledLog(line)).append('\n')
            logText.text = all
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    // log line with a faint timestamp, and a colour for links (mint), skips (amber) and failures (red)
    private fun styledLog(line: String): CharSequence {
        val s = SpannableString(line)
        val stamp = line.length > 13 && line[2] == ':' && line[5] == ':'
        val color = when {
            line.startsWith("----") -> cFaint
            line.contains("FAILED") || line.contains("DENIED") || line.contains("could not") -> cLive
            line.contains("[linked") -> cMint
            line.contains("SKIPPED") || line.contains("IGNORED") || line.contains("REJECTED") || line.contains("dropped]") -> cAmber
            else -> 0
        }
        if (color != 0) s.setSpan(ForegroundColorSpan(color), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (stamp) s.setSpan(ForegroundColorSpan(cFaint), 0, 12, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return s
    }

    private fun logHeader(): String =
        "multilinked log from \"${nameInput.text}\"/$myId (${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE})\n"

    private fun shareLog() {
        val text = logHeader() + logLines.joinToString("\n")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "multilinked log ${nameInput.text}")
            putExtra(Intent.EXTRA_TEXT, text.takeLast(100_000))
        }
        startActivity(Intent.createChooser(send, "Share log"))
    }

    // writes the whole log to a text file and returns a shareable link to it
    private fun logFileUri(): Pair<String, Uri> {
        val tag = nameInput.text.toString().filter { it.isLetterOrDigit() }.ifEmpty { "phone" }
        val f = File(filesDir, "multilinked-log-$tag.txt")
        f.writeText(logHeader() + logLines.joinToString("\n") + "\n")
        return Pair(tag, FileProvider.getUriForFile(this, "$packageName.fileprovider", f))
    }

    // Shares the whole log as a text file (no copy-paste size limit)
    private fun shareLogFile() {
        try {
            val (tag, uri) = logFileUri()
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "multilinked log $tag")
                clipData = ClipData.newRawUri("log", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Share log file"))
        } catch (e: Exception) {
            log("could not share the log file: ${e.message}")
            Toast.makeText(this, "Could not share the log file: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // Opens an email already addressed to the log address, with the log file attached
    private fun emailLog() {
        try {
            val (tag, uri) = logFileUri()
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "message/rfc822"
                putExtra(Intent.EXTRA_EMAIL, arrayOf(logEmail))
                putExtra(Intent.EXTRA_SUBJECT, "multilinked log $tag (${Build.MODEL})")
                putExtra(Intent.EXTRA_TEXT, "Log from \"$tag\"/$myId, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}. The log file is attached.")
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("log", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Email the log to $logEmail"))
        } catch (e: Exception) {
            log("could not open an email app: ${e.message}")
            Toast.makeText(this, "Could not open an email app. Use File or Text instead.", Toast.LENGTH_LONG).show()
        }
    }

    private fun already(e: Exception, code: Int) = (e as? ApiException)?.statusCode == code

    private fun describe(e: Exception): String =
        if (e is ApiException) "code ${e.statusCode} (${ConnectionsStatusCodes.getStatusCodeString(e.statusCode)})"
        else (e.message ?: e.toString())

    private fun playServicesVersion(): String = try {
        packageManager.getPackageInfo("com.google.android.gms", 0).versionName ?: "unknown"
    } catch (_: Exception) { "unknown" }

    private fun hex(sid: Int): String = Integer.toHexString(sid)

    // "Name/deviceId" so two phones with the same name can be told apart
    private fun label(ep: String): String {
        val n = neighbors[ep] ?: pending[ep] ?: ep.take(4)
        val id = idOf[ep]
        return if (id != null) "$n/$id" else n
    }

    private fun linkList(): String =
        if (neighbors.isEmpty()) "none" else neighbors.keys.joinToString(", ") { label(it) }

    private fun logRadioState() {
        val bt = try {
            (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled
        } catch (_: Exception) { null }
        val wifi = try {
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled
        } catch (_: Exception) { null }
        val loc = try {
            if (Build.VERSION.SDK_INT >= 28)
                (getSystemService(Context.LOCATION_SERVICE) as LocationManager).isLocationEnabled
            else null
        } catch (_: Exception) { null }
        fun f(b: Boolean?) = when (b) { true -> "ON"; false -> "OFF"; null -> "unknown" }
        log("Radios: bluetooth ${f(bt)}, wifi ${f(wifi)}, location ${f(loc)}")
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        log(if (missing.isEmpty()) "Permissions: all granted" else "Permissions MISSING: ${missing.joinToString { it.substringAfterLast('.') }}")
    }

    private fun treeInfo(): String? {
        val now = SystemClock.elapsedRealtime()
        val st = streams.values.maxByOrNull { it.lastNewFrameAt } ?: return null
        if (now - st.lastNewFrameAt > 20000) return null
        val p = st.parent
        val role = when {
            st.isRoot -> "I am the ROOT"
            p != null -> "parent ${label(p)}"
            else -> "parent undecided"
        }
        val skip = if (st.pruned.isEmpty()) "nobody" else st.pruned.joinToString(", ") { label(it) }
        return "TREE ${hex(st.sid)}: $role, not sending to: $skip"
    }

    private fun logStats() {
        val parts = ArrayList<String>()
        for ((ep, st) in txStats) {
            if (st.sent + st.dropped + st.skipped == 0) continue
            val avg = if (st.done > 0) st.sumMs / st.done else 0
            parts.add("to ${label(ep)}: sent ${st.sent}, skipped(pruned) ${st.skipped}, dropped ${st.dropped}, failed ${st.failed}, send time avg ${avg}ms max ${st.maxMs}ms")
        }
        txStats.clear()
        if (rxFrames + rxGaps + rxStale > 0) {
            val by = (rxNew.keys + rxDup.keys).toSet().joinToString(", ") { "${label(it)} ${rxNew[it] ?: 0} new/${rxDup[it] ?: 0} dup" }
            parts.add("received $rxFrames new frames ($rxGaps missing, $rxStale duplicate/late) by neighbour: $by; longest gap between new frames ${rxMaxGap}ms")
            rxFrames = 0; rxGaps = 0; rxStale = 0; rxMaxGap = 0
            rxNew.clear(); rxDup.clear()
        }
        val t = track
        if (t != null) {
            val bufMs = if (trackStarted) ((framesWritten - t.playbackHeadPosition.toLong()) * 1000 / sampleRate) else 0
            parts.add("playback: buffered about ${bufMs}ms, underruns so far ${t.underrunCount}, frames lost to a full buffer $playbackOverflow")
        }
        treeInfo()?.let { parts.add(it) }
        if (parts.isNotEmpty()) log("STATS group $groupId links[${linkList()}] " + parts.joinToString(" | "))
    }

    // ---------- permissions ----------

    private fun neededPermissions(): Array<String> {
        val l = mutableListOf<String>()
        l += Manifest.permission.RECORD_AUDIO
        l += Manifest.permission.ACCESS_COARSE_LOCATION
        l += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 31) {
            l += Manifest.permission.BLUETOOTH_ADVERTISE
            l += Manifest.permission.BLUETOOTH_CONNECT
            l += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) l += Manifest.permission.NEARBY_WIFI_DEVICES
        return l.toTypedArray()
    }

    // what is needed to be visible and to look around (the microphone is not)
    private fun hasRadioPerms(): Boolean = neededPermissions()
        .filter { it != Manifest.permission.RECORD_AUDIO }
        .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun requestPermsThenStart() {
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startSession() else {
            log("Asking for permissions: ${missing.joinToString { it.substringAfterLast('.') }}")
            requestPermissions(missing.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQ_NEARBY) {          // asked from the Nearby screen: no session is started
            devicesDrawn = ""
            syncRadios()
            refreshDevices()
            return
        }
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) startSession()
        else {
            afterStart = null
            statusView.text = "Permissions denied. Allow them in Settings and press start again."
            log("Permissions DENIED: ${perms.indices.filter { results.getOrNull(it) != PackageManager.PERMISSION_GRANTED }.joinToString { perms[it].substringAfterLast('.') }}")
        }
    }

    // ---------- session + search ----------

    private fun startSession() {
        saveSettings()
        myName = savedName.ifEmpty { "?" }
        allowed = parseNames(allowedInput.text.toString())
        blocked = parseNames(blockedInput.text.toString())
        running = true
        groupId = myId
        dropped = 0
        tickCount = 0
        log("SESSION start: name \"$myName\"/$myId, group $groupId, role ${if (isSpeaker) "SPEAKER" else "listener"}, only-link-with ${if (allowed.isEmpty()) "anyone" else allowed.joinToString(",")}, blocked ${if (blocked.isEmpty()) "nobody" else blocked.joinToString(",")}")
        logRadioState()
        if (wireEnabled) wire.begin(myId, myName)       // listen for Wi-Fi / Bluetooth links; they are only dialled while searching
        refreshButtons()
        updateStatus()
        handler.postDelayed(tick, 2000)
        handler.postDelayed(watch, 400)
        val qrAction = afterStart
        afterStart = null
        if (qrAction != null) qrAction() else startSearch()
        syncRadios()
        refreshDevices()
    }

    private fun stopSession() {
        stopBroadcast()
        stopSearch("session stopped")
        handler.removeCallbacks(endRunnable)
        handler.removeCallbacks(tick)
        handler.removeCallbacks(watch)
        stopTrack()
        running = false                     // set first so closing links are not logged as problems
        client.stopAllEndpoints()             // also stops Nearby advertising and discovery
        resetRadios()
        ble.stopAll()
        wire.stopAll()
        handshakes.clear()
        neighbors.clear()
        idOf.clear()
        pending.clear()
        pendingSince.clear()
        groupAtConnect.clear()
        loopLinks.clear()
        manualRequests.clear()
        requestDialogs.values.toList().forEach { it.dismiss() }
        requestDialogs.clear()
        inFlight.clear()
        txStats.clear()
        streams.clear()
        rootState = null
        rxNew.clear(); rxDup.clear()
        groupId = myId
        log("SESSION stopped")
        refreshButtons()
        statusView.text = "Not running"
        syncRadios()
        refreshDevices()
    }

    // The name other phones read before connecting: "deviceId|groupId|mode|name"
    // mode: s = searching (link automatically), i = only visible, r = a person is asking to connect
    private fun advName(mode: String): String = "$myId|$groupId|$mode|${if (running) myName else savedName}"

    // Forget what was running, so the next syncRadios() starts it afresh
    private fun resetRadios() {
        client.stopAdvertising()
        client.stopDiscovery()
        advertised = null
        discovering = false
        seen.clear()
        seenAt.clear()
        lastTry.clear()
    }

    // Brings advertising, discovery and the iPhone scan in line with what is wanted right now
    private fun syncRadios() {
        if (!::client.isInitialized) return
        val presence = foreground && hasRadioPerms()
        val target = qrTarget

        // after scanning a code we only look; otherwise be findable while searching, or just visible while open
        val wantAdv = if (target == null && (searching || (presence && visibleToOthers))) advName(if (searching) "s" else "i") else null
        if (wantAdv != advertised) {
            if (advertised != null) client.stopAdvertising()
            advertised = wantAdv
            if (wantAdv != null) {
                val adv = AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
                client.startAdvertising(wantAdv, serviceId, connectionCallback, adv)
                    .addOnSuccessListener { log("advertising started ($wantAdv)") }
                    .addOnFailureListener {
                        if (already(it, ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING)) { log("advertising was already running ($wantAdv)"); return@addOnFailureListener }
                        if (advertised == wantAdv) advertised = null          // the next retry (every 4 s while searching) starts it again
                        log("advertising FAILED: ${describe(it)}")
                        if (searching) statusView.text = "Advertising failed: ${describe(it)}"
                    }
            }
        }

        val listing = presence && devicesShown
        val wantDisc = listing || (searching && !qrHosting && !(target != null && qrTargetIos))
        if (wantDisc != discovering) {
            discovering = wantDisc
            if (wantDisc) {
                val disc = DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
                client.startDiscovery(serviceId, discoveryCallback, disc)
                    .addOnSuccessListener { log("discovery started") }
                    .addOnFailureListener {
                        if (already(it, ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING)) { log("discovery was already running"); return@addOnFailureListener }
                        discovering = false                                  // the next retry (every 4 s while searching) starts it again
                        log("discovery FAILED: ${describe(it)}")
                        if (searching) statusView.text = "Discovery failed: ${describe(it)}"
                    }
            } else {
                client.stopDiscovery()
                seen.clear()
            }
        }

        if (bleEnabled && (listing || (searching && (target == null || qrTargetIos)))) ble.startSearch()
        else { ble.stopSearch(); seenIphones.clear() }

        // Wi-Fi / hotspot and Bluetooth links search in the same window as Nearby. Not for an iPhone scanned by QR (they cannot use these).
        // Showing my code: only be findable. After scanning a code: only look for that one phone, and do not send beacons.
        val wireIosTarget = target != null && qrTargetIos
        wire.setSearch(
            want = wireEnabled && running && searching && !wireIosTarget,
            dialOut = !qrHosting,
            advertise = target == null,
            onlyId = if (target != null && !qrTargetIos) target else null)
    }

    // Advertise + discover together. Stops at the first new link or after searchSeconds.
    private fun startSearch() {
        if (!running || searching) return
        searching = true
        refreshButtons()
        // A normal search does everything. Showing a code: be findable only. Scanned a code: only look.
        val target = qrTarget
        val seconds = if (qrHosting || target != null) qrSeconds else searchSeconds
        val mode = when { qrHosting -> ", showing my QR code"; target != null -> ", looking for scanned device $target"; else -> "" }
        log("SEARCH start as group $groupId$mode (auto-stops at first new link or after $seconds s)")

        // every search starts with fresh advertising and discovery
        resetRadios()
        ble.clearCooldown()
        syncRadios()
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, retryMs)

        handler.postDelayed(searchTimeout, seconds * 1000L)
        updateStatus()
    }

    private fun stopSearch(reason: String) {
        if (!searching) return
        searching = false
        handler.removeCallbacks(searchTimeout)
        handler.removeCallbacks(retry)
        qrHosting = false
        qrTarget = null
        syncRadios()
        qrDialog?.dismiss()
        qrDialog = null
        log("SEARCH stop: $reason")
        if (wireEnabled && running) log("LINKS ${wire.diag()}")      // what the Wi-Fi / Bluetooth links did during this search
        refreshButtons()
        updateStatus()
    }

    private fun updateStatus() {
        nearbyBusy = pending.keys.any { !ble.isBle(it) && !wire.isWire(it) }
        if (running) {
            val n = neighbors.size
            val parts = ArrayList<String>()
            parts.add("$n link${if (n == 1) "" else "s"}")
            parts.add(if (searching) "Searching" else "Idle")
            parts.add("group $groupId")
            if (dropped > 0) parts.add("$dropped dropped")
            statusView.text = parts.joinToString("  ·  ")
        }
        refreshStatusDot()
        refreshLists()
    }

    private fun clearStalePending() {
        val now = SystemClock.elapsedRealtime()
        val stale = pendingSince.filter { now - it.value > if (it.key in manualRequests) manualWaitMs else 15000L }.keys.toList()
        for (id in stale) {
            pendingSince.remove(id)
            val lab = label(id)
            pending.remove(id)
            handshakes.remove(id)
            groupAtConnect.remove(id)
            log("connection attempt with $lab never finished: cleared")
            requestDialogs.remove(id)?.dismiss()
            if (ble.isBle(id)) ble.disconnect(id)
            else if (wire.isWire(id)) wire.disconnect(id)
            else if (manualRequests.remove(id)) { client.disconnectFromEndpoint(id); toast("$lab did not answer.") }
            else client.disconnectFromEndpoint(id)      // close the half-open Nearby connection too, or the next try is refused as "already connected"
        }
    }

    // ---------- groups (keeps the network a tree) ----------

    private class Adv(val id: String, val group: String, val name: String, val mode: String = "s")

    private fun parse(s: String): Adv? {
        val p = s.split("|", limit = 3)
        return if (p.size < 3) null else Adv(p[0], p[1], p[2])
    }

    // Nearby advertisement (see advName); parse() above reads the iPhone's "id|group|name"
    private fun parseAdv(s: String): Adv? {
        val p = s.split("|", limit = 4)
        return if (p.size < 4) null else Adv(p[0], p[1], p[3], p[2])
    }

    private fun sendGroupControl(ep: String, type: Int, text: String) {
        val b = text.toByteArray()
        val buf = ByteBuffer.allocate(2 + b.size)
        buf.put(type.toByte())
        buf.put(b.size.toByte())
        buf.put(b)
        sendRaw(ep, buf.array())
    }

    private fun readText(bytes: ByteArray): String = String(bytes, 2, bytes[1].toInt() and 0xFF)

    // Adopt a new group id and pass it on to everyone except the phone that told us
    private fun setGroup(g: String, why: String, except: String?) {
        if (g == groupId) return
        log("GROUP $groupId -> $g ($why)")
        groupId = g
        for (ep in neighbors.keys) if (ep != except) sendGroupControl(ep, tGroup, g)
        syncRadios()                        // the advertised name carries the group id
        updateStatus()
    }

    // Right after linking: compare the groups the two phones had when they linked.
    // (Using the group from link time, not the current one, so the order the hellos
    // arrive in cannot make a good link look like a loop.)
    private fun handleHello(from: String, theirGroup: String) {
        val mine = groupAtConnect[from] ?: groupId
        log("HELLO from ${label(from)}: their group $theirGroup, my group when we linked $mine, my group now $groupId")
        if (theirGroup == mine) {
            // Same group before linking: this link closes a loop. Keep the network a tree by closing it.
            loopLinks.add(from)
            log("LOOP: ${label(from)} was already in my group, so this link makes a loop. Closing it.")
            if (myId > (idOf[from] ?: "")) disconnectEp(from)
        } else if (theirGroup < groupId) {
            setGroup(theirGroup, "merged with ${label(from)}", from)
        }
    }

    private fun handleGroup(from: String, g: String) {
        if (g != groupId) setGroup(g, "told by ${label(from)}", from)
    }

    // ---------- QR linking ----------

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // runs the action now, or after starting a session
    private fun inSession(action: () -> Unit) {
        if (running) action() else { afterStart = action; requestPermsThenStart() }
    }

    private fun showMyCode() = inSession {
        if (neighbors.size >= maxLinks) toast("This phone already has $maxLinks links.")
        else {
            stopSearch("showing my QR code")
            qrHosting = true
            startSearch()
            showQrDialog("ML1|a|$myId|$myName")
        }
    }

    // a panel that slides up from the bottom over a dimmed screen (QR code, connect request)
    private fun bottomSheet(content: LinearLayout): Dialog {
        val r = dpf(28f)
        content.background = GradientDrawable().apply {
            setColor(cSurface)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val handle = View(this).apply { background = rounded(cLine, 2) }
        content.addView(handle, 0, LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.62f)
            navigationBarColor = cSurface
        }
        return dialog
    }

    private fun sheetBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(20), dp(10), dp(20), dp(20))
    }

    private fun showQrDialog(text: String) {
        val box = sheetBox()
        box.addView(heading("Your code", 22f, cText), lp(WRAP_CONTENT, WRAP_CONTENT, top = 18))
        box.addView(tv("Scan this with the other phone to link", 13f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 4))
        val qrBox = FrameLayout(this).apply { background = rounded(Color.WHITE, 24) }
        val image = ImageView(this).apply {
            setImageBitmap(qrBitmap(text, dp(204)))
            contentDescription = "QR code for linking to this phone"
        }
        qrBox.addView(image, FrameLayout.LayoutParams(dp(204), dp(204), Gravity.CENTER))
        box.addView(qrBox, LinearLayout.LayoutParams(dp(240), dp(240)).apply { topMargin = dp(18) })

        val waiting = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cMintSoft, 16)
            setPadding(dp(12), dp(7), dp(14), dp(7))
            addView(View(context).apply { background = circle(cMint) }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(8) })
            addView(tv("$myName  ·  waiting for scan", 12f, cMint, true))
        }
        box.addView(waiting, lp(WRAP_CONTENT, WRAP_CONTENT, top = 16))
        val close = styledButton("Close", cRaised, cText, cLine)
        box.addView(close, lp(MATCH_PARENT, WRAP_CONTENT, top = 20))
        box.addView(tv("Closing the code stops the search.", 12f, cFaint), lp(WRAP_CONTENT, WRAP_CONTENT, top = 10))

        val dialog = bottomSheet(box)
        close.setOnClickListener { dialog.dismiss() }
        // closing the code by hand ends the search; stopSearch clears qrHosting before it dismisses
        dialog.setOnDismissListener { if (qrHosting) stopSearch("code closed") }
        qrDialog = dialog
        dialog.show()
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 1)
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val px = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) cBg else Color.WHITE }
        return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
    }

    private fun openScanner() {
        if (neighbors.size >= maxLinks) { toast("This phone already has $maxLinks links."); return }
        IntentIntegrator(this)
            .setCaptureActivity(ScanActivity::class.java)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt("Point at the code on the other phone")
            .setBeepEnabled(false)
            .setOrientationLocked(true)
            .initiateScan()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) result.contents?.let { handleScanned(it) }
        else @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
    }

    private fun handleScanned(text: String) {
        val p = text.split("|", limit = 4)
        if (p.size < 4 || p[0] != "ML1") { toast("That is not a Multilinked code."); return }
        val ios = p[1] == "i"
        val id = p[2]
        val name = p[3]
        if (!running) {                       // the checks below read the settings
            blocked = parseNames(blockedInput.text.toString())
            allowed = parseNames(allowedInput.text.toString())
        }
        val why = whyNotAllowed(name)
        if (id == myId) return
        if (why != null) { toast("Cannot link with $name: $why."); return }
        if (ios && !bleEnabled) { toast("Turn on iPhone support in Settings to link with an iPhone."); return }
        inSession {
            if (idOf.any { it.value == id && neighbors.containsKey(it.key) }) toast("Already linked with $name.")
            else {
                stopSearch("scanned a QR code")
                qrTarget = id
                qrTargetIos = ios
                startSearch()
                toast("Connecting to $name...")
            }
        }
    }

    // ---------- discovery + connections ----------

    // While searching: link with this phone if the rules allow it. If it is not searching yet it declines,
    // and the retry below asks again, so it does not matter which phone pressed Search first.
    private fun considerLink(endpointId: String, adv: Adv) {
        if (!searching || qrHosting) return          // only listing: nothing links by itself
        val who = "\"${adv.name}\"/${adv.id} (group ${adv.group})"
        val why = whyNotAllowed(adv.name)
        val target = qrTarget
        if (target != null && adv.id != target) { log("found $who: not the scanned device"); return }
        if (target != null && adv.group == groupId) toast("${adv.name} is already in your chain.")
        when {
            why != null ->
                log("found $who: IGNORED, $why")
            neighbors.containsKey(endpointId) || isLinked(adv.id) ->
                log("found $who: already linked")
            pending.containsKey(endpointId) ->
                log("found $who: connection already in progress")
            adv.group == groupId ->
                log("found $who: SKIPPED, already in my group, linking would make a loop")
            neighbors.size >= maxLinks ->
                log("found $who: SKIPPED, I already have $maxLinks links")
            target != null || myId < adv.id || (SystemClock.elapsedRealtime() - (seenAt[endpointId] ?: SystemClock.elapsedRealtime())) >= fallbackMs -> {
                log("found $who: I start the connection${if (target == null && myId > adv.id) " (they did not, so I do)" else ""}")
                pending[endpointId] = adv.name
                pendingSince[endpointId] = SystemClock.elapsedRealtime()
                lastTry[endpointId] = SystemClock.elapsedRealtime()
                client.requestConnection(advName("s"), endpointId, connectionCallback)
                    .addOnFailureListener {
                        pending.remove(endpointId); pendingSince.remove(endpointId)
                        log("request to $who FAILED: ${describe(it)}")
                    }
            }
            else -> log("found $who: waiting for them to start the connection (they must be searching too; I start it myself after ${fallbackMs / 1000} s if they do not)")
        }
    }

    private val retry = object : Runnable {
        override fun run() {
            if (!searching) return
            syncRadios()          // starts advertising / discovery again if one of them failed (it only does something if one is missing)
            val now = SystemClock.elapsedRealtime()
            for ((ep, adv) in seen.toMap()) {
                if (pending.containsKey(ep) || neighbors.containsKey(ep)) continue
                if (now - (lastTry[ep] ?: 0L) >= retryMs) considerLink(ep, adv)
            }
            handler.postDelayed(this, retryMs)
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            val adv = parseAdv(info.endpointName)
            if (adv == null) { log("found $endpointId with unreadable name \"${info.endpointName}\": ignored"); return }
            idOf[endpointId] = adv.id
            seen[endpointId] = adv
            if (!seenAt.containsKey(endpointId)) seenAt[endpointId] = SystemClock.elapsedRealtime()
            refreshDevices()
            considerLink(endpointId, adv)
        }

        override fun onEndpointLost(endpointId: String) {
            log("endpoint lost: ${label(endpointId)}")
            seen.remove(endpointId)
            seenAt.remove(endpointId)
            refreshDevices()
        }
    }

    private fun rejectRequest(endpointId: String, from: String, why: String) {
        log("connection request from $from: REJECTED ($why)")
        pending.remove(endpointId)
        pendingSince.remove(endpointId)
        client.rejectConnection(endpointId)
    }

    // A link (Nearby or Bluetooth LE) is fully set up on both sides
    private fun linkUp(endpointId: String, name: String) {
        neighbors[endpointId] = name
        log("link with ${label(endpointId)} is over ${viaName(endpointId)}")
        addLine("[linked with ${label(endpointId)}] (now ${neighbors.size} link${if (neighbors.size == 1) "" else "s"})")
        sendGroupControl(endpointId, tHello, groupAtConnect[endpointId] ?: groupId)
        // A new neighbour during a live stream: tell it not to send us that stream
        val now = SystemClock.elapsedRealtime()
        for (st in streams.values) {
            if (!st.isRoot && st.parent != null && now - st.lastNewFrameAt < 5000) {
                sendStreamControl(endpointId, tPrune, st.sid)
            }
        }
        stopSearch("linked with ${label(endpointId)}")
        refreshDevices()
    }

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val adv = parseAdv(info.endpointName)
            if (adv == null) { rejectRequest(endpointId, "\"${info.endpointName}\"", "unreadable name"); return }
            idOf[endpointId] = adv.id
            val who = "\"${adv.name}\"/${adv.id} (group ${adv.group})"
            val why = whyNotAllowed(adv.name)
            if (why != null) { rejectRequest(endpointId, who, why); return }
            if (adv.group == groupId) { rejectRequest(endpointId, who, "same group as mine, would make a loop"); return }
            if (neighbors.size >= maxLinks) { rejectRequest(endpointId, who, "I already have $maxLinks links"); return }
            if (isLinked(adv.id)) { rejectRequest(endpointId, who, "already linked with that device"); return }
            when {
                info.isIncomingConnection && adv.mode == "r" -> askToAccept(endpointId, adv)
                info.isIncomingConnection && !searching -> rejectRequest(endpointId, who, "I am not searching")
                else -> {
                    log("connection with $who initiated: accepting (my group $groupId)")
                    accept(endpointId, adv)
                }
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            val name = pending.remove(endpointId)
            pendingSince.remove(endpointId)
            val code = result.status.statusCode
            val manual = manualRequests.remove(endpointId)
            requestDialogs.remove(endpointId)?.dismiss()
            if (manual && code == ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED) toast("${name ?: "The other phone"} declined.")
            if (result.status.isSuccess && name != null) {
                linkUp(endpointId, name)
            } else {
                groupAtConnect.remove(endpointId)
                log("connection with ${name ?: label(endpointId)} FAILED: code $code (${ConnectionsStatusCodes.getStatusCodeString(code)})")
            }
            updateStatus()
            refreshDevices()
        }

        override fun onDisconnected(endpointId: String) {
            if (!running) return
            val lab = label(endpointId)
            val name = neighbors.remove(endpointId)
            groupAtConnect.remove(endpointId)
            if (name != null) {
                addLine("[link with $lab dropped] (now ${neighbors.size} link${if (neighbors.size == 1) "" else "s"})")
                for (st in streams.values.toList()) {
                    st.pruned.remove(endpointId)
                    if (!st.isRoot && st.parent == endpointId) heal(st, "parent $lab dropped")
                }
                if (loopLinks.remove(endpointId)) {
                    log("that was a redundant loop link: the network is still one group")
                } else {
                    // The network just split in two. This side gets its own group id so the halves can rejoin later.
                    val fresh = "$myId${Random.nextInt(256).toString(16)}"
                    setGroup(fresh, "link with $lab dropped, my side needs its own group", null)
                }
            } else {
                log("closed link to $lab (it was not fully linked)")
            }
            updateStatus()
            refreshDevices()
        }
    }

    // ---------- Nearby screen: who is around, and asking to connect ----------

    private fun isLinked(id: String): Boolean = neighbors.keys.any { idOf[it] == id }

    private fun accept(ep: String, adv: Adv) {
        pending[ep] = adv.name
        pendingSince[ep] = SystemClock.elapsedRealtime()
        groupAtConnect[ep] = groupId          // remembered before any hello can arrive
        client.acceptConnection(ep, payloadCallback)
    }

    // someone pressed Connect next to this phone on their Nearby screen
    private fun askToAccept(ep: String, adv: Adv) {
        log("connection request from \"${adv.name}\"/${adv.id}: asking")
        manualRequests.add(ep)
        pending[ep] = adv.name
        pendingSince[ep] = SystemClock.elapsedRealtime()
        val role = if (isSpeaker) "speaker" else "listener"
        val box = sheetBox()
        val ring = FrameLayout(this).apply { background = circle(Color.TRANSPARENT, withAlpha(cMint, 0.4f), 1.5f) }
        ring.addView(avatar(adv.name, cMint, cMintSoft, 26f), FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
        box.addView(ring, LinearLayout.LayoutParams(dp(80), dp(80)).apply { topMargin = dp(18) })
        box.addView(heading("${adv.name} wants to connect", 22f, cText).apply { gravity = Gravity.CENTER },
            lp(MATCH_PARENT, WRAP_CONTENT, top = 14))
        box.addView(tv(if (running) "Link this phone with ${adv.name}?" else "This starts a session as $role and links with ${adv.name}.", 13f, cMuted).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dpf(2f), 1f)
        }, lp(MATCH_PARENT, WRAP_CONTENT, top = 6))
        val decline = styledButton("Decline", cRaised, cText, cLine)
        val acceptBtn = styledButton("Accept", cMint, cMintInk)
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(decline, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        buttons.addView(acceptBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        box.addView(buttons, lp(MATCH_PARENT, WRAP_CONTENT, top = 22))
        box.addView(tv("Declines by itself if not answered in ${(manualWaitMs - 5000) / 1000} s", 12f, cFaint),
            lp(WRAP_CONTENT, WRAP_CONTENT, top = 12))

        val dialog = bottomSheet(box)
        dialog.setCancelable(false)
        acceptBtn.setOnClickListener {
            dialog.dismiss()
            requestDialogs.remove(ep)
            if (pending.containsKey(ep)) inSession {
                when {
                    adv.group == groupId -> rejectRequest(ep, adv.name, "same group as mine, would make a loop")
                    neighbors.size >= maxLinks -> rejectRequest(ep, adv.name, "I already have $maxLinks links")
                    else -> accept(ep, adv)
                }
            }
        }
        decline.setOnClickListener {
            dialog.dismiss()
            requestDialogs.remove(ep)
            manualRequests.remove(ep)
            rejectRequest(ep, adv.name, "declined")
        }
        requestDialogs[ep] = dialog
        dialog.show()
        // answer before the asking phone gives up
        handler.postDelayed({
            if (requestDialogs[ep] === dialog) {
                requestDialogs.remove(ep)
                dialog.dismiss()
                manualRequests.remove(ep)
                rejectRequest(ep, adv.name, "not answered")
            }
        }, manualWaitMs - 5000)
    }

    private fun requestLink(ep: String, adv: Adv) = inSession {
        if (!pending.containsKey(ep) && !isLinked(adv.id)) {
            log("asking \"${adv.name}\"/${adv.id} to connect")
            manualRequests.add(ep)
            pending[ep] = adv.name
            pendingSince[ep] = SystemClock.elapsedRealtime()
            toast("Asked ${adv.name} to connect")
            client.requestConnection(advName("r"), ep, connectionCallback)
                .addOnFailureListener {
                    pending.remove(ep); pendingSince.remove(ep); manualRequests.remove(ep)
                    log("request to ${adv.name} FAILED: ${describe(it)}")
                    toast("Could not reach ${adv.name}. Try again.")
                    refreshDevices()
                }
            refreshDevices()
        }
    }

    // an iPhone that is searching accepts straight away, the same way as after scanning its code
    private fun linkIphone(id: String) = inSession {
        if (neighbors.size >= maxLinks) toast("This phone already has $maxLinks links.")
        else if (!isLinked(id)) {
            stopSearch("connecting to an iPhone")
            qrTarget = id
            qrTargetIos = true
            startSearch()
            toast("Connecting to iPhone...")
        }
    }

    private val devicesTick = object : Runnable {
        override fun run() {
            if (!devicesShown) return
            refreshDevices()
            handler.postDelayed(this, 2000)
        }
    }

    private class Found(val name: String, val detail: String, val action: String, val onClick: (() -> Unit)?)

    private fun foundDevices(): List<Found> {
        val list = ArrayList<Found>()
        // a phone that restarted advertising may be listed twice for a moment: keep the newest
        val latest = LinkedHashMap<String, Pair<String, Adv>>()
        for ((ep, adv) in seen) latest[adv.id] = Pair(ep, adv)
        for ((id, pair) in latest) {
            val (ep, adv) = pair
            val detail = "$id  ·  ${if (adv.mode == "s") "Searching" else "Available"}"
            val why = whyNotAllowed(adv.name)
            list.add(when {
                isLinked(id) -> Found(adv.name, detail, "Linked", null)
                pending.containsKey(ep) -> Found(adv.name, detail, "Waiting...", null)
                why != null -> Found(adv.name, detail, "Blocked", null)
                running && adv.group == groupId -> Found(adv.name, detail, "In your chain", null)
                else -> Found(adv.name, detail, "Connect") { requestLink(ep, adv) }
            })
        }
        val now = SystemClock.elapsedRealtime()
        seenIphones.entries.removeIf { now - it.value > 8000 }
        for (id in seenIphones.keys) {
            if (latest.containsKey(id) || isLinked(id)) continue
            list.add(Found("iPhone", "$id  ·  Searching", "Connect") { linkIphone(id) })
        }
        return list
    }

    private fun refreshDevices() {
        if (!::devicesBox.isInitialized || !devicesShown) return
        val canLook = hasRadioPerms()
        val list = if (canLook) foundDevices() else emptyList()
        val state = "$canLook " + list.joinToString(";") { "${it.name}|${it.detail}|${it.action}" }
        if (state == devicesDrawn) return
        devicesDrawn = state
        devicesBox.removeAllViews()
        devicesCount.text = when (list.size) {
            0 -> "No phones found yet"
            1 -> "1 phone found"
            else -> "${list.size} phones found"
        }
        if (!canLook) {
            devicesCount.text = "Permission needed"
            devicesBox.addView(note("Multilinked needs permission to see nearby phones."))
            val allow = styledButton("Allow access", cMint, cMintInk)
            allow.setOnClickListener { requestPermissions(neededPermissions(), REQ_NEARBY) }
            devicesBox.addView(allow, lp(MATCH_PARENT, WRAP_CONTENT))
            return
        }
        if (list.isEmpty()) devicesBox.addView(note("Open Multilinked on the other phone, with Bluetooth, Wi-Fi and Location on."))
        for (f in list) devicesBox.addView(foundRow(f))
    }

    private fun foundRow(f: Found): View {
        val linked = f.action == "Linked"
        val rowView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cSurface, 16, cLine, 1)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        rowView.addView(avatar(f.name, if (linked) cMint else cText, if (linked) cMintSoft else cRaised, 16f),
            LinearLayout.LayoutParams(dp(40), dp(40)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(tv(f.name, 15f, cText, true))
        texts.addView(tv(f.detail, 12f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        rowView.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12); rightMargin = dp(8) })
        val click = f.onClick
        val action = tv(f.action, 12f, when { click != null -> cMintInk; linked -> cMint; else -> cMuted }).apply {
            typeface = fontBold
            background = if (click != null) ripple(rounded(cMint, 16), 16) else rounded(if (linked) cMintSoft else cRaised, 16)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        if (click != null) action.setOnClickListener { click() }
        rowView.addView(action, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        rowView.layoutParams = lp(MATCH_PARENT, WRAP_CONTENT, bottom = 8)
        return rowView
    }

    // ---------- links that are not Nearby: iPhones over Bluetooth LE, Android over Wi-Fi / Bluetooth ----------
    // Nearby does a handshake (name/group check, both sides accept) before a link counts.
    // Over BLE, Wi-Fi and Bluetooth the same handshake is done with two packets: INFO ("id|group|name") then ACCEPT.

    private val bleHost = object : BleLink.Host {
        override fun bleLog(msg: String) = log("BLE: $msg")

        // iPhones advertise "ML" + their device id; the Nearby screen picks this up on its next refresh
        override fun bleSeen(name: String?) {
            if (name != null && name.startsWith("ML") && name.length > 2)
                seenIphones[name.drop(2)] = SystemClock.elapsedRealtime()
        }

        override fun bleMayConnect(): Boolean =
            running && searching && neighbors.size + handshakes.size < maxLinks

        // after scanning an iPhone's code, skip iPhones that advertise another id
        override fun bleWants(name: String?): Boolean {
            val target = qrTarget ?: return true
            return name == null || !name.startsWith("ML") || name == "ML$target"
        }

        override fun bleUp(ep: String) = startHandshake(ep)

        override fun blePacket(ep: String, bytes: ByteArray) = dispatchPacket(ep, bytes)

        override fun bleClosed(ep: String) = linkEnded(ep)
    }

    // Wi-Fi / hotspot and Bluetooth links between Android phones (see WireLink.kt)
    private val wireHost = object : WireLink.Host {
        override fun wireLog(msg: String) = log(msg)

        override fun wireAllows(name: String): Boolean = whyNotAllowed(name) == null

        override fun wireUp(ep: String) {
            val why = when {
                !running -> "no session"
                !searching -> "I am not searching"
                neighbors.size + handshakes.size >= maxLinks -> "I already have $maxLinks links"
                else -> null
            }
            if (why != null) { log("${wire.via(ep)} link: closing it, $why"); wire.disconnect(ep); return }
            startHandshake(ep)
        }

        override fun wirePacket(ep: String, bytes: ByteArray) = dispatchPacket(ep, bytes)

        override fun wireClosed(ep: String) = linkEnded(ep)

        override fun wireNearbyBusy(): Boolean = nearbyBusy
    }

    // the transport is up: swap INFO packets
    private fun startHandshake(ep: String) {
        handshakes[ep] = Handshake()
        pendingSince[ep] = SystemClock.elapsedRealtime()
        sendGroupControl(ep, tInfo, "$myId|$groupId|$myName")
    }

    // a BLE / Wi-Fi / Bluetooth link closed
    private fun linkEnded(ep: String) {
        handshakes.remove(ep)
        pending.remove(ep)
        pendingSince.remove(ep)
        connectionCallback.onDisconnected(ep)       // same clean-up as a dropped Nearby link
    }

    private fun viaName(ep: String): String = when {
        wire.isWire(ep) -> wire.via(ep)
        ble.isBle(ep) -> "Bluetooth LE (iPhone)"
        else -> "Nearby"
    }

    private fun rejectStream(ep: String, who: String, why: String) {
        log("${viaName(ep)} link with $who: REJECTED ($why)")
        disconnectEp(ep)
    }

    private fun handleInfo(ep: String, text: String) {
        val st = handshakes[ep] ?: return
        if (st.gotInfo) return
        val adv = parse(text)
        if (adv == null) { rejectStream(ep, "\"$text\"", "unreadable info"); return }
        idOf[ep] = adv.id
        val who = "\"${adv.name}\"/${adv.id} (group ${adv.group}${if (ble.isBle(ep)) ", iPhone" else ""})"
        val why = whyNotAllowed(adv.name)
        val target = qrTarget
        when {
            target != null && adv.id != target -> rejectStream(ep, who, "not the scanned device")
            why != null -> rejectStream(ep, who, why)
            adv.group == groupId -> rejectStream(ep, who, "same group as mine, would make a loop")
            neighbors.size >= maxLinks -> rejectStream(ep, who, "I already have $maxLinks links")
            neighbors.keys.any { it != ep && idOf[it] == adv.id } -> rejectStream(ep, who, "already linked with that device")
            else -> {
                log("${viaName(ep)} link with $who initiated: accepting (my group $groupId)")
                st.gotInfo = true
                st.name = adv.name
                pending[ep] = adv.name
                groupAtConnect[ep] = groupId             // remembered before any hello can arrive
                sendRaw(ep, byteArrayOf(tAccept.toByte()))
                st.sentAccept = true
                maybeFinishHandshake(ep)
            }
        }
    }

    private fun handleAccept(ep: String) {
        val st = handshakes[ep] ?: return
        st.gotAccept = true
        maybeFinishHandshake(ep)
    }

    private fun maybeFinishHandshake(ep: String) {
        val st = handshakes[ep] ?: return
        if (!(st.gotInfo && st.sentAccept && st.gotAccept)) return
        handshakes.remove(ep)
        pending.remove(ep)
        pendingSince.remove(ep)
        linkUp(ep, st.name)
        updateStatus()
    }

    // ---------- packets ----------
    // audio: [type 1][streamId 4][frame number 4][hops 1][nameLen 1][name][mu-law audio]
    // prune/graft: [type 1][streamId 4]
    // hello/group: [type 1][length 1][group id text]

    private val hopsOffset = 9

    private fun encode(sid: Int, seq: Int, hops: Int, sender: String, audio: ByteArray): ByteArray {
        val nameBytes = sender.toByteArray().let { it.copyOf(minOf(it.size, 30)) }
        val buf = ByteBuffer.allocate(11 + nameBytes.size + audio.size)
        buf.put(tAudio.toByte())
        buf.putInt(sid)
        buf.putInt(seq)
        buf.put(hops.toByte())
        buf.put(nameBytes.size.toByte())
        buf.put(nameBytes)
        buf.put(audio)
        return buf.array()
    }

    private fun sendStreamControl(ep: String, type: Int, sid: Int) {
        val b = ByteBuffer.allocate(5)
        b.put(type.toByte())
        b.putInt(sid)
        sendRaw(ep, b.array())
    }

    // One entry point for every incoming packet, whichever link (Nearby, BLE, Wi-Fi or Bluetooth) it came from
    private fun dispatchPacket(endpointId: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        try {
            when (bytes[0].toInt() and 0xFF) {
                tAudio -> handleAudio(bytes, endpointId)
                tPrune, tGraft -> handleStreamControl(bytes, endpointId)
                tHello -> handleHello(endpointId, readText(bytes))
                tGroup -> handleGroup(endpointId, readText(bytes))
                tInfo -> handleInfo(endpointId, readText(bytes))
                tAccept -> handleAccept(endpointId)
            }
        } catch (e: Exception) {
            log("bad packet from ${label(endpointId)}: ${e.message}")
        }
    }

    private fun sendRaw(ep: String, bytes: ByteArray) {
        when {
            wire.isWire(ep) -> wire.send(ep, bytes)
            ble.isBle(ep) -> ble.send(ep, bytes)
            else -> client.sendPayload(ep, Payload.fromBytes(bytes))
        }
    }

    private fun disconnectEp(ep: String) {
        when {
            wire.isWire(ep) -> wire.disconnect(ep)
            ble.isBle(ep) -> ble.disconnect(ep)
            else -> client.disconnectFromEndpoint(ep)
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            dispatchPacket(endpointId, bytes)
        }

        // A sent frame has left the queue: free a slot for that link and record how long it took
        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            if (update.status == PayloadTransferUpdate.Status.IN_PROGRESS) return
            val entry = inFlight.remove(update.payloadId) ?: return
            val st = txStats.getOrPut(entry.first) { LinkStats() }
            if (update.status == PayloadTransferUpdate.Status.SUCCESS) {
                val ms = SystemClock.elapsedRealtime() - entry.second
                st.done++
                st.sumMs += ms
                if (ms > st.maxMs) st.maxMs = ms
            } else {
                st.failed++
            }
        }
    }

    private fun stateFor(sid: Int): StreamState {
        streams[sid]?.let { return it }
        val st = StreamState(sid, SystemClock.elapsedRealtime())
        streams[sid] = st
        if (streams.size > 3) {
            val victim = streams.values.filter { it !== st && !it.isRoot }.minByOrNull { it.startedAt }
            if (victim != null) streams.remove(victim.sid)
        }
        return st
    }

    private fun handleStreamControl(bytes: ByteArray, from: String) {
        val type = bytes[0].toInt() and 0xFF
        val sid = ByteBuffer.wrap(bytes).getInt(1)
        val st = stateFor(sid)
        if (type == tPrune) {
            st.pruned.add(from)
            log("PRUNE from ${label(from)} for stream ${hex(sid)}: I will not send it to them")
        } else {
            st.pruned.remove(from)
            log("GRAFT from ${label(from)} for stream ${hex(sid)}: I will send it to them again")
        }
        refreshLists()
    }

    // Choose the neighbour that delivered the stream in the fewest hops as the one parent
    private fun decideParent(st: StreamState) {
        val parent = st.bestHops.keys.filter { neighbors.containsKey(it) }
            .minWithOrNull(compareBy<String>({ st.bestHops[it] ?: 99 }, { st.order[it] ?: 99 })) ?: return
        st.parent = parent
        st.decided = true
        val others = neighbors.keys.filter { it != parent }
        for (ep in others) sendStreamControl(ep, tPrune, st.sid)
        val heard = st.bestHops.entries.joinToString(", ") { "${label(it.key)}=${it.value}" }
        log("TREE stream ${hex(st.sid)}: parent ${label(parent)} (heard hop counts: $heard); told ${others.size} other neighbour(s) not to send it to me: ${if (others.isEmpty()) "-" else others.joinToString(", ") { label(it) }}")
        refreshLists()
    }

    // Lost the parent: ask every neighbour to send the stream again, then choose again
    private fun heal(st: StreamState, why: String) {
        val now = SystemClock.elapsedRealtime()
        log("HEAL stream ${hex(st.sid)}: $why. Asking ${neighbors.size} neighbour(s) to send it to me again")
        st.parent = null
        st.decided = false
        st.bestHops.clear()
        st.order.clear()
        st.startedAt = now
        st.lastGraftAt = now
        st.lastNewFrameAt = now
        for (ep in neighbors.keys) sendStreamControl(ep, tGraft, st.sid)
        refreshLists()
    }

    // The relay rule, per audio frame: forward it onward (only to neighbours that want it), then play it
    private fun handleAudio(bytes: ByteArray, from: String) {
        val buf = ByteBuffer.wrap(bytes)
        buf.get()                                    // type
        val sid = buf.int
        val seq = buf.int
        val hops = buf.get().toInt() and 0xFF
        val nameLen = buf.get().toInt() and 0xFF
        val nameBytes = ByteArray(nameLen); buf.get(nameBytes)
        val audio = ByteArray(buf.remaining()); buf.get(audio)

        val st = stateFor(sid)
        if (st.isRoot) { rxStale++; return }         // our own stream coming back to us

        val now = SystemClock.elapsedRealtime()
        val recvHops = hops + 1
        val prev = st.bestHops[from]
        if (prev == null) st.order[from] = st.order.size
        if (prev == null || recvHops < prev) st.bestHops[from] = recvHops
        if (!st.decided && now - st.startedAt >= decideAfterMs) decideParent(st)

        // Only accept frames newer than the last one: drops duplicates (loops) and late frames
        val last = lastSeq[sid]
        if (last != null && seq <= last) {
            rxStale++
            rxDup[from] = (rxDup[from] ?: 0) + 1
            return
        }
        if (last == null) log("new stream ${hex(sid)} from ${String(nameBytes)} via ${label(from)}, $recvHops hop(s)")
        else if (seq > last + 1) rxGaps += seq - last - 1
        lastSeq[sid] = seq
        rxFrames++
        rxNew[from] = (rxNew[from] ?: 0) + 1
        st.lastNewFrameAt = now

        if (sid == gapSid && gapLastAt != 0L) {
            val g = now - gapLastAt
            if (g > rxMaxGap) rxMaxGap = g
        }
        gapSid = sid
        gapLastAt = now

        val forward = bytes.copyOf()
        forward[hopsOffset] = (hops + 1).toByte()
        forwardAudio(forward, from, st)

        if (!isSpeaker) play(sid, String(nameBytes), recvHops, audio)
    }

    // Send to every neighbour except one and except those that pruned us,
    // but never let a slow link build up a backlog
    private fun forwardAudio(packet: ByteArray, except: String?, st: StreamState?) {
        val now = SystemClock.elapsedRealtime()
        inFlight.entries.removeIf { now - it.value.second > 1000 }   // safety: forget stale entries
        for (endpoint in neighbors.keys) {
            if (endpoint == except) continue
            val ls = txStats.getOrPut(endpoint) { LinkStats() }
            if (st != null && st.pruned.contains(endpoint)) { ls.skipped++; continue }
            if (ble.isBle(endpoint)) {
                if (ble.backlog(endpoint) >= maxInFlight) { dropped++; ls.dropped++; continue }
                ls.sent++
                ble.send(endpoint, packet)
                continue
            }
            if (wire.isWire(endpoint)) {
                if (wire.backlog(endpoint) >= maxInFlight) { dropped++; ls.dropped++; continue }
                ls.sent++
                wire.send(endpoint, packet)
                continue
            }
            val waiting = inFlight.values.count { it.first == endpoint }
            if (waiting >= maxInFlight) { dropped++; ls.dropped++; continue }   // link is behind: drop
            val payload = Payload.fromBytes(packet)
            inFlight[payload.id] = Pair(endpoint, now)
            ls.sent++
            client.sendPayload(endpoint, payload)
        }
    }

    // ---------- mu-law (G.711) compression: 16-bit sample <-> 8-bit ----------

    private fun muLawEncode(sample: Int): Byte {
        var s = sample
        val sign = if (s < 0) 0x80 else 0
        if (s < 0) s = -s
        if (s > 32635) s = 32635
        s += 0x84
        var exponent = 7
        var mask = 0x4000
        while (exponent > 0 && (s and mask) == 0) { exponent--; mask = mask shr 1 }
        val mantissa = (s shr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv().toByte()
    }

    private fun muLawDecode(b: Byte): Int {
        val u = b.toInt().inv() and 0xFF
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        val sample = (((mantissa shl 3) + 0x84) shl exponent) - 0x84
        return if ((u and 0x80) != 0) -sample else sample
    }

    // ---------- speaker: mic -> frames ----------

    private fun startBroadcast() {
        if (!running || !isSpeaker || broadcasting) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            statusView.text = "Microphone permission needed"; return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, sampleRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, pcmFrameBytes * 4))
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            statusView.text = "Could not open the microphone"
            log("microphone could not be opened")
            return
        }

        val sid = Random.nextInt()
        lastSeq[sid] = Int.MAX_VALUE        // ignore our own frames if they loop back to us
        val root = stateFor(sid)
        root.isRoot = true
        root.decided = true
        rootState = root
        broadcasting = true
        refreshButtons()
        addLine("[you are broadcasting, stream ${hex(sid)}, group $groupId, linked to: ${linkList()}]${if (searching) " (note: still searching)" else ""}")

        Thread {
            val pcm = ByteArray(pcmFrameBytes)
            var seq = 0
            try {
                rec.startRecording()
                while (broadcasting) {
                    var got = 0
                    while (got < pcmFrameBytes && broadcasting) {
                        val n = rec.read(pcm, got, pcmFrameBytes - got)
                        if (n <= 0) break
                        got += n
                    }
                    if (got < pcmFrameBytes) break
                    val audio = ByteArray(frameSamples)
                    for (i in 0 until frameSamples) {
                        val sample = (pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)
                        audio[i] = muLawEncode(sample)
                    }
                    val packet = encode(sid, seq++, 0, myName, audio)
                    handler.post { forwardAudio(packet, null, root) }   // send from the main thread
                }
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }
        }.start()
    }

    private fun stopBroadcast() {
        if (!broadcasting) return
        broadcasting = false
        refreshButtons()
        addLine("[broadcast stopped]")
    }

    // ---------- listener: frames -> speaker ----------

    private fun startTrack(sid: Int, sender: String, hops: Int) {
        stopTrack()
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val size = maxOf(minBuf, sampleRate)          // about 0.5 s buffer caps the delay
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
            .setBufferSizeInBytes(size)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        curSid = sid
        framesQueued = 0
        framesWritten = 0
        playbackOverflow = 0
        trackStarted = false
        addLine("$sender is speaking ($hops hop${if (hops == 1) "" else "s"})")
    }

    private fun play(sid: Int, sender: String, hops: Int, audio: ByteArray) {
        if (track == null || sid != curSid) startTrack(sid, sender, hops)
        val t = track ?: return
        val pcm = ByteArray(audio.size * 2)
        for (i in audio.indices) {
            val s = muLawDecode(audio[i])
            pcm[2 * i] = (s and 0xFF).toByte()
            pcm[2 * i + 1] = ((s shr 8) and 0xFF).toByte()
        }
        val w = t.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
        if (w > 0) framesWritten += w / 2
        if (w < pcm.size) playbackOverflow++
        framesQueued++
        if (!trackStarted && framesQueued >= prebufferFrames) {
            t.play()
            trackStarted = true
            log("playback started")
        }
        handler.removeCallbacks(endRunnable)
        handler.postDelayed(endRunnable, 1500)         // no frames for 1.5 s = speaker stopped
    }

    private fun stopTrack() {
        track?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        track = null
    }

    // records an event in the log and shows the latest one under the bar
    private fun addLine(line: String) {
        eventView.text = line
        log(line)
        refreshLists()
    }
}

// ---------- icons and small widgets drawn in code (no image files needed) ----------

private const val PAGE_HOME = 0
private const val PAGE_NEARBY = 1
private const val PAGE_SETTINGS = 2
private const val REQ_NEARBY = 2          // permission request from the Nearby screen (1 = starting a session)

// big round button on Home
private const val HERO_IDLE = 0           // not running: start
private const val HERO_READY = 1          // speaker, muted: tap to go live
private const val HERO_LIVE = 2           // speaker, live: tap to mute
private const val HERO_LISTEN = 3         // listener: shows incoming audio

// tiles under the status line
private const val TILE_OFF = 0
private const val TILE_ON = 1
private const val TILE_ACTIVE = 2
private const val TILE_DANGER = 3

// colour of a phone in the chain
private const val TONE_DIM = 0
private const val TONE_MINT = 1
private const val TONE_AMBER = 2

private const val ICON_PLAY = 0
private const val ICON_STOP = 1
private const val ICON_SEARCH = 2
private const val ICON_HOME = 3
private const val ICON_SETTINGS = 4
private const val ICON_MIC = 5
private const val ICON_MIC_OFF = 6
private const val ICON_QR = 7
private const val ICON_SCAN = 8
private const val ICON_HEADPHONES = 9
private const val ICON_NEARBY = 10
private const val ICON_BACK = 11
private const val ICON_CHEVRON = 12
private const val ICON_MAIL = 13
private const val ICON_FILE = 14
private const val ICON_SHARE = 15
private const val ICON_TRASH = 16
private const val ICON_LINK = 17
private const val ICON_USER = 18
private const val ICON_BAN = 19
private const val ICON_FILTER = 20
private const val ICON_BLUETOOTH = 21
private const val ICON_EYE = 22
private const val ICON_LOG = 23

// Line icons drawn on a 24 x 24 grid with a 2-unit stroke, the same as the icons in the Penpot design
private class IconView(ctx: Context, private var kind: Int, private var tint: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val r = RectF()

    fun set(kind: Int, tint: Int) {
        this.kind = kind
        this.tint = tint
        invalidate()
    }

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x1, y1, x2, y2, p)

    private fun poly(c: Canvas, close: Boolean, vararg xy: Float) {
        path.reset()
        path.moveTo(xy[0], xy[1])
        var i = 2
        while (i < xy.size) { path.lineTo(xy[i], xy[i + 1]); i += 2 }
        if (close) path.close()
        c.drawPath(path, p)
    }

    private fun rr(c: Canvas, l: Float, t: Float, rt: Float, b: Float, rad: Float) {
        r.set(l, t, rt, b)
        c.drawRoundRect(r, rad, rad, p)
    }

    private fun arc(c: Canvas, cx: Float, cy: Float, rad: Float, start: Float, sweep: Float) {
        r.set(cx - rad, cy - rad, cx + rad, cy + rad)
        c.drawArc(r, start, sweep, false, p)
    }

    // filled shapes keep the round stroke joins, so their corners stay soft
    private inline fun filled(block: () -> Unit) {
        p.style = Paint.Style.FILL_AND_STROKE
        block()
        p.style = Paint.Style.STROKE
    }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        c.save()
        c.translate((width - s) / 2f, (height - s) / 2f)
        c.scale(s / 24f, s / 24f)
        p.color = tint
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = 2f
        p.style = Paint.Style.STROKE
        when (kind) {
            ICON_PLAY -> filled { poly(c, true, 7.5f, 5f, 19f, 12f, 7.5f, 19f) }
            ICON_STOP -> filled { rr(c, 6.5f, 6.5f, 17.5f, 17.5f, 2f) }
            ICON_SEARCH -> {
                c.drawCircle(11f, 11f, 7f, p)
                line(c, 21f, 21f, 16.65f, 16.65f)
            }
            ICON_HOME -> poly(c, true, 3f, 10.5f, 12f, 3f, 21f, 10.5f, 21f, 20f, 15f, 20f, 15f, 14f, 9f, 14f, 9f, 20f, 3f, 20f)
            ICON_SETTINGS -> {
                line(c, 4f, 6f, 20f, 6f); line(c, 4f, 12f, 20f, 12f); line(c, 4f, 18f, 20f, 18f)
                filled { c.drawCircle(15f, 6f, 1.8f, p); c.drawCircle(8f, 12f, 1.8f, p); c.drawCircle(14f, 18f, 1.8f, p) }
            }
            ICON_MIC, ICON_MIC_OFF -> {
                rr(c, 9f, 2f, 15f, 15f, 3f)
                arc(c, 12f, 12f, 7f, 0f, 180f)
                line(c, 19f, 10f, 19f, 12f)
                line(c, 5f, 10f, 5f, 12f)
                line(c, 12f, 19f, 12f, 22f)
                if (kind == ICON_MIC_OFF) line(c, 3f, 3f, 21f, 21f)
            }
            ICON_QR -> {
                rr(c, 3f, 3f, 10f, 10f, 1f)
                rr(c, 14f, 3f, 21f, 10f, 1f)
                rr(c, 3f, 14f, 10f, 21f, 1f)
                filled {
                    rr(c, 14f, 14f, 16.5f, 16.5f, 0.5f)
                    rr(c, 18.5f, 18.5f, 21f, 21f, 0.5f)
                    c.drawCircle(20f, 15f, 0.6f, p)
                    c.drawCircle(15f, 20f, 0.6f, p)
                }
            }
            ICON_SCAN -> {
                poly(c, false, 3f, 8f, 3f, 3f, 8f, 3f)
                poly(c, false, 16f, 3f, 21f, 3f, 21f, 8f)
                poly(c, false, 21f, 16f, 21f, 21f, 16f, 21f)
                poly(c, false, 8f, 21f, 3f, 21f, 3f, 16f)
                line(c, 7f, 12f, 17f, 12f)
            }
            ICON_HEADPHONES -> {
                arc(c, 12f, 13f, 9f, 180f, 180f)
                line(c, 3f, 13f, 3f, 15f)
                line(c, 21f, 13f, 21f, 15f)
                rr(c, 3f, 14f, 8f, 21f, 2f)
                rr(c, 16f, 14f, 21f, 21f, 2f)
            }
            ICON_NEARBY -> {
                filled { c.drawCircle(12f, 12f, 1.6f, p) }
                arc(c, 12f, 12f, 5.5f, -45f, 90f); arc(c, 12f, 12f, 5.5f, 135f, 90f)
                arc(c, 12f, 12f, 9.5f, -45f, 90f); arc(c, 12f, 12f, 9.5f, 135f, 90f)
            }
            ICON_BACK -> poly(c, false, 15f, 18f, 9f, 12f, 15f, 6f)
            ICON_CHEVRON -> poly(c, false, 9f, 18f, 15f, 12f, 9f, 6f)
            ICON_MAIL -> {
                rr(c, 2f, 4f, 22f, 20f, 2f)
                poly(c, false, 22f, 7f, 12f, 13f, 2f, 7f)
            }
            ICON_FILE -> {
                poly(c, true, 4f, 2f, 14f, 2f, 20f, 8f, 20f, 22f, 4f, 22f)
                poly(c, false, 14f, 2f, 14f, 8f, 20f, 8f)
            }
            ICON_SHARE -> {
                c.drawCircle(18f, 5f, 3f, p); c.drawCircle(6f, 12f, 3f, p); c.drawCircle(18f, 19f, 3f, p)
                line(c, 8.59f, 13.51f, 15.42f, 17.49f)
                line(c, 15.41f, 6.51f, 8.59f, 10.49f)
            }
            ICON_TRASH -> {
                line(c, 3f, 6f, 21f, 6f)
                poly(c, false, 5f, 6f, 6f, 21f, 18f, 21f, 19f, 6f)
                poly(c, false, 9f, 6f, 9f, 3f, 15f, 3f, 15f, 6f)
            }
            ICON_LINK -> {
                c.save()
                c.rotate(-45f, 12f, 12f)
                rr(c, 1.5f, 8.5f, 13f, 15.5f, 3.5f)
                rr(c, 11f, 8.5f, 22.5f, 15.5f, 3.5f)
                c.restore()
            }
            ICON_USER -> {
                c.drawCircle(12f, 8f, 4f, p)
                arc(c, 12f, 21f, 8f, 180f, 180f)
            }
            ICON_BAN -> {
                c.drawCircle(12f, 12f, 10f, p)
                line(c, 4.93f, 4.93f, 19.07f, 19.07f)
            }
            ICON_FILTER -> poly(c, true, 22f, 3f, 2f, 3f, 10f, 12.46f, 10f, 19f, 14f, 21f, 14f, 12.46f)
            ICON_BLUETOOTH -> poly(c, false, 7f, 7f, 17f, 17f, 12f, 22f, 12f, 2f, 17f, 7f, 7f, 17f)
            ICON_EYE -> {
                path.reset()
                path.moveTo(2f, 12f)
                path.quadTo(12f, 0.5f, 22f, 12f)
                path.quadTo(12f, 23.5f, 2f, 12f)
                path.close()
                c.drawPath(path, p)
                c.drawCircle(12f, 12f, 3f, p)
            }
            ICON_LOG -> {
                line(c, 4f, 6f, 20f, 6f)
                line(c, 4f, 12f, 14f, 12f)
                line(c, 4f, 18f, 17f, 18f)
            }
        }
        c.restore()
    }
}

// Seven sound bars under the headphones; they move while audio is arriving
private class WaveView(ctx: Context, color: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val base = floatArrayOf(0.33f, 0.66f, 1f, 0.58f, 0.83f, 0.42f, 0.25f)
    private val r = RectF()
    var phase = 0f
        set(v) { field = v; invalidate() }
    var active = false
        set(v) { field = v; invalidate() }

    override fun onDraw(c: Canvas) {
        val n = base.size
        val barW = width / (n * 2f - 1f)
        if (barW <= 0f) return
        for (i in 0 until n) {
            val k = if (active) 0.55f + 0.45f * abs(sin(phase * 2f * PI.toFloat() + i * 0.9f)) else 0.35f
            val h = maxOf(barW, height * base[i] * k)
            val x = i * 2f * barW
            r.set(x, (height - h) / 2f, x + barW, (height + h) / 2f)
            c.drawRoundRect(r, barW / 2f, barW / 2f, p)
        }
    }
}

// On / off switch for the settings rows
private class SwitchView(
    ctx: Context, private val onTrack: Int, private val offTrack: Int,
    private val onKnob: Int, private val offKnob: Int
) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    var on = false
        set(v) { field = v; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        p.color = if (on) onTrack else offTrack
        r.set(0f, 0f, w, h)
        c.drawRoundRect(r, h / 2f, h / 2f, p)
        val pad = h * 0.11f
        val kr = h / 2f - pad
        p.color = if (on) onKnob else offKnob
        c.drawCircle(if (on) w - pad - kr else pad + kr, h / 2f, kr, p)
    }
}
