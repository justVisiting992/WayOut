# Authenticode signing, plan section 9. Signs exe, helper and
# installer with the same publisher identity forever so SmartScreen
# reputation accrues. Certificate comes from CI secrets only, never
# from git: WINDOWS_CERT_BASE64 and WINDOWS_CERT_PASSWORD. A release
# without them fails here on purpose: no unsigned release asset
# ever ships. Certificate choice (OV, EV or Azure Trusted Signing)
# is the user's decision with real prices before first public
# release; until then this gate keeps Windows assets out of a
# release rather than shipping them unsigned.
param([Parameter(Mandatory = $true)][string[]]$Path)
$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest
if (-not $env:WINDOWS_CERT_BASE64 -or -not $env:WINDOWS_CERT_PASSWORD) {
  throw "WINDOWS_CERT_BASE64 / WINDOWS_CERT_PASSWORD secrets are not set. Refusing to ship unsigned."
}
foreach ($file in $Path) {
  if (-not (Test-Path $file)) { throw "cannot sign missing file: $file" }
}
# Unique temp name: a fixed path could collide with a parallel run
# or leave a predictable certificate file behind.
$pfx = Join-Path $env:TEMP "wayout-signing-$([guid]::NewGuid().ToString('N')).pfx"
[IO.File]::WriteAllBytes($pfx, [Convert]::FromBase64String($env:WINDOWS_CERT_BASE64))
try {
  $signtool = Get-ChildItem "${env:ProgramFiles(x86)}\Windows Kits\10\bin\*\x64\signtool.exe" |
    Sort-Object FullName -Descending | Select-Object -First 1
  if (-not $signtool) { throw "signtool.exe not found (Windows SDK)." }
  foreach ($file in $Path) {
    & $signtool.FullName sign /f $pfx /p $env:WINDOWS_CERT_PASSWORD `
      /fd SHA256 /tr http://timestamp.digicert.com /td SHA256 $file
    if ($LASTEXITCODE -ne 0) { throw "signtool sign failed for $file" }
    & $signtool.FullName verify /pa $file
    if ($LASTEXITCODE -ne 0) { throw "signtool verify failed for $file" }
    $sig = Get-AuthenticodeSignature $file
    if ($sig.Status -ne "Valid") { throw "Signature not valid for $file : $($sig.Status)" }
  }
} finally {
  Remove-Item $pfx -Force -ErrorAction SilentlyContinue
}
