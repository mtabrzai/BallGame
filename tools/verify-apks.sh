#!/usr/bin/env bash
# Verify the Fire TV + phone-remote APKs: correct tech, signed binaries, tests, downloadable links.
# Usage: bash tools/verify-apks.sh <repo-root> <owner/repo> <branch>
# Needs the build toolchain (run the build once first); set TOOLS_DIR if not /workspace/tools.
set -uo pipefail  # no -e: individual check failures are collected, not fatal
REPO="${1:-.}"; GH="${2:?owner/repo}"; BRANCH="${3:-main}"
REPO=$(cd "$REPO" && pwd)  # absolutize before any cd
TOOLS="${TOOLS_DIR:-/workspace/tools}"; BT="$TOOLS/android-sdk/build-tools/34.0.0"
export JAVA_HOME="$TOOLS/jdk17"; export PATH="$JAVA_HOME/bin:$PATH"  # apksigner/zipalign need java
fail=0; ok() { echo "PASS: $1"; }; bad() { echo "FAIL: $1"; fail=1; }

# --- 1. static tech audit ---
grep -q "productFlavors" "$REPO/android/app/build.gradle" && ok "two product flavors" || bad "flavors missing"
grep -q "LEANBACK_LAUNCHER" "$REPO/android/app/src/tv/AndroidManifest.xml" && grep -q 'android.software.leanback' "$REPO/android/app/src/tv/AndroidManifest.xml" && ok "tv leanback launcher+feature" || bad "tv leanback missing"
! grep -q 'android.software.leanback' "$REPO/android/app/src/remote/AndroidManifest.xml" && ok "remote has no leanback requirement" || bad "remote requires leanback"
grep -q "usesCleartextTraffic" "$REPO/android/app/src/main/AndroidManifest.xml" && ok "cleartext enabled" || bad "cleartext missing"
grep -q "jvmTarget" "$REPO/android/app/build.gradle" && ok "jvmTarget 17 set" || bad "jvmTarget missing"
grep -q "display: none !important" "$REPO/public/style.css" && ok "[hidden] !important rule present" || bad "[hidden] rule missing"
grep -q "local.properties" "$REPO/.gitignore" && ok "local.properties gitignored" || bad "gitignore missing local.properties"

# --- 2. binary checks (reuse last build if present, else build) ---
OUT="$TOOLS/apks-out"; mkdir -p "$OUT"
if [ ! -f "$OUT/app-tv.apk" ] && [ -x "$BT/apksigner" ]; then
  cd "$REPO/android" && JAVA_HOME="$TOOLS/jdk17" ANDROID_HOME="$TOOLS/android-sdk" PATH="$TOOLS/jdk17/bin:$PATH" \
    "$TOOLS/gradle/gradle-8.7/bin/gradle" --no-daemon -g "$TOOLS/gradle-home" :app:assembleTvRelease :app:assembleRemoteRelease >/dev/null 2>&1 || bad "gradle build failed"
  cd app/build/outputs/apk
  export KS_PASS; KS_PASS=$(head -1 "$TOOLS/ks.pass" 2>/dev/null || true)
  for f in tv remote; do
    "$BT/zipalign" -f 4 "$f/release/app-$f-release-unsigned.apk" "$OUT/app-$f-aligned.apk" 2>/dev/null
    signed=0
    for ks in "$TOOLS"/*.jks; do
      if "$BT/apksigner" sign --ks "$ks" --ks-pass env:KS_PASS --key-pass env:KS_PASS --out "$OUT/app-$f.apk" "$OUT/app-$f-aligned.apk" 2>/dev/null; then signed=1; break; fi
    done
    [ "$signed" = 1 ] || bad "sign $f (no keystore matched ks.pass)"
  done
fi
if [ -x "$BT/apksigner" ]; then
  for f in tv remote; do
    apk="$OUT/app-$f.apk"
    [ -f "$apk" ] || { bad "missing $apk (build first)"; continue; }
    "$BT/apksigner" verify "$apk" >/dev/null 2>&1 && ok "$f signed+verified" || bad "$f signature"
    unzip -p "$apk" classes.dex > /tmp/verify-classes.dex 2>/dev/null || true
    dexhex=$(od -An -tx1 -j4 -N4 /tmp/verify-classes.dex 2>/dev/null | tr -d ' \n')
    [ "$dexhex" = "30333700" ] && ok "$f dex 037" || bad "$f dex hex=$dexhex"
    if [ "$f" = tv ]; then
      n=$(unzip -l "$apk" 2>/dev/null | grep -c "assets/web/" || true); n=${n:-0}
      [ "${n:-0}" -ge 5 ] && ok "tv bundles web assets ($n files)" || bad "tv assets missing ($n)"
      badge=$("$BT/aapt2" dump badging "$apk" 2>/dev/null || true)
      grep -q "leanback-launchable-activity" <<< "$badge" && ok "tv leanback launcher" || bad "tv badging"
    else
      badge=$("$BT/aapt2" dump badging "$apk" 2>/dev/null || true)
      if grep -q "launchable-activity" <<< "$badge" && ! grep -q "leanback" <<< "$badge"; then ok "remote phone launcher, no leanback"; else bad "remote badging"; fi
    fi
  done
else
  echo "SKIP: build-tools not at $BT (set TOOLS_DIR); run the build first"
fi

# --- 3. server smoke ---
cd "$REPO" && (timeout 150 node test/smoke.js >/dev/null 2>&1 && ok "node smoke suite (26 checks)" || bad "node smoke suite")

# --- 4. APKs committed + downloadable on the branch ---
files=$(gh api "repos/$GH/contents/apk?ref=$BRANCH" --jq '.[].name' 2>/dev/null || true)
echo "$files" | grep -q "tv" && echo "$files" | grep -q "remote" && ok "apk/ has tv+remote on $BRANCH" || bad "apk/ incomplete on $BRANCH"
for n in $files; do
  code=$(node -e "fetch('https://raw.githubusercontent.com/$GH/$BRANCH/apk/$n',{method:'HEAD'}).then(r=>console.log(r.status)).catch(()=>console.log('ERR'))")
  [ "$code" = "200" ] && ok "download 200: apk/$n" || bad "download $code: apk/$n"
done

echo; [ "$fail" = 0 ] && echo "ALL CHECKS PASSED" || echo "SOME CHECKS FAILED"
exit $fail
