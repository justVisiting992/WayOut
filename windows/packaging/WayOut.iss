; WayOut per-user installer, plan section 9. No admin for the app
; itself (helper elevation only at TUN time). Upgrades preserve
; config, learned memory, cache and the WARP identity because state
; lives in %LOCALAPPDATA%\WayOut, outside the install folder; this
; script never writes or deletes there. Uninstall asks about data,
; default keep. The installer never deletes identity on its own.
; PattN's disabled WiX script is rejected (wrong cores, no Aether,
; deletes config and identity). Inno Setup is the founded road here.
; Build: ISCC.exe /DVersion=v0.9.19-beta /DSourceDir=<publish dir> WayOut.iss

#ifndef Version
  #define Version "v0.0.0-dev"
#endif
#ifndef SourceDir
  #define SourceDir "..\dist\win-x64"
#endif

[Setup]
AppId={{8F2C1A44-7B3E-4D2A-9E51-WAYOUTWIN001}
AppName=WayOut
AppVersion={#Version}
AppPublisher=justVisiting992
DefaultDirName={localappdata}\Programs\WayOut
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputBaseFilename=WayOut-{#Version}-win-x64-setup
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
; Signing happens in CI (scripts/sign-windows.ps1) on the exe,
; helper and this installer. No unsigned release asset ships.

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; Flags: unchecked

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion
; State is never an installer file: no settings, memory, cache or
; identity path appears here, on install, upgrade or uninstall.

[Icons]
Name: "{autoprograms}\WayOut"; Filename: "{app}\WayOut.exe"
Name: "{autodesktop}\WayOut"; Filename: "{app}\WayOut.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\WayOut.exe"; Description: "Launch WayOut"; Flags: nowait postinstall skipifsilent

[Code]
var
  KeepData: Boolean;

function InitializeUninstall(): Boolean;
begin
  { Default keep: data and the saved WARP identity survive unless
    the user explicitly chooses removal. }
  KeepData := MsgBox(
    'Keep your WayOut data (settings, learned memory and saved ' +
    'connection identity)?' + #13#10 +
    'Choose Yes to keep it. This is the safe choice.',
    mbConfirmation, MB_YESNO or MB_DEFBUTTON1) = IDYES;
  Result := True;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  DataDir: String;
begin
  if (CurUninstallStep = usPostUninstall) and (not KeepData) then
  begin
    DataDir := ExpandConstant('{localappdata}\WayOut');
    if DirExists(DataDir) then
      DelTree(DataDir, True, True, True);
  end;
end;
