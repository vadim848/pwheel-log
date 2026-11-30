# Builds PWheelLog.apk without Gradle: javac -> d8 -> aapt2 link -> zipalign -> apksigner.
# Needs: tools/ext/jdk25 and an Android SDK with platforms;android-36 + build-tools;36.1.0.
# SDK: the shared one (installed via Android Studio) in %USERPROFILE%\AppData\Local\Android\Sdk, or -Sdk <path>.
param([string]$Sdk = "$env:USERPROFILE\AppData\Local\Android\Sdk")
$ErrorActionPreference = "Continue"   # native tools print notes to stderr; failures are checked via $LASTEXITCODE
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$ext = Resolve-Path "$here\..\..\ext"
$env:JAVA_HOME = "$ext\jdk25"            # process-local only
$env:ANDROID_HOME = $Sdk                 # process-local only
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$jar = "$Sdk\platforms\android-36\android.jar"
$bt = "$Sdk\build-tools\36.1.0"
foreach ($p in $jar, "$bt\d8.bat", "$bt\aapt2.exe", "$bt\apksigner.bat") { if (-not (Test-Path $p)) { throw "missing: $p" } }
$out = "$here\build"
$ver = 4; $verName = "0.4"            # bump both for every release, then publish.ps1 + push
$repo = "vadim848/pwheel-log"             # public GitHub repo with releases

Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$out\classes", "$out\dex" | Out-Null

# 0. generated constants
New-Item -ItemType Directory -Force "$out\gen\org\pwlog" | Out-Null
Set-Content -Encoding ascii "$out\gen\org\pwlog\BuildConfig.java" @"
package org.pwlog;
final class BuildConfig { static final String REPO = "$repo"; static final String VERSION = "$verName"; }
"@

# 1. compile (Java 8 level; --release 8 supplies LambdaMetafactory, android.jar on the classpath; d8 desugars)
$src = Get-ChildItem -Recurse "$here\src", "$out\gen" -Filter *.java | ForEach-Object { $_.FullName }
& javac -nowarn -Xlint:-options -encoding UTF-8 --release 8 -classpath $jar -d "$out\classes" @src
if ($LASTEXITCODE) { throw "javac failed" }

# 2. dex
$classes = Get-ChildItem -Recurse "$out\classes" -Filter *.class | ForEach-Object { $_.FullName }
& "$bt\d8.bat" --release --min-api 29 --lib $jar --output "$out\dex" @classes
if ($LASTEXITCODE) { throw "d8 failed" }

# 3. manifest-only resource table
& "$bt\aapt2.exe" link -o "$out\base.apk" --manifest "$here\AndroidManifest.xml" -I $jar `
    --min-sdk-version 29 --target-sdk-version 36 --version-code $ver --version-name $verName
if ($LASTEXITCODE) { throw "aapt2 failed" }

# 4. add classes.dex
Push-Location "$out\dex"; & jar uf "$out\base.apk" classes.dex; Pop-Location
if ($LASTEXITCODE) { throw "jar failed" }

# 5. align + sign (local test key, created on first build)
& "$bt\zipalign.exe" -f -p 4 "$out\base.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw "zipalign failed" }
$ks = "$here\pwlog-test.keystore"; $kp = "$here\keystore.properties"
if (-not (Test-Path $ks)) {
    $pw = -join ((48..57) + (97..122) | Get-Random -Count 20 | ForEach-Object { [char]$_ })
    Set-Content -Encoding ascii $kp "password=$pw"
    & keytool -genkeypair -keystore $ks -alias pwlog -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass $pw -keypass $pw -dname "CN=PWheel Log test"
    if ($LASTEXITCODE) { throw "keytool failed" }
}
$pw = ((Get-Content $kp) -replace '^password=', '')
& "$bt\apksigner.bat" sign --ks $ks --ks-key-alias pwlog --ks-pass "pass:$pw" --key-pass "pass:$pw" --out "$out\PWheelLog-$verName.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw "apksigner failed" }
& "$bt\apksigner.bat" verify "$out\PWheelLog-$verName.apk"
Write-Host "OK: $out\PWheelLog-$verName.apk"
