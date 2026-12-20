# de-goop one-time setup — Windows (PowerShell)
# Generates a signing key, signs the app, starts the server, opens the browser.
$ErrorActionPreference = "Stop"

function Log($msg) { Write-Host "[de-goop] $msg" }
function Fail($msg) { Write-Host "[de-goop] ERROR: $msg" -ForegroundColor Red; exit 1 }

if (-not (Get-Command python -ErrorAction SilentlyContinue) -and -not (Get-Command python3 -ErrorAction SilentlyContinue)) {
    Fail "Python 3 is required (https://python.org/downloads)"
}
$Py = if (Get-Command python -ErrorAction SilentlyContinue) { "python" } else { "python3" }
if (-not (Get-Command keytool -ErrorAction SilentlyContinue)) {
    Fail "A JDK is required (keytool) — install Java 17+ and ensure it is on PATH"
}

$DeGoopHome = if ($env:DEGOOP_HOME) { $env:DEGOOP_HOME } else { "$env:USERPROFILE\de-goop-mdm" }
New-Item -ItemType Directory -Force -Path "$DeGoopHome\apks" | Out-Null
Log "Data directory: $DeGoopHome"

# --- Android build-tools (aapt2, apksigner, zipalign) ---
$BT = "$DeGoopHome\android-sdk\build-tools\34.0.0"
if ($env:ANDROID_HOME -aand (Test-Path "$env:ANDROID_HOME\build-tools")) {
    $BT = Get-ChildItem "$env:ANDROID_HOME\build-tools" | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { $_.FullName }
}
if (-not (Test-Path "$BT\apksigner.bat")) {
    Log "Downloading Android build-tools 34.0.0 (Windows)..."
    $zip = "$env:TEMP\degoop-build-tools.zip"
    Invoke-WebRequest "https://dl.google.com/android/repository/build-tools_r34-windows.zip" -OutFile $zip
    $extract = "$env:TEMP\degoop-bt"
    if (Test-Path $extract) { Remove-Item $extract -Recurse -Force }
    Expand-Archive $zip -DestinationPath $extract
    New-Item -ItemType Directory -Force -Path (Split-Path $BT) | Out-Null
    $inner = Get-ChildItem $extract -Directory | Select-Object -First 1
    if ($inner) { Move-Item $inner.FullName $BT -Force } else { Move-Item $extract $BT -Force }
}

# --- Signing key (auto-generated on first run) ---
$Keystore = "$DeGoopHome\degoop-release.jks"
$Props = "$DeGoopHome\keystore.properties"
if (-not (Test-Path $Keystore)) {
    Log "Generating new signing key..."
    $pass = & $Py -c "import secrets; print(secrets.token_urlsafe(24))"
    $pass = $pass.Trim()
    & keytool -genkeypair -keystore $Keystore -alias degoop-key `
        -keyalg RSA -keysize 4096 -validity 10000 `
        -storepass $pass -keypass $pass `
        -dname "CN=de-goop Local MDM, OU=Personal, O=de-goop" | Out-Null
    Set-Content $Props "storepass=$pass`nkeypass=$pass"
    Log "Key created: $Keystore (keep it safe — it signs all future updates)"
}
$props = Get-Content $Props | ForEach-Object { $_ -split '=', 2 } | ForEach-Object { @{ $_[0] = $_[1] } }
$storepass = ($props | Where-Object { $_.storepass }).storepass
$keypass = ($props | Where-Object { $_.keypass }).keypass

# --- Download prebuilt unsigned app + server if missing ---
$BaseUrl = "https://github.com/wjvdb/de-goop/releases/latest/download"
if (-not (Test-Path "$DeGoopHome\dumbphone-dpc-unsigned.apk")) {
    Invoke-WebRequest "$BaseUrl/dumbphone-dpc-unsigned.apk" -OutFile "$DeGoopHome\dumbphone-dpc-unsigned.apk"
}
if (-not (Test-Path "$DeGoopHome\server.py")) {
    Invoke-WebRequest "$BaseUrl/server.py" -OutFile "$DeGoopHome\server.py"
}

# --- Sign ---
Log "Signing dumbphone-dpc.apk..."
& "$BT\zipalign.exe" -f -p 4 "$DeGoopHome\dumbphone-dpc-unsigned.apk" "$env:TEMP\degoop-aligned.apk"
& "$BT\apksigner.bat" sign --ks $Keystore --ks-key-alias degoop-key `
    --ks-pass "pass:$storepass" --key-pass "pass:$keypass" `
    --out "$DeGoopHome\dumbphone-dpc.apk" "$env:TEMP\degoop-aligned.apk"
if ($LASTEXITCODE -ne 0) { Fail "apksigner failed" }

# --- Start server ---
$Port = if ($env:MDM_PORT) { $env:MDM_PORT } else { "4466" }
Log "Starting server on port $Port..."
$env:DEGOOP_HOME = $DeGoopHome
$env:ANDROID_HOME = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$DeGoopHome\android-sdk" }
Start-Process -FilePath $Py -ArgumentList $DeGoopHome\server.py `
    -WorkingDirectory $DeGoopHome `
    -WindowStyle Hidden |
    ForEach-Object { Set-Content "$DeGoopHome\server.pid" $_.Id }
Start-Sleep -Seconds 3

$Url = "http://localhost:$Port"
Log "Server started. Opening $Url"
Start-Process $Url

Log "Done. On the phone: factory reset -> tap welcome title 6 times -> scan the QR in your browser."
