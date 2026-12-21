# Authenticode signing, user ruling 2026-12-20: self-signed like
# the APK, no certificate authority, no organization. Signs exe,
# helper, installer and the Inno uninstaller with our own
# long-lived WayOut certificate (CN=WayOut, RSA-4096, valid to
# 2051). The PFX and password come from CI secrets only, never
# from git: WINDOWS_CERT_BASE64 and WINDOWS_CERT_PASSWORD. A
# release without them fails here on purpose: no unsigned
# release asset ever ships. SmartScreen will still warn on
# first run because no authority vouches for us; that warning
# is documented honestly in both READMEs, with the public
# fingerprint pinned in scripts/pins.env so anyone can verify
# the signer really is this certificate.
#
# Signing road, founded: the PFX is imported into the current
# user certificate store for the signing session and signtool
# signs by pinned thumbprint (/sha1). The password therefore
# never rides a command line, where any same-user process could
# read it from the process list, and the PFX file is deleted
# the moment the import lands. package-windows.ps1 imports
# once (-Import), signs every batch and lets Inno sign the
# uninstaller from the same store session, then removes the
# certificate (-Remove) in a finally, so the private key lives
# in the store only for short signing sessions, one per
# batch and one per ISCC run, never during fetch or publish.
# A certificate that
# was already in the store before the import is never removed:
# -Import reports "preexisting" and the caller leaves it.
# Signing a file directly still works standalone: with the
# secrets in the environment and no store session standing,
# this script imports, signs and removes in one call.
param(
  [string[]]$Path,
  [switch]$Import,
  [switch]$Remove,
  [switch]$VerifyOnly
)
$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$pins = Get-Content (Join-Path $PSScriptRoot "pins.env") -Raw
if ($pins -notmatch 'WINDOWS_SIGNING_CERT_THUMBPRINT="([0-9A-Fa-f]{40})"') {
  throw "Signing thumbprint pin missing or malformed in scripts/pins.env"
}
$script:pin = $Matches[1].ToUpperInvariant()
if ($pins -notmatch 'WINDOWS_SIGNING_CERT_SHA256="([0-9A-Fa-f]{64})"') {
  throw "Signing SHA-256 pin missing or malformed in scripts/pins.env"
}
$script:pinSha256 = $Matches[1].ToUpperInvariant()
# Capture and clear the secrets before any child process
# spawns: signtool inherits this environment, and no child
# ever needs the certificate material itself.
$script:certBase64 = $env:WINDOWS_CERT_BASE64
$script:certPassword = $env:WINDOWS_CERT_PASSWORD
Remove-Item Env:WINDOWS_CERT_BASE64 -ErrorAction SilentlyContinue
Remove-Item Env:WINDOWS_CERT_PASSWORD -ErrorAction SilentlyContinue
$script:storePath = "Cert:\CurrentUser\My\$script:pin"

function Get-StandingCert {
  Get-Item $script:storePath -ErrorAction SilentlyContinue
}

function Import-SigningCert {
  # Returns "preexisting" when the pinned certificate already
  # stood in the store with its private key, "imported" when
  # this call put it there and the caller owes the removal.
  $standing = Get-StandingCert
  if ($standing -and $standing.HasPrivateKey) {
    return "preexisting"
  }
  if (-not $script:certBase64 -or
      -not $script:certPassword) {
    throw "WINDOWS_CERT_BASE64 / WINDOWS_CERT_PASSWORD secrets are not set. Refusing to ship unsigned."
  }
  # Unique temp name: a fixed path could collide with a
  # parallel run or leave a predictable certificate file
  # behind. Deleted in the finally, the moment import lands.
  $pfx = Join-Path $env:TEMP `
    "wayout-signing-$([guid]::NewGuid().ToString('N')).pfx"
  try {
    [IO.File]::WriteAllBytes($pfx,
      [Convert]::FromBase64String($script:certBase64))
    $password = ConvertTo-SecureString `
      $script:certPassword -AsPlainText -Force
    $imported = @(Import-PfxCertificate -FilePath $pfx `
      -CertStoreLocation "Cert:\CurrentUser\My" `
      -Password $password)
    if ($imported.Count -ne 1) {
      foreach ($extra in $imported) {
        Remove-Item "Cert:\CurrentUser\My\$($extra.Thumbprint)" `
          -Force -ErrorAction SilentlyContinue
      }
      throw "Signing PFX must carry exactly one certificate."
    }
    $imported = $imported[0]
  } finally {
    Remove-Item $pfx -Force -ErrorAction SilentlyContinue
    if (Test-Path $pfx) {
      throw "Signing PFX could not be deleted from TEMP."
    }
  }
  if ($imported.Thumbprint.ToUpperInvariant() -ne $script:pin) {
    # Remove the certificate this import actually put in the
    # store, by its own thumbprint. Removing the pinned path
    # here would delete a preexisting pinned certificate and
    # leave the wrong imported one standing with its key.
    $wrongPath = "Cert:\CurrentUser\My\$($imported.Thumbprint)"
    Remove-Item $wrongPath -Force -ErrorAction SilentlyContinue
    if (Get-Item $wrongPath -ErrorAction SilentlyContinue) {
      throw "Imported certificate is not the pinned WayOut certificate and could not be removed from the store."
    }
    throw "Imported certificate is not the pinned WayOut certificate."
  }
  $sha256 = [Security.Cryptography.SHA256]::Create()
  try {
    $actualSha256 = [Convert]::ToHexString(
      $sha256.ComputeHash($imported.RawData))
  } finally { $sha256.Dispose() }
  if ($actualSha256 -ne $script:pinSha256) {
    Remove-Item $script:storePath -Force `
      -ErrorAction SilentlyContinue
    throw "Imported certificate SHA-256 is not the pinned WayOut fingerprint."
  }
  if (-not $imported.HasPrivateKey) {
    Remove-Item $script:storePath -Force `
      -ErrorAction SilentlyContinue
    throw "Imported WayOut certificate carries no private key."
  }
  return "imported"
}

function Remove-SigningCert {
  if (Get-StandingCert) {
    Remove-Item $script:storePath -Force
  }
  if (Get-StandingCert) {
    throw "Signing certificate still stands in the store after removal."
  }
}

function Assert-SignedFile {
  param([Parameter(Mandatory = $true)][string]$File)
  # Self-signed road: chain trust will never report Valid,
  # since no authority vouches for us, so signtool verify
  # /pa is the wrong check. The right check is exact: a
  # signature exists, its hash matches the file, a
  # timestamp countersignature stands, and the signer is
  # byte-for-byte the pinned WayOut certificate. The
  # observed status is logged so it can be allowlisted
  # from evidence, never guessed.
  $sig = Get-AuthenticodeSignature $File
  Write-Host "Signature status $($sig.Status) for $File"
  # Allowlist, never a denylist: a self-signed pinned signer
  # reads NotTrusted (no authority vouches for the chain) or
  # Valid where a machine trusts the certificate. Every
  # other status, NotSigned, HashMismatch, UnknownError,
  # NotSupportedFileFormat, Incompatible, is a broken or
  # unproven signature and refuses. The old road rejected
  # only two statuses and waved the rest through.
  if ($sig.Status -ne "Valid" -and
      $sig.Status -ne "NotTrusted") {
    throw "Signature broken for $File : $($sig.Status)"
  }
  if (-not $sig.SignerCertificate) {
    throw "No signer certificate on $File"
  }
  if (-not $sig.TimeStamperCertificate) {
    throw "No timestamp countersignature on $File; signature would die with the certificate"
  }
  $actual = $sig.SignerCertificate.Thumbprint.ToUpperInvariant()
  if ($actual -ne $script:pin) {
    throw "Signer fingerprint mismatch for $File : $actual is not the pinned $script:pin"
  }
  # Thumbprint is the SHA-1 name; the SHA-256 pin is the
  # load-bearing fingerprint, proven on the signer itself,
  # not only on the imported certificate.
  $sha256 = [Security.Cryptography.SHA256]::Create()
  try {
    $actualSha256 = [Convert]::ToHexString(
      $sha256.ComputeHash($sig.SignerCertificate.RawData))
  } finally { $sha256.Dispose() }
  if ($actualSha256 -ne $script:pinSha256) {
    throw "Signer SHA-256 mismatch for $File : not the pinned WayOut certificate"
  }
}

if ($Import) {
  Import-SigningCert
  return
}
if ($Remove) {
  Remove-SigningCert
  return
}
if (-not $Path -or $Path.Count -eq 0) {
  throw "sign-windows.ps1 needs -Path, -Import or -Remove."
}
if ($VerifyOnly) {
  foreach ($file in $Path) {
    if (-not (Test-Path $file)) {
      throw "cannot verify missing file: $file"
    }
    Assert-SignedFile $file
    Write-Host "Verified $file signed by pinned WayOut certificate"
  }
  return
}
foreach ($file in $Path) {
  if (-not (Test-Path $file)) {
    throw "cannot sign missing file: $file"
  }
}

$session = $null
try {
  if (-not (Get-StandingCert)) {
    $session = Import-SigningCert
  }
  $signtool = Get-ChildItem `
    "${env:ProgramFiles(x86)}\Windows Kits\10\bin\*\x64\signtool.exe" `
    -ErrorAction SilentlyContinue |
    Sort-Object { [version]($_.Directory.Parent.Name) } -Descending |
    Select-Object -First 1
  if (-not $signtool) { throw "signtool.exe not found (Windows SDK)." }
  foreach ($file in $Path) {
    # Timestamp service is a network call per file; one
    # transient failure must not kill the whole package after
    # both publishes. Three attempts, short backoff. The
    # certificate is named by thumbprint, never by PFX file
    # and password, so no secret rides this command line.
    $signed = $false
    foreach ($attempt in 1..3) {
      & $signtool.FullName sign /sha1 $script:pin /s My `
        /fd SHA256 /tr http://timestamp.digicert.com /td SHA256 `
        /d "WayOut" `
        /du "https://github.com/justVisiting992/WayOut/releases" `
        $file
      if ($LASTEXITCODE -eq 0) { $signed = $true; break }
      if ($attempt -lt 3) { Start-Sleep -Seconds (5 * $attempt) }
    }
    if (-not $signed) {
      throw "signtool sign failed for $file after 3 attempts"
    }
    Assert-SignedFile $file
    Write-Host "Signed $file with pinned WayOut certificate $script:pin"
  }
} finally {
  if ($session -eq "imported") {
    Remove-SigningCert
  }
}
