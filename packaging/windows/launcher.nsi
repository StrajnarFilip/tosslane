Unicode True
RequestExecutionLevel user
SilentInstall silent
Name "TossLane"
VIProductVersion "0.0.1.0"
VIAddVersionKey "ProductName" "TossLane"
VIAddVersionKey "ProductVersion" "0.0.1"
VIAddVersionKey "FileVersion" "0.0.1"
VIAddVersionKey "FileDescription" "TossLane launcher"
VIAddVersionKey "LegalCopyright" "TossLane contributors"
OutFile "../../build/win-cross/TossLane.exe"
!include "FileFunc.nsh"
Section
    ${GetParameters} $0
    Exec '"$EXEDIR\runtime\bin\javaw.exe" --enable-native-access=ALL-UNNAMED "-Dtosslane.native=$EXEDIR\native" "-Dtosslane.launcher=$EXEDIR\TossLane.exe" -cp "$EXEDIR\lib\*" lane.MainKt $0'
SectionEnd
