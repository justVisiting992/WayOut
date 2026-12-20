# Authenticode signing, user ruling 2026-12-20: self-signed like
# the APK, no certificate authority, no organization. Signs exe,
# helper and installer with our own long-lived WayOut certificate
# (CN=WayOut, RSA-4096, valid to 2051). The PFX and password come
# from CI secrets only, never from git: WINDOWS_CERT_BASE64 and
# WINDOWS_CERT_PASSWORD. A release without them fails here on
# purpose: no unsigned release asset ever ships. SmartScreen will
# still warn on first run because no authority vouches for us;
# that warning is documented honestly in both READMEs, with the
# public fingerprint pinned in scripts/pins.env so anyone can
# verify the signer really is this certificate.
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
    # Self-signed road: chain trust will never report Valid, since
    # no authority vouches for us, so signtool verify /pa is the
    # wrong check. The right check is exact: a signature exists,
    # its hash matches the file, and the signer certificate is
    # byte-for-byte the pinned WayOut certificate from pins.env.
    $sig = Get-AuthenticodeSignature $file
    if ($sig.Status -eq "NotSigned" -or $sig.Status -eq "HashMismatch") {
      throw "Signature broken for $file : $($sig.Status)"
    }
    if (-not $sig.SignerCertificate) { throw "No signer certificate on $file" }
    $pins = Get-Content (Join-Path $PSScriptRoot "pins.env") -Raw
    if ($pins -notmatch 'WINDOWS_SIGNING_CERT_THUMBPRINT="([0-9A-Fa-f]+)"') {
      throw "Signing fingerprint pin missing from scripts/pins.env"
    }
    $pin = $Matches[1].ToUpperInvariant()
    $actual = $sig.SignerCertificate.Thumbprint.ToUpperInvariant()
    if ($actual -ne $pin) {
      throw "Signer fingerprint mismatch for $file : $actual is not the pinned $pin"
    }
    Write-Host "Signed $file with pinned WayOut certificate $actual"
  }
} finally {
  Remove-Item $pfx -Force -ErrorAction SilentlyContinue
}
