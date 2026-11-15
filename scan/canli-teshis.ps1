$ErrorActionPreference = "Stop"

try {
    $tcp = [System.Net.Sockets.TcpClient]::new("127.0.0.1", 24680)
    $tcp.ReceiveTimeout = 4000
    $stream = $tcp.GetStream()
    $writer = [System.IO.StreamWriter]::new($stream, [System.Text.Encoding]::ASCII)
    $writer.AutoFlush = $true
    $writer.WriteLine("diag")
    $reader = [System.IO.StreamReader]::new($stream, [System.Text.Encoding]::UTF8)
    $line = $reader.ReadLine()
    $tcp.Close()
} catch {
    Write-Host "[HATA] 127.0.0.1:24680 baglanamadi! Once ACTIVETURKS.exe veya mcoscan-server.exe acik olsun." -ForegroundColor Red
    exit 1
}

if (-not $line) {
    Write-Host "[HATA] Sunucudan yanit gelmedi." -ForegroundColor Red
    exit 1
}

$d = $line | ConvertFrom-Json
if (-not $d.ok) {
    Write-Host "[BILGI] $($d.st)" -ForegroundColor Yellow
    exit 1
}

$names = @{
    14 = "Altin (14)"
    15 = "Demir (15)"
    16 = "Komur (16)"
    21 = "Lapis (21)"
    56 = "Elmas (56)"
    73 = "Kiziltas (73)"
    74 = "Kiziltas* (74)"
    129 = "Zumrut (129)"
    153 = "Kuvars (153)"
}

$out = New-Object System.Collections.Generic.List[string]
$out.Add("=== #ACTIVETURKS CANLI ANTI-XRAY TESHIS ===")
$out.Add(("Pozisyon: ({0:F1}, {1:F1}, {2:F1}) | Chunk={3} | Katman={4}" -f $d.pos[0], $d.pos[1], $d.pos[2], $d.chunks, $d.sections))
$out.Add("")
$out.Add("Maden           | Ham     | Acik    | Gomulu  | Y<=16 Ham | Y<=16 Acik")
$out.Add("----------------+---------+---------+---------+-----------+-----------")
foreach ($o in $d.ores) {
    $nm = if ($names.ContainsKey([int]$o.id)) { $names[[int]$o.id] } else { "ID $($o.id)" }
    $out.Add(("{0,-15} | {1,7} | {2,7} | {3,7} | {4,9} | {5,10}" -f $nm, $o.raw, $o.exp, $o.bur, $o.y16raw, $o.y16exp))
}
$out.Add("")
$secStr = ($d.sec0 | ForEach-Object { "id$($_[0]):$($_[1])" }) -join ", "
$out.Add("Mevcut Chunk Y=0..15 en sik bloklar: $secStr")

if ($d.samples.Count -gt 0) {
    $out.Add("")
    $out.Add("En yakin gomulu degerli maden ornekleri (6 komsu ID [-x,+x,-y,+y,-z,+z]):")
    foreach ($s in $d.samples) {
        $nb = ($s.n -join ",")
        $out.Add(("  id={0} @ ({1},{2},{3}) -> komsular=[{4}]" -f $s.b[3], $s.b[0], $s.b[1], $s.b[2], $nb))
    }
} else {
    $out.Add("")
    $out.Add("Yakinlarda bellekte gomulu Elmas/Altin/Zumrut ornegi YOK (0).")
}

if ($d.PSObject.Properties.Name -contains "stone") {
    $out.Add("")
    $out.Add(("Duvar Arkasi Tas Acilma (fake->1): adet={0} | maxMesafe={1} | ofset=({2},{3},{4}) | dogrulanmisMaden={5}" -f `
        $d.stone.cnt, $d.stone.maxDist, $d.stone.d[0], $d.stone.d[1], $d.stone.d[2], $d.verified))
}

if ($d.watch.Count -gt 0) {
    $out.Add("")
    $out.Add("Canli Kazma / Blok Acilma Izleri (son $($d.watch.Count)):")
    foreach ($w in $d.watch) {
        $out.Add(("  ({0},{1},{2}) id: {3} -> {4} | kirmaMesafe={5} oyuncuMesafe={6}" -f $w.b[0], $w.b[1], $w.b[2], $w.old, $w.new, $w.bdist, $w.pdist))
    }
} else {
    $out.Add("")
    $out.Add("Canli acilma kaydi henuz yok (oyunda 1-2 tas kirip tekrar calistir).")
}

$text = $out -join "`r`n"
Write-Host $text
$reportPath = Join-Path $PSScriptRoot "teshis-raporu.txt"
Set-Content -Path $reportPath -Value $text -Encoding UTF8
Write-Host "`nRapor kaydedildi: $reportPath" -ForegroundColor Green
