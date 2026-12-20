#!/usr/bin/env python3
"""
Local MDM Provisioning & Managed APK Server (port 4466).

Serves the signed Dumbphone DPC APK, Kreving APK (~/kreving-stack/dist/kreving.apk),
any drop-in APKs in ~/dumbphone-mdm/apks/, the /api/apps catalog for the on-device
Device Owner APK manager, and the Android Enterprise provisioning QR webpage.
"""

from __future__ import annotations

import base64
from collections import deque
from datetime import datetime, timezone
import hashlib
import html
import ipaddress
import json
import os
import re
import subprocess
import threading
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

# All locations are configurable via environment variables so the server runs on
# any machine (Linux, macOS, Windows) without code changes:
#   DEGOOP_HOME     - data directory (APK, apks/, hosts, QR artifacts)
#   KREVING_APK_PATH- optional Kreving APK location
#   ANDROID_HOME    - Android SDK location, used to find aapt2/apksigner
#   AAPT2_BIN / APKSIGNER_BIN - explicit tool paths override everything
import shutil

BASE_DIR = Path(os.environ.get("DEGOOP_HOME", str(Path.home() / "de-goop-mdm")))
APK_PATH = BASE_DIR / "dumbphone-dpc.apk"
KREVING_APK_PATH = Path(os.environ.get("KREVING_APK_PATH", str(BASE_DIR / "apks" / "kreving.apk")))
EXTRA_APKS_DIR = BASE_DIR / "apks"
HOSTS_PATH = BASE_DIR / "hosts-baseline.txt"
PROVISIONING_JSON_PATH = BASE_DIR / "provisioning.json"
PROVISIONING_QR_PNG_PATH = BASE_DIR / "provisioning-qr.png"

_ANDROID_HOME = os.environ.get("ANDROID_HOME", "")


def _find_android_tool(name: str) -> str:
    explicit = os.environ.get(name.upper() + "_BIN")
    if explicit:
        return explicit
    if _ANDROID_HOME:
        build_tools = Path(_ANDROID_HOME) / "build-tools"
        if build_tools.is_dir():
            for version in sorted(build_tools.iterdir(), reverse=True):
                candidate = version / name
                if candidate.exists():
                    return str(candidate)
    return shutil.which(name) or name


AAPT2_BIN = _find_android_tool("aapt2")
APKSIGNER_BIN = _find_android_tool("apksigner")

PORT = int(os.environ.get("MDM_PORT", "4466"))
ADMIN_COMPONENT = "com.local.dumbphonedpc/com.local.dumbphonedpc.DumbphoneDeviceAdminReceiver"

EVENTS_LOCK = threading.Lock()
RECENT_EVENTS: deque[dict[str, str]] = deque(maxlen=20)


def record_event(kind: str, client_ip: str, detail: str) -> None:
    ts = datetime.now(timezone.utc).strftime("%H:%M:%S UTC")
    with EVENTS_LOCK:
        RECENT_EVENTS.appendleft({"time": ts, "kind": kind, "ip": client_ip, "detail": detail})


def detect_candidate_ips() -> list[str]:
    """Return usable non-loopback, non-docker IPv4 addresses sorted with LAN first."""
    candidates: list[str] = []
    try:
        out = subprocess.check_output(
            ["ip", "-4", "-o", "addr", "show", "scope", "global"],
            text=True,
            timeout=3,
        )
        for line in out.splitlines():
            parts = line.split()
            if len(parts) < 4:
                continue
            iface = parts[1]
            ip_cidr = parts[3]
            ip_str = ip_cidr.split("/")[0]
            if iface.startswith(("docker", "br-", "veth", "virbr")):
                continue
            try:
                ip_obj = ipaddress.ip_address(ip_str)
            except ValueError:
                continue
            if ip_obj.is_private and not iface.startswith("tailscale"):
                candidates.insert(0, ip_str)
            else:
                candidates.append(ip_str)
    except Exception:
        pass
    seen: set[str] = set()
    unique: list[str] = []
    for ip_str in candidates:
        if ip_str not in seen:
            seen.add(ip_str)
            unique.append(ip_str)
    return unique or ["127.0.0.1"]


def parse_apk_badging(apk_path: Path) -> dict[str, str | int]:
    """Extract packageName, versionCode, versionName, and application-label via aapt2."""
    info: dict[str, str | int] = {
        "packageName": "",
        "versionCode": 0,
        "versionName": "",
        "label": apk_path.stem,
    }
    try:
        out = subprocess.check_output(
            [AAPT2_BIN, "dump", "badging", str(apk_path)],
            stderr=subprocess.STDOUT,
            text=True,
            timeout=10,
        )
        pkg_match = re.search(
            r"package:\s+name='([^']+)'\s+versionCode='(\d+)'\s+versionName='([^']*)'",
            out,
        )
        if pkg_match:
            info["packageName"] = pkg_match.group(1)
            info["versionCode"] = int(pkg_match.group(2))
            info["versionName"] = pkg_match.group(3)
        lbl_match = re.search(r"application-label:'([^']+)'", out)
        if lbl_match:
            info["label"] = lbl_match.group(1)
    except Exception:
        pass
    return info


def file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def build_managed_apk_entries(base_url: str) -> list[dict[str, object]]:
    """Return metadata for all managed APKs served by this gateway."""
    sources: list[tuple[str, Path, str, str]] = [
        (
            "Dumbphone DPC & Filtered Browser",
            APK_PATH,
            "/dumbphone-dpc.apk",
            "Device Owner policy enforcer, filtered WebView browser, and MDM Apps manager",
        ),
        (
            "Kreving",
            KREVING_APK_PATH,
            "/apks/kreving.apk",
            "Local Kreving client (~/kreving-stack/dist/kreving.apk)",
        ),
    ]
    if EXTRA_APKS_DIR.is_dir():
        for extra in sorted(EXTRA_APKS_DIR.glob("*.apk")):
            if extra.name in ("dumbphone-dpc.apk", "kreving.apk"):
                continue
            sources.append(
                (
                    extra.stem,
                    extra,
                    f"/apks/{urllib.parse.quote(extra.name)}",
                    f"Managed APK ({extra.name})",
                )
            )

    entries: list[dict[str, object]] = []
    for display_name, path, url_path, description in sources:
        if not path.is_file():
            continue
        badging = parse_apk_badging(path)
        size_bytes = path.stat().st_size
        entries.append(
            {
                "name": display_name,
                "label": badging["label"] or display_name,
                "packageName": badging["packageName"],
                "versionCode": badging["versionCode"],
                "versionName": badging["versionName"],
                "sizeBytes": size_bytes,
                "sizeMb": f"{size_bytes / (1024 * 1024):.2f}",
                "sha256": file_sha256(path),
                "path": url_path,
                "downloadUrl": f"{base_url}{url_path}",
                "description": description,
            }
        )

    # Split-APK bundles: apks/<bundle-name>/ containing base.apk + config splits.
    # Served as one catalog entry with an "apks" list the on-device installer
    # streams into a single PackageInstaller session.
    if EXTRA_APKS_DIR.is_dir():
        for bundle_dir in sorted(p for p in EXTRA_APKS_DIR.iterdir() if p.is_dir()):
            apk_files = sorted(
                bundle_dir.glob("*.apk"),
                key=lambda p: (0 if p.name == "base.apk" else 1, p.name),
            )
            if not apk_files:
                continue
            base_apk = apk_files[0]
            badging = parse_apk_badging(base_apk)
            total_bytes = sum(p.stat().st_size for p in apk_files)
            entries.append(
                {
                    "name": bundle_dir.name,
                    "label": badging["label"] or bundle_dir.name,
                    "packageName": badging["packageName"],
                    "versionCode": badging["versionCode"],
                    "versionName": badging["versionName"],
                    "sizeBytes": total_bytes,
                    "sizeMb": f"{total_bytes / (1024 * 1024):.2f}",
                    "sha256": file_sha256(base_apk),
                    "path": f"/apks/{bundle_dir.name}/",
                    "downloadUrl": f"{base_url}/apks/{urllib.parse.quote(bundle_dir.name)}/base.apk",
                    "apks": [
                        {
                            "name": p.name,
                            "url": f"{base_url}/apks/{urllib.parse.quote(bundle_dir.name)}/{urllib.parse.quote(p.name)}",
                            "sha256": file_sha256(p),
                            "sizeBytes": p.stat().st_size,
                        }
                        for p in apk_files
                    ],
                    "description": f"Split-APK bundle ({len(apk_files)} files: base + config splits)",
                }
            )
    return entries


def resolve_apk_path(request_path: str) -> Path | None:
    """Map an HTTP APK path to an approved local APK file."""
    if request_path == "/dumbphone-dpc.apk":
        return APK_PATH if APK_PATH.is_file() else None
    if request_path in ("/apks/kreving.apk", "/kreving.apk"):
        return KREVING_APK_PATH if KREVING_APK_PATH.is_file() else None
    if request_path.startswith("/apks/") and EXTRA_APKS_DIR.is_dir():
        rel_parts = [urllib.parse.unquote(p) for p in request_path[len("/apks/"):].split("/")]
        if any(part in ("", ".", "..") or "/" in part or "\\" in part for part in rel_parts):
            return None
        if len(rel_parts) == 1:
            filename = rel_parts[0]
            if not filename.endswith(".apk"):
                return None
            candidate = (EXTRA_APKS_DIR / filename).resolve()
            if candidate.parent == EXTRA_APKS_DIR.resolve() and candidate.is_file():
                return candidate
        if len(rel_parts) == 2:
            bundle_name, filename = rel_parts
            if not filename.endswith(".apk"):
                return None
            candidate = (EXTRA_APKS_DIR / bundle_name / filename).resolve()
            bundle_root = (EXTRA_APKS_DIR / bundle_name).resolve()
            if (
                candidate.parent == bundle_root
                and bundle_root.parent == EXTRA_APKS_DIR.resolve()
                and candidate.is_file()
            ):
                return candidate
    return None


def get_apk_metadata() -> dict[str, str | int | bool]:
    """Inspect the signed DPC APK and extract certificate SHA-256 checksum."""
    if not APK_PATH.exists():
        return {
            "exists": False,
            "size_bytes": 0,
            "size_mb": "0.0",
            "cert_sha256_hex": "",
            "cert_sha256_base64": "",
            "version_code": 0,
            "version_name": "",
        }

    cert_hex = ""
    cert_b64 = ""
    try:
        out = subprocess.check_output(
            [APKSIGNER_BIN, "verify", "--print-certs", str(APK_PATH)],
            stderr=subprocess.STDOUT,
            text=True,
            timeout=10,
        )
        match = re.search(r"Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]+)", out)
        if match:
            cert_hex = match.group(1).lower()
            cert_b64 = (
                base64.urlsafe_b64encode(bytes.fromhex(cert_hex))
                .decode("ascii")
                .rstrip("=")
            )
    except Exception:
        pass

    badging = parse_apk_badging(APK_PATH)
    size_bytes = APK_PATH.stat().st_size
    return {
        "exists": True,
        "size_bytes": size_bytes,
        "size_mb": f"{size_bytes / (1024 * 1024):.2f}",
        "cert_sha256_hex": cert_hex,
        "cert_sha256_base64": cert_b64,
        "version_code": badging["versionCode"],
        "version_name": badging["versionName"],
    }


def count_hosts_entries() -> tuple[int, int]:
    """Count total lines and mapped 0.0.0.0 rules in hosts-baseline.txt."""
    if not HOSTS_PATH.exists():
        return 0, 0
    total = 0
    mapped = 0
    with HOSTS_PATH.open("r", encoding="utf-8", errors="ignore") as f:
        for line in f:
            total += 1
            if line.startswith("0.0.0.0 "):
                mapped += 1
    return total, mapped


def build_provisioning_payload(
    host: str,
    port: int,
    cert_b64: str,
    wifi_ssid: str = "",
    wifi_password: str = "",
    wifi_security: str = "WPA",
) -> dict[str, object]:
    """Construct the Android Enterprise QR Device Owner provisioning payload."""
    payload: dict[str, object] = {
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": ADMIN_COMPONENT,
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": (
            f"http://{host}:{port}/dumbphone-dpc.apk"
        ),
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": cert_b64,
        "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": True,
        "android.app.extra.PROVISIONING_SKIP_ENCRYPTION": True,
    }
    if wifi_ssid:
        payload["android.app.extra.PROVISIONING_WIFI_SSID"] = wifi_ssid
        if wifi_security and wifi_security != "NONE":
            payload["android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE"] = wifi_security
            if wifi_password:
                payload["android.app.extra.PROVISIONING_WIFI_PASSWORD"] = wifi_password
        else:
            payload["android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE"] = "NONE"
    return payload


def generate_qr_bytes(payload_compact_json: str, fmt: str) -> bytes:
    """Render a high-scannability QR code via qrencode with 4-module quiet zone."""
    if fmt == "svg":
        cmd = ["qrencode", "-t", "SVG", "-m", "4", "-l", "M", "-o", "-"]
    else:
        cmd = ["qrencode", "-t", "PNG", "-s", "10", "-m", "4", "-l", "M", "-o", "-"]
    proc = subprocess.run(
        cmd,
        input=payload_compact_json.encode("utf-8"),
        capture_output=True,
        check=True,
        timeout=10,
    )
    return proc.stdout


def write_default_artifacts() -> None:
    """Persist default provisioning.json and provisioning-qr.png in ~/dumbphone-mdm."""
    meta = get_apk_metadata()
    if not meta["exists"] or not meta["cert_sha256_base64"]:
        return
    ips = detect_candidate_ips()
    payload = build_provisioning_payload(ips[0], PORT, str(meta["cert_sha256_base64"]))
    PROVISIONING_JSON_PATH.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    compact = json.dumps(payload, separators=(",", ":"))
    PROVISIONING_QR_PNG_PATH.write_bytes(generate_qr_bytes(compact, "png"))


def render_index_html(
    selected_host: str,
    candidate_ips: list[str],
    meta: dict[str, str | int | bool],
    hosts_stats: tuple[int, int],
    wifi_ssid: str,
    wifi_password: str,
    wifi_security: str,
) -> str:
    payload = build_provisioning_payload(
        selected_host,
        PORT,
        str(meta["cert_sha256_base64"]),
        wifi_ssid=wifi_ssid,
        wifi_password=wifi_password,
        wifi_security=wifi_security,
    )
    payload_json = json.dumps(payload, indent=2)

    qs = urllib.parse.urlencode(
        {
            "host": selected_host,
            "wifi_ssid": wifi_ssid,
            "wifi_password": wifi_password,
            "wifi_security": wifi_security,
        }
    )

    ip_options = "\n".join(
        f'<option value="{html.escape(ip)}" {"selected" if ip == selected_host else ""}>'
        f"{html.escape(ip)}:{PORT}</option>"
        for ip in candidate_ips
    )

    apk_status_badge = (
        f'<span class="badge ok">Signed DPC v{meta["version_name"]} ({meta["size_mb"]} MB)</span>'
        if meta["exists"] and meta["cert_sha256_base64"]
        else '<span class="badge err">APK Missing or Unsigned</span>'
    )

    base_url = f"http://{selected_host}:{PORT}"
    managed_apps = build_managed_apk_entries(base_url)
    app_rows_html = "\n".join(
        f"""<div class="app-row">
          <div>
            <strong>{html.escape(str(app["name"]))}</strong>
            <span class="muted">v{html.escape(str(app["versionName"]))} (code {app["versionCode"]}) &bull; {app["sizeMb"]} MB</span><br/>
            <code>{html.escape(str(app["packageName"]))}</code>
          </div>
          <a class="btn secondary" href="{html.escape(str(app["path"]))}">Download</a>
        </div>"""
        for app in managed_apps
    )

    total_lines, mapped_domains = hosts_stats

    return f"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>de-goop Provisioning Gateway</title>
  <style>
    :root {{
      --bg: #0f172a;
      --card: #1e293b;
      --border: #334155;
      --text: #f8fafc;
      --muted: #94a3b8;
      --accent: #38bdf8;
      --ok-bg: #064e3b;
      --ok-text: #6ee7b7;
      --err-bg: #7f1d1d;
      --err-text: #fca5a5;
    }}
    * {{ box-sizing: border-box; }}
    body {{
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: var(--bg);
      color: var(--text);
      line-height: 1.5;
    }}
    .wrap {{
      max-width: 1120px;
      margin: 0 auto;
      padding: 28px 20px 48px;
    }}
    header {{
      display: flex;
      flex-wrap: wrap;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      margin-bottom: 24px;
      border-bottom: 1px solid var(--border);
      padding-bottom: 16px;
    }}
    h1 {{
      margin: 0;
      font-size: 1.55rem;
      letter-spacing: -0.02em;
    }}
    .sub {{
      margin: 4px 0 0;
      color: var(--muted);
      font-size: 0.92rem;
    }}
    .muted {{
      color: var(--muted);
      font-size: 0.85rem;
      margin-left: 6px;
    }}
    .badge {{
      display: inline-block;
      padding: 6px 12px;
      border-radius: 999px;
      font-size: 0.85rem;
      font-weight: 600;
    }}
    .badge.ok {{ background: var(--ok-bg); color: var(--ok-text); }}
    .badge.err {{ background: var(--err-bg); color: var(--err-text); }}
    .grid {{
      display: grid;
      grid-template-columns: 400px 1fr;
      gap: 24px;
      align-items: start;
    }}
    @media (max-width: 880px) {{
      .grid {{ grid-template-columns: 1fr; }}
    }}
    .card {{
      background: var(--card);
      border: 1px solid var(--border);
      border-radius: 14px;
      padding: 20px;
    }}
    .qr-box {{
      background: #ffffff;
      border-radius: 12px;
      padding: 18px;
      display: flex;
      justify-content: center;
      align-items: center;
      margin-bottom: 14px;
    }}
    .qr-box img {{
      width: 100%;
      max-width: 340px;
      height: auto;
      display: block;
    }}
    .btn-row {{
      display: flex;
      flex-wrap: wrap;
      gap: 10px;
      margin-top: 12px;
    }}
    a.btn, button.btn {{
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
      background: var(--accent);
      color: #082f49;
      font-weight: 700;
      font-size: 0.9rem;
      padding: 9px 14px;
      border-radius: 8px;
      border: none;
      text-decoration: none;
      cursor: pointer;
    }}
    a.btn.secondary, button.btn.secondary {{
      background: #334155;
      color: var(--text);
    }}
    h2 {{
      margin: 0 0 12px;
      font-size: 1.12rem;
    }}
    ol.steps {{
      margin: 0;
      padding-left: 20px;
    }}
    ol.steps li {{
      margin-bottom: 10px;
    }}
    .callout {{
      background: rgba(56, 189, 248, 0.1);
      border: 1px solid rgba(56, 189, 248, 0.35);
      border-radius: 10px;
      padding: 12px 14px;
      font-size: 0.9rem;
      margin-bottom: 14px;
    }}
    code {{
      background: #0f172a;
      border: 1px solid #334155;
      padding: 2px 6px;
      border-radius: 5px;
      font-size: 0.86em;
      color: #7dd3fc;
      word-break: break-all;
    }}
    pre {{
      background: #0b1120;
      border: 1px solid var(--border);
      border-radius: 10px;
      padding: 14px;
      overflow-x: auto;
      font-size: 0.82rem;
      line-height: 1.45;
      color: #cbd5e1;
      margin: 10px 0 0;
    }}
    .kv {{
      display: grid;
      grid-template-columns: 165px 1fr;
      gap: 8px 12px;
      font-size: 0.88rem;
      margin-top: 8px;
    }}
    .kv .k {{ color: var(--muted); }}
    .app-row {{
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      padding: 10px 0;
      border-top: 1px solid var(--border);
    }}
    .app-row:first-of-type {{ border-top: none; padding-top: 0; }}
    .form-row {{
      display: grid;
      grid-template-columns: 1fr 1fr;
      gap: 10px;
      margin-top: 10px;
    }}
    label {{
      display: block;
      font-size: 0.82rem;
      color: var(--muted);
      margin-bottom: 4px;
    }}
    input, select {{
      width: 100%;
      padding: 8px 10px;
      border-radius: 8px;
      border: 1px solid var(--border);
      background: #0f172a;
      color: var(--text);
      font-size: 0.9rem;
    }}
    details {{
      margin-top: 14px;
      border-top: 1px solid var(--border);
      padding-top: 12px;
    }}
    summary {{
      cursor: pointer;
      color: var(--accent);
      font-weight: 600;
      font-size: 0.9rem;
    }}
    .stack {{
      display: flex;
      flex-direction: column;
      gap: 18px;
    }}
    .events {{
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 0.82rem;
      color: #cbd5e1;
      background: #0b1120;
      border: 1px solid var(--border);
      border-radius: 10px;
      padding: 12px;
      max-height: 160px;
      overflow-y: auto;
    }}
    .event-line {{ margin-bottom: 4px; }}
    .event-line:last-child {{ margin-bottom: 0; }}
  </style>
</head>
<body>
  <div class="wrap">
    <header>
      <div>
        <h1>de-goop Provisioning Gateway</h1>
        <p class="sub">Scanning this QR code directly starts Android Device Owner enrollment and locks down the phone.</p>
      </div>
      {apk_status_badge}
    </header>

    <div class="grid">
      <div class="card">
        <div class="qr-box">
          <img id="qr-img" src="/qr.svg?{qs}" alt="Android MDM Provisioning QR Code" />
        </div>
        <div style="font-size: 0.86rem; color: var(--muted); text-align: center;">
          Phone downloads DPC from:<br/>
          <code>http://{html.escape(selected_host)}:{PORT}/dumbphone-dpc.apk</code>
        </div>
        <div class="btn-row" style="justify-content: center;">
          <a class="btn" href="/dumbphone-dpc.apk">Download DPC APK</a>
          <a class="btn secondary" href="/qr.png?{qs}" download="provisioning-qr.png">Save QR PNG</a>
          <a class="btn secondary" href="/api/apps" target="_blank">Apps JSON</a>
        </div>

        <form method="GET" action="/" style="margin-top: 16px; border-top: 1px solid var(--border); padding-top: 14px;">
          <label for="host">Server LAN IP (reachable by phone)</label>
          <select id="host" name="host" onchange="this.form.submit()">
            {ip_options}
          </select>

          <details {"open" if wifi_ssid else ""}>
            <summary>Optional: Embed Wi-Fi credentials in QR (zero-touch Wi-Fi)</summary>
            <div style="margin-top: 10px;">
              <label for="wifi_ssid">Wi-Fi SSID</label>
              <input id="wifi_ssid" name="wifi_ssid" value="{html.escape(wifi_ssid)}" placeholder="Leave blank to pick Wi-Fi on phone" />
            </div>
            <div class="form-row">
              <div>
                <label for="wifi_password">Wi-Fi Password</label>
                <input id="wifi_password" name="wifi_password" type="password" value="{html.escape(wifi_password)}" placeholder="Network password" />
              </div>
              <div>
                <label for="wifi_security">Security</label>
                <select id="wifi_security" name="wifi_security">
                  <option value="WPA" {"selected" if wifi_security == "WPA" else ""}>WPA / WPA2 / WPA3</option>
                  <option value="WEP" {"selected" if wifi_security == "WEP" else ""}>WEP</option>
                  <option value="NONE" {"selected" if wifi_security == "NONE" else ""}>Open (None)</option>
                </select>
              </div>
            </div>
            <div class="btn-row">
              <button class="btn" type="submit">Update QR Code</button>
              <a class="btn secondary" href="/?host={urllib.parse.quote(selected_host)}">Clear Wi-Fi</a>
            </div>
          </details>
        </form>
      </div>

      <div class="stack">
        <div class="card">
          <h2>How to Scan &amp; Lock the Phone</h2>
          <div class="callout">
            <strong>Important:</strong> Android only allows QR Device Owner lockdown from a <strong>factory-reset Welcome screen</strong>. Once enrolled, open the <strong>MDM Apps</strong> icon on the phone to update the browser/DPC in-place and install/update <strong>Kreving</strong> silently without wiping.
          </div>
          <ol class="steps">
            <li><strong>Factory reset</strong> the Android phone so it starts at the initial <strong>Welcome / Start</strong> setup screen.</li>
            <li>Tap any blank area around the Welcome title <strong>6 times in rapid succession</strong> until the Android QR setup camera opens.</li>
            <li>Connect to your local Wi-Fi (<code>{html.escape(selected_host)}</code> subnet) when prompted — or embed Wi-Fi credentials in the QR on the left.</li>
            <li>Scan the QR code on the left. Android downloads <code>dumbphone-dpc.apk</code> from port <code>{PORT}</code>, activates Device Owner MDM, keeps global DNS unfiltered, and launches with <strong>Filtered Browser</strong> + <strong>MDM Apps</strong>.</li>
          </ol>
        </div>

        <div class="card">
          <h2>Managed APKs Served to Phone (<code>/api/apps</code>)</h2>
          {app_rows_html}
        </div>

        <div class="card">
          <h2>Live Phone Provisioning Activity</h2>
          <div id="events" class="events">Waiting for phone to scan QR or fetch managed APKs...</div>
        </div>

        <div class="card">
          <h2>Active Build &amp; Policy Summary</h2>
          <div class="kv">
            <div class="k">Package / Receiver</div>
            <div><code>{ADMIN_COMPONENT}</code></div>
            <div class="k">Signer SHA-256 (B64)</div>
            <div><code>{html.escape(str(meta["cert_sha256_base64"]))}</code></div>
            <div class="k">Global DNS Policy</div>
            <div>Control D social filter (<code>no-ads-malware-porn-gambling-social.freedns.controld.com</code>) for DNS-level blocking of listed domains + ads. Chrome additionally enforces a managed <code>URLBlocklist</code> (YouTube, Netflix, Douyin and ~28 social/content domains) pushed by the DPC. The <strong>Load messages (10s)</strong> button temporarily switches to adblock-only DNS (<code>dns.adguard-dns.com</code>), then reverts.</div>
            <div class="k">Restrictions</div>
            <div><code>DISALLOW_INSTALL_UNKNOWN_SOURCES</code>, <code>DISALLOW_SAFE_BOOT</code>, <code>DISALLOW_FACTORY_RESET</code>, <code>DISALLOW_ADD_USER</code>, <code>DISALLOW_DEBUGGING_FEATURES</code></div>
            <div class="k">App Enforcement</div>
            <div>Default-allow Play Store + instant suspension/hiding of social feeds &amp; third-party browsers (<code>ACTION_PACKAGE_ADDED</code> + boot sweep)</div>
            <div class="k">Embedded Blocklist</div>
            <div>{mapped_domains:,} blocked host records ({total_lines:,} lines) in <code>assets/hosts.txt</code>, synced daily via <code>HostsSyncWorker</code>, plus hardcoded main social domains (YouTube, Douyin) in <code>FilteredWebViewActivity</code></div>
          </div>
        </div>

        <div class="card">
          <div style="display: flex; justify-content: space-between; align-items: center;">
            <h2 style="margin: 0;">Provisioning JSON Payload</h2>
            <button class="btn secondary" type="button" onclick="navigator.clipboard.writeText(document.getElementById('json-pre').textContent)">Copy JSON</button>
          </div>
          <pre id="json-pre">{html.escape(payload_json)}</pre>
        </div>
      </div>
    </div>
  </div>
  <script>
    async function refreshEvents() {{
      try {{
        const res = await fetch('/api/events', {{ cache: 'no-store' }});
        if (!res.ok) return;
        const items = await res.json();
        const box = document.getElementById('events');
        if (!items.length) return;
        box.innerHTML = items.map(e =>
          `<div class="event-line">[${{e.time}}] <strong>${{e.kind}}</strong> from ${{e.ip}} — ${{e.detail}}</div>`
        ).join('');
      }} catch (_) {{}}
    }}
    setInterval(refreshEvents, 2000);
    refreshEvents();
  </script>
</body>
</html>
"""


class ProvisioningHandler(BaseHTTPRequestHandler):
    server_version = "de-goop/1.0"

    def _parse_params(self) -> tuple[str, urllib.parse.ParseResult, dict[str, str]]:
        parsed = urllib.parse.urlparse(self.path)
        query = urllib.parse.parse_qs(parsed.query)
        candidates = detect_candidate_ips()
        host = query.get("host", [candidates[0]])[0]
        if host not in candidates:
            host = candidates[0]
        params = {
            "host": host,
            "wifi_ssid": query.get("wifi_ssid", [""])[0].strip(),
            "wifi_password": query.get("wifi_password", [""])[0],
            "wifi_security": query.get("wifi_security", ["WPA"])[0].strip() or "WPA",
        }
        return parsed.path, parsed, params

    def _base_url_from_request(self, fallback_host: str) -> str:
        host_header = (self.headers.get("Host") or "").strip()
        if host_header:
            return f"http://{host_header}"
        return f"http://{fallback_host}:{PORT}"

    def _serve_apk(self, apk_file: Path, head_only: bool) -> None:
        total_size = apk_file.stat().st_size
        if head_only:
            record_event("APK HEAD", self.client_address[0], f"{apk_file.name} ({total_size} bytes)")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Length", str(total_size))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Disposition", f'attachment; filename="{apk_file.name}"')
            self.end_headers()
            return

        range_header = self.headers.get("Range")
        start = 0
        end = total_size - 1
        status = HTTPStatus.OK

        if range_header and range_header.startswith("bytes="):
            byte_range = range_header[len("bytes="):].split(",")[0].strip()
            if "-" in byte_range:
                s_part, e_part = byte_range.split("-", 1)
                if s_part:
                    start = int(s_part)
                if e_part:
                    end = min(int(e_part), total_size - 1)
                if start > end or start >= total_size:
                    self.send_error(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    return
                status = HTTPStatus.PARTIAL_CONTENT

        length = end - start + 1
        self.send_response(status)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(length))
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Disposition", f'attachment; filename="{apk_file.name}"')
        if status == HTTPStatus.PARTIAL_CONTENT:
            self.send_header("Content-Range", f"bytes {start}-{end}/{total_size}")
        self.end_headers()

        sent = 0
        with apk_file.open("rb") as f:
            f.seek(start)
            remaining = length
            while remaining > 0:
                chunk = f.read(min(65536, remaining))
                if not chunk:
                    break
                self.wfile.write(chunk)
                sent += len(chunk)
                remaining -= len(chunk)
        record_event("APK DOWNLOAD", self.client_address[0], f"{apk_file.name}: {sent:,} bytes")

    def do_HEAD(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        apk_file = resolve_apk_path(parsed.path)
        if parsed.path == "/dumbphone-dpc.apk" or parsed.path.startswith("/apks/") or parsed.path == "/kreving.apk":
            if apk_file is None:
                self.send_error(HTTPStatus.NOT_FOUND, "APK not found")
                return
            self._serve_apk(apk_file, head_only=True)
            return
        self.send_response(HTTPStatus.OK)
        self.end_headers()

    def do_GET(self) -> None:
        path, _, params = self._parse_params()
        meta = get_apk_metadata()
        candidates = detect_candidate_ips()

        if path == "/":
            hosts_stats = count_hosts_entries()
            body = render_index_html(
                selected_host=params["host"],
                candidate_ips=candidates,
                meta=meta,
                hosts_stats=hosts_stats,
                wifi_ssid=params["wifi_ssid"],
                wifi_password=params["wifi_password"],
                wifi_security=params["wifi_security"],
            ).encode("utf-8")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
            return

        if path == "/api/apps":
            base_url = self._base_url_from_request(params["host"])
            apps = build_managed_apk_entries(base_url)
            body = json.dumps({"apps": apps}, indent=2).encode("utf-8")
            record_event("APP CATALOG", self.client_address[0], f"Listed {len(apps)} managed APKs")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
            return

        if path == "/api/events":
            with EVENTS_LOCK:
                body = json.dumps(list(RECENT_EVENTS)).encode("utf-8")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
            return

        if path == "/provisioning.json":
            payload = build_provisioning_payload(
                params["host"],
                PORT,
                str(meta["cert_sha256_base64"]),
                wifi_ssid=params["wifi_ssid"],
                wifi_password=params["wifi_password"],
                wifi_security=params["wifi_security"],
            )
            body = (json.dumps(payload, indent=2) + "\n").encode("utf-8")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
            return

        if path in ("/qr.svg", "/qr.png"):
            payload = build_provisioning_payload(
                params["host"],
                PORT,
                str(meta["cert_sha256_base64"]),
                wifi_ssid=params["wifi_ssid"],
                wifi_password=params["wifi_password"],
                wifi_security=params["wifi_security"],
            )
            payload_compact = json.dumps(payload, separators=(",", ":"))
            fmt = "svg" if path.endswith(".svg") else "png"
            data = generate_qr_bytes(payload_compact, fmt)
            self.send_response(HTTPStatus.OK)
            self.send_header(
                "Content-Type",
                "image/svg+xml; charset=utf-8" if fmt == "svg" else "image/png",
            )
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)
            return

        apk_file = resolve_apk_path(path)
        if apk_file is not None:
            self._serve_apk(apk_file, head_only=False)
            return

        self.send_error(HTTPStatus.NOT_FOUND, "Not Found")


def main() -> None:
    write_default_artifacts()
    ThreadingHTTPServer.allow_reuse_address = True
    server = ThreadingHTTPServer(("0.0.0.0", PORT), ProvisioningHandler)
    ips = detect_candidate_ips()
    print(f"de-goop Provisioning Server listening on http://0.0.0.0:{PORT}")
    print(f"Open in browser: http://localhost:{PORT} or http://{ips[0]}:{PORT}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
