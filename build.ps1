# #ACTIVETURKS build script — client.jar + mcoscan-server.exe
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$dist = Join-Path $root "dist"
New-Item -ItemType Directory -Force -Path $dist, (Join-Path $dist "lib") | Out-Null

# ---- locate javac ----
$javac = Get-Command javac -ErrorAction SilentlyContinue
if ($javac) { $javacPath = $javac.Source } else {
    $javacPath = Get-ChildItem "C:\Program Files\Eclipse Adoptium", "C:\Program Files\Java", "$env:USERPROFILE\.jdks" -Directory -ErrorAction SilentlyContinue |
        Where-Object Name -match 'jdk' | ForEach-Object { Join-Path $_.FullName "bin\javac.exe" } |
        Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $javacPath) { Write-Host "javac not found! Please install a JDK."; exit 1 }
$jarPath = Join-Path (Split-Path $javacPath -Parent) "jar.exe"

# ---- client ----
Write-Host "[1/3] Compiling client..."
$out = Join-Path $root "client\build"
New-Item -ItemType Directory -Force -Path $out | Out-Null
$lib = Join-Path $root "client\lib"
& $javacPath -encoding UTF8 -cp "$lib\*" -d $out (Get-ChildItem (Join-Path $root "client\src") -Recurse -Filter *.java | ForEach-Object FullName)
if ($LASTEXITCODE -ne 0) { exit 1 }
$manifest = Join-Path $root "client\MANIFEST.tmp"
"Main-Class: mcoresp.Main`nClass-Path: lib/jna-5.14.0.jar lib/jna-platform-5.14.0.jar`n" | Set-Content $manifest -Encoding ASCII
& $jarPath cfm (Join-Path $dist "client.jar") $manifest -C $out .
if ($LASTEXITCODE -ne 0) { exit 1 }
Copy-Item "$lib\jna-*.jar" (Join-Path $dist "lib") -Force
Write-Host "OK: dist\client.jar"

# ---- scanner server ----
Write-Host "[2/3] Compiling scanner..."
$gcc = Join-Path $root "tools\w64devkit\bin\x86_64-w64-mingw32-gcc.exe"
& $gcc -O2 -Wall -Wextra -o (Join-Path $dist "mcoscan-server.exe") (Join-Path $root "scan\mcoscan-server.c") -s -lws2_32 -lm
if ($LASTEXITCODE -ne 0) { exit 1 }
Write-Host "OK: dist\mcoscan-server.exe"

# ---- app bundle: dist\ACTIVETURKS\ACTIVETURKS.exe ----
Write-Host "[3/3] Packaging application..."
$app = Join-Path $dist "ACTIVETURKS"
Remove-Item -Recurse -Force $app -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path (Join-Path $app "app\lib") | Out-Null
& $gcc -O2 -mwindows -o (Join-Path $app "ACTIVETURKS.exe") (Join-Path $root "scan\launcher.c") -s
if ($LASTEXITCODE -ne 0) { exit 1 }
Copy-Item (Join-Path $dist "client.jar") (Join-Path $app "app")
Copy-Item (Join-Path $dist "mcoscan-server.exe") (Join-Path $app "app")
Copy-Item "$lib\jna-*.jar" (Join-Path $app "app\lib")
Copy-Item (Join-Path $root "scan\live-diag.*") $dist -Force
Copy-Item (Join-Path $root "scan\live-diag.*") $app -Force
$jre = Join-Path (Split-Path (Split-Path $javacPath -Parent) -Parent) "jre"
if (Test-Path $jre) { Copy-Item $jre (Join-Path $app "jre") -Recurse }
Compress-Archive -Path $app -DestinationPath (Join-Path $dist "ACTIVETURKS.zip") -Force
Write-Host "OK: dist\ACTIVETURKS\ACTIVETURKS.exe  (+ dist\ACTIVETURKS.zip)"
Write-Host "`nRun: dist\ACTIVETURKS\ACTIVETURKS.exe (or dist\mcoscan-server.exe + dist\run-client.bat)"
