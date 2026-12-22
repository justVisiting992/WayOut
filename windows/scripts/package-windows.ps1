# Package WayOut Windows, plan sections 8 and 9. One script CI and
# a human run alike: fetch pinned cores, list seed and geo seed,
# decode fonts,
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

# A release-shaped version without -Release would produce
# unsigned assets that look publishable. Refuse: only a version
# ending in the exact -dev suffix packages unsigned; -dev.1
# still looks like a release and signs or does not package.
$isDevVersion = $Version -match '-dev$'
if (-not $Release -and -not $isDevVersion) {
  throw "Version $Version without -Release would ship unsigned release-shaped assets. Pass -Release or use a version ending in -dev."
}
# A release-shaped version from a dirty tree would stamp the
# HEAD commit on assets that commit does not describe. Refuse
# before anything is fetched or built; dev versions may package
# a dirty tree because they claim no commit. Git failing to
# answer refuses too: unproven clean is not clean.
if (-not $isDevVersion) {
  $dirty = git -C $root status --porcelain
  if ($LASTEXITCODE -ne 0) {
    throw "git status failed; refusing to package release-shaped $Version from an unproven tree."
  }
  if ($dirty) {
    throw "Working tree is dirty; refusing to package release-shaped $Version. Commit or stash first, or use a -dev version."
  }
}
# Signing secrets must not ride in the environment of every
# child process (curl, dotnet/MSBuild running repo code, ISCC).
# Capture and clear them here; they are restored only around
# the import call itself. The certificate then stands in the
# current user store for one short signing session at a time,
# a file batch or one ISCC run, never during fetch or
# publish, because while imported it is a signing oracle for
# same-user processes. Signtool and Inno sign by pinned
# thumbprint, so no password ever rides a command line or a
# child environment. A certificate that already stood in the
# store before the run is used and never deleted.
$script:certBase64 = $env:WINDOWS_CERT_BASE64
$script:certPassword = $env:WINDOWS_CERT_PASSWORD
Remove-Item Env:WINDOWS_CERT_BASE64 -ErrorAction SilentlyContinue
Remove-Item Env:WINDOWS_CERT_PASSWORD -ErrorAction SilentlyContinue
if ($Release -and (-not $script:certBase64 -or
    -not $script:certPassword)) {
  throw "Release packaging needs WINDOWS_CERT_BASE64 and WINDOWS_CERT_PASSWORD. Refusing to ship unsigned."
}
function Invoke-SignImport {
  $env:WINDOWS_CERT_BASE64 = $script:certBase64
  $env:WINDOWS_CERT_PASSWORD = $script:certPassword
  try { return & scripts/sign-windows.ps1 -Import }
  finally {
    Remove-Item Env:WINDOWS_CERT_BASE64 -ErrorAction SilentlyContinue
    Remove-Item Env:WINDOWS_CERT_PASSWORD -ErrorAction SilentlyContinue
  }
}
function Invoke-Sign {
  param([Parameter(Mandatory = $true)][string[]]$Path)
  $session = Invoke-SignImport
  try { & scripts/sign-windows.ps1 -Path $Path }
  finally {
    if ($session -eq "imported") {
      & scripts/sign-windows.ps1 -Remove
    }
  }
}
function Invoke-VerifySigned {
  param([Parameter(Mandatory = $true)][string[]]$Path)
  & scripts/sign-windows.ps1 -Path $Path -VerifyOnly
}
# The Inno sign tool command for SignedUninstaller: the same
# thumbprint road, so the uninstaller Inno embeds is signed
# by the pinned certificate during the ISCC run itself, the
# only moment it can be signed. $f is Inno's file placeholder.
function Get-InnoSignToolCommand {
  $pins = Get-Content "scripts/pins.env" -Raw
  if ($pins -notmatch 'WINDOWS_SIGNING_CERT_THUMBPRINT="([0-9A-Fa-f]+)"') {
    throw "Signing fingerprint pin missing from scripts/pins.env"
  }
  $pin = $Matches[1].ToUpperInvariant()
  $signtool = Get-ChildItem `
    "${env:ProgramFiles(x86)}\Windows Kits\10\bin\*\x64\signtool.exe" `
    -ErrorAction SilentlyContinue |
    Sort-Object { [version]($_.Directory.Parent.Name) } -Descending |
    Select-Object -First 1
  if (-not $signtool) { throw "signtool.exe not found (Windows SDK)." }
  # $q is Inno's quote placeholder, $f its quoted filename:
  # the signtool path carries spaces, and this command is
  # printed on failure, so it must never carry a secret.
  # The thumbprint is public and safe to echo.
  return '$q' + $signtool.FullName + '$q sign /sha1 ' + $pin +
    ' /s My /fd SHA256 /tr http://timestamp.digicert.com' +
    ' /td SHA256 /d $qWayOut$q $f'
}

# Native arguments are printed on failure: secrets must
# never enter them, by construction.
function Invoke-Native {
  param([Parameter(Mandatory = $true)][string]$File,
        [string[]]$Arguments = @())
  & $File @Arguments
  if ($LASTEXITCODE -ne 0) {
    throw "$File $($Arguments -join ' ') failed with exit code $LASTEXITCODE"
  }
}

# The packaging body runs inside a function so the captured
# secrets are cleared in a finally on every road alike.
function Invoke-Package {
Invoke-Native bash @("scripts/fetch-cores.sh")
# Prove the interpreter, fetch-cores road: python3 can be the
# Microsoft Store stub on a human machine while a real python
# stands beside it, and the stub breaks packaging silently.
$script:python = $null
foreach ($candidate in @("python", "python3")) {
  if (-not (Get-Command $candidate -ErrorAction SilentlyContinue)) { continue }
  & $candidate -c "import sys; sys.exit(0 if sys.version_info[0] == 3 else 1)" 2>$null
  if ($LASTEXITCODE -eq 0) { $script:python = $candidate; break }
}
if (-not $script:python) { throw "working python 3 required for packaging" }
Invoke-Native $script:python @("scripts/decode-fonts.py")
Invoke-Native $script:python @("scripts/decode-icon.py")
# The geo seed fetch-cores cut from the pinned Xray geo
# files must stand whole before any publish spends time:
# exact-category seed files plus their manifest, beside
# the exe in both packages. A missing piece refuses here,
# never as a first connection waiting on a geo download.
foreach ($geoSeedFile in @("geosite.dat", "geoip.dat",
    "geoip-only-cn-private.dat", "manifest.json")) {
  if (-not (Test-Path "assets/geo-seed/$geoSeedFile" -PathType Leaf)) {
    throw "assets/geo-seed/$geoSeedFile missing; fetch-cores geo seed did not land"
  }
}

$dist = Join-Path $root "dist"
New-Item -ItemType Directory -Force $dist | Out-Null
$numeric = ($Version -replace '^v', '' -replace '-.*$', '')
# Build commit stamp, Android BUILD_COMMIT road: About shows
# version (commit12). InformationalVersion carries it after +,
# CurrentVersion strips it, so update comparison never sees it.
$buildCommit = $env:WAYOUT_BUILD_COMMIT
if (-not $buildCommit) { $buildCommit = $env:GITHUB_SHA }
if (-not $buildCommit) {
  $buildCommit = (git -C $root rev-parse HEAD 2>$null)
}
# The stamp must not lie: a release-shaped package whose
# environment commit differs from the tree HEAD would name a
# commit the assets were not built from. Refuse when HEAD is
# readable and they disagree.
if (-not $isDevVersion -and $buildCommit) {
  $headCommit = (git -C $root rev-parse HEAD 2>$null)
  if ($LASTEXITCODE -eq 0 -and $headCommit -and
      -not $headCommit.StartsWith($buildCommit, [StringComparison]::OrdinalIgnoreCase) -and
      -not $buildCommit.StartsWith($headCommit, [StringComparison]::OrdinalIgnoreCase)) {
    throw "Build commit $buildCommit does not match HEAD $headCommit; refusing to stamp release-shaped $Version with a commit it was not built from."
  }
}
if ($buildCommit -match '^[0-9a-fA-F]{12,64}$') {
  $informational = "$Version+$($buildCommit.ToLowerInvariant())"
} else {
  $informational = $Version
}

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
  # ReadyToRun measured decision, 2026-12-20: PublishReadyToRun is
  # feasible for both arches from the windows x64 CI host (Microsoft
  # cross-compilation table: Windows X64 SDK targets Windows Arm64),
  # and it works with self-contained WPF. It stays OFF, explicitly,
  # until measured on device: the runtime pack already ships
  # ReadyToRun framework assemblies, our own code is small, R2R
  # grows assemblies two to three times (Microsoft impact note)
  # against an already large package, and the helper-then-app
  # shared-folder overwrite of R2R framework images is unproven.
  # Flip only with a cold-start and size measurement per arch on a
  # real device, plus a verify-exe gate that proves R2R images
  # actually landed. Guessing a startup win is not a measurement.
  Invoke-Native dotnet @(
    "publish", "src/WayOut.Helper/WayOut.Helper.csproj", "-c", "Release",
    "-r", $arch, "--self-contained", "true",
    "-p:PublishSingleFile=false", "-p:PublishTrimmed=false",
    "-p:PublishReadyToRun=false",
    "-p:DebugType=none", "-p:DebugSymbols=false",
    "-p:Version=$numeric", "-p:FileVersion=$numeric.0",
    "-p:SatelliteResourceLanguages=en%3Bru%3Bzh-Hans",
    "-p:InformationalVersion=$informational", "-o", $out)
  Invoke-Native dotnet @(
    "publish", "src/WayOut.App/WayOut.App.csproj", "-c", "Release",
    "-r", $arch, "--self-contained", "true",
    "-p:PublishSingleFile=false", "-p:PublishTrimmed=false",
    "-p:PublishReadyToRun=false",
    "-p:DebugType=none", "-p:DebugSymbols=false",
    "-p:Version=$numeric", "-p:FileVersion=$numeric.0",
    "-p:SatelliteResourceLanguages=en%3Bru%3Bzh-Hans",
    "-p:InformationalVersion=$informational", "-o", $out)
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
  # Cores beside the exe, PattN layout. Xray is native per arch
  # (PattN package-zip.yml maps windows-arm64 to the arm64 asset),
  # and each Xray zip carries its own signed wintun.dll, so TUN is
  # native on arm64 too. Only Aether stays x64 on arm64, on PattN's
  # founded road (Windows 11 on ARM runs it); device proof owed,
  # stated in the notes until then.
  $xrayStage = if ($arch -eq "win-arm64") { "cores/xray-arm64" } else { "cores/xray-x64" }
  New-Item -ItemType Directory -Force "$out/bin/aether", "$out/bin/xray" | Out-Null
  Copy-Item cores/aether/* "$out/bin/aether/" -Recurse -Force
  Copy-Item "$xrayStage/*" "$out/bin/xray/" -Recurse -Force
  if (-not (Test-Path "$out/bin/aether/aether.exe")) {
    throw "aether.exe missing from $arch staging"
  }
  if (-not (Test-Path "$out/bin/xray/p-xray-p.exe")) {
    throw "p-xray-p.exe missing from $arch staging (fetch-cores rename road)"
  }
  if (-not (Test-Path "$out/bin/xray/wintun.dll")) {
    throw "wintun.dll missing from $arch staging, TUN cannot create its adapter"
  }
  # Slim staging: xray.exe is the byte-identical source of
  # p-xray-p.exe, shipping both doubles the core for nothing.
  # The full geo data files never ship in bin/xray: routing
  # reads five categories, and the exact-category geo seed
  # cut from these pinned files rides beside the exe below.
  # Symbols never ship.
  # Aether pluggable transports are Psiphon and Tor cores:
  # WayOut runs MASQUE only and rejects both roads in code, so
  # 41 MB of rejected transports never ship. The batch and
  # no-window launchers are upstream conveniences, not ours.
  Remove-Item "$out/bin/aether/pt" -Recurse -Force -ErrorAction SilentlyContinue
  Remove-Item "$out/bin/aether/run-aether.bat" -Force -ErrorAction SilentlyContinue
  Remove-Item "$out/bin/xray/xray_no_window.cmd", "$out/bin/xray/xray_no_window.ps1", "$out/bin/xray/xray_no_window.vbs" -Force -ErrorAction SilentlyContinue
  # Crash-dump diagnostics serve dotnet-dump, not the app.
  Remove-Item "$out/createdump.exe", "$out/mscordaccore.dll", "$out/mscordbi.dll", "$out/mscorrc.dll" -Force -ErrorAction SilentlyContinue
  Get-ChildItem $out -Filter "mscordaccore_*.dll" | Remove-Item -Force
  Remove-Item "$out/bin/xray/xray.exe" -Force -ErrorAction SilentlyContinue
  Remove-Item "$out/bin/xray/geoip.dat", "$out/bin/xray/geosite.dat", "$out/bin/xray/geoip-only-cn-private.dat" -Force -ErrorAction SilentlyContinue
  # Full geo banned from bin/xray, proven, not assumed: any
  # .dat left under bin is geo data or a stranger, and
  # either refuses the package instead of riding along.
  $binDat = @(Get-ChildItem "$out/bin" -Recurse -Filter *.dat)
  if ($binDat.Count -ne 0) {
    throw "geo data must not ship in bin: $($binDat.FullName -join ', ')"
  }
  Get-ChildItem $out -Recurse -Filter *.pdb | Remove-Item -Force
  Copy-Item assets/mixed_seed.txt "$out/mixed_seed.txt" -Force
  # Geo seed beside the exe, both packages alike: the app
  # seeds its state geo files from here on first run, so
  # routing works before any geo download. The installer
  # staging copies this folder whole, manifest included;
  # verify-exe proves hashes, categories and size caps.
  New-Item -ItemType Directory -Force "$out/geo-seed" | Out-Null
  Copy-Item assets/geo-seed/* "$out/geo-seed/" -Force
  foreach ($geoSeedFile in @("geosite.dat", "geoip.dat",
      "geoip-only-cn-private.dat", "manifest.json")) {
    if (-not (Test-Path "$out/geo-seed/$geoSeedFile" -PathType Leaf)) {
      throw "geo-seed/$geoSeedFile missing from $arch staging"
    }
  }
  # License and notices ride in every asset, zip and setup
  # alike: AGPL app, bundled cores, no silent omission.
  foreach ($notice in @("LICENSE", "NOTICE")) {
    $noticePath = Join-Path (Split-Path $root -Parent) $notice
    if (-not (Test-Path $noticePath)) {
      throw "$notice missing at repo root, refusing to package without it"
    }
    Copy-Item $noticePath "$out/$notice" -Force
  }
  if ($Release) { Invoke-Sign -Path "$out/WayOut.exe", "$out/WayOut.Helper.exe", "$out/WayOut.dll", "$out/WayOut.Helper.dll", "$out/WayOut.Core.dll", "$out/WayOut.Engine.dll", "$out/WayOut.Windows.dll" }
  # Portable: marker switches state to .\data beside the exe. It
  # is written after signing and only into this zip staging.
  "portable" | Out-File "$out/portable.txt" -Encoding ascii
  $zip = Join-Path $dist "WayOut-$Version-$arch.zip"
  Compress-Archive -Path "$out/*" -DestinationPath $zip -Force
  $zipArgs = @("scripts/verify-exe.py", $zip, "--arch", $arch, "--version", $Version)
  if ($Release) {
    # Identity, not just a certificate table: every signed
    # first-party file inside the zip must be byte-identical
    # to the staging file this run signed.
    $zipArgs += "--signed"
    $zipArgs += "--expect-signed-dir"
    $zipArgs += $out
  }
  Invoke-Native $script:python $zipArgs
}

# Per-user installer per arch, each from its own staging without
# portable.txt. State and identity live outside the install
# folder, so upgrades preserve them by construction. The user
# downloads only their arch, setup and zip alike.
# CI probes the real ISCC and passes it in WAYOUT_ISCC; the
# first ISCC.exe on PATH can be a shim the probe exists to avoid.
# The Inno pin lives in scripts/pins.env (INNO_SETUP_VERSION):
# the exact version CI installs when Inno is absent, and the
# floor a probed compiler must meet, because the runner image
# preinstalls a newer Inno that choco refuses to downgrade.
# CI passes the version its probe resolved in
# WAYOUT_ISCC_VERSION (the ISCC FileVersion can be blank, run
# 221, so this script never re-probes it); a probed version
# below the pin refuses here too, so the pass-through cannot
# silently build the installer with an older compiler. A human
# run without the probe prints the pin instead of guessing.
$innoPin = $null
foreach ($line in Get-Content "scripts/pins.env") {
  if ($line -match '^INNO_SETUP_VERSION="([0-9]+\.[0-9]+\.[0-9]+)"$') {
    $innoPin = $Matches[1]
  }
}
if (-not $innoPin) {
  throw "INNO_SETUP_VERSION pin missing or unparseable in scripts/pins.env"
}
$isccPath = $env:WAYOUT_ISCC
# A probed compiler path that no longer stands must fail,
# never fall back to whatever ISCC.exe PATH offers first
# (the shim the probe exists to avoid) while the probed
# version claim in WAYOUT_ISCC_VERSION still rides along.
# A version claim without the probed path is the same
# unproven compiler wearing a proven version.
if ($isccPath -and -not (Test-Path $isccPath -PathType Leaf)) {
  throw "WAYOUT_ISCC '$isccPath' does not stand; refusing to fall back to a PATH ISCC.exe."
}
if ($env:WAYOUT_ISCC_VERSION -and -not $isccPath) {
  throw "WAYOUT_ISCC_VERSION stands without WAYOUT_ISCC; refusing to trust a version claim for an unprobed compiler."
}
if (-not $isccPath) {
  $iscc = Get-Command ISCC.exe -ErrorAction SilentlyContinue
  if ($iscc) { $isccPath = $iscc.Source }
}
if (-not $isccPath) { throw "Inno Setup ISCC.exe not found. Install innosetup $innoPin or newer first." }
if ($env:WAYOUT_ISCC_VERSION) {
  $isccVersion = $null
  if (-not [version]::TryParse($env:WAYOUT_ISCC_VERSION, [ref]$isccVersion)) {
    throw "WAYOUT_ISCC_VERSION '$env:WAYOUT_ISCC_VERSION' is not a version; refusing to build the installer with an unproven compiler."
  }
  if ($isccVersion -lt [version]$innoPin) {
    throw "ISCC $isccVersion is below the pinned Inno floor $innoPin (scripts/pins.env); refusing to build the installer with it."
  }
  Write-Host "ISCC: $isccPath (version $isccVersion, pin floor $innoPin)"
} else {
  Write-Host "ISCC: $isccPath (version unprobed, human road; pin floor $innoPin in scripts/pins.env)"
}
foreach ($arch in @("win-x64", "win-arm64")) {
  $installerStage = Join-Path $dist "installer-$arch"
  Copy-Item (Join-Path $dist $arch) $installerStage -Recurse -Force
  Remove-Item (Join-Path $installerStage "portable.txt") -Force
  if (Test-Path (Join-Path $installerStage "portable.txt")) {
    throw "portable.txt leaked into $arch installer staging"
  }
  # Installer staging verified per arch before ISCC, same
  # verify-exe gates as the portable zip minus the portable
  # marker: a swapped or foreign-arch staging must fail here,
  # not inside a signed setup on a user machine.
  $stageArgs = @("scripts/verify-exe.py", $installerStage, "--staging", "--arch", $arch, "--version", $Version)
  if ($Release) { $stageArgs += "--signed" }
  Invoke-Native $script:python $stageArgs
  $isccArgs = @(
    "/DVersion=$Version", "/DNumericVersion=$numeric.0",
    "/DArch=$arch",
    "/DSourceDir=$installerStage", "/O$dist")
  $signedUninstallerDir = Join-Path $dist "signed-uninstaller-$arch"
  if ($Release) {
    # Signed setup and uninstaller, release only: Inno signs
    # both through this sign tool command during compilation,
    # by thumbprint from a short store session around this
    # ISCC run alone. A dev package has no certificate and
    # its setup and uninstaller stay unsigned, stated plainly.
    # The signed uninstaller copy lands in its own per-arch
    # folder so it can be verified before upload, then the
    # folder is deleted: no stale signed copy can be reused.
    if (Test-Path $signedUninstallerDir) {
      Remove-Item $signedUninstallerDir -Recurse -Force
    }
    New-Item -ItemType Directory -Force $signedUninstallerDir | Out-Null
    $isccArgs += "/DSignUninstaller=1"
    $isccArgs += "/DSignedUninstallerDir=$signedUninstallerDir"
    $isccArgs += "/Swayoutsign=$(Get-InnoSignToolCommand)"
  }
  $isccArgs += "packaging/WayOut.iss"
  $isccSession = $null
  try {
    if ($Release) { $isccSession = Invoke-SignImport }
    Invoke-Native $isccPath $isccArgs
  } finally {
    if ($isccSession -eq "imported") {
      & scripts/sign-windows.ps1 -Remove
    }
  }
  $setup = Join-Path $dist "WayOut-$Version-$arch-setup.exe"
  if (-not (Test-Path $setup)) { throw "installer produced no $setup" }
  if ($Release) {
    # Inno signed the setup itself; re-signing here would
    # mask a dropped signing define while the uninstaller
    # stayed unsigned. Verify both, sign nothing.
    try {
      $uninstallerCopies = @(Get-ChildItem $signedUninstallerDir -File |
        Where-Object { $_.Name -like "unins*.exe" })
      if ($uninstallerCopies.Count -ne 1) {
        throw "expected exactly one signed uninstaller copy for $arch, got $($uninstallerCopies.Count)"
      }
      Invoke-VerifySigned -Path $setup, $uninstallerCopies[0].FullName
    } finally {
      Remove-Item $signedUninstallerDir -Recurse -Force `
        -ErrorAction SilentlyContinue
    }
  }
  $setupArgs = @("scripts/verify-exe.py", $setup, "--setup", "--arch", $arch, "--version", $Version)
  if ($Release) { $setupArgs += "--signed" }
  Invoke-Native $script:python $setupArgs
}

# Final signature pass over the exact files being summed:
# a copy or swap between signing and packaging fails here,
# not on a user machine. The zip interior is re-verified
# against the installer staging in the same pass: the zip
# was made from the portable staging before the installer
# copy existed, so only this last identity check proves the
# bytes being summed still carry the files that were signed.
if ($Release) {
  foreach ($arch in @("win-x64", "win-arm64")) {
    $stage = Join-Path $dist "installer-$arch"
    Invoke-VerifySigned -Path `
      "$stage/WayOut.exe", "$stage/WayOut.Helper.exe", `
      "$stage/WayOut.dll", "$stage/WayOut.Helper.dll", `
      "$stage/WayOut.Core.dll", "$stage/WayOut.Engine.dll", `
      "$stage/WayOut.Windows.dll", `
      (Join-Path $dist "WayOut-$Version-$arch-setup.exe")
    Invoke-Native $script:python @(
      "scripts/verify-exe.py",
      (Join-Path $dist "WayOut-$Version-$arch.zip"),
      "--arch", $arch, "--version", $Version,
      "--signed", "--expect-signed-dir", $stage)
  }
}

# SHA-256 sums beside every asset of this version, sorted: the
# update checker verifies the download against these before
# anything is staged. The asset set is exact, not a count:
# four files with one expected name swapped for a stray
# would pass a count and fail only in the publish job, or
# worse, ride a debug artifact under a sums file that
# blesses the wrong shape.
$expectedAssets = @(
  "WayOut-$Version-win-arm64-setup.exe",
  "WayOut-$Version-win-arm64.zip",
  "WayOut-$Version-win-x64-setup.exe",
  "WayOut-$Version-win-x64.zip") | Sort-Object
$assetFiles = @(Get-ChildItem $dist -File |
  Where-Object { $_.Name -like "WayOut-$Version-*" } |
  Sort-Object Name)
$assetNames = @($assetFiles | ForEach-Object { $_.Name })
if (($assetNames -join "`n") -ne ($expectedAssets -join "`n")) {
  throw "expected exactly the 4 Windows assets for $Version ($($expectedAssets -join ', ')), got $($assetNames -join ', ')"
}
$lines = $assetFiles |
  ForEach-Object {
    $hash = (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower()
    "$hash  $($_.Name)"
  }
# LF only, written as bytes: Out-File on Windows ends lines
# CRLF, and the publish job verifies this file on Ubuntu
# with sha256sum -c, where the carriage return rides into
# the file name and every asset reads missing. The sums
# format is the Unix one on every road that reads it.
$sumsText = ($lines -join "`n") + "`n"
[IO.File]::WriteAllText("$dist/SHA256SUMS.txt", $sumsText,
  [Text.Encoding]::ASCII)
Write-Host "Packaged $Version :"
Get-ChildItem $dist -File | Select-Object Name, Length
}
try {
  Invoke-Package
} finally {
  $script:certBase64 = $null
  $script:certPassword = $null
}
