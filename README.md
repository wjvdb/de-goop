# de-goop

Android Device Owner "dumbphone" MDM: QR provisioning, app denylist enforcement,
a filtered WebView browser, and silent app installation from a local server.

## Layout

- `server.py` — provisioning & managed-APK HTTP server (port 4466): QR payload,
  APK catalog, split-APK bundles, event log.
- `dumbphone-dpc/` — Android Device Owner app (Kotlin/Gradle): policy enforcement,
  app denylist, filtered browser, silent PackageInstaller installs.
- `guide.md` — full Ubuntu build & provisioning guide.

## Setup

Follow `guide.md`. Signing keys, APKs and the downloaded blocklist are intentionally
not committed — generate your own keystore and fetch the blocklist as described there.

## Security note

`guide.md` contains example keystore passwords from the original setup. Replace them
with your own before sharing this repository anywhere.
