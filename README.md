# #ACTIVETURKS

Minecraft 1.8.9 (`sonoyuncuclient.exe`) için harici ore ESP. Oyuna DLL/agent enjekte etmez; bellek okur ve şeffaf overlay çizer.

## Yapı
- `scan/mcoscan-server.c` — oyun belleğinden chunk/ore verisi ve `RenderManager` üzerinden canlı kamera (konum/yaw/pitch) okur, `127.0.0.1:24680` üzerinden sunar (`get`, `pos`). Anti-Xray sahte ore'ları filtreler.
- `client/src/mcoresp/` — Java Swing/JNA overlay: 3D kutular (near-plane kırpmalı), radar, oyun içi menü.
- `build.ps1` — `dist/client.jar` ve `dist/mcoscan-server.exe` derler (JDK 8+, `tools/w64devkit` gerekir).

## Kullanım
1. `powershell -File build.ps1`
2. Oyun açıkken `dist\mcoscan-server.exe` çalıştır.
3. `dist\run-client.bat` çalıştır.
4. Oyunda `INSERT`: menü (↑↓ seç, ←→/ENTER değiştir). Overlay yalnızca Minecraft öndeyken görünür.

Konsol komutları: `esp`, `radar`, `fov N`, `scale N`, `status`, `quit`.

Yalnızca kendi dünyalarında/sunucularında test için.
