[Setup]
AppId=TossLane
AppName=TossLane
AppVersion=0.0.1
DefaultDirName={localappdata}\Programs\TossLane
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputDir=..\..\dist
OutputBaseFilename=TossLane-0.0.1-x64
Compression=lzma2
SolidCompression=yes
UninstallDisplayIcon={app}\TossLane.exe
[Files]
Source: "..\..\build\win\TossLane\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion
[Icons]
Name: "{autoprograms}\TossLane"; Filename: "{app}\TossLane.exe"
[Registry]
Root: HKCU; Subkey: "Software\Classes\*\shell\TossLane"; ValueType: string; ValueData: "Send with TossLane"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\*\shell\TossLane\command"; ValueType: string; ValueData: """{app}\TossLane.exe"" --send ""%1"""
Root: HKCU; Subkey: "Software\Classes\Directory\shell\TossLane"; ValueType: string; ValueData: "Send with TossLane"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\Directory\shell\TossLane\command"; ValueType: string; ValueData: """{app}\TossLane.exe"" --send ""%1"""
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueName: "TossLane"; Flags: dontcreatekey uninsdeletevalue
