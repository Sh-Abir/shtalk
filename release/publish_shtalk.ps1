$ErrorActionPreference = 'Stop'
try {
    $bundle = Split-Path -Parent $PSScriptRoot
    $stage = Join-Path $PSScriptRoot 'staging'
    $manifestSource = Join-Path $stage 'update.json'
    $appRoot = 'E:\Amader Net Complain app\runtime\AmaderNetHosting\complaint_app'
    $publicRoot = Join-Path $appRoot 'static'
    $target = Join-Path $publicRoot 'downloads\shtalk'
    $backupRoot = 'E:\Amader Net Complain app\runtime\AmaderNetHosting\backups'
    $expectedSigner = 'decc6b2f833e2957725011ea565a8832b78a2d8b5f64cc599a766c43ed78126a'

    $principal = [Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
    if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
        throw 'Administrator approval is required to publish files into the protected website folder.'
    }
    if (-not (Test-Path -LiteralPath $manifestSource)) { throw 'The staged update manifest is missing.' }

    $manifest = Get-Content -LiteralPath $manifestSource -Raw | ConvertFrom-Json
    $versionCode = [int]$manifest.versionCode
    $versionName = [string]$manifest.versionName
    $apkUrl = [string]$manifest.apkUrl
    $apkUri = [Uri]$apkUrl
    if ($apkUri.Scheme -ne 'https' -or $apkUri.Host -ne 'amader-net.com' -or
        -not $apkUri.AbsolutePath.StartsWith('/static/downloads/shtalk/', [StringComparison]::OrdinalIgnoreCase)) {
        throw 'The manifest apkUrl is not the expected HTTPS ShTalk download path.'
    }
    $apkName = Split-Path -Leaf $apkUri.AbsolutePath
    if ($apkName -notlike 'shtalk-*.apk') { throw 'Unexpected staged APK name.' }
    $apkSource = Join-Path $stage $apkName
    if (-not (Test-Path -LiteralPath $apkSource)) { throw "The staged APK $apkName is missing." }

    # The manifest, Gradle config, APK metadata and signature must all agree.
    $gradle = Get-Content -LiteralPath (Join-Path $bundle 'app\build.gradle.kts') -Raw
    if ($gradle -notmatch "versionCode\s*=\s*$versionCode" -or
        $gradle -notmatch "versionName\s*=\s*""$([regex]::Escape($versionName))""") {
        throw 'The manifest version does not match app/build.gradle.kts.'
    }
    $expectedHash = (Get-FileHash -LiteralPath $apkSource -Algorithm SHA256).Hash.ToLowerInvariant()
    if (([string]$manifest.sha256).ToLowerInvariant() -ne $expectedHash) {
        throw 'The staged APK does not match the release manifest checksum.'
    }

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

    $aapt = Find-SdkTool 'aapt.exe'
    $apksigner = Find-SdkTool 'apksigner.bat'
    if (-not $aapt -or -not $apksigner) {
        throw 'Android SDK build-tools (aapt.exe and apksigner.bat) are required to verify the staged APK.'
    }
    $badging = & $aapt dump badging $apkSource
    if ($LASTEXITCODE -ne 0) { throw 'Could not read the staged APK badging.' }
    $badgingText = $badging -join "`n"
    if ($badgingText -notmatch "package: name='com\.amader\.dialing'") { throw 'Unexpected APK package name.' }
    if ($badgingText -notmatch "versionCode='$versionCode'") { throw 'APK versionCode does not match the manifest.' }
    if ($badgingText -notmatch "versionName='$([regex]::Escape($versionName))'") { throw 'APK versionName does not match the manifest.' }
    if ($badgingText -match 'application-debuggable') { throw 'The release APK must not be debuggable.' }

    if (-not $env:JAVA_HOME) {
        $studioJbr = 'C:\Program Files\Android\Android Studio\jbr'
        if (Test-Path -LiteralPath $studioJbr) { $env:JAVA_HOME = $studioJbr }
    }
    # apksigner prints JVM warnings to stderr on modern JBRs; those are not
    # verification failures, so native stderr must not be promoted to an error.
    $previousErrorAction = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $certs = & $apksigner verify --print-certs $apkSource 2>&1
    $signerExit = $LASTEXITCODE
    $ErrorActionPreference = $previousErrorAction
    if ($signerExit -ne 0) { throw 'The staged APK signature is invalid.' }
    if (($certs -join "`n") -notmatch [regex]::Escape($expectedSigner)) {
        throw 'The staged APK is not signed with the expected ShTalk signer.'
    }

    if (-not (Test-Path -LiteralPath $publicRoot)) { throw 'The existing Amader Net public static folder was not found.' }
    New-Item -ItemType Directory -Path $target -Force | Out-Null

    $oldFiles = @($apkName, 'update.json') | ForEach-Object { Join-Path $target $_ } | Where-Object { Test-Path -LiteralPath $_ }
    if ($oldFiles.Count -gt 0) {
        $backup = Join-Path $backupRoot ('shtalk-release-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
        New-Item -ItemType Directory -Path $backup -Force | Out-Null
        foreach ($file in $oldFiles) { Copy-Item -LiteralPath $file -Destination $backup -Force }
    }

    $publishedApk = Join-Path $target $apkName
    Copy-Item -LiteralPath $apkSource -Destination $publishedApk -Force
    Copy-Item -LiteralPath $manifestSource -Destination (Join-Path $target 'update.json') -Force
    $publishedHash = (Get-FileHash -LiteralPath $publishedApk -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($publishedHash -ne $expectedHash) { throw 'The published APK checksum verification failed.' }

    $localResult = 'not verified'
    try {
        $local = Invoke-WebRequest -UseBasicParsing -Uri 'http://127.0.0.1:18880/static/downloads/shtalk/update.json' -TimeoutSec 15
        $localManifest = $local.Content | ConvertFrom-Json
        if ($local.StatusCode -eq 200 -and [int]$localManifest.versionCode -eq $versionCode) {
            $localResult = "HTTP 200, versionCode $versionCode"
        } else { $localResult = 'Local route version mismatch' }
    } catch { $localResult = $_.Exception.Message }

    $publicResult = 'not verified'
    try {
        $public = Invoke-WebRequest -UseBasicParsing -Uri 'https://amader-net.com/static/downloads/shtalk/update.json' -TimeoutSec 20
        $publicManifest = $public.Content | ConvertFrom-Json
        if ($public.StatusCode -eq 200 -and [int]$publicManifest.versionCode -eq $versionCode -and
            ([string]$publicManifest.sha256).ToLowerInvariant() -eq $expectedHash) {
            $publicResult = "HTTPS HTTP 200, versionCode $versionCode, checksum matches"
        } else { $publicResult = 'HTTPS response did not match the prepared release manifest' }
    } catch { $publicResult = $_.Exception.Message }

    $result = [pscustomobject]@{
        release = "Shtalk $versionName"
        apkName = $apkName
        apkBytes = (Get-Item -LiteralPath $publishedApk).Length
        sha256 = $publishedHash
        signerSha256 = $expectedSigner
        localUrlCheck = $localResult
        publicUrlCheck = $publicResult
        websiteHtmlChanged = $false
    }
    $resultJson = $result | ConvertTo-Json -Depth 3
    [IO.File]::WriteAllText((Join-Path $stage 'publish-result.json'), $resultJson, [Text.UTF8Encoding]::new($false))
    Write-Output $resultJson
} catch {
    [IO.File]::WriteAllText((Join-Path $PSScriptRoot 'publish-error.txt'), ($_ | Out-String), [Text.UTF8Encoding]::new($false))
    throw
}
