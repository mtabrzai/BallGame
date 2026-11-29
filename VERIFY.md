# Verification checklist (Fire TV + phone remote APKs)

Companion to the `fire-tv-apk-verification` skill. Run the scripted version:

```bash
bash tools/verify-apks.sh . mtabrzai/BallGame vibe/neon-bounce-3e056c
```

## 1. Technology audit (static)

- [ ] `android/app/build.gradle`: two product flavors (`tv`, `remote`), distinct applicationIds, `compileSdk 34`, `minSdk 24`, `targetSdk 34`, `compileOptions`/`kotlinOptions.jvmTarget = 17`
- [ ] `src/tv/AndroidManifest.xml`: `LEANBACK_LAUNCHER` + required `android.software.leanback` + `android:banner`, landscape
- [ ] `src/remote/AndroidManifest.xml`: orientation override via `tools:replace`, **no** leanback requirement
- [ ] shared manifest: `INTERNET`, `usesCleartextTraffic=true`, touchscreen `required=false`, `exported=true`
- [ ] TV app hosts the game server in-process (`MiniServer`) and bundles the web app (`copyWebAssets` → tv flavor assets)
- [ ] phone has UDP discovery (`Discovery`) + native tilt injection (`__nbTilt`, `setControlAxis`)
- [ ] web CSS: `[hidden] { display: none !important; }`; no bare `inset`/`100dvh`/`clamp()`/flex-`gap` without fallbacks
- [ ] `.gitignore` covers `android/local.properties` and build outputs

## 2. Binary checks (per APK)

- [ ] `apksigner verify` passes (signed v1+v2 — unsigned release APKs are not installable)
- [ ] tv: `aapt2 dump badging` shows `leanback-launchable-activity` + required leanback + landscape
- [ ] remote: plain `launchable-activity`, portrait/`fullSensor`, no leanback feature
- [ ] `classes.dex` version `037` (minSdk 24, Fire OS 6+)
- [ ] tv APK contains `assets/web/*` (all 6 files); remote APK dex contains discovery + tilt code

## 3. Functional tests

- [ ] `node test/smoke.js` — all 26 checks green (1P + 2P)
- [ ] same suite against the Java `MiniServer` on the JVM (compile with `javac`, run its `main()`, point the suite at it) + UDP discovery probe reply
- [ ] headless page E2E (jsdom): no JS errors, TV lobby shows room code, remote joins and play screen shows

## 4. Downloadable APKs

- [ ] `apk/neon-bounce-tv.apk` and `apk/neon-bounce-remote.apk` committed on the branch
- [ ] raw URLs return HTTP 200 and match committed SHAs:
  `https://raw.githubusercontent.com/mtabrzai/BallGame/<branch>/apk/<file>.apk`
- [ ] README links point at them; note: new signing key ⇒ uninstall old APK first
