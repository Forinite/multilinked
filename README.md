# Multilinked (Android proof of concept, live one-way voice)

One phone is the SPEAKER, the rest LISTEN, in near real time, relayed phone to phone.

1. Push this folder to GitHub; the workflow in .github/workflows builds the APK
   (Actions > latest run > Artifacts). Or open it in Android Studio and Run.
2. Phones need Google Play services, Bluetooth + Wi-Fi ON (no internet needed),
   Location ON, and the app kept open with the screen on (relay phones too).
3. app/debug.keystore must stay in the repo: it keeps every build signed with the
   same key so a new APK installs over the old app (no uninstall needed).

## Updating the app
Install the new APK over the old one. Every build gets a higher version number and is signed with the same
key, so phones (and Xender) offer it as an update. A build older than 21 Nov 2026 was signed with another
key and has to be uninstalled once.

## Using it
- "Start session" fixes the name, role and "only link with" list, and starts a search.
- "Search for devices" advertises and looks for new links. It stops at the first new link
  or after 30 s, and can be pressed again at any time without dropping existing links.
  Both phones that should link must be searching at the same time.
  A middle phone that needs two links has to search twice.
- "Show logs" opens a timestamped log (Share sends it as text, Clear empties it).

## Nearby screen (Android)
While the app is open, other phones can see it, whether or not it is searching. The Nearby tab lists them;
"Connect" sends a request that the other person accepts or declines. Accepting starts a session if none is
running. Turn "Visible to nearby phones" off in Settings to hide (searching still makes you findable).
iPhones are listed only while they are searching, and the iPhone app has no Nearby tab yet.
Update every Android phone together: older builds cannot read the new advertisement.

## Link by QR code
Tap "My code" on one phone and "Scan code" on the other. The two link directly, with no need to press Search.
A session starts automatically (with the Speak / Listen choice already selected) if none is running.
The code holds only the phone's temporary id and name. The same rules as a search still apply (blocked names,
"only link with", no loops, max 5 links). Works offline, between any mix of Android and iPhone.

## How phones find and link with each other (Android to Android)
A search now looks in three ways at once, so one weak radio no longer stops a link. The first one that works wins,
and everything after that (groups, tree routing, audio) is exactly as before. The ideas come from the Network app.

- **Nearby** (as before), with fixes: "already advertising / discovering" is no longer treated as a failure; a failed
  start is retried every 4 s during the search; the phone that is *not* the one that should start a link starts it
  itself after 8 s if nothing happened; a connection attempt that stalls is closed properly so the next try is not refused.
- **Wi-Fi / hotspot** (`WireLink.kt`): searching phones send a UDP beacon every 3 s and dial whoever they hear over TCP
  (port 47641, beacons on 47642). If the router or hotspot blocks broadcasts, a sweep of the local /24 finds the phone instead.
  Works on one router, or when one phone is the hotspot. No internet needed.
- **Bluetooth** (`WireLink.kt`): phones that linked before and paired phones are dialled first (no scan). Unpaired phones are
  found by a short scan after the first 8 s, but only if they are visible: Settings > "Bluetooth visibility" on that phone.

Same rules as before apply to all of them: both phones must be searching, blocked names, "only link with", no loops (same
group), max 5 links, QR codes. A phone reachable in two ways still gets one link. Settings > "Wi-Fi & Bluetooth links" turns
the two new ways off (Nearby then behaves as before, apart from the fixes above). iPhones still link over Bluetooth LE.
The log shows `LINKS ...` at the end of each search and "link with X is over Wi-Fi / Bluetooth / Nearby" for each link.

## Screens
- Home: a speak / listen switch (locked while a session runs), then one big round button. Before a
  session it starts one; in speak mode it is the mic (tap to go live, tap again to mute; it turns red
  with a LIVE tag); in listen mode it shows headphones and moving sound bars while audio arrives.
  Under it: the status line, four tiles (Stop, Search, My code, Scan) and the "Your chain" card:
  where this phone's audio comes from, you, and the phones that get audio through you. It lists
  direct neighbours only, and roles appear once audio starts (before that, linked phones are greyed out).
- Settings: your name (a random 3-letter name is picked on first launch), names to never connect to,
  an optional "only link with" list for testing, and Show logs. Changes apply the next time you start
  a session.
- Logs: Email opens an email already addressed to obefortune2@gmail.com with the log attached
  (you press send), File and Text share it any other way, Clear empties it.

## How links and audio work
- LINKS: every phone carries a group id (shown in the status line and logs). Two phones in the
  same group never link, because that link would close a loop. Linking two groups merges them
  (the smaller id wins). When a link drops, each side gets a fresh group id so the halves can
  rejoin later. A phone also refuses more than 5 links.
- AUDIO (tree routing): a broadcast is first sent to everyone for ~0.4 s. Each phone picks the
  neighbour that delivered it in the fewest hops as its PARENT and sends PRUNE ("don't send me
  this stream") to its other neighbours; it only forwards to neighbours that have not pruned it.
  If the parent link drops, or no new frames arrive for 0.8 s, the phone sends GRAFT ("send it to
  me again") and picks a parent again. Playback keeps a 3-frame (180 ms) cushion.
- Log screen buttons: Text (share as text), File (share the whole log as a file), Clear.

## Test the chain with 4 phones
| Phone | Name | Only link with | Role     |
|-------|------|----------------|----------|
| 1     | A    | B              | Speaker  |
| 2     | B    | A,C            | Listener |
| 3     | C    | B,D            | Listener |
| 4     | D    | C              | Listener |

## Branding and design
- Logo: three linked nodes, the first one wrapped in a broadcast ring (one speaker, voice relayed down the chain).
  Launcher icon is an adaptive vector icon (with a themed monochrome layer for Android 13+) in
  app/src/main/res/drawable (ic_launcher_*) and mipmap-anydpi-v26. The in-app logo is drawable/ic_logo.xml.
- Dark theme, designed in Penpot first. Background #0B0F17, accent mint #3DDC97 (links and actions),
  red #FF4D5E (live, stop, errors), amber #FFB547 (the phone your audio comes from).
  The colours live in the "colours" block at the top of MainActivity.kt; icons are drawn in code (IconView).
- The QR code and incoming connect requests open as panels that slide up from the bottom.

## iPhone support (new)

iPhones can now be part of the same chain as Android phones. **Nothing about Android-to-Android
linking changed**: those links still use Nearby Connections exactly as before.

Why a second link type: Google Nearby Connections does not exist on iOS, and Apple's own
peer-to-peer framework cannot talk to Android. So Android <-> iPhone links use Bluetooth LE, with the
same packets (hello, group, prune/graft, mu-law audio) split into BLE-sized fragments.

How it works
- An iPhone advertises a Multilinked BLE service and runs a small GATT server. An Android phone
  scans for it and connects as the BLE *central* (Android never advertises over BLE).
  Two iPhones link the same way; the one with the smaller device id connects.
- Because there is no Nearby handshake, BLE links do their own: both sides send `INFO`
  ("id|group|name"), run the same checks (blocked names, same group = loop, max 5 links), then send
  `ACCEPT`. After that, the normal HELLO / group / tree logic applies unchanged.
- Android code: `BleLink.kt` (new) plus small hooks in `MainActivity.kt` (`sendRaw`, `dispatchPacket`,
  `linkUp`, and the `ble*` handshake functions). Settings has an "iPhone support (Bluetooth LE)"
  switch; turn it OFF to get exactly the old behaviour.
- iOS code is in `ios/` (SwiftUI): `Transport.swift` (BLE), `Mesh.swift` (the same group/tree logic
  ported from Kotlin), `AudioIO.swift`, `Views.swift`.

Building the iOS app (needs a Mac with Xcode 15+ and an Apple ID)
1. `brew install xcodegen`, then in the `ios/` folder run `xcodegen generate`.
2. Open `ios/Multilinked.xcodeproj`, select the Multilinked target > Signing & Capabilities, pick your
   Team, and change the bundle identifier if Xcode asks.
3. Plug in an iPhone and press Run. Allow Bluetooth and Microphone when asked.
   (Bluetooth does not work in the iOS Simulator.)
The `build-ios` GitHub workflow only checks that the code compiles for the simulator (no signing).

Use on iPhone: keep the app open with the screen on (it does this automatically while a session is
running). Both phones must be searching at the same time, as on Android.

Known limits
- BLE is slower than Nearby. Audio is 64 kbit/s, which BLE can carry, but a link between an iPhone
  and a phone far away or with interference may drop frames more than Nearby does. Check the STATS
  lines in the log ("dropped", "missing").
- Search keeps running only while the app is in the foreground (iOS does not advertise names in the
  background).
- Android: searching now also scans BLE, which uses a little more battery during the 30 s search.
