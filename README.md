# Panel AllStar

A small AllStar / IAX2 client for one radio: the UNIPRO ZX (L809), Android 5.1.1 (API 22), 160×128 landscape
panel, d-pad and side keys, no touchscreen. Package `com.doug.panelallstar`.

One IAX2 registration plus one call, G.711 µ-law at 8 kHz in 20 ms frames, half duplex. Written from RFC 5456.
No Kotlin, no AndroidX, no native code. The debug APK is about 60 KB.

## Build and install

```sh
./gradlew assembleDebug            # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest   # frame/IE/µ-law/MD5 unit tests
adb -s da2ac5a install -r app/build/outputs/apk/debug/app-debug.apk
```

Needs JDK 17+ and an Android SDK with `platforms;android-34` and `build-tools;34.0.0`
(`local.properties` points at `~/Android/Sdk`). The app compiles against SDK 34 but has minSdk and targetSdk 22.

## Home screen

This radio's launcher (`com.android.launcher3`) hides every installed app: `isHideAllAp` is hardcoded to `true`.
So Panel AllStar registers as a home app instead. The first time you press Home after installing, choose
**Panel AllStar**, then **Always**. The radio then boots straight into it, and Home always returns to it.

That chooser is a system dialog. On this panel its list is cut short and its buttons show no focus, so
**Setup → Set as home** shows the d-pad steps and opens it. The main screen says "Not home app" until it is set.
The steps:

1. Center: the chooser opens.
2. If a list of apps shows, highlight Panel AllStar, press Center, then press Down 6 times. Skip this step if the
   dialog says "Use Panel AllStar" instead; there, Center would mean Just once.
3. Right, then Center. That is ALWAYS.

- **Setup → Radio settings** opens the radio's own settings app (Wi-Fi, Bluetooth, screen timeout…).
- **Setup → Stock launcher** opens the original home screen and clears Panel AllStar as the default. The next
  Home press asks again which home app to use.

## Side keys

Measured on the radio:

| Key | Reported as | Firmware function |
|---|---|---|
| Front, bottom left "people" | d-pad Left (scan 64, keycode 21) | none; Panel AllStar uses it for d-pad focus |
| Front, bottom right "people" | d-pad Right (scan 65, keycode 22) | none; Panel AllStar uses it for d-pad focus |
| Side, upper | `DTT_SOS` (scan 138, keycode 260) | On release the firmware broadcasts `unipro.zello.contacts`. With Zello removed, the system helper `debug.test` crashes on every press. |
| Side, lower | `FN3` (scan 59, keycode 266) | none; broadcast as `unipro.hotkey.p3.down` and `.up` |

Leave `debug.test` installed. It's the firmware's system helper: it handles language, recovery/reset, LED,
Wi-Fi, audio, time, USB and power requests from the radio's settings and services, not just Zello. Its crash on
the SOS key is harmless; just don't use that key.

**The lower side key brings Panel AllStar's main screen to the front** from any screen: the radio's settings, the
stock launcher, or a Setup screen. It's the way back if the home-screen choice is ever lost. While the radio is
asleep the firmware ignores this key, so press the power key first. Don't use PTT to wake it: with Panel AllStar
in front, PTT transmits.

## Use

1. **Setup** (d-pad to Setup, center key). Each entry opens one field on its own screen, with the radio's keyboard
   below it: Host, Port (default 4569), User, Pass, Dial. Enter on the keyboard, or BACK then Save, stores it.
   No credentials are built in.
2. **PTT** row: press the side PTT key once. Its keyCode is saved (on this radio: `DTT_PTT`, 261).
3. Back on the main screen the app registers, dials, and stays in the call. It shows the node, the link state
   (Offline, Registering, Registered, Connected, Receiving, TRANSMIT, Error) and one error line.
4. Hold the PTT key to talk; release to listen. Transmitting requires your amateur radio license.
5. **Disconnect** hangs up, unregisters and releases the wake lock. **Connect** starts again. BACK does nothing
   on the home screen.

### Web setup

Setup, then **Web setup**, starts a small settings page and shows its address and a 6-digit PIN on the radio,
e.g. `http://192.168.50.210:8080`. Open that address in a browser on the same network, enter the PIN, and edit
Host, Port, User, Password and Dial. Saving makes the radio reconnect.

- The page runs only while the Web setup screen is open, for at most 10 minutes. The radio's screen stays on
  meanwhile. BACK turns it off.
- A new PIN is made each time the screen opens. After 5 wrong PINs the page shuts off until it is reopened.
- The password is never sent to the browser. Leave it blank to keep the current one.
- The PTT key can only be set on the radio, because it has to be learned from a key press.
- The page is plain HTTP, so use it only on a network you trust.

The **Dial** string is the extension or node number. Use `number@context` to send a called context.

## How it behaves

- **Protocol:** registration uses REGREQ with a call token, then REGAUTH (MD5), then REGACK. The call uses NEW with
  a call token, then AUTHREQ/AUTHREP (MD5), then ACCEPT and ANSWER. Registration is refreshed at 75% of the
  server's refresh time. Full frames are retransmitted until acknowledged (5 tries).
- **PTT signalling:** on PTT down the app sends a control KEY (12), then voice: one full frame followed by mini
  frames. On PTT up it sends UNKEY (13) and stops sending voice. app_rpt uses KEY/UNKEY for IAX phone-mode
  keying.
- **Receive:** audio plays on the speaker through a 60 ms prebuffer. Received audio is ignored while
  transmitting.
- **Failures:** any failure (timeout, reject, hangup, INVAL) drops everything and retries after 2, 4, 8 … 60 s.
- **Keep-alive:** a foreground service holds a partial wake lock, a Wi-Fi lock and audio focus, so receive
  continues after the 60 s screen timeout.
- **Time-out timer:** transmission stops by itself after 180 s.

### PTT with the screen off

With the screen off, Android delivers no key events to apps. This radio's firmware wakes the screen on PTT and
sends the broadcasts `unipro.hotkey.ptt.down` and `unipro.hotkey.ptt.up`. The service acts on those only if the
Panel AllStar main screen is in front, or was in front when the radio went to sleep.

### Zello

Zello (`com.loudtalks`) is a system app, starts on boot, and `persist.sys.zello.ptt=true` on this radio. If Zello
is in front, it gets the PTT key and Panel AllStar ignores it. Even when Panel AllStar is in front, Zello still
briefly takes audio focus on each PTT press, as seen on the radio. If Zello is signed in, check whether it also
transmits in that case. This app does not stop Zello or change its settings.

## Testing against local Asterisk

`test-asterisk/` contains a plain Asterisk 20 (chan_iax2) container. It is **not** an AllStar node.

```sh
docker build -t panelallstar-asterisk test-asterisk
test-asterisk/run.sh                         # UDP 4569 on the host network
IAX_HOST=127.0.0.1 IAX_USER=radio1 IAX_PASS=localtest-only IAX_DIAL=1999 \
  ./gradlew :app:testDebugUnitTest --tests '*LiveServerTest*' --rerun
```

Peer `radio1` requires MD5 auth and call tokens. The test extensions are:

- `1999`: echo
- `2001`: 1004 Hz test tone
- `2002`: 2 s tone, then 3 s silence, repeating

## Not implemented (by design)

Video, text, transfers (TXREQ is answered with TXREJ), multiple calls, EchoLink, DMR, D-Star, Fusion, M17, P25,
NXDN, plaintext or RSA auth, and codecs other than µ-law.
