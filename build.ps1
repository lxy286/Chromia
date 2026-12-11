# Chromia 构建脚本（不依赖 Gradle，直接用 aapt2 + javac + d8 + apksigner）
# 用法：pwsh -File build.ps1
param(
    [string]$Sdk      = "C:\temp\sdk",
    [string]$XposedApi = "C:\temp\xposed-api-82.jar",
    [string]$Version  = "1.0",
    [int]$VersionCode = 0
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$bt   = Join-Path $Sdk "build-tools\36.0.0"
$aapt2     = Join-Path $bt "aapt2.exe"
$zipalign  = Join-Path $bt "zipalign.exe"
$apksigner = Join-Path $bt "apksigner.bat"
$d8        = Join-Path $bt "d8.bat"
$androidJar = Join-Path $Sdk "platforms\android-36\android.jar"

$out = Join-Path $root "build"
$gen = Join-Path $out "gen"
$cls = Join-Path $out "classes"
$dex = Join-Path $out "dex"
foreach ($d in @($out, $gen, $cls, $dex)) {
    if (Test-Path $d) { Remove-Item $d -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $d | Out-Null
}

$resZip = Join-Path $out "res.zip"
$baseApk = Join-Path $out "base.apk"
$unAligned = Join-Path $out "unaligned.apk"
$aligned = Join-Path $out "aligned.apk"
$final = Join-Path $root ("Chromia-v{0}.apk" -f $Version)

# versionCode 由版本号推导：1.0.0 -> 10000，1.2.3 -> 10203（可用 -VersionCode 手动覆盖）
if ($VersionCode -le 0) {
    $parts = @($Version.Split('.') + @("0", "0"))
    $major = [int]$parts[0]; $minor = [int]$parts[1]; $patch = [int]$parts[2]
    $VersionCode = $major * 10000 + $minor * 100 + $patch
}

Write-Host "[1/6] compile resources"
& $aapt2 compile --dir (Join-Path $root "res") -o $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/6] link resources"
& $aapt2 link -o $baseApk -I $androidJar --manifest (Join-Path $root "AndroidManifest.xml") `
    -R $resZip --java $gen -A (Join-Path $root "assets") `
    --min-sdk-version 29 --target-sdk-version 36 --version-code $VersionCode --version-name $Version `
    --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] javac"
$sources = @()
$sources += Get-ChildItem (Join-Path $root "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem $gen -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$argFile = Join-Path $out "javac.args"
# javac 的 @argfile 里反斜杠是转义符，统一换成正斜杠
$cp = ($androidJar + ";" + $XposedApi) -replace '\\','/'
$outDir = $cls -replace '\\','/'
$srcList = ($sources | ForEach-Object { ($_ -replace '\\','/') }) -join "`n"
@"
-source
11
-target
11
-nowarn
-encoding
UTF-8
-classpath
$cp
-d
$outDir
$srcList
"@ | Out-File -Encoding ascii $argFile
& javac "@$argFile"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] d8"
$classFiles = Get-ChildItem $cls -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $d8 --release --min-api 29 --lib $androidJar --classpath $XposedApi --output $dex @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/6] 打包 dex 进 apk"
$py = @"
import zipfile, sys
src, dst, dex = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(src) as zi, zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED) as zo:
    for it in zi.infolist():
        if it.filename == 'classes.dex':
            continue
        zo.writestr(it, zi.read(it.filename))
    zo.write(dex, 'classes.dex')
"@
$pyFile = Join-Path $out "pack.py"
$py | Out-File -Encoding utf8 $pyFile
& py $pyFile $baseApk $unAligned (Join-Path $dex "classes.dex")
if ($LASTEXITCODE -ne 0) { throw "pack failed" }

& $zipalign -f -p 4 $unAligned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] 签名"
$ks = Join-Path $root "debug.keystore"
if (-not (Test-Path $ks)) {
    & keytool -genkeypair -keystore $ks -storepass chromia -keypass chromia `
        -alias chromia -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=Chromia, OU=Dev, O=Chromia, L=Qingdao, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}
& $apksigner sign --ks $ks --ks-pass pass:chromia --key-pass pass:chromia `
    --ks-key-alias chromia --out $final $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& $apksigner verify --print-certs $final | Select-Object -First 3
Write-Host "OK -> $final"