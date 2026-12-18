param()
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$Out = Join-Path $Root "build\test-classes"
if (Test-Path $Out) { Remove-Item $Out -Recurse -Force }
New-Item -ItemType Directory -Path $Out | Out-Null

$plainSrc = @(
    "$Root\src\com\hazynyx\miratv\AdbWire.java",
    "$Root\src\com\hazynyx\miratv\CountryCode.java",
    "$Root\src\com\hazynyx\miratv\RtspText.java",
    "$Root\src\com\hazynyx\miratv\WfdCaps.java",
    "$Root\src\com\hazynyx\miratv\MiceServer.java"
)
$testSrc = Get-ChildItem "$Root\tests\java" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& javac --release 8 -encoding UTF-8 -d $Out ($plainSrc + $testSrc)
if ($LASTEXITCODE -ne 0) { exit 1 }

& java -cp $Out com.hazynyx.testing.TestRunner `
    com.hazynyx.miratv.AdbWireTest `
    com.hazynyx.miratv.CountryCodeTest `
    com.hazynyx.miratv.RtspTextTest `
    com.hazynyx.miratv.WfdCapsTest `
    com.hazynyx.miratv.MiceServerTest
exit $LASTEXITCODE
