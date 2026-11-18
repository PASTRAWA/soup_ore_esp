# HANDOFF — #ACTIVETURKS

Status: working. Ore coordinates are accurate (Anti-Xray filtered + `update-radius = 2` passive reveal tracking), live camera is read directly from the `RenderManager` singleton at the monitor's native refresh rate (`monitorHz`), overlay stays aligned when menus/inventory are open, hides on Alt-Tab, and settings live in the in-game `INSERT` menu.

Key notes:
- `RenderManager` structural signature: `+16..+32 = (X,Z,Y)` equals `+40..+56 = (X,Y,Z)`; yaw `+68`, pitch `+12` (float). Discovered via heap scan at startup (`discover_render_manager`).
- Full heap scan takes ~1.2 s (fast cached rescan runs every `100 ms`); client polls `get` every `150 ms` and `pos` at `monitorHz`.
- Legacy DLL injection, Java agent, and C# experiments have been removed.
