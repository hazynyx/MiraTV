# Builds MiraTV Android TV APK with Android SDK build-tools only (no Gradle).
#   powershell -ExecutionPolicy Bypass -File .\build.ps1
param(
    [string]$Sdk = "",
    [string]$KeyDir = (Join-Path $HOME ".miratv")
)

$ErrorActionPreference = "Continue"
$Root = $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($Sdk)) {
    $candidates = @(
        $env:ANDROID_HOME,
        $env:ANDROID_SDK_ROOT,
        (Join-Path $env:LOCALAPPDATA "Android\Sdk"),
        "C:\Android"
    )
    foreach ($c in $candidates) {
        if (-not [string]::IsNullOrWhiteSpace($c) -and (Test-Path (Join-Path $c "platforms\android-34\android.jar"))) {
            $Sdk = $c
            break
        }
    }
}

$BT   = Join-Path $Sdk "build-tools\34.0.0"
$Jar  = Join-Path $Sdk "platforms\android-34\android.jar"
$B    = Join-Path $Root "build"
$MinSdk = 30

function Fail($msg) { Write-Host "ERROR: $msg" -ForegroundColor Red; exit 1 }

foreach ($f in @($Jar, "$BT\aapt2.exe", "$BT\d8.bat", "$BT\apksigner.bat", "$BT\zipalign.exe")) {
    if (-not (Test-Path $f)) { Fail "missing $f (Sdk='$Sdk')" }
}
if (-not (Get-Command javac -ErrorAction SilentlyContinue)) { Fail "javac not found (JDK 17)" }
if (-not (Get-Command keytool -ErrorAction SilentlyContinue)) { Fail "keytool not found (JDK 17)" }

if (Test-Path $B) { Remove-Item $B -Recurse -Force }
New-Item -ItemType Directory -Path "$B\classes", "$B\dex" | Out-Null

Write-Host "1/5 aapt2 compile + link"
& "$BT\aapt2.exe" compile --dir "$Root\res" -o "$B\res.zip"
if ($LASTEXITCODE -ne 0) { Fail "aapt2 compile failed" }
& "$BT\aapt2.exe" link -o "$B\base.apk" -I $Jar --manifest "$Root\AndroidManifest.xml" --java "$B\gen" --min-sdk-version $MinSdk --target-sdk-version 34 "$B\res.zip"
if ($LASTEXITCODE -ne 0) { Fail "aapt2 link failed" }

Write-Host "2/5 javac"
$src = @("$Root\src", "$B\gen") | ForEach-Object { Get-ChildItem $_ -Recurse -Filter *.java } | ForEach-Object { $_.FullName }
& javac --release 8 -encoding UTF-8 -Xlint:-options -classpath $Jar -d "$B\classes" $src
if ($LASTEXITCODE -ne 0) { Fail "javac failed" }

Write-Host "3/5 d8"
$classes = Get-ChildItem "$B\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$BT\d8.bat" --release --min-api $MinSdk --lib $Jar --output "$B\dex" $classes
if ($LASTEXITCODE -ne 0) { Fail "d8 failed" }

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$B\base.apk", [System.IO.Compression.ZipArchiveMode]::Update)
[void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$B\dex\classes.dex", "classes.dex")
$zip.Dispose()

Write-Host "4/5 zipalign"
& "$BT\zipalign.exe" -f -p 4 "$B\base.apk" "$B\aligned.apk"
if ($LASTEXITCODE -ne 0) { Fail "zipalign failed" }

Write-Host "5/5 signing"
$KS       = Join-Path $KeyDir "release.jks"
$PassFile = Join-Path $KeyDir "release-pass.dpapi"
if (-not (Test-Path $KS)) {
    New-Item -ItemType Directory -Force $KeyDir | Out-Null
    $bytes = New-Object byte[] 24
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $plain = [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+', 'A').Replace('/', 'B')
    ConvertTo-SecureString $plain -AsPlainText -Force | ConvertFrom-SecureString | Set-Content $PassFile -Encoding ascii
    $env:MIRATV_KS_PASS = $plain
    & keytool -genkeypair -keystore $KS -storetype PKCS12 -storepass:env MIRATV_KS_PASS -alias miratv -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=MiraTV"
    if ($LASTEXITCODE -ne 0) { Remove-Item Env:MIRATV_KS_PASS; Fail "keytool failed" }
    Write-Host "   New key created: $KS" -ForegroundColor Yellow
}
if (-not (Test-Path $PassFile)) { Fail "missing $PassFile" }
$sec = Get-Content $PassFile | ConvertTo-SecureString
$env:MIRATV_KS_PASS = [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec))
& "$BT\apksigner.bat" sign --ks $KS --ks-key-alias miratv --ks-pass env:MIRATV_KS_PASS --out "$B\miratv.apk" "$B\aligned.apk"
$signed = $LASTEXITCODE
Remove-Item Env:MIRATV_KS_PASS
if ($signed -ne 0) { Fail "apksigner failed" }

Write-Host ""
Write-Host "Built: $B\miratv.apk" -ForegroundColor Green
