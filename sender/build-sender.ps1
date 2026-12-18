param()
$ErrorActionPreference = "Stop"
$Root = $PSScriptRoot
$Csc = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (-not (Test-Path $Csc)) { throw "Missing .NET Framework csc.exe at $Csc" }
New-Item -ItemType Directory -Force -Path "$Root\bin" | Out-Null
& $Csc /nologo /optimize+ /platform:x64 /out:"$Root\bin\MiraTV-Sender.exe" "$Root\MiraTV-Sender.cs"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "Built: $Root\bin\MiraTV-Sender.exe" -ForegroundColor Green
