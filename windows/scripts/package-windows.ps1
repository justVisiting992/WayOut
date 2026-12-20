# Package WayOut Windows, plan sections 8 and 9. One script CI and
# a human run alike: fetch pinned cores and seed, decode fonts,
# publish self-contained single-file per arch, lay out cores beside
# the exe, portable zip with the portable.txt marker, per-user
# installer for x64, SHA256SUMS beside every asset, verify-exe gate.
# Usage: package-windows.ps1 -Version v0.9.19-beta [-Release]
#
# Every native command goes through Invoke-Native: PowerShell does
# not stop on a native non-zero exit by itself, and a failed
# dotnet publish or ISCC run must never package stale output.
# Staging is cleaned first for the same reason. portable.txt goes
# only into the zip staging; the installer staging is a separate
# copy without it, so an installed copy keeps state in
# %LOCALAPPDATA%\WayOut and never beside the exe.
param(
  [Parameter(Mandatory = $true)][string]$Version,
  [switch]$Release
)
$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest
if ($Version -notmatch '^v[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$') {
  throw "Version must look like v0.9.19-beta, got: $Version"
}
$root = Split-Path $PSScriptRoot -Parent
Set-Location $root

function Invoke-Native {
  param([Parameter(Mandatory = $true)][string]$File,
        [string[]]$Arguments = @())
  & $File @Arguments
  if ($LASTEXITCODE -ne 0) {
    throw "$File $($Arguments -join ' ') failed with exit code $LASTEXITCODE"
  }
}

Invoke-Native bash @("scripts/fetch-cores.sh")
Invoke-Native python @("scripts/decode-fonts.py")
Invoke-Native python @("scripts/decode-icon.py")

$dist = Join-Path $root "dist"
New-Item -ItemType Directory -Force $dist | Out-Null
$numeric = ($Version -replace '^v', '' -replace '-.*$', '')

# Clean staging and this version's old assets: nothing stale can
# ride into a zip, an installer or the sums file.
foreach ($stale in @("win-x64", "win-arm64", "installer-x64")) {
  $path = Join-Path $dist $stale
  if (Test-Path $path) { Remove-Item $path -Recurse -Force }
}
Get-ChildItem $dist -File -ErrorAction SilentlyContinue |
  Where-Object { $_.Name -like "WayOut-$Version-*" -or $_.Name -eq "SHA256SUMS.txt" } |
  Remove-Item -Force

foreach ($arch in @("win-x64", "win-arm64")) {
  $out = Join-Path $dist $arch
  Invoke-Native dotnet @(
    "publish", "src/WayOut.App/WayOut.App.csproj", "-c", "Release",
    "-r", $arch, "--self-contained", "true",
    "-p:PublishSingleFile=true", "-p:PublishTrimmed=false",
    "-p:Version=$numeric", "-p:FileVersion=$numeric.0",
    "-p:InformationalVersion=$Version", "-o", $out)
  Invoke-Native dotnet @(
    "publish", "src/WayOut.Helper/WayOut.Helper.csproj", "-c", "Release",
    "-r", $arch, "--self-contained", "true",
    "-p:PublishSingleFile=true",
    "-p:Version=$numeric", "-p:FileVersion=$numeric.0",
    "-p:InformationalVersion=$Version", "-o", $out)
  if (-not (Test-Path "$out/WayOut.exe")) {
    throw "publish produced no WayOut.exe for $arch (AssemblyName drift?)"
  }
  if (-not (Test-Path "$out/WayOut.Helper.exe")) {
    throw "publish produced no WayOut.Helper.exe for $arch"
  }
  # Cores beside the exe, PattN layout. arm64 ships the x64 Aether
  # core on PattN's founded road (Windows 11 on ARM runs it);
  # device proof owed, stated in the notes until then.
  New-Item -ItemType Directory -Force "$out/bin/aether", "$out/bin/xray" | Out-Null
  Copy-Item cores/aether/* "$out/bin/aether/" -Recurse -Force
  Copy-Item cores/xray/* "$out/bin/xray/" -Recurse -Force
  if (-not (Test-Path "$out/bin/aether/aether.exe")) {
    throw "aether.exe missing from $arch staging"
  }
  if (-not (Test-Path "$out/bin/xray/p-xray-p.exe")) {
    throw "p-xray-p.exe missing from $arch staging (fetch-cores rename road)"
  }
  Copy-Item assets/mixed_seed.txt "$out/mixed_seed.txt" -Force
  if ($Release) { & scripts/sign-windows.ps1 -Path "$out/WayOut.exe", "$out/WayOut.Helper.exe" }
  # Portable: marker switches state to .\data beside the exe. It
  # is written after signing and only into this zip staging.
  "portable" | Out-File "$out/portable.txt" -Encoding ascii
  $zip = Join-Path $dist "WayOut-$Version-$arch.zip"
  Compress-Archive -Path "$out/*" -DestinationPath $zip -Force
  Invoke-Native python @("scripts/verify-exe.py", $zip, "--arch", $arch, "--version", $Version)
}

# Per-user installer, x64, from its own staging without
# portable.txt. State and identity live outside the install
# folder, so upgrades preserve them by construction.
$installerStage = Join-Path $dist "installer-x64"
Copy-Item (Join-Path $dist "win-x64") $installerStage -Recurse -Force
Remove-Item (Join-Path $installerStage "portable.txt") -Force
if (Test-Path (Join-Path $installerStage "portable.txt")) {
  throw "portable.txt leaked into installer staging"
}
$iscc = Get-Command ISCC.exe -ErrorAction SilentlyContinue
if (-not $iscc) { throw "Inno Setup ISCC.exe not found. Install innosetup first." }
Invoke-Native $iscc.Source @(
  "/DVersion=$Version", "/DNumericVersion=$numeric.0",
  "/DSourceDir=$installerStage", "/O$dist", "packaging/WayOut.iss")
$setup = Join-Path $dist "WayOut-$Version-win-x64-setup.exe"
if (-not (Test-Path $setup)) { throw "installer produced no $setup" }
if ($Release) { & scripts/sign-windows.ps1 -Path $setup }

# SHA-256 sums beside every asset of this version, sorted: the
# update checker verifies the download against these before
# anything is staged.
$lines = Get-ChildItem $dist -File |
  Where-Object { $_.Name -like "WayOut-$Version-*" } |
  Sort-Object Name |
  ForEach-Object {
    $hash = (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower()
    "$hash  $($_.Name)"
  }
if (-not $lines) { throw "no assets packaged for $Version" }
$lines | Out-File "$dist/SHA256SUMS.txt" -Encoding ascii
Write-Host "Packaged $Version :"
Get-ChildItem $dist -File | Select-Object Name, Length
