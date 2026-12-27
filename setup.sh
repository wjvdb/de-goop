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

# Unique temp workspace for downloads and scratch files, cleaned on exit.
WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/degoop-setup.XXXXXX")"
trap 'rm -rf "$WORK_DIR"' EXIT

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
    curl -fL "https://dl.google.com/android/repository/$PKG" -o "$WORK_DIR/build-tools.zip"
    unzip -q "$WORK_DIR/build-tools.zip" -d "$WORK_DIR/bt"
    mkdir -p "$ANDROID_HOME/build-tools"
    rm -rf "$ANDROID_HOME/build-tools/34.0.0"
    mv "$WORK_DIR/bt/android-14" "$BT" 2>/dev/null || mv "$WORK_DIR/bt/"*/ "$ANDROID_HOME/build-tools/34.0.0" 2>/dev/null || {
      mkdir -p "$BT" && cp -R "$WORK_DIR/bt/." "$BT/";
    }
  fi
fi

# --- Signing key (auto-generated on first run) ---
KEYSTORE="$DEGOOP_HOME/degoop-release.jks"
PROPS="$DEGOOP_HOME/keystore.properties"
if [[ ! -f "$KEYSTORE" ]]; then
  log "Generating new signing key..."
  PASS=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
  printf '%s\n%s\n' "$PASS" "$PASS" | keytool -genkeypair -keystore "$KEYSTORE" -alias degoop-key \
    -keyalg RSA -keysize 4096 -validity 10000 \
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

# Verify downloads against the digests published on the GitHub release. If the digest
# cannot be read, warn loudly instead of silently trusting an unverified file.
expected_digest() {
  local asset="$1" body
  body=$(curl -fsSL -H "Accept: application/vnd.github+json" -H "User-Agent: de-goop-setup" \
    "https://api.github.com/repos/wjvdb/de-goop/releases/latest" 2>&1) || true
  python3 -c '
import json, sys
asset = sys.argv[1]
try:
    rel = json.loads(sys.argv[2])
except Exception:
    sys.exit(0)
for a in rel.get("assets", []):
    d = a.get("digest") or ""
    if a.get("name") == asset and d.startswith("sha256:"):
        print(d[len("sha256:"):].lower())
        break
' "$asset" "$body"
}
verify_file() {
  local path="$1" label="$2" expected actual
  if [[ "${DEGOOP_SKIP_VERIFY:-}" == "1" ]]; then
    log "WARNING: DEGOOP_SKIP_VERIFY=1 — skipping verification of $label. Do not trust an unverified download."
    return
  fi
  expected=$(expected_digest "$label")
  if [[ -z "$expected" ]]; then
    fail "Could not read expected SHA-256 for $label from the GitHub release. Aborting; do not run unverified downloads. (Set DEGOOP_SKIP_VERIFY=1 for offline use.)"
  fi
  compute_hash() {
    if command -v sha256sum >/dev/null 2>&1; then
      sha256sum "$1" | awk '{print $1}'
    else
      shasum -a 256 "$1" | awk '{print $1}'
    fi
  }
  actual=$(compute_hash "$path")
  if [[ "$actual" != "$expected" ]]; then
    log "Stale or corrupted $label (expected $expected, got $actual); re-downloading from latest release..."
    rm -f "$path"
    if ! curl -fL "$BASE_URL/$label" -o "$path"; then
      rm -f "$path"
      fail "Could not re-download $label from the latest release. Aborting."
    fi
    actual=$(compute_hash "$path")
    if [[ "$actual" != "$expected" ]]; then
      rm -f "$path"
      fail "SHA-256 mismatch for $label after re-download (expected $expected, got $actual). Aborting — do not run unverified downloads."
    fi
  fi
  log "SHA-256 verified for $label"
}
verify_file "$DEGOOP_HOME/dumbphone-dpc-unsigned.apk" "dumbphone-dpc-unsigned.apk"
verify_file "$DEGOOP_HOME/server.py" "server.py"

# --- Fix for ARM64 Linux: x86_64 build-tools need emulation ---
# Google ships Linux build-tools as x86-64 ELF binaries. On ARM64 Linux,
# we use qemu-x86_64-static (provided by the arm64 qemu-user-static package)
# to run them directly, avoiding the need for binfmt + the x86_64 dynamic linker.
#
# Note: 'qemu-user-static' is available as an arm64 package even when cross-arch
# repos are missing — so we skip 'apt-get update' (which fails for missing amd64
# dists) and just install directly.
QEMU_X86=""
if [[ "$(uname -m)" == "aarch64" || "$(uname -m)" == "arm64" ]]; then
  log "ARM64 Linux detected; setting up x86_64 emulation via qemu."

  # Try to install qemu-user-static (the arm64 package provides
  # qemu-x86_64-static for running x86_64 binaries).  We skip
  # apt-get update because noble-ports doesn't cross-distribute amd64
  # packages, so the amd64 dists always return 404.
  if run_priv apt-get install -y qemu-user-static >/dev/null; then
    QEMU_X86="$(command -v qemu-x86_64-static 2>/dev/null)"
    if [[ -n "$QEMU_X86" ]]; then
      log "qemu-x86_64-static found at $QEMU_X86."
    else
      log "WARNING: qemu-user-static installed but qemu-x86_64-static not found."
      log "  Building will likely fail on ARM64."
    fi
  else
    log "WARNING: Could not install qemu-user-static. Build-tools will fail on ARM64."
    log "  Manual fix: sudo apt-get install -y qemu-user-static"
  fi

  # qemu-x86_64-static needs the x86_64 dynamic linker (/lib64/ld-linux-x86-64.so.2)
  # on the host filesystem.  noble-ports doesn't provide libc6:amd64, so we download
  # the linker directly from the full Ubuntu amd64 archives.
  if [[ -n "$QEMU_X86" && ! -e /lib64/ld-linux-x86-64.so.2 ]]; then
    log "x86_64 linker missing; downloading from Ubuntu archives..."

    # Detect the system's glibc version from the ARM64 ld-linux-aarch64.so.1 file.
    GLIBC_MAJOR=""
    for LD_PATH in /lib64/ld-linux-aarch64.so.1 /lib/ld-linux-aarch64.so.1; do
      if [[ -x "$LD_PATH" ]]; then
        GLIBC_MAJOR="$($LD_PATH --version 2>&1 | grep -oP 'GLIBC [0-9]+\.[0-9]+' | awk '{print $2}' || true)"
        break
      fi
    done
    # Noble (24.04) default is glibc 2.39.
    [[ -z "$GLIBC_MAJOR" ]] && GLIBC_MAJOR="2.39"

    # Try multiple possible noble sub-versions.  The exact version number
    # (0ubuntu1, 0ubuntu6, etc.) varies by server image build.
    FOUND=false
    for SUBVER in 0ubuntu{1,2,3,4,5,6,7,8,9,10}; do
      LIBC6_DEB="libc6_${GLIBC_MAJOR}-${SUBVER}_amd64.deb"
      LIBC6_URL="https://archive.ubuntu.com/ubuntu/pool/main/g/glibc/$LIBC6_DEB"
      if curl -fsSL -o "$WORK_DIR/libc6.deb" "$LIBC6_URL" 2>/dev/null && \
         dpkg-deb -I "$WORK_DIR/libc6.deb" >/dev/null 2>&1; then
        log "  Found: $LIBC6_DEB"
        FOUND=true
        break
      fi
    done

    if [[ "$FOUND" == true ]]; then
      mkdir -p "$WORK_DIR/libc6-extract"
      run_priv dpkg -x "$WORK_DIR/libc6.deb" "$WORK_DIR/libc6-extract"
      # The linker may be in ./lib/x86_64-linux-gnu/ or ./lib64/
      for LD_SRC in "$WORK_DIR/libc6-extract/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2" \
                    "$WORK_DIR/libc6-extract/lib64/ld-linux-x86-64.so.2"; do
        if [[ -f "$LD_SRC" ]]; then
          run_priv install -m 755 "$LD_SRC" /lib64/ld-linux-x86-64.so.2
          log "x86_64 linker installed from $LIBC6_DEB (glibc $GLIBC_MAJOR)."
          break
        fi
      done
      if [[ ! -e /lib64/ld-linux-x86-64.so.2 ]]; then
        log "WARNING: libc6 deb downloaded but linker not found inside."
        log "  Tried: $LIBC6_URL"
        log "  Manual fix: download $LIBC6_DEB from the Ubuntu archive and extract"
        log "  the linker (ld-linux-x86-64.so.2) to /lib64/ld-linux-x86-64.so.2"
      fi
    else
      log "WARNING: Could not find x86_64 libc6 deb in Ubuntu archives."
      log "  Tried glibc $GLIBC_MAJOR sub-versions 0ubuntu{1..10}."
      log "  Your glibc version may differ, or noble-ports may not provide"
      log "  the x86_64 libc6 package."
      log "  Manual fix: download the correct x86_64 libc6 deb from"
      log "    http://archive.ubuntu.com/ubuntu/pool/main/g/glibc/"
      log "  (look for libc6_<version>_amd64.deb matching your system),"
      log "  then extract and install the linker:"
      log "    dpkg -x <file>.deb /tmp/degoop-libc6"
      log "    sudo install -m 755 /tmp/degoop-libc6/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2 /lib64/ld-linux-x86-64.so.2"
    fi
  fi
fi
# (If not ARM64, QEMU_X86 stays empty and tools run natively.)

# --- Sign ---
BT="$ANDROID_HOME/build-tools/34.0.0"
[[ -x "$BT/apksigner" ]] || fail "Android build-tools not found at $BT"
log "Signing dumbphone-dpc.apk..."

# Helper: run a build-tool, using qemu-x86_64-static on ARM64 if available.
run_bt() {
  if [[ -n "$QEMU_X86" ]]; then
    "$QEMU_X86" "$@"
  else
    "$@"
  fi
}

run_bt "$BT/zipalign" -f -p 4 "$DEGOOP_HOME/dumbphone-dpc-unsigned.apk" "$WORK_DIR/aligned.apk"
export DEGOOP_STOREPASS="$storepass" DEGOOP_KEYPASS="$keypass"
run_bt "$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias degoop-key \
  --ks-pass "env:DEGOOP_STOREPASS" --key-pass "env:DEGOOP_KEYPASS" \
  --out "$DEGOOP_HOME/dumbphone-dpc.apk" "$WORK_DIR/aligned.apk"
unset DEGOOP_STOREPASS DEGOOP_KEYPASS

# --- Start server ---
log "Starting server on port ${MDM_PORT:-4466}..."
if [[ -f "$DEGOOP_HOME/server.pid" ]]; then
  _pid="$(cat "$DEGOOP_HOME/server.pid")"
  if [[ -n "$_pid" ]] && kill -0 "$_pid" 2>/dev/null; then
    # Stale PID files can point at an unrelated process: only kill a process
    # provably running this project's server.py.
    if [[ "$(uname -s)" == "Linux" && -r "/proc/$_pid/cmdline" ]]; then
      if grep -q "server.py" "/proc/$_pid/cmdline" 2>/dev/null; then
        kill "$_pid" 2>/dev/null || true
        sleep 1
      else
        log "Stale PID file points at PID $_pid which is not a de-goop server — skipping."
      fi
    else
      kill "$_pid" 2>/dev/null || true
      sleep 1
    fi
  fi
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
