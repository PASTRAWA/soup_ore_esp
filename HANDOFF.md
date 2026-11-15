# HANDOFF — #ACTIVETURKS

Durum: çalışıyor. Ore konumları doğru (Anti-Xray filtreli), kamera `RenderManager` singleton'ından 60 FPS okunuyor (manuel hizalama yok), menü/envanterde overlay kaymıyor, alt-tab'da overlay gizleniyor, ayarlar oyun içi INSERT menüsünde.

Önemli notlar:
- `RenderManager` yapısal imza: `+16..+32 = (X,Z,Y)` ile `+40..+56 = (X,Y,Z)` eşit; yaw `+68`, pitch `+12` (float). Adres açılışta heap taramasıyla bulunur (`discover_render_manager`).
- Chunk taraması ~1.2 sn; client her ~400 ms `get`, her ~14 ms `pos` ister.
- Eski enjeksiyon/agent/C# denemeleri ve probe dosyaları temizlendi.
