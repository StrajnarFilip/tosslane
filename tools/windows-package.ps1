$ErrorActionPreference = 'Stop'
Set-Location "$PSScriptRoot\.."
.\gradlew.bat -PdesktopOnly :desktop:installDist :desktop:test
if ($LASTEXITCODE) { throw "Desktop build failed" }
if (Test-Path build\win\TossLane) { Remove-Item -LiteralPath build\win\TossLane -Recurse -Force }
& "$env:JAVA_HOME\bin\jpackage.exe" --type app-image --name TossLane --app-version 0.0.1 --input desktop\build\install\tosslane\lib --main-jar desktop.jar --main-class lane.MainKt --dest build\win --java-options '--enable-native-access=ALL-UNNAMED' --java-options '-Dtosslane.launcher=$APPDIR\..\TossLane.exe' --java-options '-Dtosslane.native=$APPDIR\native'
if ($LASTEXITCODE) { throw "Runtime packaging failed" }
dotnet publish packaging\windows\native\LaneBridge.csproj -c Release -o build\win\TossLane\app\native
if ($LASTEXITCODE) { throw "WinRT bridge build failed" }
& "C:\Program Files (x86)\Inno Setup 6\ISCC.exe" packaging\windows\installer.iss
if ($LASTEXITCODE) { throw "Installer compilation failed" }
