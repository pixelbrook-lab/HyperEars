# Installs only this fork's release certificate. No root, package removal or configuration changes.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ApkPath,
    [string]$Serial,
    [string]$AdbPath = 'adb',
    [string]$BuildTools,
    [switch]$VerifyOnly
)

$ErrorActionPreference = 'Stop'
$expectedSigner = '1cd14de0be0345df8d54b0c1bda3562c4328cbd7b229729ead524714be921ea4'
$apk = (Get-Item -LiteralPath $ApkPath -ErrorAction Stop).FullName
$checksum = (Get-Content -LiteralPath "$apk.sha256" -Raw).Trim()
if ($checksum -notmatch '^([A-Fa-f0-9]{64})(?:\s+\*?[^\r\n]+)?$') {
    throw 'Invalid .sha256 file.'
}
if ((Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash -ne $Matches[1]) {
    throw 'APK checksum mismatch. Download the matching APK and checksum again.'
}
if (-not $BuildTools) {
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }
    if (-not $sdk) { throw 'Specify -BuildTools or set ANDROID_HOME.' }
    $BuildTools = Get-ChildItem -LiteralPath (Join-Path $sdk 'build-tools') -Directory |
        Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
        Sort-Object { [version]$_.Name } -Descending |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $BuildTools) { throw 'Android SDK Build Tools not found.' }
$signer = Join-Path $BuildTools 'apksigner.bat'
$aapt = Join-Path $BuildTools 'aapt2.exe'
$report = & $signer verify --verbose --print-certs $apk
$verified = $LASTEXITCODE -eq 0
$digests = @($report | ForEach-Object {
    if ($_ -match '^(?:Signer #\d+|V[0-9.]+ Signer:) certificate SHA-256 digest: ([a-f0-9]{64})$') {
        $Matches[1]
    }
} | Sort-Object -Unique)
if (-not $verified -or $report -notcontains 'Number of signers: 1' -or
    $digests.Count -ne 1 -or $digests[0] -ne $expectedSigner) {
    throw 'APK signature mismatch. Use the signed pixelbrook-lab/HyperEars release.'
}
$manifest = & $aapt dump badging $apk
if ($LASTEXITCODE -ne 0 -or ($manifest -join "`n") -notmatch "(?m)^package: name='dev\.hyperears' versionCode='(\d+)'") {
    throw 'Unexpected Android application ID or missing version.'
}
$versionCode = $Matches[1]
Write-Host "Verified dev.hyperears versionCode=$versionCode and release certificate."
if ($VerifyOnly) { return }
if ([string]::IsNullOrWhiteSpace($Serial)) {
    throw 'Provide the exact target serial with -Serial. Use -VerifyOnly for an offline check.'
}
$state = & $AdbPath -s $Serial get-state
if ($LASTEXITCODE -ne 0 -or $state -ne 'device') { throw 'The selected Android device is not online.' }
$result = & $AdbPath -s $Serial install -r --no-incremental $apk 2>&1
$installCode = $LASTEXITCODE
$description = $result -join "`n"
if ($installCode -ne 0 -or $description -notmatch '(?m)^Success\s*$') {
    throw "Installation failed. The installer will never uninstall the current package. $description"
}
$details = & $AdbPath -s $Serial shell dumpsys package dev.hyperears
if ($LASTEXITCODE -ne 0 -or ($details -join "`n") -notmatch "(?m)^\s*versionCode=$versionCode(?:\s|$)") {
    throw 'Installed package version could not be verified. Check the device before continuing.'
}
Write-Host "Installed and verified versionCode=$versionCode. Configure scopes and reload hosts separately."
