# 一键：构建 -> 安装 -> 在 Vector/LSPosed 里重新启用（换包后 apk_path 会变，必须重新启用）-> 重启 Chrome
param(
    [string]$Sdk = "C:\temp\sdk",
    [switch]$NoBuild
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$apk = Join-Path $root "Chromia-v1.0.apk"
$cli = "/data/adb/lspd/cli"

if (-not $NoBuild) {
    & pwsh -NoProfile -File (Join-Path $root "build.ps1") -Sdk $Sdk
}

Write-Host "== install"
adb install -r --no-incremental $apk

Write-Host "== re-enable in framework (apk path changed after reinstall)"
adb shell su -c "$cli modules disable dev.chromia" | Out-Null
adb shell su -c "$cli modules enable dev.chromia"
adb shell su -c "$cli scope set dev.chromia com.android.chrome/0"

Write-Host "== restart chrome"
adb shell am force-stop com.android.chrome
Start-Sleep -Seconds 1
adb shell am start -n com.android.chrome/com.google.android.apps.chrome.Main | Out-Null
Start-Sleep -Seconds 6

Write-Host "== logs"
adb logcat -d -v brief | Select-String -Pattern "Chromia:"