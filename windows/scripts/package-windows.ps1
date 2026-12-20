# Package WayOut Windows, plan sections 8 and 9. One script CI and
# a human run alike: fetch pinned cores and seed, decode fonts,
# publish self-contained single-file per arch, lay out cores beside
# the exe, portable zip with the portable.txt marker, per-user
# installer for x64, SHA256SUMS beside every asset, verify-exe gate.
# Usage: package-windows.ps1 -Version v0.9.19-beta [-Release]
param(
  [Parameter(Mandatory = $true)][string]$Version,
  [switch]$Release
)
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
Set-Location $root

bash scripts/fetch-cores.sh
python scripts/decode-fonts.py

$dist = Join-Path $root "dist"
New-Item -ItemType Directory -Force $dist | Out-Null
$numeric = ($Version -replace '^v', '' -replace '-.*$', '')

foreach ($arch in @("win-x64", "win-arm64")) {
  $out = Join-Path $dist $arch
  dotnet publish src/WayOut.App/WayOut.App.csproj -c Release -r $arch `
    --self-contained true `
    -p:PublishSingleFile=true -p:PublishTrimmed=false `
    -p:Version=$numeric -o $out
  dotnet publish src/WayOut.Helper/WayOut.Helper.csproj -c Release -r $arch `
    --self-contained true -p:PublishSingleFile=true -o $out
  # Cores beside the exe, PattN layout. arm64 ships the x64 Aether
  # core on PattN's founded road (Windows 11 on ARM runs it);
  # device proof owed, stated in the notes until then.
  New-Item -ItemType Directory -Force "$out/bin/aether", "$out/bin/xray" | Out-Null
  Copy-Item cores/aether/* "$out/bin/aether/" -Recurse -Force
  Copy-Item cores/xray/* "$out/bin/xray/" -Recurse -Force
  Copy-Item assets/mixed_seed.txt "$out/mixed_seed.txt" -Force
  if ($Release) { & scripts/sign-windows.ps1 -Path "$out/WayOut.exe", "$out/WayOut.Helper.exe" }
  # Portable: marker switches state to .\data beside the exe.
  "portable" | Out-File "$out/portable.txt" -Encoding ascii
  $zip = Join-Path $dist "WayOut-$Version-$arch.zip"
  Compress-Archive -Path "$out/*" -DestinationPath $zip -Force
  python scripts/verify-exe.py $zip --arch $arch --version $Version
}

# Per-user installer, x64. State and identity live outside the
# install folder, so upgrades preserve them by construction.
$iscc = Get-Command ISCC.exe -ErrorAction SilentlyContinue
if (-not $iscc) { throw "Inno Setup ISCC.exe not found. Install innosetup first." }
& $iscc.Source "/DVersion=$Version" "/DSourceDir=$dist\win-x64" `
  "/O$dist" packaging/WayOut.iss
$setup = Join-Path $dist "WayOut-$Version-win-x64-setup.exe"
if ($Release) { & scripts/sign-windows.ps1 -Path $setup }

# SHA-256 sums beside every asset: the update checker verifies the
# download against these before anything is staged.
$lines = Get-ChildItem $dist -File |
  Where-Object { $_.Name -like "WayOut-$Version-*" } |
  ForEach-Object {
    $hash = (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower()
    "$hash  $($_.Name)"
  }
$lines | Out-File "$dist/SHA256SUMS.txt" -Encoding ascii
Write-Host "Packaged $Version :"
Get-ChildItem $dist -File | Select-Object Name, Length
