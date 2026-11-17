package mcoresp;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinUser;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MC penceresinin üstüne binen transparan, tık-geçirmez (JNA), her zaman üstte
 * olan overlay. İki katman:
 * 1) Tam ekran 3D perspektif + near-plane kırpmalı (zNear=0.08) ore ESP kutuları
 * 2) Sağ alt köşede 2D radar + maden lejantı
 *
 * Kamera açıları (yaw/pitch) ve oyuncu konumu (px/py/pz) doğrudan Minecraft'ın
 * RenderManager nesnesinden 60 FPS'te okunur; menü/envanter açıkken imleç oynasa
 * bile kutular asla kaymaz ve madenlere yaklaştıkça gerçek 3D perspektifle büyür.
 */
public final class OverlayWindow extends JPanel {

    private final EspState state;
    private final JFrame frame;
    private int trackDebugCount;

    private static final int RADAR_RADIUS = 132;
    private static final int RADAR_MARGIN = 28;
    private static final int MAX_MARKERS = 200;
    private static final double Z_NEAR = 0.08;

    private static final int[][] CUBE_EDGES = {
        {0, 1}, {1, 3}, {3, 2}, {2, 0},
        {4, 5}, {5, 7}, {7, 6}, {6, 4},
        {0, 4}, {1, 5}, {2, 6}, {3, 7}
    };

    private static final BasicStroke THICK = new BasicStroke(1.6f);
    private static final BasicStroke THIN = new BasicStroke(1f);
    private static final Font LABEL_FONT = new Font("Segoe UI", Font.BOLD, 11);
    private static final Font LEGEND_FONT = new Font("Segoe UI", Font.PLAIN, 12);
    private static final Font HUD_FONT = new Font("Consolas", Font.BOLD, 12);

    private static final Map<Integer, Color> COLOR_CACHE = new HashMap<>();

    private static final int WS_EX_NOACTIVATE = 0x08000000;
    private static final int WS_EX_TOOLWINDOW = 0x00000080;
    private static final int SWP_NOSIZE = 0x0001;
    private static final int SWP_NOMOVE = 0x0002;
    private static final int SWP_NOACTIVATE = 0x0010;
    private static final int SWP_SHOWWINDOW = 0x0040;
    private static final WinDef.HWND HWND_TOPMOST = new WinDef.HWND(Pointer.createConstant(-1));

    /** User32.INSTANCE'da olmayan küçük user32 parçası. */
    private interface U32Ext extends com.sun.jna.Library {
        U32Ext I = com.sun.jna.Native.load("user32", U32Ext.class,
                com.sun.jna.win32.W32APIOptions.UNICODE_OPTIONS);
        boolean IsIconic(WinDef.HWND hWnd);
        boolean ClientToScreen(WinDef.HWND hWnd, WinUser.POINT lpPoint);
        short GetAsyncKeyState(int vKey);
        boolean SetWindowPos(WinDef.HWND hWnd, WinDef.HWND hWndInsertAfter,
                             int X, int Y, int cx, int cy, int uFlags);
    }

    /** Windows zamanlayıcı çözünürlüğünü 1 ms'ye indirir (144/165/240 Hz akıcılığı için). */
    private interface Winmm extends com.sun.jna.Library {
        Winmm I = com.sun.jna.Native.load("winmm", Winmm.class);
        int timeBeginPeriod(int uPeriod);
    }

    private final java.util.concurrent.atomic.AtomicBoolean repaintQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private long fpsWindowStartNs = System.nanoTime();
    private int fpsCounter;

    public OverlayWindow(EspState state) {
        this.state = state;
        setOpaque(false);
        setDoubleBuffered(true);

        try { Winmm.I.timeBeginPeriod(1); } catch (Throwable ignore) { }

        frame = new JFrame("#ACTIVETURKS Overlay");
        frame.setUndecorated(true);
        frame.setBackground(new Color(0, 0, 0, 0));
        frame.setContentPane(this);
        frame.setAlwaysOnTop(true);
        frame.setFocusableWindowState(false);
        frame.setType(JFrame.Type.UTILITY);
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowOpened(WindowEvent e) { applyClickThrough(); }
        });

        state.onCameraChange = this::scheduleRepaint;

        Thread pacer = new Thread(this::paceLoop, "overlay-pacer");
        pacer.setDaemon(true);
        pacer.start();
    }

    private void scheduleRepaint() {
        if (frame.isVisible() && repaintQueued.compareAndSet(false, true)) {
            SwingUtilities.invokeLater(() -> {
                repaintQueued.set(false);
                repaint();
            });
        }
    }

    private void paceLoop() {
        long nextNs = System.nanoTime();
        long lastCheckNs = nextNs;
        while (true) {
            int hz = Math.max(30, Math.min(500, state.monitorHz));
            long stepNs = 1_000_000_000L / hz;
            nextNs += stepNs;
            long now = System.nanoTime();
            long rem = nextNs - now;
            if (rem > 500_000L) {
                if (rem > stepNs * 2) nextNs = now;
                else java.util.concurrent.locks.LockSupport.parkNanos(rem);
            } else if (rem < -stepNs * 2) {
                nextNs = now;
            }
            if (Thread.currentThread().isInterrupted()) return;

            final boolean doWindowCheck = (System.nanoTime() - lastCheckNs) >= 120_000_000L;
            if (doWindowCheck) lastCheckNs = System.nanoTime();

            SwingUtilities.invokeLater(() -> onTick(doWindowCheck));
        }
    }

    // ---- oyun içi menü (INSERT aç/kapa, ↑↓ seç, ←→/ENTER değiştir) ----
    private boolean menuOpen;
    private int menuSel;
    private final boolean[] keyPrev = new boolean[256];
    private boolean mcForeground;
    private WinDef.HWND lastMcHwnd;

    private static boolean isMcTitle(String s) {
        String t = s.toLowerCase();
        return t.contains("minecraft") || t.contains("sonoyuncu");
    }

    private boolean computeMcForeground() {
        try {
            WinDef.HWND fg = User32.INSTANCE.GetForegroundWindow();
            if (fg == null) return false;
            if (lastMcHwnd != null && fg.equals(lastMcHwnd)) return true;
            char[] t = getWindowTitle(fg);
            return t != null && isMcTitle(new String(t));
        } catch (Throwable e) {
            return true;
        }
    }

    private boolean pressed(int vk) {
        boolean down = (U32Ext.I.GetAsyncKeyState(vk) & 0x8000) != 0;
        boolean edge = down && !keyPrev[vk];
        keyPrev[vk] = down;
        return edge;
    }

    private int menuItemCount() { return OreDefs.ALL.length + 10; }

    private void pollMenuKeys() {
        boolean ins = pressed(0x2D);
        boolean esc = pressed(0x1B);
        boolean up = pressed(0x26), down = pressed(0x28);
        boolean left = pressed(0x25), right = pressed(0x27), enter = pressed(0x0D);
        if (ins) menuOpen = !menuOpen;
        else if (esc && menuOpen) menuOpen = false;
        if (!menuOpen) return;
        int n = menuItemCount();
        if (up) menuSel = (menuSel + n - 1) % n;
        if (down) menuSel = (menuSel + 1) % n;
        int dir = right ? 1 : left ? -1 : 0;
        boolean act = enter || dir != 0;
        if (!act) return;
        int ores = OreDefs.ALL.length;
        if (menuSel < ores) {
            OreDefs.OreDef d = OreDefs.ALL[menuSel];
            state.toggleOre(d.id, !state.isEnabled(d.id));
        } else if (menuSel == ores) {
            if (dir != 0) state.maxDistance = clamp(state.maxDistance + dir * 8, 16, 160);
        } else if (menuSel == ores + 1) {
            if (dir != 0) state.fovDegrees = clamp(state.fovDegrees + dir * 5, 30, 110);
        } else if (menuSel == ores + 2) {
            state.showRadar = !state.showRadar;
        } else if (menuSel == ores + 3) {
            if (dir != 0) state.radarScale = clamp(state.radarScale + dir * 0.2, 0.4, 3.0);
        } else if (menuSel == ores + 4) {
            state.showTracers = !state.showTracers;
        } else if (menuSel == ores + 5) {
            state.groupVeins = !state.groupVeins;
        } else if (menuSel == ores + 6) {
            state.revealAlert = !state.revealAlert;
        } else if (menuSel == ores + 7) {
            state.setValuablePreset();
        } else if (menuSel == ores + 8) {
            boolean all = !state.isEnabled(OreDefs.ALL[0].id);
            state.setAllOres(all);
        } else if (enter) {
            System.exit(0);
        }
    }

    private void drawMenu(Graphics2D g2) {
        int ores = OreDefs.ALL.length;
        int rowH = 18, w = 264;
        int h = (menuItemCount() + 2) * rowH + 12;
        boolean hasAlert = state.alertText != null && System.currentTimeMillis() < state.alertUntilMs;
        int x = 12, y = hasAlert ? 74 : 46;
        g2.setColor(new Color(10, 12, 18, 220));
        g2.fillRoundRect(x, y, w, h, 8, 8);
        g2.setColor(new Color(90, 200, 255, 230));
        g2.drawRoundRect(x, y, w, h, 8, 8);
        g2.setFont(HUD_FONT);
        g2.setColor(Color.WHITE);
        g2.drawString("#ACTIVETURKS Menü [INSERT/ESC]", x + 10, y + 15);
        g2.setColor(new Color(170, 190, 210));
        g2.drawString("↑↓ seç   ←→/ENTER değiştir", x + 10, y + 15 + rowH - 3);
        int ry = y + 2 * rowH + 2;
        for (int i = 0; i < menuItemCount(); i++) {
            String text; Color c = Color.WHITE;
            if (i < ores) {
                OreDefs.OreDef d = OreDefs.ALL[i];
                boolean on = state.isEnabled(d.id);
                text = (on ? "[X] " : "[ ] ") + d.name;
                c = on ? colorOf(d.rgb) : new Color(130, 130, 140);
            } else if (i == ores) {
                text = "Görüş Mesafesi: " + (int) state.maxDistance;
            } else if (i == ores + 1) {
                text = "FOV: " + (int) state.fovDegrees;
            } else if (i == ores + 2) {
                text = "Radar: " + (state.showRadar ? "AÇIK" : "KAPALI");
            } else if (i == ores + 3) {
                text = String.format(java.util.Locale.US, "Radar Ölçeği: %.1fx", state.radarScale);
            } else if (i == ores + 4) {
                text = "Tracer Çizgisi: " + (state.showTracers ? "AÇIK" : "KAPALI");
            } else if (i == ores + 5) {
                text = "Damar Gruplama: " + (state.groupVeins ? "AÇIK" : "KAPALI");
            } else if (i == ores + 6) {
                text = "Uyarı Sesi: " + (state.revealAlert ? "AÇIK" : "KAPALI");
            } else if (i == ores + 7) {
                text = "Sadece Değerliler (ENTER)";
                c = new Color(120, 235, 255);
            } else if (i == ores + 8) {
                text = "Hepsini aç/kapat";
            } else {
                text = "Programı kapat (ENTER)";
                c = new Color(255, 120, 120);
            }
            if (i == menuSel) {
                g2.setColor(new Color(90, 200, 255, 75));
                g2.fillRect(x + 4, ry - rowH + 5, w - 8, rowH);
            }
            g2.setColor(c);
            g2.drawString(text, x + 12, ry);
            ry += rowH;
        }
    }

    private void onTick(boolean doWindowCheck) {
        if (doWindowCheck) {
            mcForeground = computeMcForeground();
            trackWindowBounds();
        }
        if (frame.isVisible()) {
            if (mcForeground) {
                try { pollMenuKeys(); } catch (Throwable ignore) { }
            }
            repaint();
        }
    }

    private void detectMonitorHz(int cx, int cy) {
        try {
            java.awt.GraphicsDevice[] devs = java.awt.GraphicsEnvironment
                    .getLocalGraphicsEnvironment().getScreenDevices();
            for (java.awt.GraphicsDevice gd : devs) {
                java.awt.Rectangle b = gd.getDefaultConfiguration().getBounds();
                if (b.contains(cx, cy)) {
                    int hz = gd.getDisplayMode().getRefreshRate();
                    if (hz >= 30 && hz <= 500) state.monitorHz = hz;
                    return;
                }
            }
        } catch (Throwable ignore) { }
    }

    private void trackWindowBounds() {
        int[] rect = findMcWindow();
        if (rect != null && !mcForeground) {
            if (frame.isVisible()) frame.setVisible(false);
            return;
        }
        if (rect == null) {
            if (trackDebugCount++ < 5) System.out.println("[overlay] Minecraft penceresi bulunamadi");
            if (frame.isVisible()) frame.setVisible(false);
            return;
        }
        final int x = rect[0], y = rect[1], w = rect[2] - rect[0], h = rect[3] - rect[1];
        detectMonitorHz(x + w / 2, y + h / 2);
        if (trackDebugCount++ < 5)
            System.out.printf("[overlay] hedef pencere bounds=%d,%d %dx%d (%dHz)%n", x, y, w, h, state.monitorHz);
        if (frame.getX() != x || frame.getY() != y || frame.getWidth() != w || frame.getHeight() != h) {
            frame.setBounds(x, y, w, h);
        }
        if (!frame.isVisible()) {
            frame.setVisible(true);
            applyClickThrough();
        }
        reinforceTopmost();
    }

    private void reinforceTopmost() {
        try {
            Pointer hWndPtr = Native.getComponentPointer(frame);
            if (hWndPtr == null) return;
            U32Ext.I.SetWindowPos(new WinDef.HWND(hWndPtr), HWND_TOPMOST,
                    0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
        } catch (Throwable ignore) { }
    }

    private void applyClickThrough() {
        try {
            Pointer hWndPtr = Native.getComponentPointer(frame);
            if (hWndPtr == null) return;
            WinDef.HWND hWnd = new WinDef.HWND(hWndPtr);
            int exStyle = User32.INSTANCE.GetWindowLong(hWnd, WinUser.GWL_EXSTYLE);
            exStyle |= WinUser.WS_EX_LAYERED | WinUser.WS_EX_TRANSPARENT
                    | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW;
            User32.INSTANCE.SetWindowLong(hWnd, WinUser.GWL_EXSTYLE, exStyle);
        } catch (Throwable t) {
            System.out.println("[overlay] click-through uygulanamadı: " + t);
        }
    }

    private int[] findMcWindow() {
        WinDef.HWND exact = User32.INSTANCE.FindWindow(null, "SonOyuncu Client");
        int[] exactRect = clientRect(exact);
        if (exactRect != null) {
            lastMcHwnd = exact;
            return exactRect;
        }

        final Holder holder = new Holder();
        User32.INSTANCE.EnumWindows((hWnd, data) -> {
            if (!User32.INSTANCE.IsWindowVisible(hWnd) || U32Ext.I.IsIconic(hWnd)) return true;
            char[] title = getWindowTitle(hWnd);
            if (title == null) return true;
            String t = new String(title).toLowerCase();
            if (!t.contains("minecraft") && !t.contains("sonoyuncu")) return true;

            int[] r = clientRect(hWnd);
            if (r == null) return true;
            int w = r[2] - r[0], h = r[3] - r[1];
            int area = w * h;
            if (area > holder.area) {
                holder.area = area;
                holder.x = r[0];
                holder.y = r[1];
                holder.w = w;
                holder.h = h;
                holder.hwnd = hWnd;
            }
            return true;
        }, null);

        if (holder.area == 0) return null;
        lastMcHwnd = holder.hwnd;
        return new int[]{ holder.x, holder.y, holder.x + holder.w, holder.y + holder.h };
    }

    private static int[] clientRect(WinDef.HWND hWnd) {
        if (hWnd == null || !User32.INSTANCE.IsWindowVisible(hWnd) || U32Ext.I.IsIconic(hWnd)) return null;
        WinUser.RECT rc = new WinUser.RECT();
        if (User32.INSTANCE.GetClientRect(hWnd, rc)) {
            int w = rc.right - rc.left, h = rc.bottom - rc.top;
            if (w > 200 && h > 200) {
                WinUser.POINT pt = new WinUser.POINT(0, 0);
                if (U32Ext.I.ClientToScreen(hWnd, pt)) {
                    return new int[]{ pt.x, pt.y, pt.x + w, pt.y + h };
                }
            }
        }
        WinUser.RECT wr = new WinUser.RECT();
        if (User32.INSTANCE.GetWindowRect(hWnd, wr)) {
            int w = wr.right - wr.left, h = wr.bottom - wr.top;
            if (w > 200 && h > 200) return new int[]{ wr.left, wr.top, wr.right, wr.bottom };
        }
        return null;
    }

    private static final class Holder {
        int area, x, y, w, h;
        WinDef.HWND hwnd;
    }

    private static char[] getWindowTitle(WinDef.HWND hWnd) {
        int len = User32.INSTANCE.GetWindowTextLength(hWnd);
        if (len <= 0) return null;
        char[] buf = new char[len + 1];
        int copied = User32.INSTANCE.GetWindowText(hWnd, buf, buf.length);
        if (copied <= 0) return null;
        return java.util.Arrays.copyOf(buf, copied);
    }

    // ---- çizim ----

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        fpsCounter++;
        long nowNs = System.nanoTime();
        if (nowNs - fpsWindowStartNs >= 1_000_000_000L) {
            state.actualFps = fpsCounter;
            fpsCounter = 0;
            fpsWindowStartNs = nowNs;
        }

        Graphics2D g2 = (Graphics2D) g;
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        List<EspState.OreHit> visible = state.visibleOres();
        drawHud(g2, visible.size());

        if (!state.hasPos) return;

        try {
            if (state.showEsp) drawEsp(g2, visible);
            if (state.showRadar) drawRadar(g2, visible);
            if (menuOpen) drawMenu(g2);
        } catch (Exception e) {
            System.out.println("[overlay] paint hatası: " + e);
        }
    }

    private static String facingName(double yaw) {
        double y = EspState.normalizeYaw(yaw);
        if (y >= -45 && y < 45) return "Güney (+Z)";
        if (y >= 45 && y < 135) return "Batı (-X)";
        if (y >= -135 && y < -45) return "Doğu (+X)";
        return "Kuzey (-Z)";
    }

    private void drawHud(Graphics2D g2, int visCount) {
        List<EspState.OreHit> all = state.ores;
        int cDia = 0, cGold = 0, cIron = 0, cCoal = 0, cRed = 0, cLava = 0, cSpw = 0;
        for (EspState.OreHit o : all) {
            switch (o.def.id) {
                case 56: cDia++; break;
                case 14: cGold++; break;
                case 11: cLava++; break;
                case 52: cSpw++; break;
                case 15: cIron++; break;
                case 16: cCoal++; break;
                case 73: case 74: cRed++; break;
            }
        }
        String yHint = "";
        if (state.hasPos && state.py <= 60.0) {
            int iy = (int) Math.floor(state.py);
            if (iy >= 9 && iy <= 13) yHint = " [Elmas Katı]";
            else if (iy > 13) yHint = " [Y11:-" + (iy - 11) + "]";
        }
        String info = String.format(
                "#ACTIVETURKS | X:%.1f Y:%.1f%s Z:%.1f | %s | %d/%dHz | Görünen:%d/%d (Elmas:%d Altın:%d Lav:%d Spw:%d Demir:%d)",
                state.px, state.py, yHint, state.pz, facingName(state.yaw),
                state.actualFps, state.monitorHz,
                visCount, all.size(), cDia, cGold, cLava, cSpw, cIron);
        g2.setFont(HUD_FONT);
        FontMetrics fm = g2.getFontMetrics();
        int w = fm.stringWidth(info) + 14;
        int h = fm.getHeight() + 6;
        int x = 12, y = 12;
        g2.setColor(new Color(10, 12, 18, 175));
        g2.fillRoundRect(x, y, w, h, 6, 6);
        g2.setColor(new Color(90, 200, 255, 220));
        g2.drawRoundRect(x, y, w, h, 6, 6);
        g2.setColor(new Color(240, 245, 255, 240));
        g2.drawString(info, x + 7, y + fm.getAscent() + 3);

        String alert = state.alertText;
        if (alert != null && System.currentTimeMillis() < state.alertUntilMs) {
            int aw = fm.stringWidth(alert) + 18;
            int ay = y + h + 6;
            Color ac = colorOf(state.alertRgb);
            g2.setColor(new Color(18, 22, 32, 225));
            g2.fillRoundRect(x, ay, aw, h, 6, 6);
            g2.setColor(ac);
            g2.drawRoundRect(x, ay, aw, h, 6, 6);
            g2.drawString(alert, x + 9, ay + fm.getAscent() + 3);
        }
    }

    private static final class ProjectedBox {
        final Path2D.Float wireframe;
        final float minX, maxX, minY, maxY;
        final float dist;
        final Color color;
        final String name;

        ProjectedBox(Path2D.Float wireframe, float minX, float maxX, float minY, float maxY,
                     Color color, String name, float dist) {
            this.wireframe = wireframe;
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.color = color;
            this.name = name;
            this.dist = dist;
        }
    }

    private static long packBlockKey(long bx, long by, long bz) {
        return ((bx & 0x3FFFFFFL) << 38) | ((bz & 0x3FFFFFFL) << 12) | (by & 0xFFFL);
    }

    private static boolean isTracerId(int id) {
        return id == 56 || id == 129 || id == 14 || id == 52;
    }

    private static final class OreVein {
        final double minX, minY, minZ, maxX, maxY, maxZ;
        final int count;
        final OreDefs.OreDef def;

        OreVein(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                int count, OreDefs.OreDef def) {
            this.minX = minX; this.minY = minY; this.minZ = minZ;
            this.maxX = maxX; this.maxY = maxY; this.maxZ = maxZ;
            this.count = count;
            this.def = def;
        }
    }

    private List<OreVein> buildVeins(List<EspState.OreHit> ores) {
        Map<Long, EspState.OreHit> grid = new HashMap<>(ores.size() * 2);
        List<EspState.OreHit> uniq = new ArrayList<>(ores.size());
        for (EspState.OreHit ore : ores) {
            long ibx = (long) Math.floor(ore.x);
            long iby = (long) Math.floor(ore.y);
            long ibz = (long) Math.floor(ore.z);
            long key = packBlockKey(ibx, iby, ibz);
            if (!grid.containsKey(key)) {
                grid.put(key, ore);
                uniq.add(ore);
            }
        }

        List<OreVein> out = new ArrayList<>(Math.min(uniq.size(), MAX_MARKERS));
        boolean cluster = state.groupVeins;
        java.util.ArrayDeque<long[]> queue = cluster ? new java.util.ArrayDeque<>() : null;

        for (EspState.OreHit seed : uniq) {
            long sx = (long) Math.floor(seed.x);
            long sy = (long) Math.floor(seed.y);
            long sz = (long) Math.floor(seed.z);
            long skey = packBlockKey(sx, sy, sz);
            if (grid.remove(skey) == null) continue;

            long minX = sx, maxX = sx, minY = sy, maxY = sy, minZ = sz, maxZ = sz;
            int cnt = 1;
            if (cluster) {
                queue.clear();
                queue.add(new long[]{ sx, sy, sz });
                while (!queue.isEmpty() && cnt < 24) {
                    long[] cur = queue.poll();
                    for (int dx = -1; dx <= 1 && cnt < 24; dx++) {
                        for (int dy = -1; dy <= 1 && cnt < 24; dy++) {
                            for (int dz = -1; dz <= 1 && cnt < 24; dz++) {
                                if (dx == 0 && dy == 0 && dz == 0) continue;
                                long nx = cur[0] + dx, ny = cur[1] + dy, nz = cur[2] + dz;
                                long nk = packBlockKey(nx, ny, nz);
                                EspState.OreHit nb = grid.get(nk);
                                if (nb != null && nb.def.id == seed.def.id) {
                                    grid.remove(nk);
                                    cnt++;
                                    if (nx < minX) minX = nx;
                                    if (nx > maxX) maxX = nx;
                                    if (ny < minY) minY = ny;
                                    if (ny > maxY) maxY = ny;
                                    if (nz < minZ) minZ = nz;
                                    if (nz > maxZ) maxZ = nz;
                                    queue.add(new long[]{ nx, ny, nz });
                                }
                            }
                        }
                    }
                }
            }
            out.add(new OreVein(minX, minY, minZ, maxX + 1.0, maxY + 1.0, maxZ + 1.0, cnt, seed.def));
            if (out.size() >= MAX_MARKERS) break;
        }
        return out;
    }

    private void drawEsp(Graphics2D g2, List<EspState.OreHit> ores) {
        int sw = getWidth(), sh = getHeight();
        if (ores.isEmpty() || sw <= 0 || sh <= 0) return;

        double eyeY = state.py + EspState.EYE_HEIGHT;
        double yawRad = Math.PI * state.yaw / 180.0;
        double pitchRad = Math.PI * state.pitch / 180.0;

        double cosY = Math.cos(yawRad), sinY = Math.sin(yawRad);
        double cosP = Math.cos(pitchRad), sinP = Math.sin(pitchRad);

        // MC 1.8.9 kamera eksenleri: yaw 0 = +Z (güney), +90 = -X (batı); pitch pozitif = aşağı bakış
        double fx = -sinY * cosP, fy = -sinP, fz = cosY * cosP;   // ileri (camZ)
        double rx = -cosY, rz = -sinY;                            // sağ   (camX)
        double ux = -sinY * sinP, uy = cosP, uz = cosY * sinP;    // yukarı (camY)

        double fovY = Math.PI * clamp(state.fovDegrees, 30, 110) / 180.0;
        double scale = sh / (2.0 * Math.tan(fovY / 2.0));
        double halfW = sw / 2.0, halfH = sh / 2.0;

        List<OreVein> veins = buildVeins(ores);
        List<ProjectedBox> boxes = new ArrayList<>(veins.size());
        double[] cx = new double[8], cy = new double[8], cz = new double[8];

        if (state.showTracers) {
            int tracerCnt = 0;
            g2.setStroke(new BasicStroke(1.25f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            for (OreVein v : veins) {
                if (!isTracerId(v.def.id)) continue;
                if (tracerCnt++ >= 12) break;
                double dcx = (v.minX + v.maxX) * 0.5 - state.px;
                double dcy = (v.minY + v.maxY) * 0.5 - eyeY;
                double dcz = (v.minZ + v.maxZ) * 0.5 - state.pz;
                double tcX = dcx * rx + dcz * rz;
                double tcY = dcx * ux + dcy * uy + dcz * uz;
                double tcZ = dcx * fx + dcy * fy + dcz * fz;

                float tx, ty;
                if (tcZ > Z_NEAR) {
                    tx = (float) (halfW + tcX * scale / tcZ);
                    ty = (float) (halfH - tcY * scale / tcZ);
                } else {
                    double vx = tcX, vy = -tcY;
                    double len = Math.hypot(vx, vy);
                    if (len < 1e-6) { vx = 0; vy = 1; len = 1; }
                    double r = Math.hypot(halfW, halfH);
                    tx = (float) clamp(halfW + (vx / len) * r, 24, sw - 24);
                    ty = (float) clamp(halfH + (vy / len) * r, 24, sh - 24);
                }
                Color c = colorOf(v.def.rgb);
                g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 145));
                g2.drawLine((int) halfW, (int) halfH, (int) tx, (int) ty);
            }
        }

        for (OreVein v : veins) {
            double dcx = (v.minX + v.maxX) * 0.5 - state.px;
            double dcy = (v.minY + v.maxY) * 0.5 - eyeY;
            double dcz = (v.minZ + v.maxZ) * 0.5 - state.pz;
            double dist2 = dcx * dcx + dcy * dcy + dcz * dcz;
            if (!Double.isFinite(dist2)) continue;
            float dist = (float) Math.sqrt(dist2);

            boolean anyFront = false;
            for (int c = 0; c < 8; c++) {
                double wx = ((c & 1) != 0 ? v.maxX : v.minX) - state.px;
                double wy = ((c & 2) != 0 ? v.maxY : v.minY) - eyeY;
                double wz = ((c & 4) != 0 ? v.maxZ : v.minZ) - state.pz;
                cx[c] = wx * rx + wz * rz;
                cy[c] = wx * ux + wy * uy + wz * uz;
                cz[c] = wx * fx + wy * fy + wz * fz;
                if (cz[c] > Z_NEAR) anyFront = true;
            }
            if (!anyFront) continue;

            Path2D.Float path = new Path2D.Float();
            float minX = Float.POSITIVE_INFINITY, maxX = Float.NEGATIVE_INFINITY;
            float minY = Float.POSITIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
            int drawnEdges = 0;

            for (int[] edge : CUBE_EDGES) {
                int i0 = edge[0], i1 = edge[1];
                double x0 = cx[i0], y0 = cy[i0], z0 = cz[i0];
                double x1 = cx[i1], y1 = cy[i1], z1 = cz[i1];

                if (z0 <= Z_NEAR && z1 <= Z_NEAR) continue;
                if (z0 < Z_NEAR) {
                    double t = (Z_NEAR - z0) / (z1 - z0);
                    x0 += t * (x1 - x0);
                    y0 += t * (y1 - y0);
                    z0 = Z_NEAR;
                } else if (z1 < Z_NEAR) {
                    double t = (Z_NEAR - z1) / (z0 - z1);
                    x1 += t * (x0 - x1);
                    y1 += t * (y0 - y1);
                    z1 = Z_NEAR;
                }

                float sx0 = (float) (halfW + x0 * scale / z0);
                float sy0 = (float) (halfH - y0 * scale / z0);
                float sx1 = (float) (halfW + x1 * scale / z1);
                float sy1 = (float) (halfH - y1 * scale / z1);

                path.moveTo(sx0, sy0);
                path.lineTo(sx1, sy1);
                drawnEdges++;

                if (sx0 < minX) minX = sx0;
                if (sx0 > maxX) maxX = sx0;
                if (sy0 < minY) minY = sy0;
                if (sy0 > maxY) maxY = sy0;
                if (sx1 < minX) minX = sx1;
                if (sx1 > maxX) maxX = sx1;
                if (sy1 < minY) minY = sy1;
                if (sy1 > maxY) maxY = sy1;
            }

            if (drawnEdges == 0) continue;
            // Ekran sınırlarıyla kesişiyor mu kontrol et
            if (maxX < -200 || minX > sw + 200 || maxY < -200 || minY > sh + 200) continue;

            String labelName = v.count > 1 ? (v.def.name + " x" + v.count) : v.def.name;
            boxes.add(new ProjectedBox(path, minX, maxX, minY, maxY,
                    colorOf(v.def.rgb), labelName, dist));
        }

        // Uzaktakiler önce çizilsin, yakındakiler üstte kalsın (Painter's Algorithm)
        boxes.sort((a, b) -> Float.compare(b.dist, a.dist));

        for (ProjectedBox b : boxes) {
            Color c = b.color;
            // Mesafeye göre çizgi kalınlığı: yaklaştıkça kalınlaşır (1.2px -> 3.0px)
            float strokeW = (float) clamp(3.0 - b.dist * 0.04, 1.2, 3.0);
            int alpha = (int) clamp(245 - b.dist * 1.2, 150, 245);

            // Dış gölge (okunabilirlik için)
            g2.setStroke(new BasicStroke(strokeW + 1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.setColor(new Color(0, 0, 0, 110));
            g2.draw(b.wireframe);

            // Ana 3D tel kafes kutu
            g2.setStroke(new BasicStroke(strokeW, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), alpha));
            g2.draw(b.wireframe);

            if (b.dist <= 36f || b.name.startsWith("Lav") || b.name.startsWith("Elmas") || b.name.startsWith("Spawner")) {
                String distStr = b.dist < 10f
                        ? String.format(java.util.Locale.US, "%.1fm", b.dist)
                        : ((int) Math.round(b.dist) + "m");
                String label = b.name + " " + distStr;
                g2.setFont(LABEL_FONT);
                FontMetrics fm = g2.getFontMetrics();
                int tw = fm.stringWidth(label);
                float cxScreen = clampFloat((b.minX + b.maxX) * 0.5f, 40f, sw - 40f);
                float ly = clampFloat(b.maxY + 3f, 24f, sh - 20f);
                float lx = cxScreen - tw * 0.5f;

                g2.setColor(new Color(8, 10, 14, 185));
                g2.fillRoundRect((int) lx - 4, (int) ly - 1, tw + 8, fm.getHeight() + 1, 4, 4);
                g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 255));
                g2.drawString(label, lx, ly + fm.getAscent() - 1);
            }
        }
    }

    private void drawRadar(Graphics2D g2, List<EspState.OreHit> ores) {
        int cx = getWidth() - RADAR_RADIUS - RADAR_MARGIN;
        int cy = getHeight() - RADAR_RADIUS - RADAR_MARGIN;
        double scale = state.radarScale;
        double rangeBlocks = RADAR_RADIUS / scale;
        double yawRad = Math.PI * state.yaw / 180.0;
        double cosY = Math.cos(yawRad), sinY = Math.sin(yawRad);

        g2.setColor(new Color(8, 8, 12, 160));
        g2.fill(new Ellipse2D.Double(cx - RADAR_RADIUS, cy - RADAR_RADIUS, RADAR_RADIUS * 2.0, RADAR_RADIUS * 2.0));
        g2.setColor(new Color(255, 255, 255, 90));
        g2.setStroke(THIN);
        for (double r : new double[]{ RADAR_RADIUS / 3.0, 2 * RADAR_RADIUS / 3.0 })
            g2.draw(new Ellipse2D.Double(cx - r, cy - r, r * 2, r * 2));
        g2.setColor(new Color(255, 255, 255, 160));
        g2.setStroke(THICK);
        g2.draw(new Ellipse2D.Double(cx - RADAR_RADIUS, cy - RADAR_RADIUS, RADAR_RADIUS * 2.0, RADAR_RADIUS * 2.0));

        int radarCount = 0;
        for (EspState.OreHit ore : ores) {
            if (radarCount++ >= MAX_MARKERS) break;
            double dx = ore.x - state.px, dz = ore.z - state.pz;
            double right = dx * (-cosY) + dz * (-sinY);
            double forward = dx * (-sinY) + dz * cosY;
            float sx = (float) (cx + right * scale);
            float sy = (float) (cy - forward * scale);

            double d = Math.sqrt(dx * dx + dz * dz);
            float px2 = sx, py2 = sy;
            if (d > rangeBlocks) {
                float k = (float) (RADAR_RADIUS / (d * scale));
                px2 = cx + (sx - cx) * k;
                py2 = cy + (sy - cy) * k;
            }
            Color c = colorOf(ore.def.rgb);
            g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), d > rangeBlocks ? 95 : 235));
            int size = ore.def.id == 56 ? 6 : 4;
            g2.fill(new Ellipse2D.Float(px2 - size / 2f, py2 - size / 2f, size, size));
        }

        g2.setColor(Color.WHITE);
        int[] ax = { cx, cx - 5, cx, cx + 5 };
        int[] ay = { cy - 7, cy + 6, cy + 3, cy + 6 };
        g2.fillPolygon(ax, ay, 4);

        drawLegend(g2, ores, cx, cy);
    }

    private void drawLegend(Graphics2D g2, List<EspState.OreHit> ores, int cx, int cy) {
        Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        int counted = 0;
        for (EspState.OreHit o : ores) {
            if (counted++ >= MAX_MARKERS) break;
            counts.merge(o.def.name, 1, Integer::sum);
        }

        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> {
            boolean aDia = a.getKey().equals("Elmas");
            boolean bDia = b.getKey().equals("Elmas");
            if (aDia != bDia) return aDia ? -1 : 1;
            int c = Integer.compare(b.getValue(), a.getValue());
            return c != 0 ? c : a.getKey().compareTo(b.getKey());
        });
        if (entries.size() > 7) entries.subList(7, entries.size()).clear();

        g2.setFont(LEGEND_FONT);
        FontMetrics fm = g2.getFontMetrics();
        int y = cy - RADAR_RADIUS - 18 - entries.size() * 16;
        for (Map.Entry<String, Integer> e : entries) {
            Color c = null;
            for (EspState.OreHit o : ores) {
                if (o.def.name.equals(e.getKey())) { c = colorOf(o.def.rgb); break; }
            }
            if (c == null) continue;
            String line = e.getKey() + " x" + e.getValue();
            int w = fm.stringWidth(line);
            g2.setColor(new Color(0, 0, 0, 200));
            g2.fillRect(cx - RADAR_RADIUS + 2, y - 1, w + 8, fm.getHeight() + 2);
            g2.setColor(c);
            g2.fillRect(cx - RADAR_RADIUS + 4, y + 3, 8, 8);
            g2.setColor(new Color(255, 255, 255, 230));
            g2.drawString(line, cx - RADAR_RADIUS + 16, y + fm.getAscent());
            y += 16;
        }
    }

    private static Color colorOf(int rgb) {
        return COLOR_CACHE.computeIfAbsent(rgb, Color::new);
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static float clampFloat(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
