# Package WayOut Windows, plan sections 8 and 9. One script CI and
# a human run alike: fetch pinned cores and seed, decode fonts,
# publish self-contained per arch the PattN way (user ruling
# 2026-12-20): the runtime rides inside the package so no runtime
# download stands between user and app, but ONE copy per arch,
# shared by app and helper in a single folder, never two
# single-file exes each embedding their own runtime, and never
# both arches in one download. Portable zip and per-user
# installer per arch, SHA256SUMS beside every asset, verify gate.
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
foreach ($stale in @("win-x64", "win-arm64",
    "installer-win-x64", "installer-win-arm64")) {
  $path = Join-Path $dist $stale
  if (Test-Path $path) { Remove-Item $path -Recurse -Force }
}
Get-ChildItem $dist -File -ErrorAction SilentlyContinue |
  Where-Object { $_.Name -like "WayOut-$Version-*" -or $_.Name -eq "SHA256SUMS.txt" } |
  Remove-Item -Force

foreach ($arch in @("win-x64", "win-arm64")) {
  $out = Join-Path $dist $arch
  # Shared-folder self-contained publish: helper first, app
  # second into the SAME folder. The app publish is the superset
  # (WPF plus WinForms runtime), so it overwrites shared runtime
  # files with identical copies and adds its own; the helper exe,
  # dll, deps and runtimeconfig from the first publish stay. One
  # runtime copy serves both exes. No PublishSingleFile: that was
  # the four-runtimes shape (app and helper, x64 and arm64).
  Invoke-Native dotnet @(
    "publish", "src/WayOut.Helper/WayOut.Helper.csproj", "-c", "Release",
    "-r", $arch, "--self-contained", "true",
    "-p:PublishSingleFile=false", "-p:PublishTrimmed=false",
    "-p:DebugType=none", "-p:DebugSymbols=false",
    "-p:Version=$numeric", "-p:FileVersion=$numeric.0",
    "-p:InformationalVersion=$Version", "-o", $out)
  Invoke-Native dotnet @(
    "publish", "src/WayOut.App/WayOut.App.csproj", "-c", "Release",
    "-r", $arch, "--self-contained", "true",
    "-p:PublishSingleFile=false", "-p:PublishTrimmed=false",
    "-p:DebugType=none", "-p:DebugSymbols=false",
    "-p:Version=$numeric", "-p:FileVersion=$numeric.0",
    "-p:InformationalVersion=$Version", "-o", $out)
  if (-not (Test-Path "$out/WayOut.exe")) {
    throw "publish produced no WayOut.exe for $arch (AssemblyName drift?)"
  }
  if (-not (Test-Path "$out/WayOut.Helper.exe")) {
    throw "publish produced no WayOut.Helper.exe for $arch"
  }
  # The shared runtime must actually be in the folder: a silent
  # framework-dependent fallback would strand users at a runtime
  # download prompt, the exact road the ruling rejected.
  foreach ($runtimeFile in @("coreclr.dll", "hostfxr.dll",
      "hostpolicy.dll", "System.Private.CoreLib.dll",
      "PresentationFramework.dll", "WayOut.dll",
      "WayOut.Helper.dll", "WayOut.runtimeconfig.json",
      "WayOut.Helper.runtimeconfig.json", "WayOut.deps.json",
      "WayOut.Helper.deps.json")) {
    if (-not (Test-Path "$out/$runtimeFile")) {
      throw "self-contained publish missing $runtimeFile for $arch"
    }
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
  # Slim staging: xray.exe is the byte-identical source of
  # p-xray-p.exe, shipping both doubles the core for nothing.
  # Geo data files serve geo routing rules; our generated chain
  # config uses AsIs field rules only, never geo, so they stay
  # out. Symbols never ship.
  Remove-Item "$out/bin/xray/xray.exe" -Force -ErrorAction SilentlyContinue
  Remove-Item "$out/bin/xray/geoip.dat", "$out/bin/xray/geosite.dat" -Force -ErrorAction SilentlyContinue
  Get-ChildItem $out -Recurse -Filter *.pdb | Remove-Item -Force
  Copy-Item assets/mixed_seed.txt "$out/mixed_seed.txt" -Force
  if ($Release) { & scripts/sign-windows.ps1 -Path "$out/WayOut.exe", "$out/WayOut.Helper.exe" }
  # Portable: marker switches state to .\data beside the exe. It
  # is written after signing and only into this zip staging.
  "portable" | Out-File "$out/portable.txt" -Encoding ascii
  $zip = Join-Path $dist "WayOut-$Version-$arch.zip"
  Compress-Archive -Path "$out/*" -DestinationPath $zip -Force
  Invoke-Native python @("scripts/verify-exe.py", $zip, "--arch", $arch, "--version", $Version)
}

# Per-user installer per arch, each from its own staging without
# portable.txt. State and identity live outside the install
# folder, so upgrades preserve them by construction. The user
# downloads only their arch, setup and zip alike.
$iscc = Get-Command ISCC.exe -ErrorAction SilentlyContinue
if (-not $iscc) { throw "Inno Setup ISCC.exe not found. Install innosetup first." }
foreach ($arch in @("win-x64", "win-arm64")) {
  $installerStage = Join-Path $dist "installer-$arch"
  Copy-Item (Join-Path $dist $arch) $installerStage -Recurse -Force
  Remove-Item (Join-Path $installerStage "portable.txt") -Force
  if (Test-Path (Join-Path $installerStage "portable.txt")) {
    throw "portable.txt leaked into $arch installer staging"
  }
  Invoke-Native $iscc.Source @(
    "/DVersion=$Version", "/DNumericVersion=$numeric.0",
    "/DArch=$arch",
    "/DSourceDir=$installerStage", "/O$dist", "packaging/WayOut.iss")
  $setup = Join-Path $dist "WayOut-$Version-$arch-setup.exe"
  if (-not (Test-Path $setup)) { throw "installer produced no $setup" }
  if ($Release) { & scripts/sign-windows.ps1 -Path $setup }
}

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
