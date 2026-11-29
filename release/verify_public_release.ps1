$ErrorActionPreference = 'Stop'
$stage = Join-Path $PSScriptRoot 'staging'
$manifest = Get-Content -LiteralPath (Join-Path $stage 'update.json') -Raw | ConvertFrom-Json
$versionCode = [int]$manifest.versionCode
$versionName = [string]$manifest.versionName
$expectedSigner = 'decc6b2f833e2957725011ea565a8832b78a2d8b5f64cc599a766c43ed78126a'
$tempApk = Join-Path $env:TEMP ('shtalk-public-check-' + [guid]::NewGuid().ToString('N') + '.apk')

function Find-SdkTool([string]$name) {
    $roots = @()
    if ($env:ANDROID_HOME) { $roots += $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT) { $roots += $env:ANDROID_SDK_ROOT }
    if ($env:LOCALAPPDATA) { $roots += (Join-Path $env:LOCALAPPDATA 'Android\Sdk') }
    foreach ($root in ($roots | Select-Object -Unique)) {
        $toolsDir = Join-Path $root 'build-tools'
        if (-not (Test-Path -LiteralPath $toolsDir)) { continue }
        $found = Get-ChildItem -LiteralPath $toolsDir -Directory -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending | ForEach-Object {
                $candidate = Join-Path $_.FullName $name
                if (Test-Path -LiteralPath $candidate) { $candidate }
            } | Select-Object -First 1
        if ($found) { return $found }
    }
    return $null
}

try {
    $aapt = Find-SdkTool 'aapt.exe'
    $apksigner = Find-SdkTool 'apksigner.bat'
    if (-not $aapt -or -not $apksigner) {
        throw 'Android SDK build-tools (aapt.exe and apksigner.bat) are required.'
    }

    $remoteManifest = Invoke-RestMethod -Uri 'https://amader-net.com/static/downloads/shtalk/update.json' -TimeoutSec 20
    if ([int]$remoteManifest.versionCode -ne $versionCode -or
        ([string]$remoteManifest.sha256).ToLowerInvariant() -ne ([string]$manifest.sha256).ToLowerInvariant()) {
        throw 'The public release manifest does not match the prepared release.'
    }

    Invoke-WebRequest -UseBasicParsing -Uri ([string]$manifest.apkUrl) -OutFile $tempApk -TimeoutSec 120
    $remoteHash = (Get-FileHash -LiteralPath $tempApk -Algorithm SHA256).Hash.ToLowerInvariant()
    $remoteBytes = (Get-Item -LiteralPath $tempApk).Length
    if ($remoteHash -ne ([string]$manifest.sha256).ToLowerInvariant()) {
        throw 'The public APK download failed SHA-256 verification.'
    }

    $badging = & $aapt dump badging $tempApk
    if ($LASTEXITCODE -ne 0) { throw 'Could not read the public APK badging.' }
    $badgingText = $badging -join "`n"
    if ($badgingText -notmatch "package: name='com\.amader\.dialing'") { throw 'Unexpected public APK package name.' }
    if ($badgingText -notmatch "versionCode='$versionCode'") { throw 'Public APK versionCode mismatch.' }
    if ($badgingText -notmatch "versionName='$([regex]::Escape($versionName))'") { throw 'Public APK versionName mismatch.' }
    if ($badgingText -match 'application-debuggable') { throw 'The public APK must not be debuggable.' }

    if (-not $env:JAVA_HOME) {
        $studioJbr = 'C:\Program Files\Android\Android Studio\jbr'
        if (Test-Path -LiteralPath $studioJbr) { $env:JAVA_HOME = $studioJbr }
    }
    # JVM warnings on stderr are not signature verification failures.
    $previousErrorAction = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $certs = & $apksigner verify --print-certs $tempApk 2>&1
    $signerExit = $LASTEXITCODE
    $ErrorActionPreference = $previousErrorAction
    if ($signerExit -ne 0) { throw 'The public APK signature is invalid.' }
    if (($certs -join "`n") -notmatch [regex]::Escape($expectedSigner)) {
        throw 'The public APK is not signed with the expected ShTalk signer.'
    }

    [pscustomobject]@{
        manifest = 'HTTPS verified'
        apk = 'HTTPS downloaded and verified'
        bytes = $remoteBytes
        sha256 = $remoteHash
        versionCode = $versionCode
        versionName = $versionName
        signerSha256 = $expectedSigner
        debuggable = $false
    } | ConvertTo-Json -Depth 3
} finally {
    if (Test-Path -LiteralPath $tempApk) { Remove-Item -LiteralPath $tempApk -Force }
}
