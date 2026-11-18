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
    Write-Host "[ERROR] Could not connect to 127.0.0.1:24680! Make sure ACTIVETURKS.exe or mcoscan-server.exe is running." -ForegroundColor Red
    exit 1
}

if (-not $line) {
    Write-Host "[ERROR] No response from server." -ForegroundColor Red
    exit 1
}

$d = $line | ConvertFrom-Json
if (-not $d.ok) {
    Write-Host "[INFO] $($d.st)" -ForegroundColor Yellow
    exit 1
}

$names = @{
    14  = "Gold (14)"
    15  = "Iron (15)"
    16  = "Coal (16)"
    21  = "Lapis (21)"
    56  = "Diamond (56)"
    73  = "Redstone (73)"
    74  = "Redstone* (74)"
    129 = "Emerald (129)"
    153 = "Quartz (153)"
}

$out = New-Object System.Collections.Generic.List[string]
$out.Add("=== #ACTIVETURKS LIVE ANTI-XRAY DIAGNOSTIC ===")
$out.Add(("Position: ({0:F1}, {1:F1}, {2:F1}) | Chunks={3} | Sections={4}" -f $d.pos[0], $d.pos[1], $d.pos[2], $d.chunks, $d.sections))
$out.Add("")
$out.Add("Ore             | Raw     | Exposed | Buried  | Y<=16 Raw | Y<=16 Exp")
$out.Add("----------------+---------+---------+---------+-----------+----------")
foreach ($o in $d.ores) {
    $nm = if ($names.ContainsKey([int]$o.id)) { $names[[int]$o.id] } else { "ID $($o.id)" }
    $out.Add(("{0,-15} | {1,7} | {2,7} | {3,7} | {4,9} | {5,9}" -f $nm, $o.raw, $o.exp, $o.bur, $o.y16raw, $o.y16exp))
}
$out.Add("")
$secStr = ($d.sec0 | ForEach-Object { "id$($_[0]):$($_[1])" }) -join ", "
$out.Add("Current Chunk Y=0..15 top blocks: $secStr")

if ($d.samples.Count -gt 0) {
    $out.Add("")
    $out.Add("Nearest buried high-value ore samples (6 neighbor IDs [-x,+x,-y,+y,-z,+z]):")
    foreach ($s in $d.samples) {
        $nb = ($s.n -join ",")
        $out.Add(("  id={0} @ ({1},{2},{3}) -> neighbors=[{4}]" -f $s.b[3], $s.b[0], $s.b[1], $s.b[2], $nb))
    }
} else {
    $out.Add("")
    $out.Add("No buried Diamond/Gold/Emerald samples nearby in memory (0).")
}

if ($d.PSObject.Properties.Name -contains "stone") {
    $out.Add("")
    $out.Add(("Behind-Wall Stone Reveal (fake->1): count={0} | maxDist={1} | offset=({2},{3},{4}) | verifiedOres={5}" -f `
        $d.stone.cnt, $d.stone.maxDist, $d.stone.d[0], $d.stone.d[1], $d.stone.d[2], $d.verified))
}

if ($d.watch.Count -gt 0) {
    $out.Add("")
    $out.Add("Live Mining / Block Reveal Log (last $($d.watch.Count)):")
    foreach ($w in $d.watch) {
        $out.Add(("  ({0},{1},{2}) id: {3} -> {4} | breakDist={5} playerDist={6}" -f $w.b[0], $w.b[1], $w.b[2], $w.old, $w.new, $w.bdist, $w.pdist))
    }
} else {
    $out.Add("")
    $out.Add("No live reveal events yet (mine 1-2 stone blocks in-game and run again).")
}

$text = $out -join "`r`n"
Write-Host $text
$reportPath = Join-Path $PSScriptRoot "diag-report.txt"
Set-Content -Path $reportPath -Value $text -Encoding UTF8
Write-Host "`nReport saved: $reportPath" -ForegroundColor Green
