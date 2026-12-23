; WayOut per-user installer, plan section 9. No admin for the app
; itself (helper elevation only at TUN time). Upgrades preserve
; config, learned memory, cache and the WARP identity because state
; lives in %LOCALAPPDATA%\WayOut, outside the install folder; this
; script never writes or deletes there. Uninstall asks about data,
; default keep. The installer never deletes identity on its own.
; PattN's disabled WiX script is rejected (wrong cores, no Aether,
; deletes config and identity). Inno Setup is the founded road here.
; Self-contained like PattN: the runtime rides inside the package,
; one copy shared by app and helper, so setup asks for nothing
; extra and no runtime download stands between user and app.
; Build: ISCC.exe /DVersion=v0.9.19-beta /DArch=win-x64
;   /DSourceDir=<publish dir> WayOut.iss

#ifndef Version
  #define Version "v0.0.0-dev"
#endif
#ifndef SourceDir
  #define SourceDir "..\dist\installer-win-x64"
#endif
#ifndef Arch
  #define Arch "win-x64"
#endif
; One installer per architecture, PattN road: the user downloads
; only their arch, and setup refuses the wrong one by name.
#if Arch == "win-arm64"
  #define ArchAllowed "arm64"
  ; Aether ships x64 only and x64 emulation is Windows 11 on
  ; ARM; Windows 10 ARM would install a dead entry core.
  #define MinWinVersion "10.0.22000"
#elif Arch == "win-x64"
  #define ArchAllowed "x64os"
  ; .NET 10 floor is Windows 10; older Windows installs dead.
  #define MinWinVersion "10.0.17763"
#else
  ; An unknown Arch must refuse at compile time. Falling
  ; through to the x64 branch would build an x64 installer
  ; wearing the unknown arch name in its file name.
  #error Unknown Arch: expected win-x64 or win-arm64
#endif
#ifndef NumericVersion
  #define NumericVersion "0.0.0.0"
#endif

[Setup]
AppId={{8F2C1A44-7B3E-4D2A-9E51-7A90C41D2B03}
AppName=WayOut
AppVersion={#Version}
AppPublisher=justVisiting992
AppPublisherURL=https://github.com/justVisiting992/WayOut
AppSupportURL=https://github.com/justVisiting992/WayOut/issues
VersionInfoVersion={#NumericVersion}
VersionInfoCompany=justVisiting992
VersionInfoDescription=WayOut for Windows
; Explicit version resource, no Inno defaults: verify-exe
; gates every field below in the produced setup exe, so a
; blank copyright or a default product version cannot ship.
AppCopyright=Copyright justVisiting992, AGPL-3.0
VersionInfoCopyright=Copyright justVisiting992, AGPL-3.0
VersionInfoProductName=WayOut
VersionInfoProductVersion={#NumericVersion}
VersionInfoTextVersion={#NumericVersion}
VersionInfoProductTextVersion={#Version}
VersionInfoOriginalFileName=WayOut-{#Version}-{#Arch}-setup.exe
SetupIconFile=..\src\WayOut.App\Assets\WayOut.ico
; Wizard artwork: the designed bird on the Obsidian surface
; color, BMP so every compiler at the pin floor reads it.
; Back colors match the bitmap ground so scaling never
; shows a seam.
WizardImageFile=..\src\WayOut.App\Assets\WizardImage.bmp
WizardSmallImageFile=..\src\WayOut.App\Assets\WizardSmallImage.bmp
WizardImageBackColor=$170F0B
WizardSmallImageBackColor=$170F0B
UninstallDisplayIcon={app}\WayOut.exe
DefaultDirName={localappdata}\Programs\WayOut
; Fixed per-user folder: InstallDelete below clears runtime
; orphans by wildcard, which is only safe in a folder this
; installer owns. A changeable target could point it at a
; shared tools folder and delete other programs' dll files.
DisableDirPage=yes
DisableProgramGroupPage=yes
MinVersion={#MinWinVersion}
PrivilegesRequired=lowest
ArchitecturesAllowed={#ArchAllowed}
ArchitecturesInstallIn64BitMode={#ArchAllowed}
OutputBaseFilename=WayOut-{#Version}-{#Arch}-setup
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
; Explicit, not the auto default: auto shows the language
; dialog only when detection fails, so a Persian user on an
; English Windows would never be offered Persian. The
; previous language is remembered on upgrade and uninstall
; by the Inno default, so the dialog is a first-install
; choice, not an every-upgrade question.
ShowLanguageDialog=yes
LicenseFile=..\..\LICENSE
; Running-app road, Inno founded patterns only, never a kill.
; AppMutex names the single-instance mutex the app itself creates
; (SingleInstance("WayOut") in App.xaml.cs, mutex Local\WayOut):
; Setup and Uninstall check it at startup and ask the user to
; close WayOut first, then continue or cancel. That quit goes
; through the app's own tray Quit path, which tears TUN, the WFP
; kill switch, the system proxy and the cores down cleanly, so an
; upgrade or uninstall can never strand them or corrupt state.
; Identity and settings live outside {app} and are never touched.
; CloseApplications is the second line for orphaned helper or
; core processes still holding files Setup must replace: Restart
; Manager asks them to close, the user decides, and force is
; never used, so nothing is killed and no unsaved state is lost.
; The elevated helper may refuse a non-elevated close request;
; then Setup stops and asks instead of forcing, which is the safe
; outcome. RestartApplications stays off: the app does not
; register for restart, and silently relaunching into a tunnel
; after an upgrade is the user's choice, via the postinstall
; launch option below. SetupMutex keeps two setups from racing.
; A silent upgrade while WayOut runs therefore does not force
; anything: quit WayOut first, then run Setup.
AppMutex=Local\WayOut
CloseApplications=yes
CloseApplicationsFilter=*.exe,*.dll
RestartApplications=no
SetupMutex=WayOutSetup-8F2C1A44-7B3E-4D2A-9E51-7A90C41D2B03
; Signing happens in CI (scripts/sign-windows.ps1) on the exe,
; helper and this installer. No unsigned release asset ships.
; The uninstaller Inno embeds is signed during the ISCC run
; itself, the only moment it can be: release packaging passes
; SignUninstaller and a sign tool command that signs by the
; pinned certificate thumbprint from the store session, so
; no password rides any command line. A dev package passes
; neither and its uninstaller stays unsigned, like its setup.
; Release installers are built only through
; package-windows.ps1 -Release: a manual compile without
; the define silently produces unsigned setup and
; uninstaller, and the package verify gates are what make
; that omission fail closed in the canonical road.
#ifdef SignUninstaller
SignTool=wayoutsign
SignedUninstaller=yes
SignedUninstallerDir={#SignedUninstallerDir}
SignToolRetryCount=2
SignToolRetryDelay=5000
#endif

; Four installer languages, the app four. English is the
; Inno default and the fallback. Russian and Simplified
; Chinese are the official Inno translations (jrsoftware
; issrc Files/Languages, 6.5.0+), vendored at languages/
; like Persian below: the GitHub runner compiler does not
; carry ChineseSimplified.isl, proven by the 2026-12-22
; packaging failure, so compiler-bundled copies cannot be
; trusted to exist. Their SHA-256 pins stand in
; scripts/check-windows-static.py beside the Persian one.
; Persian has no official Inno translation, so the founded
; unofficial file by Peyman Mohammadi (jrsoftware issrc,
; Files/Languages/Unofficial/Farsi.isl, 6.5.0+) is vendored
; at languages/Farsi.isl with its credit intact and three
; named adaptations in its header: the project language
; word, ZWNJ compounds joined, one corrupted word repaired.
; Its SHA-256 is pinned in scripts/check-windows-static.py,
; so the vendored text cannot drift in silence. Setup picks
; the language by the user UI language (LanguageID in each
; .isl) and the language dialog, the Inno default, lets the
; user override; the choice is remembered for upgrade and
; uninstall. The license page stays the English AGPL text
; in every language: legal text is not translated here.
[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"
Name: "persian"; MessagesFile: "languages\Farsi.isl"
Name: "chinesesimplified"; MessagesFile: "languages\ChineseSimplified.isl"
Name: "russian"; MessagesFile: "languages\Russian.isl"

; Every string this script itself shows, in all four
; languages, through the founded [CustomMessages] road.
; Wizard chrome comes from the .isl files above; nothing
; user-visible is hardcoded English in [Tasks], [Run] or
; [Code] any more. Message-box button captions follow
; Windows itself, the Inno documented limit.
[CustomMessages]
english.CreateDesktopShortcut=Create a desktop shortcut
english.LaunchWayOut=Launch WayOut
english.DowngradeRefused=WayOut %1 is already installed. This setup is older (%2) and will not downgrade it.
english.StrandedRecovery=WayOut still has recovery state from a previous session (kill switch or system proxy). Uninstalling now could leave your connection blocked or your proxy pointing at WayOut.%nOpen WayOut once, let it recover, disconnect, quit WayOut, then uninstall.
english.DataDeleteFailed=WayOut data could not be fully deleted. Some files remain in:%n%1%nDelete that folder by hand if you want it gone.
english.KeepData=Keep your WayOut data (settings, learned memory and saved connection identity)?%nChoose Yes to keep it. This is the safe choice.
persian.CreateDesktopShortcut=ایجاد میانبر روی دسکتاپ
persian.LaunchWayOut=اجرای WayOut
persian.DowngradeRefused=WayOut نسخه %1 هم‌اکنون نصب شده است. این نصب‌کننده قدیمی‌تر است (%2) و آن را به نسخه قدیمی‌تر برنمی‌گرداند.
persian.StrandedRecovery=WayOut هنوز از جلسه قبلی وضعیت بازیابی دارد (قطع‌کنندهٔ اضطراری یا پروکسی سیستم). حذف آن در این وضعیت می‌تواند اتصال شما را مسدود نگه دارد یا پروکسی شما را همچنان به WayOut وصل نگه دارد.%nیک بار WayOut را باز کنید تا بازیابی انجام شود، اتصال را قطع کنید، از WayOut خارج شوید و سپس آن را حذف کنید.
persian.DataDeleteFailed=داده‌های WayOut به‌طور کامل حذف نشدند. برخی فایل‌ها در این مسیر باقی مانده‌اند:%n%1%nاگر می‌خواهید کاملاً پاک شوند، آن پوشه را دستی حذف کنید.
persian.KeepData=داده‌های WayOut شما نگه داشته شود (تنظیمات، حافظه آموخته‌شده و هویت اتصال ذخیره‌شده)؟%nبرای نگه داشتن آن‌ها «بله» را انتخاب کنید. این انتخاب امن است.
chinesesimplified.CreateDesktopShortcut=创建桌面快捷方式
chinesesimplified.LaunchWayOut=启动 WayOut
chinesesimplified.DowngradeRefused=已安装 WayOut %1。此安装程序版本较旧（%2），不会降级。
chinesesimplified.StrandedRecovery=WayOut 仍保留上次会话的恢复状态（防泄漏开关或系统代理）。现在卸载可能会让连接继续被阻断，或让代理仍指向 WayOut。%n请先打开一次 WayOut，让它完成恢复，然后断开连接、退出 WayOut，再进行卸载。
chinesesimplified.DataDeleteFailed=WayOut 数据未能完全删除。部分文件仍留在：%n%1%n如需彻底清除，请手动删除该文件夹。
chinesesimplified.KeepData=保留您的 WayOut 数据（设置、已学习的记忆和保存的连接身份）吗？%n选择“是”即可保留。这是最安全的选择。
russian.CreateDesktopShortcut=Создать ярлык на рабочем столе
russian.LaunchWayOut=Запустить WayOut
russian.DowngradeRefused=WayOut %1 уже установлен. Этот установщик старше (%2) и не будет понижать версию.
russian.StrandedRecovery=У WayOut всё ещё есть состояние восстановления от предыдущего сеанса (kill switch или системный прокси). Удаление сейчас может оставить соединение заблокированным или прокси по-прежнему указывающим на WayOut.%nОткройте WayOut один раз, дайте ему восстановиться, отключитесь, выйдите из WayOut, затем удалите его.
russian.DataDeleteFailed=Данные WayOut не удалось удалить полностью. Некоторые файлы остались в:%n%1%nУдалите эту папку вручную, если хотите убрать её совсем.
russian.KeepData=Сохранить ваши данные WayOut (настройки, выученную память и сохранённую личность подключения)?%nВыберите «Да», чтобы сохранить их. Это безопасный выбор.

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopShortcut}"; Flags: unchecked

[InstallDelete]
; Upgrade hygiene, guarded. An existing portable.txt in the
; target folder must not turn the installed copy portable and
; orphan its %LOCALAPPDATA% state, so it is deleted, but only
; when no portable data\ folder sits beside it: deleting the
; marker over a live data\ folder would orphan that state
; instead, so with data\ present the marker stays and the copy
; stays portable with its state intact. {app} itself and a
; portable data\ folder are never deleted here.
; The first-party dll files are not deleted here at all: the
; publish ships WayOut.Core.dll, WayOut.Engine.dll and
; WayOut.Windows.dll and [Files] overwrites them with
; ignoreversion, so a pre-install delete only breaks the
; standing install if the upgrade is cancelled, and a
; post-install delete would remove the fresh copies.
Type: files; Name: "{app}\portable.txt"; Check: NoPortableData
; Known-removed package files: [Files] never deletes unlisted
; files, so every file dropped from the package gets its
; InstallDelete line in the same change that drops it.
Type: filesandordirs; Name: "{app}\bin\aether\pt"
Type: files; Name: "{app}\bin\aether\run-aether.bat"
Type: files; Name: "{app}\bin\xray\xray_no_window.cmd"
Type: files; Name: "{app}\bin\xray\xray_no_window.ps1"
Type: files; Name: "{app}\bin\xray\xray_no_window.vbs"
Type: files; Name: "{app}\createdump.exe"
Type: files; Name: "{app}\mscordaccore.dll"
Type: files; Name: "{app}\mscordbi.dll"
Type: files; Name: "{app}\mscorrc.dll"
Type: files; Name: "{app}\mscordaccore_*.dll"
Type: files; Name: "{app}\bin\xray\xray.exe"
Type: files; Name: "{app}\bin\xray\geoip.dat"
Type: files; Name: "{app}\bin\xray\geosite.dat"
; Satellite folders: only en, ru and zh-Hans ship (verify-exe
; gates the package). A folder left by an older runtime or a
; wider satellite set must not survive an upgrade. Inno has no
; negative wildcard, so the known .NET satellite names are
; listed; ru and zh-Hans are deliberately absent.
Type: filesandordirs; Name: "{app}\cs"
Type: filesandordirs; Name: "{app}\de"
Type: filesandordirs; Name: "{app}\es"
Type: filesandordirs; Name: "{app}\fr"
Type: filesandordirs; Name: "{app}\it"
Type: filesandordirs; Name: "{app}\ja"
Type: filesandordirs; Name: "{app}\ko"
Type: filesandordirs; Name: "{app}\pl"
Type: filesandordirs; Name: "{app}\pt-BR"
Type: filesandordirs; Name: "{app}\tr"
Type: filesandordirs; Name: "{app}\zh-Hant"

[UninstallRun]
; The app registers a per-user logon task named WayOut
; (Autostart.cs); uninstall must not leave it pointing at a
; deleted exe. A portable copy sharing the task name loses it
; too and re-enables it in Settings; named trade, not silent.
Filename: "{sys}\schtasks.exe"; Parameters: "/Delete /TN ""WayOut"" /F"; Flags: runhidden; RunOnceId: "DeleteWayOutTask"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Excludes: "portable.txt,data\*"; Flags: recursesubdirs ignoreversion
; portable.txt belongs only to the portable zip. The package script
; stages the installer without it and this Excludes is the second
; lock: an installed copy must keep state in %LOCALAPPDATA%\WayOut.
; State is never an installer file: no settings, memory, cache or
; identity path appears here, on install, upgrade or uninstall.

[Icons]
; IconFilename explicit on both shortcuts: implicit shortcut
; icons ride the shell icon cache, and a stale power-symbol
; icon from an early build survived upgrades on the desktop
; (user photo 2026-12-23). The exe carries the designed bird
; ICO at every size, verified by verify-exe.py hash gate.
Name: "{autoprograms}\WayOut"; Filename: "{app}\WayOut.exe"; IconFilename: "{app}\WayOut.exe"
Name: "{autodesktop}\WayOut"; Filename: "{app}\WayOut.exe"; IconFilename: "{app}\WayOut.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\WayOut.exe"; Description: "{cm:LaunchWayOut}"; Flags: nowait postinstall skipifsilent runasoriginaluser

[Code]
var
  KeepData: Boolean;

function VersionPart(const Text: String; Index: Integer): Integer;
var
  Rest, Part: String;
  DotPos, I: Integer;
begin
  Rest := Text;
  if (Length(Rest) > 0) and
     ((Rest[1] = 'v') or (Rest[1] = 'V')) then
    Delete(Rest, 1, 1);
  DotPos := Pos('+', Rest);
  if DotPos > 0 then
    Rest := Copy(Rest, 1, DotPos - 1);
  DotPos := Pos('-', Rest);
  if DotPos > 0 then
    Rest := Copy(Rest, 1, DotPos - 1);
  Result := 0;
  for I := 1 to Index do
  begin
    DotPos := Pos('.', Rest);
    if DotPos > 0 then
    begin
      Part := Copy(Rest, 1, DotPos - 1);
      Delete(Rest, 1, DotPos);
    end
    else
    begin
      Part := Rest;
      Rest := '';
    end;
    if I = Index then
      Result := StrToIntDef(Part, 0);
  end;
end;

{ Prerelease ordering mirrors UpdateCheck.CompareVersions in
  src/WayOut.App/UpdateCheck.cs exactly, so setup and the
  in-app checker can never disagree: numeric core first, then
  a plain release is newer than its prerelease (0.9.18 over
  0.9.18-beta), a newer core wins whatever the suffix
  (0.9.19-beta over 0.9.18), and prerelease identifiers
  compare dot by dot, numeric as numbers (beta.10 after
  beta.2), numeric before alphanumeric, shorter prefix first.
  Build metadata after a plus sign never orders. }
function PrereleasePart(const Text: String): String;
var
  Rest: String;
  DashPos, PlusPos: Integer;
begin
  Rest := Text;
  PlusPos := Pos('+', Rest);
  if PlusPos > 0 then
    Rest := Copy(Rest, 1, PlusPos - 1);
  DashPos := Pos('-', Rest);
  if DashPos > 0 then
    Result := Trim(Copy(Rest, DashPos + 1, Length(Rest)))
  else
    Result := '';
end;

function IdentifierCount(const Text: String): Integer;
var
  I: Integer;
begin
  if Text = '' then
  begin
    Result := 0;
    Exit;
  end;
  Result := 1;
  for I := 1 to Length(Text) do
    if Text[I] = '.' then
      Result := Result + 1;
end;

function IdentifierAt(const Text: String; Index: Integer): String;
var
  Rest: String;
  DotPos, I: Integer;
begin
  Rest := Text;
  Result := '';
  for I := 1 to Index do
  begin
    DotPos := Pos('.', Rest);
    if DotPos > 0 then
    begin
      if I = Index then
        Result := Copy(Rest, 1, DotPos - 1);
      Delete(Rest, 1, DotPos);
    end
    else
    begin
      if I = Index then
        Result := Rest;
      Rest := '';
    end;
  end;
end;

function IsNumericIdentifier(const Text: String): Boolean;
var
  I: Integer;
begin
  Result := Length(Text) > 0;
  for I := 1 to Length(Text) do
    if (Text[I] < '0') or (Text[I] > '9') then
      Result := False;
end;

function CompareNumericIdentifier(const A, B: String): Integer;
var
  At, Bt: String;
begin
  At := A;
  Bt := B;
  while (Length(At) > 0) and (At[1] = '0') do
    Delete(At, 1, 1);
  while (Length(Bt) > 0) and (Bt[1] = '0') do
    Delete(Bt, 1, 1);
  if Length(At) <> Length(Bt) then
  begin
    if Length(At) > Length(Bt) then
      Result := 1
    else
      Result := -1;
  end
  else
    Result := CompareStr(At, Bt);
end;

function ComparePrerelease(const A, B: String): Integer;
var
  I, CountA, CountB, Order: Integer;
  PartA, PartB: String;
  NumA, NumB: Boolean;
begin
  if (A = '') and (B = '') then
  begin
    Result := 0;
    Exit;
  end;
  if A = '' then
  begin
    Result := 1;
    Exit;
  end;
  if B = '' then
  begin
    Result := -1;
    Exit;
  end;
  CountA := IdentifierCount(A);
  CountB := IdentifierCount(B);
  Result := 0;
  for I := 1 to CountA do
  begin
    if I > CountB then
      Break;
    PartA := IdentifierAt(A, I);
    PartB := IdentifierAt(B, I);
    NumA := IsNumericIdentifier(PartA);
    NumB := IsNumericIdentifier(PartB);
    if NumA and NumB then
      Order := CompareNumericIdentifier(PartA, PartB)
    else if NumA then
      Order := -1
    else if NumB then
      Order := 1
    else
      Order := CompareStr(PartA, PartB);
    if Order <> 0 then
    begin
      Result := Order;
      Exit;
    end;
  end;
  if CountA > CountB then
    Result := 1
  else if CountA < CountB then
    Result := -1;
end;

{ Negative: Mine older than Installed. Zero: same. Positive:
  Mine newer. }
function CompareSetupVersions(const Mine, Installed: String): Integer;
var
  I, MinePart, TheirPart: Integer;
begin
  Result := 0;
  for I := 1 to 3 do
  begin
    MinePart := VersionPart(Mine, I);
    TheirPart := VersionPart(Installed, I);
    if MinePart <> TheirPart then
    begin
      if MinePart > TheirPart then
        Result := 1
      else
        Result := -1;
      Exit;
    end;
  end;
  Result := ComparePrerelease(
    PrereleasePart(Mine), PrereleasePart(Installed));
end;

function NoPortableData(): Boolean;
begin
  Result := not DirExists(ExpandConstant('{app}\data'));
end;

function InitializeSetup(): Boolean;
var
  Installed: String;
begin
  Result := True;
  { No IsAdmin refusal: PrivilegesRequired=lowest keeps the
    normal road unelevated, runasoriginaluser relaunches the
    app unelevated, and refusing an elevated token also blocks
    the built-in Administrator, UAC-off admins and the CI
    smoke road, whose per-user paths are correct for their
    own account. Over-the-shoulder admin installs land in
    that admin profile by Windows design, named not refused. }
  { Silent setup while WayOut runs: AppMutex would prompt,
    and a silent run must never prompt or force-close. Abort
    instead; quit WayOut first, then run setup. }
  if WizardSilent and CheckForMutexes('Local\WayOut') then
  begin
    Log('Silent setup aborted: WayOut is running (AppMutex).');
    Result := False;
    Exit;
  end;
  { Downgrade guard: an older setup over a newer install can
    strand state the old build cannot read. Same or newer is
    the upgrade road, prerelease order included: a 0.9.18-beta
    setup refuses over an installed 0.9.18, a 0.9.18 setup
    upgrades an installed 0.9.18-beta, and 0.9.19-beta
    upgrades both. Unparseable versions never block: their
    core parts read as zero, so a real setup always wins. }
  if RegQueryStringValue(HKCU,
      'Software\Microsoft\Windows\CurrentVersion\Uninstall\' +
      '{8F2C1A44-7B3E-4D2A-9E51-7A90C41D2B03}_is1',
      'DisplayVersion', Installed) then
  begin
    if CompareSetupVersions('{#Version}', Installed) < 0 then
    begin
      { A silent run must never prompt: log the refusal and
        abort, the same road as the silent AppMutex abort
        above. The message box is for interactive runs only.
        FmtMessage, never ExpandConstant with the registry
        version inside the constant text: a tampered
        DisplayVersion holding a comma or brace must stay
        inert display text, not constant syntax. }
      Log('Setup refused: downgrade from installed ' +
        Installed + ' to {#Version}.');
      if not WizardSilent then
        MsgBox(FmtMessage(CustomMessage('DowngradeRefused'), [Installed, '{#Version}']), mbError, MB_OK);
      Result := False;
    end;
  end;
end;

{ Reparse guard for the one recursive delete in this script.
  DelTree follows directory junctions and symbolic links, so
  a state folder that is, or contains, a junction to
  somewhere else would delete the target tree, not WayOut
  state. GetFileAttributesW is the founded Win32 road:
  FILE_ATTRIBUTE_REPARSE_POINT ($400) marks junctions,
  symlinks, mount points and cloud placeholders alike, and
  every one of them refuses the delete. The user explicit No
  still deletes ordinary state; a reparse tree stays for a
  hand delete, named in the log and the failure message. }
function GetFileAttributesW(lpFileName: String): Cardinal;
  external 'GetFileAttributesW@kernel32.dll stdcall';

function IsReparsePoint(const Path: String): Boolean;
var
  Attrs: Cardinal;
begin
  Attrs := GetFileAttributesW(Path);
  Result := (Attrs <> $FFFFFFFF) and
    ((Attrs and $400) <> 0);
end;

{ True means do not delete: a reparse point stands in the
  tree, or the tree is deeper than any state folder WayOut
  writes and the scan refuses to vouch for it. }
function TreeHasReparsePoint(const Dir: String;
  Depth: Integer): Boolean;
var
  FindRec: TFindRec;
  Child: String;
begin
  Result := True;
  if Depth > 32 then
    Exit;
  if IsReparsePoint(Dir) then
    Exit;
  if FindFirst(Dir + '\*', FindRec) then
  begin
    try
      repeat
        if (FindRec.Name <> '.') and
           (FindRec.Name <> '..') then
        begin
          Child := Dir + '\' + FindRec.Name;
          if IsReparsePoint(Child) then
            Exit;
          if DirExists(Child) and
             TreeHasReparsePoint(Child, Depth + 1) then
            Exit;
        end;
      until not FindNext(FindRec);
    finally
      FindClose(FindRec);
    end;
  end;
  Result := False;
end;

function EffectiveStateDir(): String;
begin
  { Exactly Settings.StateDir(): a portable.txt beside the exe
    means state lives in the data folder under the app folder,
    otherwise %LOCALAPPDATA%\WayOut. The uninstaller checks
    and, only on the user explicit No, deletes that one
    directory, never the other copy state. No brace constant
    may stand inside a brace comment: its closing brace would
    end the comment early and ISCC would read the rest as code,
    proven by the 2026-12-23 packaging failure at this line. }
  if FileExists(ExpandConstant('{app}\portable.txt')) then
    Result := ExpandConstant('{app}\data')
  else
    Result := ExpandConstant('{localappdata}\WayOut');
end;

function InitializeUninstall(): Boolean;
var
  StateDir: String;
begin
  { Stranded state refuses uninstall: a kill-switch marker or a
    proxy recovery record in %LOCALAPPDATA%\WayOut means a
    previous session may have left WFP filters holding or the
    system proxy pointed at WayOut. Uninstalling now would
    delete the app that owns the recovery road and strand
    both. Open WayOut once, let it recover, disconnect
    cleanly, then uninstall. }
  StateDir := EffectiveStateDir();
  if FileExists(StateDir + '\killswitch-up.marker') or
     FileExists(StateDir + '\proxy-recovery.json') then
  begin
    Log('Uninstall refused: stranded kill-switch marker or ' +
      'proxy recovery record in ' + StateDir);
    if not UninstallSilent then
      MsgBox(ExpandConstant('{cm:StrandedRecovery}'),
        mbError, MB_OK);
    Result := False;
    Exit;
  end;
  { Default keep: data and the saved WARP identity survive unless
    the user explicitly chooses removal. }
  if UninstallSilent then
    KeepData := True
  else
    KeepData := MsgBox(
    ExpandConstant('{cm:KeepData}'),
    mbConfirmation, MB_YESNO or MB_DEFBUTTON1) = IDYES;
  Result := True;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  DataDir: String;
begin
  if (CurUninstallStep = usPostUninstall) and (not KeepData) then
  begin
    DataDir := EffectiveStateDir();
    if DirExists(DataDir) then
    begin
      if TreeHasReparsePoint(DataDir, 0) then
      begin
        Log('Uninstall data deletion refused: reparse ' +
          'point in state tree ' + DataDir);
        if not UninstallSilent then
          MsgBox(FmtMessage(CustomMessage('DataDeleteFailed'), [DataDir]), mbError, MB_OK);
      end
      else if not DelTree(DataDir, True, True, True) or DirExists(DataDir) then
      begin
        Log('Uninstall data deletion incomplete: ' + DataDir);
        if not UninstallSilent then
          MsgBox(FmtMessage(CustomMessage('DataDeleteFailed'), [DataDir]), mbError, MB_OK);
      end;
    end;
  end;
end;
