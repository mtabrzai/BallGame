# Building the two APKs (Fire TV + phone)

The game is web-based, and the APKs are self-contained apps around it (same
connection model as FireCric: **the Fire TV hosts the game, the phone connects
directly to the TV over Wi-Fi — no laptop/server machine needed**). One Gradle
project builds **both** via product flavors:

| Flavor | applicationId | App name | What it does |
|---|---|---|---|
| `tv` | `com.neonbounce.tv` | Neon Bounce | Runs the game server **in-process** (`MiniServer.java`: HTTP + WebSocket + 60 fps sim, a port of `server.js`/`wsmini.js`), serves the bundled web app from `assets/web/`, loads `http://127.0.0.1:8080/` in a WebView, and answers UDP discovery probes on port 8772 |
| `remote` | `com.neonbounce.remote` | NB Remote | **FIND TV** button broadcasts a UDP discovery probe and lists TVs found on the Wi-Fi (or enter the TV's `IP:8080` manually), then loads `http://<tv-ip>:8080/remote` in a WebView |

Pairing: the TV lobby shows a 4-letter **room code** (with a **NEW CODE**
button); the phone remote page asks for that code and then streams input to
the TV. Both apps also still work against a standalone `node server.js` host
(browser flow in the repo root) — the web pages are unchanged.

> Prebuilt signed APKs (built from this source) are in [`apk/`](../apk) —
> `apk/neon-bounce-tv.apk` (Fire TV) and `apk/neon-bounce-remote.apk` (phone).

## Build (any machine with JDK 17 + Android SDK; Android Studio optional)

```bash
cd android
# with a Gradle 8.x distribution and ANDROID_HOME set:
gradle :app:assembleTvRelease :app:assembleRemoteRelease
# the web app from ../public is copied into the tv flavor's assets automatically
```

Or in Android Studio: **File → Open** → `android/`, then Build → APK, tick
`tvRelease` + `remoteRelease`. Sign with your keystore (or `zipalign` +
`apksigner` the unsigned outputs).

## Install & play

**Fire TV:** enable *Settings → My Fire TV → Developer options → ADB debugging*
and *Apps from Unknown Sources*, then `adb install apk/neon-bounce-tv.apk`
(or sideload via file manager). The app appears on the Fire TV home screen
(leanback banner), landscape, fullscreen, and **immediately shows the game
lobby with a room code** — the server runs inside the app. D-pad arrows move
the plate as a fallback; MENU / the ⚙ button reopens the CONNECT screen
(retries the server if it failed to start).

**Phone:** `adb install apk/neon-bounce-remote.apk`, open **NB Remote** on the
same Wi-Fi, tap **FIND TV** (or type the TV's `IP:8080`), **CONNECT**, enter
the 4-letter room code from the TV, then **START**.

## Requirements at runtime

- TV and phone on the same Wi-Fi (LAN only, by design — the room code is the
  only pairing secret). Cleartext HTTP is allowed in the manifest for this.
- `minSdk 24` covers Fire TV Stick (Fire OS 6+, incl. 6.7.1.1) and virtually
  all phones; dex 037, signed v1+v2.
