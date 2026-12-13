param(
    [Parameter(Mandatory)][string]$Project,   # folder containing AndroidManifest.xml and src\**\*.java
    [Parameter(Mandatory)][string]$Out        # output .apk path
)
# Minimal Gradle-free Android build: aapt2 link (manifest only) -> javac -> d8 -> add dex -> zipalign -> apksigner
$ErrorActionPreference = 'Stop'
$root = Join-Path $env:LOCALAPPDATA 'AndroidDev'
$sdk  = "$root\sdk"
$jdk  = (Get-ChildItem "$root\jdk" -Directory | Select-Object -First 1).FullName
$bt   = "$sdk\build-tools\34.0.0"
$jar  = "$sdk\platforms\android-34\android.jar"
$work = Join-Path $Project 'build'
if (Test-Path $work) { Remove-Item $work -Recurse -Force }
New-Item -ItemType Directory -Force "$work\classes", "$work\dex" | Out-Null

function Run($exe, $argList) {
    $prev = $ErrorActionPreference; $ErrorActionPreference = 'Continue'   # native tools print progress to stderr
    $o = & $exe @argList 2>&1
    $code = $LASTEXITCODE
    $ErrorActionPreference = $prev
    if ($code -ne 0) { $o | Out-String | Write-Host; throw "failed: $exe (exit $code)" }
    $o | Where-Object { "$_" -match 'error|warning: \[' } | Out-String | Write-Host
}

$manifest = Join-Path $Project 'AndroidManifest.xml'
$base = "$work\base.apk"
Run "$bt\aapt2.exe" @('link', '-o', $base, '-I', $jar, '--manifest', $manifest, '--min-sdk-version', '28', '--target-sdk-version', '28')

$srcs = Get-ChildItem (Join-Path $Project 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Run "$jdk\bin\javac.exe" (@('--release', '8', '-Xlint:-options', '-encoding', 'UTF-8', '-classpath', $jar, '-d', "$work\classes") + $srcs)

Run "$jdk\bin\jar.exe" @('cf', "$work\classes.jar", '-C', "$work\classes", '.')
$env:JAVA_HOME = $jdk
Run "$bt\d8.bat" @('--lib', $jar, '--min-api', '28', '--output', "$work\dex", "$work\classes.jar")

Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($base, 'Update')
[void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$work\dex\classes.dex", 'classes.dex')
$zip.Dispose()

$aligned = "$work\aligned.apk"
Run "$bt\zipalign.exe" @('-f', '4', $base, $aligned)

$ks = Join-Path $PSScriptRoot 'debug.keystore'
if (-not (Test-Path $ks)) {
    Run "$jdk\bin\keytool.exe" @('-genkeypair', '-keystore', $ks, '-storepass', 'android', '-keypass', 'android', '-alias', 'dura',
        '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000', '-dname', 'CN=DuraPlayer')
}
New-Item -ItemType Directory -Force (Split-Path $Out) | Out-Null
Run "$bt\apksigner.bat" @('sign', '--ks', $ks, '--ks-pass', 'pass:android', '--key-pass', 'pass:android', '--out', $Out, $aligned)
"BUILT: $Out ($([math]::Round((Get-Item $Out).Length/1KB)) KB)"
