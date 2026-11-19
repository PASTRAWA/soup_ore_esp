package mcoresp;

import java.util.List;

/** Shared thread-safe state between the companion client and overlay/HUD. */
public final class EspState {

    public volatile boolean hasPos;
    public volatile double px, py, pz;
    public volatile double yaw, pitch;          // MC rotationYaw/Pitch (degrees)
    public volatile int mcSensPercent = 100;    // MC Options -> Controls -> Sensitivity (%)
    public volatile Runnable onCameraChange;

    public volatile List<OreHit> ores = java.util.Collections.emptyList();
    public volatile String status = "initializing...";

    public volatile int chunkRadius = 8;
    public volatile double radarScale = 1.1;    // blocks -> pixels
    public volatile double maxDistance = 64;
    public volatile boolean showRadar = true;
    public volatile boolean showEsp = true;
    public volatile boolean showTracers = true;
    public volatile boolean groupVeins = true;
    public volatile boolean boxFill = true;
    public volatile boolean revealAlert = false;
    public volatile int monitorHz = detectDefaultHz();
    public volatile int actualFps;
    public volatile String alertText;
    public volatile int alertRgb = 0x00FFFF;
    public volatile long alertUntilMs;
    public volatile double fovDegrees = 70;     // MC FOV setting
    public static final double EYE_HEIGHT = 1.62;

    private static final java.io.File CONFIG_FILE = new java.io.File(
            System.getProperty("user.home", "."), ".activeturks.properties");

    public EspState() {
        loadConfig();
    }

    /**
     * Minecraft 1.8.9 EntityRenderer + Entity.setAngles formula:
     *   f = mouseSensitivity * 0.6 + 0.2   (100% -> mouseSensitivity = 0.5 -> f = 0.5)
     *   f1 = f^3 * 8.0                     (100% -> f1 = 1.0)
     *   dYaw = dx * f1 * 0.15
     */
    public double mouseYawPitchStep() {
        double sens = Math.max(0.0, Math.min(1.0, mcSensPercent / 200.0));
        double f = sens * 0.6 + 0.2;
        double f1 = f * f * f * 8.0;
        return f1 * 0.15;
    }

    private static int detectDefaultHz() {
        try {
            int hz = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDisplayMode().getRefreshRate();
            return (hz >= 30 && hz <= 500) ? hz : 60;
        } catch (Throwable t) {
            return 60;
        }
    }

    public static double normalizeYaw(double y) {
        double r = y % 360.0;
        if (r >= 180.0) r -= 360.0;
        if (r < -180.0) r += 360.0;
        return r;
    }

    /** Enabled ore IDs (toggled from the in-game menu; copy-on-write). */
    private volatile java.util.Set<Integer> enabledIds = allIds();

    public static java.util.Set<Integer> allIds() {
        java.util.Set<Integer> s = new java.util.HashSet<>();
        for (OreDefs.OreDef d : OreDefs.ALL) s.add(d.id);
        return s;
    }

    public boolean isEnabled(int id) {
        return enabledIds.contains(id);
    }

    public void toggleOre(int id, boolean on) {
        java.util.Set<Integer> next = new java.util.HashSet<>(enabledIds);
        if (on) next.add(id); else next.remove(id);
        enabledIds = next;
        saveConfig();
    }

    public void setAllOres(boolean on) {
        enabledIds = on ? allIds() : new java.util.HashSet<>();
        saveConfig();
    }

    public void setValuablePreset() {
        java.util.Set<Integer> next = new java.util.HashSet<>();
        next.add(56); next.add(14); next.add(129);
        next.add(11); next.add(52); next.add(54);
        enabledIds = next;
        saveConfig();
    }

    public void loadConfig() {
        if (!CONFIG_FILE.isFile()) return;
        try (java.io.FileInputStream in = new java.io.FileInputStream(CONFIG_FILE)) {
            java.util.Properties p = new java.util.Properties();
            p.load(in);
            maxDistance = parseDouble(p.getProperty("maxDistance"), maxDistance, 16, 160);
            fovDegrees = parseDouble(p.getProperty("fovDegrees"), fovDegrees, 30, 110);
            radarScale = parseDouble(p.getProperty("radarScale"), radarScale, 0.4, 3.0);
            showRadar = Boolean.parseBoolean(p.getProperty("showRadar", String.valueOf(showRadar)));
            showEsp = Boolean.parseBoolean(p.getProperty("showEsp", String.valueOf(showEsp)));
            showTracers = Boolean.parseBoolean(p.getProperty("showTracers", String.valueOf(showTracers)));
            groupVeins = Boolean.parseBoolean(p.getProperty("groupVeins", String.valueOf(groupVeins)));
            boxFill = Boolean.parseBoolean(p.getProperty("boxFill", String.valueOf(boxFill)));
            revealAlert = Boolean.parseBoolean(p.getProperty("revealAlert", String.valueOf(revealAlert)));
            String oresStr = p.getProperty("enabledIds");
            if (oresStr != null) {
                java.util.Set<Integer> next = new java.util.HashSet<>();
                for (String part : oresStr.split(",")) {
                    String s = part.trim();
                    if (!s.isEmpty()) {
                        try { next.add(Integer.parseInt(s)); } catch (NumberFormatException ignore) { }
                    }
                }
                enabledIds = next;
            }
        } catch (Throwable ignore) { }
    }

    public void saveConfig() {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(CONFIG_FILE)) {
            java.util.Properties p = new java.util.Properties();
            p.setProperty("maxDistance", String.valueOf(maxDistance));
            p.setProperty("fovDegrees", String.valueOf(fovDegrees));
            p.setProperty("radarScale", String.format(java.util.Locale.US, "%.2f", radarScale));
            p.setProperty("showRadar", String.valueOf(showRadar));
            p.setProperty("showEsp", String.valueOf(showEsp));
            p.setProperty("showTracers", String.valueOf(showTracers));
            p.setProperty("groupVeins", String.valueOf(groupVeins));
            p.setProperty("boxFill", String.valueOf(boxFill));
            p.setProperty("revealAlert", String.valueOf(revealAlert));
            StringBuilder sb = new StringBuilder();
            for (Integer id : enabledIds) {
                if (sb.length() > 0) sb.append(',');
                sb.append(id);
            }
            p.setProperty("enabledIds", sb.toString());
            p.store(out, "#ActiveTurks Config");
        } catch (Throwable ignore) { }
    }

    private static double parseDouble(String s, double def, double min, double max) {
        if (s == null) return def;
        try {
            double v = Double.parseDouble(s.trim());
            return Double.isFinite(v) ? Math.max(min, Math.min(max, v)) : def;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** Parsed ore hit entry. */
    public static final class OreHit {
        public final double x, y, z;
        public final OreDefs.OreDef def;

        public OreHit(double x, double y, double z, OreDefs.OreDef def) {
            this.x = x; this.y = y; this.z = z;
            this.def = def;
        }
    }

    /** Returns visible, enabled ores within maxDistance sorted by rarity and distance. */
    public List<OreHit> visibleOres() {
        if (!hasPos) return java.util.Collections.emptyList();
        List<OreHit> src = ores;
        double m2 = maxDistance * maxDistance;
        double eyeY = py + EYE_HEIGHT;
        List<EspState.OreHit> out = new java.util.ArrayList<>();
        for (OreHit o : src) {
            if (!isEnabled(o.def.id)) continue;
            double dx = o.x - px, dz = o.z - pz;
            double d2 = dx * dx + dz * dz;
            if (Double.isFinite(d2) && d2 <= m2) out.add(o);
        }
        out.sort((a, b) -> {
            int c = Integer.compare(rarity(a.def.id), rarity(b.def.id));
            if (c != 0) return c;
            c = Double.compare(dist2(a, eyeY), dist2(b, eyeY));
            if (c != 0) return c;
            c = Double.compare(a.x, b.x);
            if (c != 0) return c;
            c = Double.compare(a.y, b.y);
            if (c != 0) return c;
            return Double.compare(a.z, b.z);
        });
        return out;
    }

    /** Prioritize rare ores first so they are not dropped by marker limits. */
    private static int rarity(int id) {
        switch (id) {
            case 56: return 0;      // diamond
            case 129: return 1;     // emerald
            case 14: return 2;      // gold
            case 11: return 2;      // lava lake (Y<=16)
            case 52: return 2;      // spawner
            case 54: return 2;      // chest (Y<=55)
            default: return 3;
        }
    }

    private double dist2(OreHit o, double eyeY) {
        double dx = o.x - px, dy = o.y - eyeY, dz = o.z - pz;
        return dx * dx + dy * dy + dz * dz;
    }
}
