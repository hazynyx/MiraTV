param(
    [string]$Ip = "",
    [int]$Fps = 60,
    [int]$Bitrate = 12,
    [string]$Codec = "h264",
    [switch]$NoAudio
)
$Root = $PSScriptRoot
$Exe = Join-Path $Root "bin\MiraTV-Sender.exe"
if (-not (Test-Path $Exe)) {
    & (Join-Path $Root "build-sender.ps1")
}
$argsList = @("--fps", $Fps, "--bitrate", $Bitrate, "--codec", $Codec)
if (-not [string]::IsNullOrWhiteSpace($Ip)) { $argsList += @("--ip", $Ip) }
if ($NoAudio) { $argsList += "--no-audio" }
& $Exe @argsList
