#!/usr/bin/env bash
# de-goop one-time setup — macOS / Linux
# Generates a signing key, signs the app, starts the server, opens the browser.
set -euo pipefail

log() { echo "[de-goop] $*"; }
fail() { echo "[de-goop] ERROR: $*" >&2; exit 1; }

# --- Prerequisites: Python 3 + JDK 17+ (offer to install missing ones) ---
command -v curl >/dev/null 2>&1 || fail "curl is required"

java_major() {
  local line ver
  line=$(java -version 2>&1 | head -n 1) || return 1
  ver=$(printf '%s' "$line" | sed -E 's/.*version "([^"]+)".*/\1/')
  [[ -n "$ver" && "$ver" != "$line" ]] || return 1
  if [[ "$ver" == 1.* ]]; then
    ver=$(printf '%s' "$ver" | cut -d. -f2)
  else
    ver=$(printf '%s' "$ver" | cut -d. -f1)
  fi
  [[ "$ver" =~ ^[0-9]+$ ]] || return 1
  printf '%s' "$ver"
}

python_ok() { command -v python3 >/dev/null 2>&1; }
jdk_ok() {
  command -v java >/dev/null 2>&1 && command -v keytool >/dev/null 2>&1 || return 1
  local m
  m=$(java_major) || return 1
  [[ "$m" -ge 17 ]]
}

ask_yes_no() {
  [[ -t 0 ]] || return 1
  local reply
  read -r -p "$1 [Y/n] " reply || return 1
  reply=${reply:-Y}
  [[ "$reply" =~ ^[Yy] ]]
}

# Run a command with sudo when needed (bash 3.2 compatible, no empty arrays).
run_priv() {
  if [[ $EUID -ne 0 ]] && command -v sudo >/dev/null 2>&1; then
    sudo "$@"
  else
    "$@"
  fi
}

install_python() {
  case "$(uname -s)" in
    Darwin)
      command -v brew >/dev/null 2>&1 || return 1
      brew install python
      ;;
    *)
      if command -v apt-get >/dev/null 2>&1; then
        run_priv apt-get update && run_priv apt-get install -y python3
      elif command -v dnf >/dev/null 2>&1; then
        run_priv dnf install -y python3
      elif command -v yum >/dev/null 2>&1; then
        run_priv yum install -y python3
      elif command -v pacman >/dev/null 2>&1; then
        run_priv pacman -S --needed --noconfirm python
      elif command -v zypper >/dev/null 2>&1; then
        run_priv zypper install -y python3
      else
        return 1
      fi
      ;;
  esac
}

install_qrencode() {
  case "$(uname -s)" in
    Darwin)
      command -v brew >/dev/null 2>&1 || return 1
      brew install qrencode
      ;;
    *)
      if command -v apt-get >/dev/null 2>&1; then
        run_priv apt-get install -y qrencode
      elif command -v dnf >/dev/null 2>&1; then
        run_priv dnf install -y qrencode
      elif command -v yum >/dev/null 2>&1; then
        run_priv yum install -y qrencode
      elif command -v pacman >/dev/null 2>&1; then
        run_priv pacman -S --needed --noconfirm qrencode
      elif command -v zypper >/dev/null 2>&1; then
        run_priv zypper install -y qrencode
      else
        return 1
      fi
      ;;
  esac
}

install_jdk() {
  local prefix rc
  case "$(uname -s)" in
    Darwin)
      command -v brew >/dev/null 2>&1 || return 1
      brew install openjdk@17 || return 1
      prefix="$(brew --prefix)/opt/openjdk@17"
      export PATH="$prefix/bin:$PATH"
      rc="$HOME/.zshrc"
      if [[ -f "$HOME/.bashrc" && ! -f "$HOME/.zshrc" ]]; then rc="$HOME/.bashrc"; fi
      if ! grep -q "openjdk@17" "$rc" 2>/dev/null; then
        printf '\n# de-goop: OpenJDK 17\nexport PATH="%s/bin:$PATH"\n' "$prefix" >> "$rc"
        log "Added OpenJDK 17 to PATH in $rc"
      fi
      ;;
    *)
      if command -v apt-get >/dev/null 2>&1; then
        run_priv apt-get update && run_priv apt-get install -y openjdk-17-jdk-headless
      elif command -v dnf >/dev/null 2>&1; then
        run_priv dnf install -y java-17-openjdk-devel
      elif command -v yum >/dev/null 2>&1; then
        run_priv yum install -y java-17-openjdk-devel
      elif command -v pacman >/dev/null 2>&1; then
        run_priv pacman -S --needed --noconfirm jdk17-openjdk
      elif command -v zypper >/dev/null 2>&1; then
        run_priv zypper install -y java-17-openjdk-devel
      else
        return 1
      fi
      ;;
  esac
}

if ! python_ok; then
  log "Python 3 was not found."
  if ask_yes_no "Install Python 3 automatically?"; then
    log "Installing Python 3..."
    install_python || fail "Automatic install failed. Install Python 3 yourself: https://www.python.org/downloads/"
  else
    fail "Install Python 3 yourself first: https://www.python.org/downloads/ (macOS: brew install python; Ubuntu/Debian: sudo apt install python3)"
  fi
fi
python_ok || fail "python3 is still not available after install."

if ! jdk_ok; then
  log "A JDK 17+ (java + keytool) was not found."
  if ask_yes_no "Install OpenJDK 17 automatically?"; then
    log "Installing OpenJDK 17..."
    install_jdk || fail "Automatic install failed. Install a JDK 17+ yourself: https://adoptium.net/"
  else
    fail "Install a JDK 17+ yourself first: https://adoptium.net/ (macOS: brew install openjdk@17; Ubuntu/Debian: sudo apt install openjdk-17-jdk)"
  fi
fi
jdk_ok || fail "JDK 17+ is still not available after install (check that java/keytool are on PATH)."

# --- qrencode (used by server.py to render the provisioning QR code) ---
# Best effort: if it cannot be installed, server.py falls back to a built-in
# pure-Python QR renderer, so this is never fatal.
if ! command -v qrencode >/dev/null 2>&1; then
  log "qrencode not found; trying to install it..."
  install_qrencode || log "Could not install qrencode automatically; the server will use its built-in QR renderer."
fi

log "Prerequisites OK: Python $(python3 --version 2>&1 | awk '{print $2}'), Java $(java_major)."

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
      Darwin) PKG="build-tools_r34-macosx.zip" ;;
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
# Read the passwords back explicitly: 'source <(...)' process substitution is
# unreliable on macOS' bash 3.2 under 'set -u' (variables end up unbound).
storepass=$(sed -n 's/^storepass=//p' "$PROPS" | head -n 1)
keypass=$(sed -n 's/^keypass=//p' "$PROPS" | head -n 1)
[[ -n "$storepass" && -n "$keypass" ]] || fail "Could not read signing passwords from $PROPS"

# --- Download prebuilt unsigned app + server if missing ---
BASE_URL="https://github.com/wjvdb/de-goop/releases/latest/download"
[[ -f "$DEGOOP_HOME/dumbphone-dpc-unsigned.apk" ]] || \
  curl -fL "$BASE_URL/dumbphone-dpc-unsigned.apk" -o "$DEGOOP_HOME/dumbphone-dpc-unsigned.apk"
[[ -f "$DEGOOP_HOME/server.py" ]] || curl -fL "$BASE_URL/server.py" -o "$DEGOOP_HOME/server.py"

# --- Fix for ARM64 Linux: x86_64 build-tools need emulation ---
# Google ships Linux build-tools as x86-64 binaries. On ARM64 Linux,
# we need binfmt + QEMU + the x86_64 dynamic linker.  This is tricky
# because multi-arch must be configured and the linker path differs
# from what binfmt expects.
if [[ "$(uname -m)" == "aarch64" || "$(uname -m)" == "arm64" ]]; then
  log "ARM64 Linux detected; setting up x86_64 emulation for build-tools..."
  LOG_ARM64_FAIL=false

  # 1. Enable multi-arch for amd64 (needed so apt can install amd64 libs)
  if ! dpkg --print-foreign-architectures 2>/dev/null | grep -q amd64; then
    if ! run_priv dpkg --add-architecture amd64 >/dev/null 2>&1; then
      run_priv echo "WARNING: Could not enable amd64 multi-arch."
      LOG_ARM64_FAIL=true
    else
      log "amd64 multi-arch enabled."
    fi
  fi

  # 2. Update package lists (must run after multi-arch is enabled)
  if [[ "$LOG_ARM64_FAIL" == false ]]; then
    if run_priv apt-get update >/dev/null 2>&1; then
      log "apt updated (fetching amd64 package lists)."
    else
      run_priv echo "WARNING: apt-get update failed; emulation will likely fail."
      LOG_ARM64_FAIL=true
    fi
  fi

  # 3. Install emulation + linker (libc6:amd64 is the correct multi-arch package)
  if [[ "$LOG_ARM64_FAIL" == false ]]; then
    if run_priv apt-get install -y binfmt-support qemu-user-static libc6:amd64 >/dev/null 2>&1; then
      # 4. binfmt registers QEMU with interpreter path /lib64/ld-linux-x86-64.so.2,
      #    but libc6:amd64 installs the linker at
      #    /lib/x86_64-linux-gnu/ld-linux-x86-64.so.2  — symlink it.
      if [[ ! -e /lib64/ld-linux-x86-64.so.2 ]]; then
        LD_PATH="/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2"
        if [[ -f "$LD_PATH" ]]; then
          run_priv ln -sf "$LD_PATH" /lib64/ld-linux-x86-64.so.2
          log "Symlinked x86_64 linker: /lib64/ld-linux-x86-64.so.2 -> $LD_PATH"
        else
          # Fallback: try /lib64/ld-linux-x86-64.so.2 directly (some distros)
          run_priv echo "WARNING: x86_64 linker not found in standard locations."
          run_priv echo "  Try: sudo ln -s /lib/x86_64-linux-gnu/ld-linux-x86-64.so.2 /lib64/ld-linux-x86-64.so.2"
          LOG_ARM64_FAIL=true
        fi
      fi

      if [[ "$LOG_ARM64_FAIL" == false ]]; then
        log "x86_64 emulation ready; build-tools should now work."
      else
        log "WARNING: binfmt + QEMU installed but x86_64 linker path mismatch."
        log "  Manual fix: sudo ln -s /lib/x86_64-linux-gnu/ld-linux-x86-64.so.2 /lib64/ld-linux-x86-64.so.2"
      fi
    else
      log "WARNING: Could not install binfmt + QEMU + libc6:amd64."
      log "  Manual fix: sudo dpkg --add-architecture amd64 && sudo apt-get update && sudo apt install binfmt-support qemu-user-static libc6:amd64"
      LOG_ARM64_FAIL=true
    fi
  fi

  if [[ "$LOG_ARM64_FAIL" == true ]]; then
    log "  Or: use an x86_64 Linux machine for building."
  fi
fi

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
