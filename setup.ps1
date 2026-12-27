# de-goop one-time setup - Windows (PowerShell)
# Generates a signing key, signs the app, starts the server, opens the browser.
$ErrorActionPreference = "Stop"

function Log($msg) { Write-Host "[de-goop] $msg" }
function Fail($msg) { Write-Host "[de-goop] ERROR: $msg" -ForegroundColor Red; exit 1 }

# --- Prerequisites: Python 3 + JDK 17+ (offer to install missing ones) ---
function Get-PythonCommand {
    foreach ($candidate in @('python', 'python3', 'py')) {
        if (Get-Command $candidate -ErrorAction SilentlyContinue) {
            $v = & $candidate -c "import sys; print(sys.version_info.major)" 2>$null
            if ($LASTEXITCODE -eq 0 -and "$v".Trim() -eq "3") { return $candidate }
        }
    }
    return $null
}

function Get-JavaMajor {
    if (-not (Get-Command java -ErrorAction SilentlyContinue)) { return $null }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { $line = (& java -version 2>&1 | Select-Object -First 1) }
    finally { $ErrorActionPreference = $prev }
    if ($line -match 'version "([^"]+)"') {
        $ver = $matches[1]
        if ($ver -match '^1\.(\d+)') { return [int]$matches[1] }
        if ($ver -match '^(\d+)') { return [int]$matches[1] }
    }
    return $null
}

function Test-Jdk {
    if (-not (Get-Command keytool -ErrorAction SilentlyContinue)) { return $false }
    $major = Get-JavaMajor
    return ($null -ne $major -and $major -ge 17)
}

function Ask-YesNo($prompt) {
    try { $reply = Read-Host "$prompt [Y/n]" } catch { return $false }
    if ([string]::IsNullOrWhiteSpace($reply)) { return $true }
    return $reply -match '^[Yy]'
}

function Refresh-Path {
    $env:Path = [Environment]::GetEnvironmentVariable('Path', 'Machine') + ';' + [Environment]::GetEnvironmentVariable('Path', 'User')
}

$Py = Get-PythonCommand
if ($null -eq $Py) {
    Log "Python 3 was not found."
    if (Ask-YesNo "Install Python 3 automatically with winget?") {
        if (Get-Command winget -ErrorAction SilentlyContinue) {
            Log "Installing Python 3..."
            winget install -e --id Python.Python.3.12 --accept-package-agreements --accept-source-agreements
            if ($LASTEXITCODE -ne 0) { Fail "winget could not install Python 3. Install it yourself: https://www.python.org/downloads/" }
            Refresh-Path
        } else {
            Fail "winget is not available. Install Python 3 yourself: https://www.python.org/downloads/"
        }
    } else {
        Fail "Install Python 3 yourself first: https://www.python.org/downloads/"
    }
    $Py = Get-PythonCommand
    if ($null -eq $Py) { Fail "Python 3 is still not available after install (restart PowerShell and re-run, or add Python to PATH)." }
}

if (-not (Test-Jdk)) {
    Log "A JDK 17+ (java + keytool) was not found."
    if (Ask-YesNo "Install OpenJDK 17 automatically with winget?") {
        if (Get-Command winget -ErrorAction SilentlyContinue) {
            Log "Installing OpenJDK 17..."
            winget install -e --id Microsoft.OpenJDK.17 --accept-package-agreements --accept-source-agreements
            if ($LASTEXITCODE -ne 0) { Fail "winget could not install OpenJDK 17. Install it yourself: https://adoptium.net/" }
            Refresh-Path
        } else {
            Fail "winget is not available. Install a JDK 17+ yourself: https://adoptium.net/"
        }
    } else {
        Fail "Install a JDK 17+ yourself first: https://adoptium.net/ (or: winget install -e --id Microsoft.OpenJDK.17)"
    }
    if (-not (Test-Jdk)) { Fail "JDK 17+ is still not available after install (restart PowerShell and re-run, or add Java to PATH)." }
}
Log "Prerequisites OK."

$DeGoopHome = if ($env:DEGOOP_HOME) { $env:DEGOOP_HOME } else { "$env:USERPROFILE\de-goop-mdm" }
New-Item -ItemType Directory -Force -Path "$DeGoopHome\apks" | Out-Null
Log "Data directory: $DeGoopHome"

# --- Android build-tools (aapt2, apksigner, zipalign) ---
$BT = "$DeGoopHome\android-sdk\build-tools\34.0.0"
if ($env:ANDROID_HOME -and (Test-Path "$env:ANDROID_HOME\build-tools")) {
    $BT = Get-ChildItem "$env:ANDROID_HOME\build-tools" | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { $_.FullName }
}
# Unique temp paths (never predictable, never shared)
$TempId = [guid]::NewGuid().ToString("N")
$Zip = Join-Path $env:TEMP "degoop-$TempId-build-tools.zip"
$Extract = Join-Path $env:TEMP "degoop-$TempId-bt"
$Aligned = Join-Path $env:TEMP "degoop-$TempId-aligned.apk"
if (-not (Test-Path "$BT\apksigner.bat")) {
    Log "Downloading Android build-tools 34.0.0 (Windows)..."
    Invoke-WebRequest -UseBasicParsing "https://dl.google.com/android/repository/build-tools_r34-windows.zip" -OutFile $Zip
    Expand-Archive $Zip -DestinationPath $Extract
    New-Item -ItemType Directory -Force -Path (Split-Path $BT) | Out-Null
    $inner = Get-ChildItem $Extract -Directory | Select-Object -First 1
    if ($inner) { Move-Item $inner.FullName $BT -Force } else { Move-Item $Extract $BT -Force }
    Remove-Item $Zip -Force -ErrorAction SilentlyContinue
}

# --- Signing key (auto-generated on first run) ---
$Keystore = "$DeGoopHome\degoop-release.jks"
$Props = "$DeGoopHome\keystore.properties"
if (-not (Test-Path $Keystore) -or -not (Test-Path $Props)) {
    Log "Generating new signing key..."
    $pass = (& $Py -c "import secrets; print(secrets.token_urlsafe(24))").Trim()
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & keytool -genkeypair -keystore $Keystore -alias degoop-key `
            -keyalg RSA -keysize 4096 -validity 10000 `
            -storepass $pass -keypass $pass `
            -dname "CN=de-goop Local MDM, OU=Personal, O=de-goop" 2>&1 | Out-Null
        $keytoolCode = $LASTEXITCODE
        if ($keytoolCode -ne 0) { Fail "keytool failed with exit code $keytoolCode" }
    } finally { $ErrorActionPreference = $prev }
    Set-Content -Encoding ASCII $Props "storepass=$pass`nkeypass=$pass"
    # ACL tightening: owner-only access for keystore and properties.
    # icacls is a native command — it does not throw, so check $LASTEXITCODE.
    $icaclsFail = $false
    $out = & icacls $Keystore /inheritance:r /grant:r "$env:USERNAME:F" /T 2>&1
    if ($LASTEXITCODE -ne 0) { $icaclsFail = $true; Log "WARNING: icacls failed for keystore (exit $LASTEXITCODE): $out" }
    $out = & icacls $Props /inheritance:r /grant:r "$env:USERNAME:F" /T 2>&1
    if ($LASTEXITCODE -ne 0) { $icaclsFail = $true; Log "WARNING: icacls failed for props (exit $LASTEXITCODE): $out" }
    if ($icaclsFail) { Fail "ACL tightening failed for the signing key — fix permissions before using it." }
    Log "Key created: $Keystore (keep it safe - it signs all future updates)"
}
$propLines = Get-Content $Props
$storepass = ($propLines | Where-Object { $_ -like 'storepass=*' } | Select-Object -First 1).Substring('storepass='.Length).Trim()
$keypass = ($propLines | Where-Object { $_ -like 'keypass=*' } | Select-Object -First 1).Substring('keypass='.Length).Trim()
if ([string]::IsNullOrEmpty($storepass) -or [string]::IsNullOrEmpty($keypass)) {
    Fail "Could not read signing password from $Props; delete $Keystore and $Props and re-run."
}

# --- Download prebuilt unsigned app + server if missing ---
$BaseUrl = "https://github.com/wjvdb/de-goop/releases/latest/download"

function Get-ExpectedDigest($assetName) {
    try {
        $release = Invoke-RestMethod -UseBasicParsing -Method Get -Uri "https://api.github.com/repos/wjvdb/de-goop/releases/latest" -Headers @{ "Accept" = "application/vnd.github+json"; "User-Agent" = "de-goop-setup" }
        foreach ($a in $release.assets) {
            if ($a.name -eq $assetName -and $a.digest -like "sha256:*") {
                return ($a.digest -replace "^sha256:", "").ToLower()
            }
        }
    } catch { }
    return $null
}

function Verify-FileSha256($path, $expected, $label) {
    if ([string]::IsNullOrEmpty($expected)) {
        if ($env:DEGOOP_SKIP_VERIFY -eq '1') {
            Log "WARNING: DEGOOP_SKIP_VERIFY=1 - skipping verification of $label. Do not trust an unverified download."
            return
        }
        Fail "Could not read expected SHA-256 for $label from the GitHub release. Aborting; do not install unverified files. (Set DEGOOP_SKIP_VERIFY=1 for offline use.)"
    }
    $actual = (Get-FileHash -Algorithm SHA256 $path).Hash.ToLower()
    if ($actual -ne $expected.ToLower()) {
        Log "Stale or corrupted $label (expected $expected, got $actual); re-downloading from latest release..."
        Remove-Item $path -Force -ErrorAction SilentlyContinue
        try {
            Invoke-WebRequest -UseBasicParsing "$BaseUrl/$label" -OutFile $path
        } catch {
            Remove-Item $path -Force -ErrorAction SilentlyContinue
            Fail "Could not re-download $label from the latest release. Aborting."
        }
        $actual = (Get-FileHash -Algorithm SHA256 $path).Hash.ToLower()
        if ($actual -ne $expected.ToLower()) {
            Remove-Item $path -Force -ErrorAction SilentlyContinue
            Fail "SHA-256 mismatch for $label after re-download (expected $expected, got $actual). Aborting; do not run unverified downloads."
        }
    }
    Log "SHA-256 verified for $label"
}

if (-not (Test-Path "$DeGoopHome\dumbphone-dpc-unsigned.apk")) {
    Invoke-WebRequest -UseBasicParsing "$BaseUrl/dumbphone-dpc-unsigned.apk" -OutFile "$DeGoopHome\dumbphone-dpc-unsigned.apk"
}
if (-not (Test-Path "$DeGoopHome\server.py")) {
    Invoke-WebRequest -UseBasicParsing "$BaseUrl/server.py" -OutFile "$DeGoopHome\server.py"
}
Verify-FileSha256 "$DeGoopHome\dumbphone-dpc-unsigned.apk" (Get-ExpectedDigest "dumbphone-dpc-unsigned.apk") "dumbphone-dpc-unsigned.apk"
Verify-FileSha256 "$DeGoopHome\server.py" (Get-ExpectedDigest "server.py") "server.py"

# --- Sign ---
Log "Signing dumbphone-dpc.apk..."
& "$BT\zipalign.exe" -f -p 4 "$DeGoopHome\dumbphone-dpc-unsigned.apk" $Aligned
$env:DEGOOP_STOREPASS = $storepass
$env:DEGOOP_KEYPASS = $keypass
try {
    & "$BT\apksigner.bat" sign --ks $Keystore --ks-key-alias degoop-key `
        --ks-pass "env:DEGOOP_STOREPASS" --key-pass "env:DEGOOP_KEYPASS" `
        --out "$DeGoopHome\dumbphone-dpc.apk" $Aligned
} finally {
    Remove-Item Env:DEGOOP_STOREPASS -ErrorAction SilentlyContinue
    Remove-Item Env:DEGOOP_KEYPASS -ErrorAction SilentlyContinue
    Remove-Item $Aligned -Force -ErrorAction SilentlyContinue
}
if ($LASTEXITCODE -ne 0) { Fail "apksigner failed" }

# --- Start server ---
$Port = if ($env:MDM_PORT) { $env:MDM_PORT } else { "4466" }
Log "Starting server on port $Port..."
$env:DEGOOP_HOME = $DeGoopHome
$env:ANDROID_HOME = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$DeGoopHome\android-sdk" }
Start-Process -FilePath $Py -ArgumentList "$DeGoopHome\server.py" `
    -WorkingDirectory $DeGoopHome `
    -RedirectStandardOutput "$DeGoopHome\server.log" `
    -RedirectStandardError "$DeGoopHome\server.err.log" `
    -WindowStyle Hidden |
    ForEach-Object { Set-Content "$DeGoopHome\server.pid" $_.Id }
Start-Sleep -Seconds 3

$Url = "http://localhost:$Port"
Log "Server started. Opening $Url"
Start-Process $Url

Log "Done. On the phone: factory reset -> tap welcome title 6 times -> scan the QR in your browser."
