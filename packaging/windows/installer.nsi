Unicode True
RequestExecutionLevel user
Name "TossLane"
VIProductVersion "0.0.1.0"
VIAddVersionKey "ProductName" "TossLane"
VIAddVersionKey "ProductVersion" "0.0.1"
VIAddVersionKey "FileVersion" "0.0.1"
VIAddVersionKey "FileDescription" "TossLane installer"
VIAddVersionKey "LegalCopyright" "TossLane contributors"
OutFile "../../dist/TossLane-0.0.1-x64.exe"
InstallDir "$LocalAppData\Programs\TossLane"
SetCompressor zlib
!include "x64.nsh"
!include "WinVer.nsh"
!include "LogicLib.nsh"
Page instfiles
UninstPage uninstConfirm
UninstPage instfiles

Function .onInit
    ${IfNot} ${RunningX64}
    ${OrIfNot} ${AtLeastWin10}
        MessageBox MB_ICONSTOP "TossLane requires Windows 10 or later on x64."
        Abort
    ${EndIf}
    SetRegView 64
FunctionEnd
Section
    SetOutPath "$INSTDIR"
    File /r "..\..\build\win-cross\*"
    WriteUninstaller "$INSTDIR\Uninstall.exe"
    CreateShortcut "$SMPROGRAMS\TossLane.lnk" "$INSTDIR\TossLane.exe"
    WriteRegStr HKCU "Software\Classes\*\shell\TossLane" "" "Send with TossLane"
    WriteRegStr HKCU "Software\Classes\*\shell\TossLane\command" "" '"$INSTDIR\TossLane.exe" --send "%1"'
    WriteRegStr HKCU "Software\Classes\Directory\shell\TossLane" "" "Send with TossLane"
    WriteRegStr HKCU "Software\Classes\Directory\shell\TossLane\command" "" '"$INSTDIR\TossLane.exe" --send "%1"'
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\TossLane" "DisplayName" "TossLane"
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\TossLane" "DisplayVersion" "0.0.1"
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\TossLane" "UninstallString" '"$INSTDIR\Uninstall.exe"'
SectionEnd
Section "Uninstall"
    SetRegView 64
    DeleteRegKey HKCU "Software\Classes\*\shell\TossLane"
    DeleteRegKey HKCU "Software\Classes\Directory\shell\TossLane"
    DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\TossLane"
    DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "TossLane"
    Delete "$SMPROGRAMS\TossLane.lnk"
    Delete "$INSTDIR\Uninstall.exe"
    Delete "$INSTDIR\TossLane.exe"
    RMDir /r "$INSTDIR\native"
    RMDir /r "$INSTDIR\lib"
    RMDir /r "$INSTDIR\runtime"
    RMDir "$INSTDIR"
SectionEnd
