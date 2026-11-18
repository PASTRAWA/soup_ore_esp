# soup_ore_esp

External Ore & Underground Structure ESP overlay (`#ACTIVETURKS`) for Minecraft 1.8.9 (`sonoyuncuclient.exe`).  
Does not inject any DLLs or Java agents into the game process — reads memory passively via Win32 `ReadProcessMemory` and renders a transparent click-through overlay synchronized to your monitor's refresh rate.

## Demo
https://github.com/user-attachments/assets/45a64e61-a61a-4a97-9802-f3256f5381ab

## Features
- **Native Monitor Hz Sync:** Automatically detects the monitor's refresh rate (e.g., 60 / 144 / 165 / 240 Hz) and paces both `RenderManager` camera polling and overlay rendering using 1 ms Windows timer precision (`winmm.dll` `timeBeginPeriod(1)`).
- **3D Perspective Wireframe ESP:** Near-plane clipped (`zNear = 0.08`) 3D bounding boxes with distance-scaled thickness, Vein Clustering, and 360° tracers for high-value targets (Diamond, Emerald, Gold, Spawner).
- **2D Minimap Radar & Legend:** Rotating radar in the bottom-right corner with configurable zoom scale.
- **Anti-Xray Engine Mode 2 Filtering & Wall-Reveal Tracker:** Filters buried Engine Mode 2 decoys (`is_transparent_block`) and tracks blocks passively revealed within `update-radius` during mining (`g_verified`).
- **Underground Structure Markers:** Detects underground lava lakes (`Lava Lake (Y≤16)`), `Spawner` (`52`), and underground chests (`Chest (Y≤55)`).
- **In-Game Overlay Menu (`INSERT`):** Toggle ores/structures, `Valuables Only` preset, view distance, FOV, radar scale, tracers, vein clustering, and optional alert sound (`INSERT` / `ESC` to close).
- **Live Diagnostic Tool:** `scan/live-diag.bat` queries the server's `diag` endpoint to inspect raw vs. exposed ore counts and Anti-Xray reveal radius.

## Structure
- `scan/mcoscan-server.c` — External Win32 heap scanner & local TCP JSON server on `127.0.0.1:24680` (`get`, `pos`, `diag`, `find`, `radius`, `range`).
- `scan/launcher.c` — Standalone launcher (`ACTIVETURKS.exe`) that manages `mcoscan-server.exe` and `client.jar` inside a Win32 Job Object.
- `scan/live-diag.ps1` / `scan/live-diag.bat` — Live Anti-Xray / chunk diagnostic helper.
- `client/src/mcoresp/` — Java Swing + JNA transparent overlay, camera tracking, 3D ESP projection, vein clustering, tracers, radar, and HUD.
- `build.ps1` — Compiles `dist/client.jar`, `dist/mcoscan-server.exe`, and packages `dist/ACTIVETURKS/ACTIVETURKS.exe` (`+ dist/ACTIVETURKS.zip`). Requires JDK 8+ and `tools/w64devkit`.

## Usage
1. Build:
   ```powershell
   powershell -ExecutionPolicy Bypass -File build.ps1
   ```
2. Start Minecraft (`sonoyuncuclient.exe`), then run `dist\ACTIVETURKS\ACTIVETURKS.exe` (or start `dist\mcoscan-server.exe` followed by `dist\run-client.bat`).
3. Use Windowed, Borderless, or Windows Fullscreen Optimizations mode so the external DWM layered overlay stays on top.
4. Press `INSERT` in-game to open the menu (`↑↓` select, `←→` / `ENTER` toggle or adjust, `INSERT` or `ESC` close).

Console commands (when running via `dist\run-client.bat`): `esp`, `radar`, `fov N`, `scale N`, `status`, `quit`.

> For testing and educational purposes on your own worlds/servers only.
