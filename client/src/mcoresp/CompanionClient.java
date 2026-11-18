package mcoresp;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Connects to mcoscan-server (127.0.0.1:24680).
 * - "pos": reads (px, py, pz, yaw, pitch) directly from Minecraft RenderManager at monitorHz.
 * - "get": periodically (~150 ms) refreshes the ore/structure list.
 */
public final class CompanionClient {

    private final EspState state;
    public int port = 24680;
    private volatile boolean running;
    private volatile BufferedWriter writer;
    private boolean alertSeeded;
    private final java.util.Set<Long> prevValuables = new java.util.HashSet<>();
    private long lastBeepMs;

    public CompanionClient(EspState state) {
        this.state = state;
    }

    public void start() {
        running = true;
        Thread t = new Thread(this::loop, "companion");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try {
            BufferedWriter w = writer;
            if (w != null) w.close();
        } catch (Exception ignore) { }
    }

    public void send(String cmd) {
        try {
            BufferedWriter w = writer;
            if (w != null) {
                synchronized (this) {
                    w.write(cmd);
                    w.write("\n");
                    w.flush();
                }
            }
        } catch (Exception ignore) { }
    }

    private void loop() {
        while (running) {
            try {
                state.status = "connecting to server (:" + port + ")...";
                try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    sock.setTcpNoDelay(true);
                    BufferedReader in = new BufferedReader(
                            new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                    synchronized (this) {
                        writer = new BufferedWriter(
                                new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));
                    }
                    state.status = "server connected";
                    long lastGetNs = System.nanoTime();
                    long nextTickNs = lastGetNs;
                    send("get");
                    while (running) {
                        String line = in.readLine();
                        if (line == null) break;
                        parse(line);
                        Runnable cb = state.onCameraChange;
                        if (cb != null) cb.run();

                        int hz = Math.max(30, Math.min(500, state.monitorHz));
                        long stepNs = 1_000_000_000L / hz;
                        nextTickNs += stepNs;
                        long now = System.nanoTime();
                        long remNs = nextTickNs - now;
                        if (remNs > 500_000L) {
                            if (remNs > stepNs * 2) nextTickNs = now;
                            else java.util.concurrent.locks.LockSupport.parkNanos(remNs);
                        } else if (remNs < -stepNs * 2) {
                            nextTickNs = now;
                        }
                        if (Thread.currentThread().isInterrupted()) return;

                        now = System.nanoTime();
                        if (now - lastGetNs >= 150_000_000L) {
                            lastGetNs = now;
                            send("get");
                        } else {
                            send("pos");
                        }
                    }
                }
            } catch (Exception e) {
                state.status = "reconnecting to server...";
            }
            synchronized (this) { writer = null; }
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    @SuppressWarnings("unchecked")
    private void parse(String line) {
        try {
            Object root = Json.parse(line);
            if (!(root instanceof Map)) return;
            Map<String, Object> m = (Map<String, Object>) root;

            Object ok = m.get("ok");
            if (!Boolean.TRUE.equals(ok)) {
                Object st = m.get("st");
                state.status = "server: " + st;
                return;
            }

            Object p = m.get("p");
            if (p instanceof List) {
                List<Object> v = (List<Object>) p;
                if (v.size() >= 3) {
                    state.px = num(v.get(0));
                    state.py = num(v.get(1));
                    state.pz = num(v.get(2));
                    state.hasPos = true;
                }
                if (v.size() >= 5) {
                    double yaw = num(v.get(3));
                    double pitch = num(v.get(4));
                    if (Double.isFinite(yaw) && Double.isFinite(pitch)) {
                        state.yaw = EspState.normalizeYaw(yaw);
                        state.pitch = Math.max(-90.0, Math.min(90.0, pitch));
                    }
                }
            }

            Object o = m.get("o");
            if (o instanceof List) {
                List<Object> arr = (List<Object>) o;
                java.util.ArrayList<EspState.OreHit> list = new java.util.ArrayList<>(arr.size());
                for (Object item : arr) {
                    if (!(item instanceof List)) continue;
                    List<Object> a = (List<Object>) item;
                    if (a.size() < 4) continue;
                    OreDefs.OreDef def = OreDefs.byId((int) num(a.get(3)));
                    if (def == null) continue;
                    list.add(new EspState.OreHit(num(a.get(0)), num(a.get(1)), num(a.get(2)), def));
                }
                state.ores = list;
                checkRevealAlert(list);
                StringBuilder sb = new StringBuilder("active | ores: ").append(list.size());
                Object d = m.get("d");
                if (d instanceof List) {
                    List<Object> dv = (List<Object>) d;
                    if (dv.size() >= 3)
                        sb.append(" | ch:").append(dv.get(0)).append(" ebs:").append(dv.get(1))
                          .append(" tot:").append(dv.get(2));
                }
                state.status = sb.toString();
            }
        } catch (Exception e) {
            state.status = "parse error: " + e.getMessage();
        }
    }

    private void checkRevealAlert(java.util.List<EspState.OreHit> list) {
        if (!state.hasPos) return;
        java.util.Set<Long> seen = new java.util.HashSet<>();
        EspState.OreHit bestNew = null;
        double bestDist2 = 12.0 * 12.0;
        double eyeY = state.py + EspState.EYE_HEIGHT;

        for (EspState.OreHit hit : list) {
            int id = hit.def.id;
            if (id != 56 && id != 14 && id != 129) continue;
            if (!state.isEnabled(id)) continue;
            double dx = hit.x + 0.5 - state.px;
            double dy = hit.y + 0.5 - eyeY;
            double dz = hit.z + 0.5 - state.pz;
            double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > 24.0 * 24.0) continue;

            long key = (((long) Math.floor(hit.x) & 0x3FFFFFFL) << 38)
                    | (((long) Math.floor(hit.z) & 0x3FFFFFFL) << 12)
                    | ((long) Math.floor(hit.y) & 0xFFFL);
            seen.add(key);

            if (alertSeeded && d2 <= bestDist2 && !prevValuables.contains(key)) {
                bestDist2 = d2;
                bestNew = hit;
            }
        }

        prevValuables.clear();
        prevValuables.addAll(seen);
        if (!alertSeeded) {
            alertSeeded = true;
            return;
        }
        if (bestNew != null) {
            double dist = Math.sqrt(bestDist2);
            state.alertText = String.format(java.util.Locale.US, "[!] NEW %s REVEALED (%.1fm) @ %d, %d, %d",
                    bestNew.def.name.toUpperCase(java.util.Locale.ROOT), dist,
                    (int) Math.floor(bestNew.x), (int) Math.floor(bestNew.y), (int) Math.floor(bestNew.z));
            state.alertRgb = bestNew.def.rgb;
            state.alertUntilMs = System.currentTimeMillis() + 4500L;
            if (state.revealAlert) {
                long now = System.currentTimeMillis();
                if (now - lastBeepMs > 1200L) {
                    lastBeepMs = now;
                    try { java.awt.Toolkit.getDefaultToolkit().beep(); } catch (Throwable ignore) { }
                }
            }
        }
    }

    private static double num(Object o) {
        return o instanceof Number ? ((Number) o).doubleValue() : 0;
    }
}
