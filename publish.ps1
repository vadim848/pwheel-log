# Publishes the built APK for in-app update: copies it to release/ and writes release/latest.json.
# Then commit + push to main. Usage: .\publish.ps1 -Notes "что нового"
param([string]$Notes = "")
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$b = Get-Content "$here\build.ps1" -Raw
$verName = [regex]::Match($b, '\$verName = "([^"]+)"').Groups[1].Value
$repo = [regex]::Match($b, '\$repo = "([^"]+)"').Groups[1].Value
$apk = "$here\build\PWheelLog-$verName.apk"
if (-not (Test-Path $apk)) { throw "build first: $apk" }
$rel = "$here\release"
New-Item -ItemType Directory -Force $rel | Out-Null
Get-ChildItem $rel -Filter *.apk | Remove-Item
Copy-Item $apk $rel
Copy-Item $apk "$rel\PWheelLog.apk"   # stable name for first installs: .../main/release/PWheelLog.apk
$json = [ordered]@{
    version = $verName
    apk     = "https://raw.githubusercontent.com/$repo/main/release/PWheelLog-$verName.apk"
    notes   = $Notes
} | ConvertTo-Json
[IO.File]::WriteAllText("$rel\latest.json", $json, (New-Object Text.UTF8Encoding $false))
Write-Host "release/ ready for $verName -> commit and push"
