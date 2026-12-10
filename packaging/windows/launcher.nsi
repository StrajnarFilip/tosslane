Unicode True
RequestExecutionLevel user
SilentInstall silent
Name "TossLane"
OutFile "../../build/win-cross/TossLane.exe"
!include "FileFunc.nsh"
Section
    ${GetParameters} $0
    Exec '"$EXEDIR\runtime\bin\javaw.exe" --enable-native-access=ALL-UNNAMED "-Dtosslane.native=$EXEDIR\native" "-Dtosslane.launcher=$EXEDIR\TossLane.exe" -cp "$EXEDIR\lib\*" lane.MainKt $0'
SectionEnd
