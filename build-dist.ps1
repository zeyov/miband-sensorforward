$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$aiot = Join-Path $root "tools\node_modules\.bin\aiot.cmd"

Write-Host "== Build RPK (aiot release) =="
Push-Location (Join-Path $root "rpk")
& $aiot release
$code = $LASTEXITCODE
Pop-Location
if ($code -ne 0) { throw "aiot release failed with exit code $code" }

Write-Host "== Build APK (Gradle assembleRelease) =="
if (-not $env:JAVA_HOME) {
    $defaultJdk = "C:\Program Files\Java\jdk-25.0.3"
    if (Test-Path $defaultJdk) { $env:JAVA_HOME = $defaultJdk }
}
Push-Location (Join-Path $root "android")
& .\gradlew.bat :app:testDebugUnitTest :app:assembleRelease --console=plain --no-daemon
$code = $LASTEXITCODE
Pop-Location
if ($code -ne 0) { throw "Gradle build failed with exit code $code" }

$dist = Join-Path $root "dist"
New-Item -ItemType Directory -Force $dist | Out-Null
$rpk = Get-ChildItem (Join-Path $root "rpk\dist") -Filter "com.sensorforward.bridge.release.*.rpk" |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
Copy-Item $rpk.FullName (Join-Path $dist "sensor-forward-release.rpk") -Force
Copy-Item (Join-Path $root "android\app\build\outputs\apk\release\app-release.apk") (Join-Path $dist "sensor-forward-release.apk") -Force
Write-Host "Done:"
Get-ChildItem $dist | Select-Object Name, Length, LastWriteTime | Format-Table -AutoSize
