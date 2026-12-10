package com.example.multilinked

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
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
import android.view.Gravity
import android.view.View
import android.view.Window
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
 * SCREENS: Home (speak/listen slider, start + search bar, QR buttons, Sources and Recipients lists),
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
    private class BleState { var gotInfo = false; var sentAccept = false; var gotAccept = false; var name = "" }
    private val bleStates = HashMap<String, BleState>()        // BLE links that are connected but not yet fully linked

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
    private val requestDialogs = HashMap<String, AlertDialog>()
    private val manualWaitMs = 30_000L
    private val lastTry = HashMap<String, Long>()             // endpointId -> when a search last tried it
    private val retryMs = 4_000L

    // packet types
    private val tAudio = 1
    private val tPrune = 2
    private val tGraft = 3
    private val tHello = 4                                    // "my group is X" (sent right after linking)
    private val tGroup = 5                                    // "the group is now X" (passed through the tree)
    private val tInfo = 6                                     // BLE links only: "id|group|name" (replaces the Nearby advertisement)
    private val tAccept = 7                                   // BLE links only: "I accept this link" (replaces Nearby's accept step)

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

    // colours (light theme)
    private val cBg = Color.parseColor("#F5F7FB")
    private val cWhite = Color.WHITE
    private val cText = Color.parseColor("#0F1B33")
    private val cMuted = Color.parseColor("#64748B")
    private val cBorder = Color.parseColor("#E2E8F0")
    private val cAccent = Color.parseColor("#2563EB")
    private val cAccentSoft = Color.parseColor("#E8F0FE")
    private val cTrack = Color.parseColor("#E9EDF4")        // segmented control track, neutral chips
    private val cField = Color.parseColor("#F8FAFC")        // text field fill
    private val cDanger = Color.parseColor("#DC2626")
    private val cSuccess = Color.parseColor("#16A34A")
    private val cWarn = Color.parseColor("#D97706")
    private val cInactive = Color.parseColor("#A3AEC2")

    // views
    private lateinit var appView: LinearLayout
    private lateinit var homePage: ScrollView
    private lateinit var settingsPage: ScrollView
    private lateinit var logPanel: LinearLayout
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var speakHalf: TextView
    private lateinit var listenHalf: TextView
    private lateinit var sliderBox: LinearLayout
    private lateinit var startCircle: FrameLayout
    private lateinit var startIcon: IconView
    private lateinit var startCaption: TextView
    private lateinit var searchCircle: FrameLayout
    private lateinit var searchIcon: IconView
    private lateinit var searchCaption: TextView
    private lateinit var micGroup: LinearLayout
    private lateinit var micCircle: FrameLayout
    private lateinit var micIcon: IconView
    private lateinit var micCaption: TextView
    private lateinit var centerText: TextView
    private lateinit var statusView: TextView
    private lateinit var eventView: TextView
    private lateinit var sourcesBox: LinearLayout
    private lateinit var recipientsBox: LinearLayout
    private lateinit var nameInput: EditText
    private lateinit var blockedInput: EditText
    private lateinit var allowedInput: EditText
    private lateinit var navHome: NavItem
    private lateinit var navNearby: NavItem
    private lateinit var devicesPage: ScrollView
    private lateinit var devicesBox: LinearLayout
    private lateinit var devicesCount: TextView
    private lateinit var nameChip: TextView
    private var devicesShown = false
    private var devicesDrawn = ""                             // what the list shows now, to avoid needless redraws
    private lateinit var navSettings: NavItem
    private lateinit var statusDot: View
    private lateinit var sourcesCount: TextView
    private lateinit var recipientsCount: TextView
    private var settingsShown = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------- small UI helpers ----------

    private val fontMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private fun rounded(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun circle(fill: Int): GradientDrawable =
        GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill) }

    // touch feedback on top of any rounded background
    private fun ripple(content: GradientDrawable, radiusDp: Int): Drawable {
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(radiusDp).toFloat() }
        return RippleDrawable(ColorStateList.valueOf(0x22000000), content, mask)
    }

    private fun rippleOval(content: GradientDrawable): Drawable {
        val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        return RippleDrawable(ColorStateList.valueOf(0x33000000), content, mask)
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
        tv(text, sp, color).apply { typeface = Typeface.create("sans-serif", Typeface.BOLD) }

    private fun lp(w: Int, h: Int, top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h).apply { topMargin = dp(top); bottomMargin = dp(bottom) }

    private fun circleButton(sizeDp: Int, kind: Int): Pair<FrameLayout, IconView> {
        val icon = IconView(this, kind, Color.WHITE)
        val fl = FrameLayout(this)
        fl.elevation = dp(3).toFloat()
        fl.addView(icon, FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp)))
        return Pair(fl, icon)
    }

    private fun styledButton(text: String, fill: Int, textColor: Int): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(textColor)
            typeface = fontMedium
            background = ripple(rounded(fill, 14), 14)
            stateListAnimator = null
            minHeight = dp(48)
            minimumHeight = dp(48)
            minWidth = 0
            minimumWidth = 0
            textSize = 15f
        }

    private fun styledEdit(text: String, hint: String): EditText =
        EditText(this).apply {
            setText(text)
            this.hint = hint
            setHintTextColor(cInactive)
            setSingleLine()
            textSize = 15f
            setTextColor(cText)
            background = rounded(cField, 12, cBorder, 1)
            minHeight = dp(48)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

    private fun row(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for (v in views) addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            leftMargin = dp(4); rightMargin = dp(4)
        })
    }

    // white rounded surface used by every card and settings group
    private fun surface(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(cWhite, 20, cBorder, 1)
        elevation = dp(1).toFloat()
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    // logo + title (+ optional subtitle) at the top of a page
    private fun pageHeader(title: String, subtitle: String, withLogo: Boolean): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (withLogo) {
            val logo = ImageView(this).apply {
                setImageResource(R.drawable.ic_logo)
                contentDescription = "Multilinked logo"
            }
            r.addView(logo, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) })
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(heading(title, 22f, cText))
        if (subtitle.isNotEmpty()) texts.addView(tv(subtitle, 13f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 1))
        r.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        return r
    }

    // A titled card with an item counter: the two device lists use the identical card
    private fun makeCard(title: String, subtitle: String): Triple<LinearLayout, LinearLayout, TextView> {
        val card = surface().apply { minimumHeight = dp(120) }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(heading(title, 16f, cText))
        texts.addView(tv(subtitle, 12f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        head.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val count = tv("0", 12f, cAccent, true).apply {
            gravity = Gravity.CENTER
            background = rounded(cAccentSoft, 12)
            setPadding(dp(10), dp(3), dp(10), dp(3))
        }
        head.addView(count, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(head)
        card.addView(box, lp(MATCH_PARENT, WRAP_CONTENT, top = 12))
        return Triple(card, box, count)
    }

    // label + input + helper text inside a settings group
    private fun addField(parent: LinearLayout, label: String, input: EditText, helper: String, first: Boolean) {
        parent.addView(tv(label, 14f, cText, true), lp(WRAP_CONTENT, WRAP_CONTENT, top = if (first) 0 else 18))
        parent.addView(input, lp(MATCH_PARENT, WRAP_CONTENT, top = 8))
        parent.addView(tv(helper, 12f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 6))
    }

    // one bottom-navigation entry: icon on a pill, label underneath
    private class NavItem(
        val cell: LinearLayout, val pill: FrameLayout, val icon: IconView,
        val label: TextView, val kind: Int
    )

    private fun navItem(kind: Int, label: String, onClick: () -> Unit): NavItem {
        val icon = IconView(this, kind, cMuted)
        val pill = FrameLayout(this)
        pill.addView(icon, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
        val text = tv(label, 11f, cMuted, true).apply { gravity = Gravity.CENTER }
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
            contentDescription = label
            setOnClickListener { onClick() }
        }
        cell.addView(pill, LinearLayout.LayoutParams(dp(60), dp(30)))
        cell.addView(text, lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        return NavItem(cell, pill, icon, text, kind)
    }

    private fun paintNav(item: NavItem, active: Boolean) {
        item.pill.background = if (active) rounded(cAccentSoft, 15) else null
        item.icon.set(item.kind, if (active) cAccent else cMuted)
        item.label.setTextColor(if (active) cAccent else cMuted)
    }

    // status bar matches the page, navigation bar matches the bottom menu
    private fun styleSystemBars() {
        window.statusBarColor = cBg
        window.navigationBarColor = cWhite
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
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
        loadSettings()
        bleEnabled = prefs.getBoolean("ble", true)
        visibleToOthers = prefs.getBoolean("visible", true)
        buildUi()
        loadPreviousLog()
        log("App opened. ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), Google Play services ${playServicesVersion()}, device id $myId. Build: design v2 (group links + tree routing + iPhone BLE link ${if (bleEnabled) "ON" else "OFF"})")
        refreshButtons()
    }

    private fun buildUi() {
        styleSystemBars()

        // ===== home page =====
        val homeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val header = pageHeader("multilinked", "Offline live voice relay", true) as LinearLayout
        nameChip = tv(savedName, 12f, cAccent, true).apply {
            background = ripple(rounded(cAccentSoft, 12), 12)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            maxWidth = dp(110)
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { showPage(PAGE_SETTINGS) }
        }
        header.addView(nameChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        homeCol.addView(header)

        // speak / listen segmented control: the active segment is a raised white pill on a soft track
        speakHalf = tv("Speak", 15f, cMuted, true).apply {
            gravity = Gravity.CENTER; setPadding(dp(8), dp(12), dp(8), dp(12))
            setOnClickListener { setRole(true) }
        }
        listenHalf = tv("Listen", 15f, cMuted, true).apply {
            gravity = Gravity.CENTER; setPadding(dp(8), dp(12), dp(8), dp(12))
            setOnClickListener { setRole(false) }
        }
        sliderBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(cTrack, 16)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        sliderBox.addView(speakHalf, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(2) })
        sliderBox.addView(listenHalf, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(2) })
        homeCol.addView(sliderBox, lp(MATCH_PARENT, WRAP_CONTENT, top = 22))

        // session bar: [start circle] [centre: status text or mic button] [search circle]
        val (startFl, startIc) = circleButton(48, ICON_PLAY)
        startCircle = startFl; startIcon = startIc
        startCircle.contentDescription = "Start or stop the session"
        startCircle.setOnClickListener { if (running) stopSession() else { afterStart = null; requestPermsThenStart() } }
        startCaption = tv("Start", 12f, cAccent, true).apply { gravity = Gravity.CENTER }
        val startGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(startCircle, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(startCaption, lp(WRAP_CONTENT, WRAP_CONTENT, top = 6))
        }

        val (searchFl, searchIc) = circleButton(48, ICON_SEARCH)
        searchCircle = searchFl; searchIcon = searchIc
        searchCircle.contentDescription = "Search for nearby devices"
        searchCircle.setOnClickListener { if (searching) stopSearch("stopped by you") else startSearch() }
        searchCaption = tv("Search", 12f, cMuted, true).apply { gravity = Gravity.CENTER }
        val searchGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(searchCircle, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(searchCaption, lp(WRAP_CONTENT, WRAP_CONTENT, top = 6))
        }

        val (micFl, micIc) = circleButton(48, ICON_MIC_OFF)
        micCircle = micFl; micIcon = micIc
        micCircle.contentDescription = "Go live or mute the microphone"
        micCircle.setOnClickListener { if (broadcasting) stopBroadcast() else startBroadcast() }
        micCaption = tv("Mic", 12f, cMuted, true).apply { gravity = Gravity.CENTER }
        micGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(micCircle, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(micCaption, lp(WRAP_CONTENT, WRAP_CONTENT, top = 6))
        }
        centerText = tv("Tap start", 15f, cMuted, true).apply { gravity = Gravity.CENTER }
        val center = FrameLayout(this)
        center.addView(centerText, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        center.addView(micGroup, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        val bar = surface().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cWhite, 28, cBorder, 1)
            elevation = dp(2).toFloat()
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }
        bar.addView(startGroup, LinearLayout.LayoutParams(dp(72), WRAP_CONTENT))
        bar.addView(center, LinearLayout.LayoutParams(0, dp(72), 1f))
        bar.addView(searchGroup, LinearLayout.LayoutParams(dp(72), WRAP_CONTENT))
        homeCol.addView(bar, lp(MATCH_PARENT, WRAP_CONTENT, top = 14))

        // link by QR code: show mine, or scan someone else's
        homeCol.addView(row(
            qrButton(ICON_QR, "My code") { showMyCode() },
            qrButton(ICON_SCAN, "Scan code") { openScanner() }
        ), lp(MATCH_PARENT, WRAP_CONTENT, top = 10))

        // status chip (dot + one line) and the latest event underneath
        statusDot = View(this).apply { background = circle(cInactive) }
        statusView = tv("Not running", 12f, cMuted, true).apply { gravity = Gravity.CENTER }
        val statusChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cWhite, 16, cBorder, 1)
            setPadding(dp(12), dp(7), dp(14), dp(7))
        }
        statusChip.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(8) })
        statusChip.addView(statusView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val statusWrap = LinearLayout(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
        statusWrap.addView(statusChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        homeCol.addView(statusWrap, lp(MATCH_PARENT, WRAP_CONTENT, top = 14))

        eventView = tv("", 12f, cMuted).apply { gravity = Gravity.CENTER }
        homeCol.addView(eventView, lp(MATCH_PARENT, WRAP_CONTENT, top = 8))

        // two identical cards: where audio comes from, and who gets it from this phone
        val (srcCard, srcBox, srcCount) = makeCard("Sources", "Where your audio comes from")
        val (recCard, recBox, recCount) = makeCard("Recipients", "Phones listening through you")
        sourcesBox = srcBox; recipientsBox = recBox
        sourcesCount = srcCount; recipientsCount = recCount
        homeCol.addView(srcCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 18))
        homeCol.addView(recCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 12))

        homePage = ScrollView(this).apply { addView(homeCol); isVerticalScrollBarEnabled = false }

        // ===== nearby devices page =====
        val dCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        dCol.addView(pageHeader("Nearby", "Phones with Multilinked open", false))
        val (devCard, devBox, devCount) = makeCard("Devices", "Ask one to connect")
        devicesBox = devBox; devicesCount = devCount
        dCol.addView(devCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 20))
        dCol.addView(tv("iPhones appear here only while they are searching.", 12f, cMuted).apply { gravity = Gravity.CENTER },
            lp(MATCH_PARENT, WRAP_CONTENT, top = 12))
        devicesPage = ScrollView(this).apply { addView(dCol); visibility = View.GONE; isVerticalScrollBarEnabled = false }

        // ===== settings page =====
        val sCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        sCol.addView(pageHeader("Settings", "Changes apply the next time you start a session", false))

        val profileCard = surface()
        nameInput = styledEdit(savedName, "Your name")
        addField(profileCard, "Your name", nameInput,
            "This is what other phones see. A random 3-letter name was picked for you.", true)
        sCol.addView(profileCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 20))

        val linkCard = surface()
        blockedInput = styledEdit(prefs.getString("blocked", "") ?: "", "e.g. KIM, TEO")
        addField(linkCard, "Never connect to these names", blockedInput,
            "Separate names with commas. Blocking a name blocks every phone using it.", true)
        allowedInput = styledEdit(prefs.getString("allowed", "") ?: "", "Empty = anyone")
        addField(linkCard, "Only link with (for testing)", allowedInput,
            "If you fill this in, this phone links only with these names. Handy for building a chain in one room.", false)
        sCol.addView(linkCard, lp(MATCH_PARENT, WRAP_CONTENT, top = 14))

        val bleBtn = styledButton("", cAccentSoft, cAccent)
        fun paintBle() { bleBtn.text = if (bleEnabled) "iPhone support (Bluetooth LE): ON" else "iPhone support (Bluetooth LE): OFF" }
        paintBle()
        bleBtn.setOnClickListener {
            bleEnabled = !bleEnabled
            prefs.edit().putBoolean("ble", bleEnabled).apply()
            paintBle()
            Toast.makeText(this, "Applies the next time you search. Android-to-Android links are not affected.", Toast.LENGTH_LONG).show()
        }
        sCol.addView(bleBtn, lp(MATCH_PARENT, WRAP_CONTENT, top = 14))

        val visibleBtn = styledButton("", cAccentSoft, cAccent)
        fun paintVisible() { visibleBtn.text = if (visibleToOthers) "Visible to nearby phones: ON" else "Visible to nearby phones: OFF" }
        paintVisible()
        visibleBtn.setOnClickListener {
            visibleToOthers = !visibleToOthers
            prefs.edit().putBoolean("visible", visibleToOthers).apply()
            paintVisible()
            syncRadios()
        }
        sCol.addView(visibleBtn, lp(MATCH_PARENT, WRAP_CONTENT, top = 10))

        val saveBtn = styledButton("Save settings", cAccent, Color.WHITE)
        saveBtn.setOnClickListener {
            saveSettings()
            loadRules()
            nameChip.text = savedName
            syncRadios()
            Toast.makeText(this, "Saved. Name lists apply the next time you start a session.", Toast.LENGTH_LONG).show()
        }
        sCol.addView(saveBtn, lp(MATCH_PARENT, WRAP_CONTENT, top = 20))

        val logsBtn = styledButton("Show logs", cAccentSoft, cAccent)
        logsBtn.setOnClickListener { showLogs(true) }
        sCol.addView(logsBtn, lp(MATCH_PARENT, WRAP_CONTENT, top = 10))

        // about
        val about = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        about.addView(ImageView(this).apply { setImageResource(R.drawable.ic_logo) },
            LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(10) })
        val aboutText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        aboutText.addView(tv("Multilinked", 13f, cText, true))
        val ver = appVersion()
        aboutText.addView(tv(if (ver.isEmpty()) "Offline live voice relay" else "Version $ver  ·  Offline live voice relay", 12f, cMuted))
        about.addView(aboutText)
        val aboutWrap = LinearLayout(this).apply { gravity = Gravity.CENTER }
        aboutWrap.addView(about)
        sCol.addView(aboutWrap, lp(MATCH_PARENT, WRAP_CONTENT, top = 28))

        settingsPage = ScrollView(this).apply { addView(sCol); visibility = View.GONE; isVerticalScrollBarEnabled = false }

        // ===== bottom navigation: home, nearby and settings =====
        navHome = navItem(ICON_HOME, "Home") { showPage(PAGE_HOME) }
        navNearby = navItem(ICON_SEARCH, "Nearby") { showPage(PAGE_NEARBY) }
        navSettings = navItem(ICON_SETTINGS, "Settings") { showPage(PAGE_SETTINGS) }
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(cWhite)
        }
        navRow.addView(navHome.cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        navRow.addView(navNearby.cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        navRow.addView(navSettings.cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val divider = View(this).apply { setBackgroundColor(cBorder) }
        val nav = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        nav.addView(divider, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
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
            setPadding(dp(16), dp(16), dp(16), dp(16))
            visibility = View.GONE
        }
        val backBtn = styledButton("Back", cAccentSoft, cAccent).apply { setOnClickListener { showLogs(false) } }
        val clearBtn = styledButton("Clear", cAccentSoft, cAccent).apply {
            setOnClickListener {
                logLines.clear()
                try { logFile.writeText("") } catch (_: Exception) {}
                logText.text = ""
            }
        }
        val emailBtn = styledButton("Email", cAccent, Color.WHITE).apply { setOnClickListener { emailLog() } }
        val fileBtn = styledButton("File", cAccentSoft, cAccent).apply { setOnClickListener { shareLogFile() } }
        val textBtn = styledButton("Text", cAccentSoft, cAccent).apply { setOnClickListener { shareLog() } }
        logText = TextView(this).apply {
            textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(cText); setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply { addView(logText) }
        val logCard = surface().apply { setPadding(dp(12), dp(12), dp(12), dp(12)) }
        logCard.addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val logTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logTop.addView(heading("Logs", 22f, cText), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        logPanel.addView(logTop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        logPanel.addView(row(backBtn, clearBtn), lp(MATCH_PARENT, WRAP_CONTENT, top = 14))
        logPanel.addView(row(emailBtn, fileBtn, textBtn), lp(MATCH_PARENT, WRAP_CONTENT, top = 8))
        logPanel.addView(logCard, lp(MATCH_PARENT, 0, top = 14).apply { weight = 1f })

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
        handler.removeCallbacks(devicesTick)
        if (devicesShown) loadRules()
        syncRadios()
        if (devicesShown) { devicesDrawn = ""; devicesTick.run() }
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
    }

    override fun onStop() {
        foreground = false
        handler.removeCallbacks(devicesTick)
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

    private fun styleSegment(v: TextView, active: Boolean) {
        v.background = if (active) rounded(cWhite, 12) else null
        v.elevation = if (active) dp(2).toFloat() else 0f
        v.setTextColor(if (active) cText else cMuted)
    }

    private fun refreshStatusDot() {
        if (!::statusDot.isInitialized) return
        val c = when {
            !running -> cInactive
            neighbors.isNotEmpty() -> cSuccess
            searching -> cWarn
            else -> cAccent
        }
        statusDot.background = circle(c)
    }

    private fun refreshButtons() {
        if (!::startCircle.isInitialized) return
        // segmented control: the active segment is raised, the other one stays flat
        styleSegment(speakHalf, isSpeaker)
        styleSegment(listenHalf, !isSpeaker)
        sliderBox.alpha = if (running) 0.65f else 1f

        // start / stop
        startCircle.background = rippleOval(circle(if (running) cDanger else cAccent))
        startIcon.set(if (running) ICON_STOP else ICON_PLAY, Color.WHITE)
        startCaption.text = if (running) "Stop" else "Start"
        startCaption.setTextColor(if (running) cDanger else cAccent)

        // search
        searchCircle.isEnabled = running
        searchCircle.alpha = if (running) 1f else 0.4f
        searchCircle.background = rippleOval(circle(if (searching) cAccent else cAccentSoft))
        searchIcon.set(ICON_SEARCH, if (searching) Color.WHITE else cAccent)
        searchCaption.text = if (searching) "Searching" else "Search"
        searchCaption.setTextColor(if (searching) cAccent else cMuted)

        // centre of the bar: mic button when speaking, a short note when listening
        micGroup.visibility = if (isSpeaker) View.VISIBLE else View.GONE
        centerText.visibility = if (isSpeaker) View.GONE else View.VISIBLE
        centerText.text = if (running) "Listening" else "Tap start"
        centerText.setTextColor(if (running) cText else cMuted)
        micCircle.isEnabled = running && isSpeaker
        micCircle.alpha = if (running) 1f else 0.4f
        micCircle.background = rippleOval(circle(if (broadcasting) cDanger else cAccentSoft))
        micIcon.set(if (broadcasting) ICON_MIC else ICON_MIC_OFF, if (broadcasting) Color.WHITE else cAccent)
        micCaption.text = when { !running -> "Mic"; broadcasting -> "Live"; else -> "Go live" }
        micCaption.setTextColor(if (broadcasting) cDanger else if (running) cAccent else cMuted)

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

    // friendly empty state, centred inside a card
    private fun note(text: String): TextView =
        tv(text, 13f, cMuted).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(14), dp(8), dp(14)) }

    // one device: initial avatar, name + id, and a small role chip
    private fun deviceRow(ep: String, active: Boolean, role: String): View {
        val name = neighbors[ep] ?: "?"
        val rowView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cBg, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val avatar = TextView(this).apply {
            this.text = name.trim().take(1).uppercase(Locale.getDefault()).ifEmpty { "?" }
            gravity = Gravity.CENTER
            textSize = 15f
            typeface = fontMedium
            setTextColor(if (active) cAccent else cMuted)
            background = circle(if (active) cAccentSoft else cTrack)
        }
        rowView.addView(avatar, LinearLayout.LayoutParams(dp(34), dp(34)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(tv(name, 15f, if (active) cText else cMuted, true))
        val id = idOf[ep] ?: ""
        if (id.isNotEmpty()) texts.addView(tv(id, 11f, cMuted))
        rowView.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        val chip = tv(role, 11f, if (active) cAccent else cMuted, true).apply {
            background = rounded(if (active) cAccentSoft else cTrack, 10)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        rowView.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        rowView.layoutParams = lp(MATCH_PARENT, WRAP_CONTENT, bottom = 8)
        return rowView
    }

    // Sources: where this phone's audio comes from. Recipients: phones that get audio through it.
    private fun refreshLists() {
        if (!::sourcesBox.isInitialized) return
        sourcesBox.removeAllViews()
        recipientsBox.removeAllViews()
        if (!running) {
            sourcesBox.addView(note("Start a session to see devices."))
            recipientsBox.addView(note("Start a session to see devices."))
            sourcesCount.text = "0"
            recipientsCount.text = "0"
            return
        }
        val st = currentStream()
        var srcN = 0
        var recN = 0

        // Sources
        if (isSpeaker) {
            sourcesBox.addView(note("You are the speaker."))
        } else if (st != null) {
            val p = st.parent
            if (p != null && neighbors.containsKey(p)) {
                sourcesBox.addView(deviceRow(p, true, "Source"))
                srcN = 1
            } else sourcesBox.addView(note("Choosing a source..."))
        } else {
            sourcesBox.addView(note("Waiting for a speaker."))
        }

        // Recipients
        if (neighbors.isEmpty()) {
            recipientsBox.addView(note("No linked devices yet. Press search on both phones."))
        } else if (st != null) {
            val rec = neighbors.keys.filter { it != st.parent && !st.pruned.contains(it) }
            if (rec.isEmpty()) recipientsBox.addView(note("Nobody is listening through you."))
            for (ep in rec) recipientsBox.addView(deviceRow(ep, true, "Listening"))
            recN = rec.size
        } else {
            recipientsBox.addView(note("Linked devices. Their roles show once audio starts."))
            for (ep in neighbors.keys) recipientsBox.addView(deviceRow(ep, false, "Linked"))
            recN = neighbors.size
        }
        sourcesCount.text = srcN.toString()
        recipientsCount.text = recN.toString()
    }

    // ---------- logging ----------

    private fun log(msg: String) {
        val line = "${timeFmt.format(Date())} $msg"
        logLines.add(line)
        if (logLines.size > 4000) logLines.removeAt(0)
        try { logFile.appendText(line + "\n") } catch (_: Exception) {}
        if (logVisible) {
            logText.append(line + "\n")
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
            logText.text = logLines.joinToString("\n") + "\n"
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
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
        bleStates.clear()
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
                        if (advertised == wantAdv) advertised = null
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
                        discovering = false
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
        refreshButtons()
        updateStatus()
    }

    private fun updateStatus() {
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
            groupAtConnect.remove(id)
            log("connection attempt with $lab never finished: cleared")
            requestDialogs.remove(id)?.dismiss()
            if (ble.isBle(id)) ble.disconnect(id)
            else if (manualRequests.remove(id)) { client.disconnectFromEndpoint(id); toast("$lab did not answer.") }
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

    private fun showQrDialog(text: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(cWhite, 24)
            setPadding(dp(24), dp(24), dp(24), dp(20))
        }
        box.addView(heading(myName, 18f, cText))
        box.addView(tv("Scan this with the other phone", 13f, cMuted), lp(WRAP_CONTENT, WRAP_CONTENT, top = 2))
        val image = ImageView(this).apply {
            setImageBitmap(qrBitmap(text, dp(240)))
            contentDescription = "QR code for linking to this phone"
        }
        box.addView(image, LinearLayout.LayoutParams(dp(240), dp(240)).apply { topMargin = dp(12) })
        val close = styledButton("Close", cAccentSoft, cAccent)
        box.addView(close, lp(MATCH_PARENT, WRAP_CONTENT, top = 14))

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(box)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        close.setOnClickListener { dialog.dismiss() }
        // closing the code by hand ends the search; stopSearch clears qrHosting before it dismisses
        dialog.setOnDismissListener { if (qrHosting) stopSearch("code closed") }
        qrDialog = dialog
        dialog.show()
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 1)
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val px = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) cText else Color.WHITE }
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

    private fun qrButton(kind: Int, label: String, onClick: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = ripple(rounded(cWhite, 14, cBorder, 1), 14)
            minimumHeight = dp(44)
            contentDescription = label
            setOnClickListener { onClick() }
            addView(IconView(context, kind, cAccent), LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) })
            addView(tv(label, 13f, cText, true))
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
            target != null || myId < adv.id -> {
                log("found $who: I start the connection")
                pending[endpointId] = adv.name
                pendingSince[endpointId] = SystemClock.elapsedRealtime()
                lastTry[endpointId] = SystemClock.elapsedRealtime()
                client.requestConnection(advName("s"), endpointId, connectionCallback)
                    .addOnFailureListener {
                        pending.remove(endpointId); pendingSince.remove(endpointId)
                        log("request to $who FAILED: ${describe(it)}")
                    }
            }
            else -> log("found $who: waiting for them to start the connection (they must be searching too)")
        }
    }

    private val retry = object : Runnable {
        override fun run() {
            if (!searching) return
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
            refreshDevices()
            considerLink(endpointId, adv)
        }

        override fun onEndpointLost(endpointId: String) {
            log("endpoint lost: ${label(endpointId)}")
            seen.remove(endpointId)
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
        val dialog = AlertDialog.Builder(this)
            .setTitle("${adv.name} wants to connect")
            .setMessage(if (running) "Link this phone with ${adv.name}?" else "This starts a session as $role and links with ${adv.name}.")
            .setCancelable(false)
            .setPositiveButton("Accept") { _, _ ->
                requestDialogs.remove(ep)
                if (pending.containsKey(ep)) inSession {
                    when {
                        adv.group == groupId -> rejectRequest(ep, adv.name, "same group as mine, would make a loop")
                        neighbors.size >= maxLinks -> rejectRequest(ep, adv.name, "I already have $maxLinks links")
                        else -> accept(ep, adv)
                    }
                }
            }
            .setNegativeButton("Decline") { _, _ ->
                requestDialogs.remove(ep)
                manualRequests.remove(ep)
                rejectRequest(ep, adv.name, "declined")
            }
            .create()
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
        devicesCount.text = list.size.toString()
        if (!canLook) {
            devicesBox.addView(note("Multilinked needs permission to see nearby phones."))
            val allow = styledButton("Allow access", cAccent, Color.WHITE)
            allow.setOnClickListener { requestPermissions(neededPermissions(), REQ_NEARBY) }
            devicesBox.addView(allow, lp(MATCH_PARENT, WRAP_CONTENT))
            return
        }
        if (list.isEmpty()) devicesBox.addView(note("Looking around... Open Multilinked on the other phone, with Bluetooth, Wi-Fi and Location on."))
        for (f in list) devicesBox.addView(foundRow(f))
    }

    private fun foundRow(f: Found): View {
        val rowView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cBg, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val avatar = tv(f.name.trim().take(1).uppercase(Locale.getDefault()).ifEmpty { "?" }, 15f, cAccent, true).apply {
            gravity = Gravity.CENTER
            background = circle(cAccentSoft)
        }
        rowView.addView(avatar, LinearLayout.LayoutParams(dp(34), dp(34)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(tv(f.name, 15f, cText, true))
        texts.addView(tv(f.detail, 11f, cMuted))
        rowView.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        val click = f.onClick
        val chip = tv(f.action, 12f, if (click != null) Color.WHITE else cMuted, true).apply {
            background = if (click != null) ripple(rounded(cAccent, 12), 12) else rounded(cTrack, 12)
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        if (click != null) chip.setOnClickListener { click() }
        rowView.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        rowView.layoutParams = lp(MATCH_PARENT, WRAP_CONTENT, bottom = 8)
        return rowView
    }

    // ---------- iPhone links over Bluetooth LE ----------
    // Nearby does a handshake (name/group check, both sides accept) before a link counts.
    // Over BLE the same handshake is done with two packets: INFO ("id|group|name") then ACCEPT.

    private val bleHost = object : BleLink.Host {
        override fun bleLog(msg: String) = log("BLE: $msg")

        // iPhones advertise "ML" + their device id; the Nearby screen picks this up on its next refresh
        override fun bleSeen(name: String?) {
            if (name != null && name.startsWith("ML") && name.length > 2)
                seenIphones[name.drop(2)] = SystemClock.elapsedRealtime()
        }

        override fun bleMayConnect(): Boolean =
            running && searching && neighbors.size + bleStates.size < maxLinks

        // after scanning an iPhone's code, skip iPhones that advertise another id
        override fun bleWants(name: String?): Boolean {
            val target = qrTarget ?: return true
            return name == null || !name.startsWith("ML") || name == "ML$target"
        }

        override fun bleUp(ep: String) {
            bleStates[ep] = BleState()
            pendingSince[ep] = SystemClock.elapsedRealtime()
            sendGroupControl(ep, tInfo, "$myId|$groupId|$myName")
        }

        override fun blePacket(ep: String, bytes: ByteArray) = dispatchPacket(ep, bytes)

        override fun bleClosed(ep: String) {
            bleStates.remove(ep)
            pending.remove(ep)
            pendingSince.remove(ep)
            connectionCallback.onDisconnected(ep)       // same clean-up as a dropped Nearby link
        }
    }

    private fun bleReject(ep: String, who: String, why: String) {
        log("BLE link with $who: REJECTED ($why)")
        ble.disconnect(ep)
    }

    private fun bleHandleInfo(ep: String, text: String) {
        val st = bleStates[ep] ?: return
        if (st.gotInfo) return
        val adv = parse(text)
        if (adv == null) { bleReject(ep, "\"$text\"", "unreadable info"); return }
        idOf[ep] = adv.id
        val who = "\"${adv.name}\"/${adv.id} (group ${adv.group}, iPhone)"
        val why = whyNotAllowed(adv.name)
        val target = qrTarget
        when {
            target != null && adv.id != target -> bleReject(ep, who, "not the scanned device")
            why != null -> bleReject(ep, who, why)
            adv.group == groupId -> bleReject(ep, who, "same group as mine, would make a loop")
            neighbors.size >= maxLinks -> bleReject(ep, who, "I already have $maxLinks links")
            neighbors.keys.any { it != ep && idOf[it] == adv.id } -> bleReject(ep, who, "already linked with that device")
            else -> {
                log("BLE link with $who initiated: accepting (my group $groupId)")
                st.gotInfo = true
                st.name = adv.name
                pending[ep] = adv.name
                groupAtConnect[ep] = groupId             // remembered before any hello can arrive
                sendRaw(ep, byteArrayOf(tAccept.toByte()))
                st.sentAccept = true
                bleMaybeFinish(ep)
            }
        }
    }

    private fun bleHandleAccept(ep: String) {
        val st = bleStates[ep] ?: return
        st.gotAccept = true
        bleMaybeFinish(ep)
    }

    private fun bleMaybeFinish(ep: String) {
        val st = bleStates[ep] ?: return
        if (!(st.gotInfo && st.sentAccept && st.gotAccept)) return
        bleStates.remove(ep)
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

    // One entry point for every incoming packet, whichever link (Nearby or BLE) it came from
    private fun dispatchPacket(endpointId: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        try {
            when (bytes[0].toInt() and 0xFF) {
                tAudio -> handleAudio(bytes, endpointId)
                tPrune, tGraft -> handleStreamControl(bytes, endpointId)
                tHello -> handleHello(endpointId, readText(bytes))
                tGroup -> handleGroup(endpointId, readText(bytes))
                tInfo -> bleHandleInfo(endpointId, readText(bytes))
                tAccept -> bleHandleAccept(endpointId)
            }
        } catch (e: Exception) {
            log("bad packet from ${label(endpointId)}: ${e.message}")
        }
    }

    private fun sendRaw(ep: String, bytes: ByteArray) {
        if (ble.isBle(ep)) ble.send(ep, bytes) else client.sendPayload(ep, Payload.fromBytes(bytes))
    }

    private fun disconnectEp(ep: String) {
        if (ble.isBle(ep)) ble.disconnect(ep) else client.disconnectFromEndpoint(ep)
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

// ---------- icons drawn in code (no image files needed) ----------

private const val PAGE_HOME = 0
private const val PAGE_NEARBY = 1
private const val PAGE_SETTINGS = 2
private const val REQ_NEARBY = 2          // permission request from the Nearby screen (1 = starting a session)

private const val ICON_PLAY = 0
private const val ICON_STOP = 1
private const val ICON_SEARCH = 2
private const val ICON_HOME = 3
private const val ICON_SETTINGS = 4
private const val ICON_MIC = 5
private const val ICON_MIC_OFF = 6
private const val ICON_QR = 7
private const val ICON_SCAN = 8

private class IconView(ctx: Context, private var kind: Int, private var tint: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    fun set(kind: Int, tint: Int) {
        this.kind = kind
        this.tint = tint
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        c.save()
        c.translate((width - s) / 2f, (height - s) / 2f)
        p.color = tint
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = s * 0.07f
        p.style = Paint.Style.STROKE
        when (kind) {
            ICON_PLAY -> {
                p.style = Paint.Style.FILL
                path.reset()
                path.moveTo(0.37f * s, 0.26f * s)
                path.lineTo(0.77f * s, 0.5f * s)
                path.lineTo(0.37f * s, 0.74f * s)
                path.close()
                c.drawPath(path, p)
            }
            ICON_STOP -> {
                p.style = Paint.Style.FILL
                c.drawRoundRect(RectF(0.3f * s, 0.3f * s, 0.7f * s, 0.7f * s), 0.06f * s, 0.06f * s, p)
            }
            ICON_SEARCH -> {
                c.drawCircle(0.44f * s, 0.44f * s, 0.21f * s, p)
                c.drawLine(0.6f * s, 0.6f * s, 0.78f * s, 0.78f * s, p)
            }
            ICON_HOME -> {
                path.reset()
                path.moveTo(0.14f * s, 0.5f * s)
                path.lineTo(0.5f * s, 0.18f * s)
                path.lineTo(0.86f * s, 0.5f * s)
                c.drawPath(path, p)
                path.reset()
                path.moveTo(0.24f * s, 0.44f * s)
                path.lineTo(0.24f * s, 0.82f * s)
                path.lineTo(0.76f * s, 0.82f * s)
                path.lineTo(0.76f * s, 0.44f * s)
                c.drawPath(path, p)
                path.reset()
                path.moveTo(0.43f * s, 0.82f * s)
                path.lineTo(0.43f * s, 0.62f * s)
                path.lineTo(0.57f * s, 0.62f * s)
                path.lineTo(0.57f * s, 0.82f * s)
                c.drawPath(path, p)
            }
            ICON_SETTINGS -> {
                // three sliders with round knobs
                val ys = floatArrayOf(0.27f, 0.5f, 0.73f)
                val ks = floatArrayOf(0.66f, 0.34f, 0.58f)
                for (i in 0..2) c.drawLine(0.16f * s, ys[i] * s, 0.84f * s, ys[i] * s, p)
                p.style = Paint.Style.FILL
                for (i in 0..2) c.drawCircle(ks[i] * s, ys[i] * s, 0.085f * s, p)
            }
            ICON_MIC, ICON_MIC_OFF -> {
                c.drawRoundRect(RectF(0.4f * s, 0.14f * s, 0.6f * s, 0.5f * s), 0.1f * s, 0.1f * s, p)
                c.drawArc(RectF(0.3f * s, 0.3f * s, 0.7f * s, 0.66f * s), 0f, 180f, false, p)
                c.drawLine(0.5f * s, 0.66f * s, 0.5f * s, 0.82f * s, p)
                c.drawLine(0.4f * s, 0.82f * s, 0.6f * s, 0.82f * s, p)
                if (kind == ICON_MIC_OFF) c.drawLine(0.22f * s, 0.2f * s, 0.78f * s, 0.8f * s, p)
            }
            ICON_QR -> {
                // three finder squares and a few data dots
                for ((x, y) in listOf(0.14f to 0.14f, 0.58f to 0.14f, 0.14f to 0.58f))
                    c.drawRoundRect(RectF(x * s, y * s, (x + 0.28f) * s, (y + 0.28f) * s), 0.05f * s, 0.05f * s, p)
                p.style = Paint.Style.FILL
                for ((x, y) in listOf(0.62f to 0.62f, 0.82f to 0.62f, 0.72f to 0.72f, 0.62f to 0.82f, 0.82f to 0.82f))
                    c.drawCircle(x * s, y * s, 0.055f * s, p)
            }
            ICON_SCAN -> {
                // viewfinder corners with a scan line
                for ((x, dx) in listOf(0.16f to 0.2f, 0.84f to -0.2f)) for ((y, dy) in listOf(0.16f to 0.2f, 0.84f to -0.2f)) {
                    c.drawLine(x * s, y * s, (x + dx) * s, y * s, p)
                    c.drawLine(x * s, y * s, x * s, (y + dy) * s, p)
                }
                c.drawLine(0.28f * s, 0.5f * s, 0.72f * s, 0.5f * s, p)
            }
        }
        c.restore()
    }
}
