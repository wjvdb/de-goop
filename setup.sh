#!/usr/bin/env bash
# de-goop one-time setup — macOS / Linux
# Generates a signing key, signs the app, starts the server, opens the browser.
set -euo pipefail

log() { echo "[de-goop] $*"; }
fail() { echo "[de-goop] ERROR: $*" >&2; exit 1; }

command -v python3 >/dev/null 2>&1 || fail "python3 is required (https://python.org/downloads)"
command -v keytool >/dev/null 2>&1 || fail "A JDK is required (keytool) — install Java 17+"
command -v curl >/dev/null 2>&1 || fail "curl is required"

export DEGOOP_HOME="${DEGOOP_HOME:-$HOME/de-goop-mdm}"
mkdir -p "$DEGOOP_HOME/apks"
log "Data directory: $DEGOOP_HOME"

# --- Android build-tools (aapt2, apksigner, zipalign) ---
if [[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME/build-tools" ]]; then
  log "Using Android SDK at $ANDROID_HOME"
else
  export ANDROID_HOME="$DEGOOP_HOME/android-sdk"
  BT="$ANDROID_HOME/build-tools/34.0.0"
  if [[ ! -x "$BT/apksigner" ]]; then
    log "Downloading Android build-tools 34.0.0..."
    case "$(uname -s)" in
      Darwin) PKG="build-tools_r34-macos.zip" ;;
      *)      PKG="build-tools_r34-linux.zip" ;;
    esac
    curl -fL "https://dl.google.com/android/repository/$PKG" -o /tmp/degoop-build-tools.zip
    mkdir -p /tmp/degoop-bt && rm -rf /tmp/degoop-bt/*
    unzip -q /tmp/degoop-build-tools.zip -d /tmp/degoop-bt
    mkdir -p "$ANDROID_HOME/build-tools"
    rm -rf "$ANDROID_HOME/build-tools/34.0.0"
    mv /tmp/degoop-bt/android-14 "$BT" 2>/dev/null || mv /tmp/degoop-bt/* "$ANDROID_HOME/build-tools/34.0.0" 2>/dev/null || {
      mkdir -p "$BT" && cp -R /tmp/degoop-bt/. "$BT/";
    }
  fi
fi

# --- Signing key (auto-generated on first run) ---
KEYSTORE="$DEGOOP_HOME/degoop-release.jks"
PROPS="$DEGOOP_HOME/keystore.properties"
if [[ ! -f "$KEYSTORE" ]]; then
  log "Generating new signing key..."
  PASS=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
  keytool -genkeypair -keystore "$KEYSTORE" -alias degoop-key \
    -keyalg RSA -keysize 4096 -validity 10000 \
    -storepass "$PASS" -keypass "$PASS" \
    -dname "CN=de-goop Local MDM, OU=Personal, O=de-goop" >/dev/null 2>&1
  printf 'storepass=%s\nkeypass=%s\n' "$PASS" "$PASS" > "$PROPS"
  chmod 600 "$KEYSTORE" "$PROPS"
  log "Key created: $KEYSTORE (keep it safe — it signs all future updates)"
fi
# shellcheck disable=SC1090
source <(grep -E '^(storepass|keypass)=' "$PROPS")

# --- Download prebuilt unsigned app + server if missing ---
BASE_URL="https://github.com/wjvdb/de-goop/releases/latest/download"
[[ -f "$DEGOOP_HOME/dumbphone-dpc-unsigned.apk" ]] || \
  curl -fL "$BASE_URL/dumbphone-dpc-unsigned.apk" -o "$DEGOOP_HOME/dumbphone-dpc-unsigned.apk"
[[ -f "$DEGOOP_HOME/server.py" ]] || curl -fL "$BASE_URL/server.py" -o "$DEGOOP_HOME/server.py"

# --- Sign ---
BT="$ANDROID_HOME/build-tools/34.0.0"
[[ -x "$BT/apksigner" ]] || fail "Android build-tools not found at $BT"
log "Signing dumbphone-dpc.apk..."
"$BT/zipalign" -f -p 4 "$DEGOOP_HOME/dumbphone-dpc-unsigned.apk" /tmp/degoop-aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias degoop-key \
  --ks-pass "pass:$storepass" --key-pass "pass:$keypass" \
  --out "$DEGOOP_HOME/dumbphone-dpc.apk" /tmp/degoop-aligned.apk

# --- Start server ---
log "Starting server on port ${MDM_PORT:-4466}..."
if [[ -f "$DEGOOP_HOME/server.pid" ]] && kill -0 "$(cat "$DEGOOP_HOME/server.pid")" 2>/dev/null; then
  kill "$(cat "$DEGOOP_HOME/server.pid")" || true
  sleep 1
fi
DEGOOP_HOME="$DEGOOP_HOME" ANDROID_HOME="$ANDROID_HOME" \
  nohup python3 "$DEGOOP_HOME/server.py" >> "$DEGOOP_HOME/server.log" 2>&1 &
echo $! > "$DEGOOP_HOME/server.pid"
sleep 2

URL="http://localhost:${MDM_PORT:-4466}"
log "Server running (PID $(cat "$DEGOOP_HOME/server.pid")). Opening $URL"
case "$(uname -s)" in
  Darwin) open "$URL" ;;
  *) xdg-open "$URL" 2>/dev/null || true ;;
esac

log "Done. On the phone: factory reset -> tap welcome title 6 times -> scan the QR in your browser."
