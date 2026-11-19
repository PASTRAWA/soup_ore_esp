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
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Transparent, click-through (JNA), always-on-top Minecraft-styled overlay.
 * Layers:
 * 1) Top-center bold dark-red #ActiveTurks banner + compact Minecraft tooltip HUD & nearest target compass
 * 2) Fullscreen 3D perspective ore ESP boxes (near-plane clipped, 3D face fill, vein clustering, 360° tracers)
 * 3) 2D rotating minimap radar with FOV cone, N/E/S/W compass, and Minecraft tooltip legend
 * 4) 2-column Minecraft GUI in-game menu (INSERT) with pixel switches, slider bars, and auto-saved config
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

    private static final int[][] CUBE_FACES = {
        {0, 1, 3, 2}, {4, 5, 7, 6},
        {0, 1, 5, 4}, {2, 3, 7, 6},
        {0, 2, 6, 4}, {1, 3, 7, 5}
    };

    private static final BasicStroke THICK = new BasicStroke(1.8f);
    private static final BasicStroke THIN = new BasicStroke(1f);

    // Blocky Minecraft-style monospace typography
    private static final Font TITLE_FONT  = new Font("Consolas", Font.BOLD, 24);
    private static final Font HUD_FONT    = new Font("Consolas", Font.BOLD, 13);
    private static final Font MENU_FONT   = new Font("Consolas", Font.BOLD, 12);
    private static final Font LABEL_FONT  = new Font("Consolas", Font.BOLD, 12);
    private static final Font LEGEND_FONT = new Font("Consolas", Font.BOLD, 12);

    // Classic Minecraft color palette
    private static final Color MC_DARK_RED     = new Color(170, 0, 0);
    private static final Color MC_BRIGHT_RED   = new Color(255, 85, 85);
    private static final Color MC_GOLD         = new Color(255, 170, 0);
    private static final Color MC_YELLOW       = new Color(255, 255, 85);
    private static final Color MC_GREEN        = new Color(85, 255, 85);
    private static final Color MC_AQUA         = new Color(85, 255, 255);
    private static final Color MC_GRAY         = new Color(170, 170, 170);
    private static final Color MC_DARK_GRAY    = new Color(85, 85, 85);
    private static final Color MC_BG_OBSIDIAN  = new Color(16, 0, 16, 228);
    private static final Color MC_BORDER_TOP   = new Color(145, 20, 28, 220);
    private static final Color MC_BORDER_BOT   = new Color(75, 8, 14, 220);

    private static final Map<Integer, Color> COLOR_CACHE = new HashMap<>();

    private static final int WS_EX_NOACTIVATE = 0x08000000;
    private static final int WS_EX_TOOLWINDOW = 0x00000080;
    private static final int SWP_NOSIZE = 0x0001;
    private static final int SWP_NOMOVE = 0x0002;
    private static final int SWP_NOACTIVATE = 0x0010;
    private static final int SWP_SHOWWINDOW = 0x0040;
    private static final WinDef.HWND HWND_TOPMOST = new WinDef.HWND(Pointer.createConstant(-1));

    /** Extra user32 exports missing from JNA's default User32.INSTANCE. */
    private interface U32Ext extends com.sun.jna.Library {
        U32Ext I = com.sun.jna.Native.load("user32", U32Ext.class,
                com.sun.jna.win32.W32APIOptions.UNICODE_OPTIONS);
        boolean IsIconic(WinDef.HWND hWnd);
        boolean ClientToScreen(WinDef.HWND hWnd, WinUser.POINT lpPoint);
        short GetAsyncKeyState(int vKey);
        boolean SetWindowPos(WinDef.HWND hWnd, WinDef.HWND hWndInsertAfter,
                             int X, int Y, int cx, int cy, int uFlags);
    }

    /** Lowers Windows timer resolution to 1 ms for smooth 144/165/240 Hz pacing. */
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

        frame = new JFrame("#ActiveTurks Overlay");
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

    // ---- Minecraft UI drawing helpers ----

    /** Authentic Minecraft FontRenderer text with 1/4 brightness drop shadow. */
    private static void drawMcText(Graphics2D g2, String text, int x, int y, Color c, int shadowOffset) {
        int sr = (c.getRed() & 0xFC) >> 2;
        int sg = (c.getGreen() & 0xFC) >> 2;
        int sb = (c.getBlue() & 0xFC) >> 2;
        g2.setColor(new Color(sr, sg, sb, c.getAlpha()));
        g2.drawString(text, x + shadowOffset, y + shadowOffset);
        g2.setColor(c);
        g2.drawString(text, x, y);
    }

    private static void drawMcText(Graphics2D g2, String text, int x, int y, Color c) {
        drawMcText(g2, text, x, y, c, 1);
    }

    /** Authentic Minecraft stepped-corner tooltip box with inner double-bevel frame. */
    private static void drawMcTooltipBox(Graphics2D g2, int x, int y, int w, int h,
                                         Color bg, Color borderTop, Color borderBot) {
        g2.setColor(bg);
        g2.fillRect(x + 2, y, w - 4, h);
        g2.fillRect(x, y + 2, w, h - 4);
        g2.fillRect(x + 1, y + 1, w - 2, h - 2);

        // Outer 1px black pixel rim
        g2.setColor(new Color(8, 0, 8, 235));
        g2.drawLine(x + 2, y, x + w - 3, y);
        g2.drawLine(x + 2, y + h - 1, x + w - 3, y + h - 1);
        g2.drawLine(x, y + 2, x, y + h - 3);
        g2.drawLine(x + w - 1, y + 2, x + w - 1, y + h - 3);

        // Inner gradient-style pixel border
        g2.setColor(borderTop);
        g2.drawLine(x + 2, y + 1, x + w - 3, y + 1);
        g2.drawLine(x + 1, y + 2, x + 1, y + h / 2);
        g2.drawLine(x + w - 2, y + 2, x + w - 2, y + h / 2);
        g2.setColor(borderBot);
        g2.drawLine(x + 1, y + h / 2 + 1, x + 1, y + h - 3);
        g2.drawLine(x + w - 2, y + h / 2 + 1, x + w - 2, y + h - 3);
        g2.drawLine(x + 2, y + h - 2, x + w - 3, y + h - 2);
    }

    private static void drawMcTooltipBox(Graphics2D g2, int x, int y, int w, int h) {
        drawMcTooltipBox(g2, x, y, w, h, MC_BG_OBSIDIAN, MC_BORDER_TOP, MC_BORDER_BOT);
    }

    /** Minecraft inventory-style beveled slot/button. */
    private static void drawMcSlot(Graphics2D g2, int x, int y, int w, int h, boolean selected) {
        g2.setColor(selected ? new Color(68, 16, 20, 230) : new Color(28, 24, 32, 210));
        g2.fillRect(x, y, w, h);
        // Top-left bevel highlight
        g2.setColor(selected ? MC_BRIGHT_RED : new Color(75, 70, 85, 200));
        g2.drawLine(x, y, x + w - 1, y);
        g2.drawLine(x, y, x, y + h - 1);
        // Bottom-right bevel shadow
        g2.setColor(selected ? MC_DARK_RED : new Color(14, 12, 18, 230));
        g2.drawLine(x, y + h - 1, x + w - 1, y + h - 1);
        g2.drawLine(x + w - 1, y, x + w - 1, y + h - 1);
    }

    /** Blocky Minecraft ON/OFF pixel toggle switch. */
    private static void drawMcSwitch(Graphics2D g2, int x, int y, boolean on) {
        int w = 36, h = 14;
        g2.setColor(new Color(14, 12, 18, 240));
        g2.fillRect(x, y, w, h);
        g2.setColor(on ? new Color(25, 95, 35, 235) : new Color(60, 22, 26, 220));
        g2.fillRect(x + 1, y + 1, w - 2, h - 2);
        // Knob
        int kx = on ? (x + w - 15) : (x + 2);
        g2.setColor(on ? MC_GREEN : MC_DARK_GRAY);
        g2.fillRect(kx, y + 2, 13, h - 4);
        g2.setColor(new Color(80, 75, 90, 210));
        g2.drawRect(x, y, w - 1, h - 1);
    }

    /** Blocky Minecraft bossbar/XP-style slider bar. */
    private static void drawMcSlider(Graphics2D g2, int x, int y, int w, int h,
                                     double ratio, Color fillCol, String valText) {
        double r = clamp(ratio, 0.0, 1.0);
        g2.setColor(new Color(14, 12, 18, 240));
        g2.fillRect(x, y, w, h);
        int fw = (int) Math.round((w - 2) * r);
        if (fw > 0) {
            g2.setColor(new Color(fillCol.getRed(), fillCol.getGreen(), fillCol.getBlue(), 195));
            g2.fillRect(x + 1, y + 1, fw, h - 2);
            g2.setColor(new Color(255, 255, 255, 70));
            g2.drawLine(x + 1, y + 1, x + fw, y + 1);
        }
        g2.setColor(new Color(85, 80, 95, 215));
        g2.drawRect(x, y, w - 1, h - 1);

        FontMetrics fm = g2.getFontMetrics();
        int tw = fm.stringWidth(valText);
        drawMcText(g2, valText, x + (w - tw) / 2, y + fm.getAscent() + (h - fm.getHeight()) / 2, Color.WHITE);
    }

    // ---- in-game menu (INSERT open/close, TAB column switch, ↑↓ select, ←→/ENTER change) ----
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

    private static final int RIGHT_COL_ITEMS = 11;
    private int menuItemCount() { return OreDefs.ALL.length + RIGHT_COL_ITEMS; }

    private void pollMenuKeys() {
        boolean ins = pressed(0x2D);
        boolean esc = pressed(0x1B);
        boolean tab = pressed(0x09);
        boolean up = pressed(0x26), down = pressed(0x28);
        boolean left = pressed(0x25), right = pressed(0x27), enter = pressed(0x0D);
        if (ins) menuOpen = !menuOpen;
        else if (esc && menuOpen) menuOpen = false;
        if (!menuOpen) return;

        int ores = OreDefs.ALL.length;
        int n = menuItemCount();
        if (tab) {
            if (menuSel < ores) {
                menuSel = Math.min(n - 1, ores + menuSel);
            } else {
                menuSel = Math.min(ores - 1, menuSel - ores);
            }
            return;
        }
        if (up) menuSel = (menuSel + n - 1) % n;
        if (down) menuSel = (menuSel + 1) % n;
        int dir = right ? 1 : left ? -1 : 0;
        boolean act = enter || dir != 0;
        if (!act) return;

        if (menuSel < ores) {
            OreDefs.OreDef d = OreDefs.ALL[menuSel];
            state.toggleOre(d.id, !state.isEnabled(d.id));
        } else if (menuSel == ores) {
            if (dir != 0) {
                state.maxDistance = clamp(state.maxDistance + dir * 8, 16, 160);
                state.saveConfig();
            }
        } else if (menuSel == ores + 1) {
            if (dir != 0) {
                state.fovDegrees = clamp(state.fovDegrees + dir * 5, 30, 110);
                state.saveConfig();
            }
        } else if (menuSel == ores + 2) {
            state.showRadar = !state.showRadar;
            state.saveConfig();
        } else if (menuSel == ores + 3) {
            if (dir != 0) {
                state.radarScale = clamp(state.radarScale + dir * 0.2, 0.4, 3.0);
                state.saveConfig();
            }
        } else if (menuSel == ores + 4) {
            state.showTracers = !state.showTracers;
            state.saveConfig();
        } else if (menuSel == ores + 5) {
            state.groupVeins = !state.groupVeins;
            state.saveConfig();
        } else if (menuSel == ores + 6) {
            state.boxFill = !state.boxFill;
            state.saveConfig();
        } else if (menuSel == ores + 7) {
            state.revealAlert = !state.revealAlert;
            state.saveConfig();
        } else if (menuSel == ores + 8) {
            state.setValuablePreset();
        } else if (menuSel == ores + 9) {
            boolean all = !state.isEnabled(OreDefs.ALL[0].id);
            state.setAllOres(all);
        } else if (enter) {
            System.exit(0);
        }
    }

    private void drawMenu(Graphics2D g2) {
        int ores = OreDefs.ALL.length;
        int rows = Math.max(ores, RIGHT_COL_ITEMS);
        int colW = 228, gap = 10, pad = 10;
        int rowH = 22;
        int w = pad * 2 + colW * 2 + gap;
        int h = 50 + rows * (rowH + 3) + 10;
        boolean hasAlert = state.alertText != null && System.currentTimeMillis() < state.alertUntilMs;
        int x = 12, y = hasAlert ? 92 : 66;

        drawMcTooltipBox(g2, x, y, w, h);

        // Header bar
        g2.setColor(new Color(45, 6, 10, 210));
        g2.fillRect(x + 3, y + 3, w - 6, 36);
        g2.setColor(MC_BORDER_TOP);
        g2.drawLine(x + 3, y + 39, x + w - 4, y + 39);

        g2.setFont(HUD_FONT);
        drawMcText(g2, "#ActiveTurks GUI", x + pad, y + 17, MC_DARK_RED, 2);
        g2.setFont(MENU_FONT);
        drawMcText(g2, "[INSERT/ESC] Close  [TAB] Column  [↑↓] Select  [←→/ENTER] Change",
                x + pad, y + 33, MC_GRAY);

        int leftX = x + pad;
        int rightX = x + pad + colW + gap;
        int startY = y + 46;

        // Left Column: Ores & Structures
        for (int i = 0; i < ores; i++) {
            int ry = startY + i * (rowH + 3);
            boolean sel = (menuSel == i);
            OreDefs.OreDef d = OreDefs.ALL[i];
            boolean on = state.isEnabled(d.id);

            drawMcSlot(g2, leftX, ry, colW, rowH, sel);

            // Ore color block icon
            Color oc = colorOf(d.rgb);
            g2.setColor(new Color(10, 10, 14, 240));
            g2.fillRect(leftX + 6, ry + 5, 12, 12);
            g2.setColor(oc);
            g2.fillRect(leftX + 7, ry + 6, 10, 10);

            drawMcText(g2, d.name, leftX + 24, ry + 15, on ? Color.WHITE : MC_DARK_GRAY);
            drawMcSwitch(g2, leftX + colW - 42, ry + 4, on);
        }

        // Right Column: Settings & Presets
        for (int j = 0; j < RIGHT_COL_ITEMS; j++) {
            int idx = ores + j;
            int ry = startY + j * (rowH + 3);
            boolean sel = (menuSel == idx);

            drawMcSlot(g2, rightX, ry, colW, rowH, sel);

            int swX = rightX + colW - 42;
            int slX = rightX + colW - 88;
            int slW = 82, slH = 14;

            if (j == 0) {
                drawMcText(g2, "View Dist", rightX + 8, ry + 15, Color.WHITE);
                double ratio = (state.maxDistance - 16.0) / (160.0 - 16.0);
                drawMcSlider(g2, slX, ry + 4, slW, slH, ratio, MC_AQUA, (int) state.maxDistance + "m");
            } else if (j == 1) {
                drawMcText(g2, "Camera FOV", rightX + 8, ry + 15, Color.WHITE);
                double ratio = (state.fovDegrees - 30.0) / (110.0 - 30.0);
                drawMcSlider(g2, slX, ry + 4, slW, slH, ratio, MC_GOLD, (int) state.fovDegrees + "°");
            } else if (j == 2) {
                drawMcText(g2, "2D Radar", rightX + 8, ry + 15, state.showRadar ? Color.WHITE : MC_GRAY);
                drawMcSwitch(g2, swX, ry + 4, state.showRadar);
            } else if (j == 3) {
                drawMcText(g2, "Radar Zoom", rightX + 8, ry + 15, Color.WHITE);
                double ratio = (state.radarScale - 0.4) / (3.0 - 0.4);
                drawMcSlider(g2, slX, ry + 4, slW, slH, ratio, MC_GREEN,
                        String.format(java.util.Locale.US, "%.1fx", state.radarScale));
            } else if (j == 4) {
                drawMcText(g2, "360° Tracers", rightX + 8, ry + 15, state.showTracers ? Color.WHITE : MC_GRAY);
                drawMcSwitch(g2, swX, ry + 4, state.showTracers);
            } else if (j == 5) {
                drawMcText(g2, "Vein Cluster", rightX + 8, ry + 15, state.groupVeins ? Color.WHITE : MC_GRAY);
                drawMcSwitch(g2, swX, ry + 4, state.groupVeins);
            } else if (j == 6) {
                drawMcText(g2, "3D Box Fill", rightX + 8, ry + 15, state.boxFill ? Color.WHITE : MC_GRAY);
                drawMcSwitch(g2, swX, ry + 4, state.boxFill);
            } else if (j == 7) {
                drawMcText(g2, "Alert Sound", rightX + 8, ry + 15, state.revealAlert ? Color.WHITE : MC_GRAY);
                drawMcSwitch(g2, swX, ry + 4, state.revealAlert);
            } else if (j == 8) {
                drawMcText(g2, "★ Valuables Only [ENTER]", rightX + 8, ry + 15, MC_AQUA);
            } else if (j == 9) {
                drawMcText(g2, "Toggle All Ores [ENTER]", rightX + 8, ry + 15, MC_YELLOW);
            } else {
                drawMcText(g2, "Exit #ActiveTurks [ENTER]", rightX + 8, ry + 15, MC_BRIGHT_RED);
            }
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
            if (trackDebugCount++ < 5) System.out.println("[overlay] Minecraft window not found");
            if (frame.isVisible()) frame.setVisible(false);
            return;
        }
        final int x = rect[0], y = rect[1], w = rect[2] - rect[0], h = rect[3] - rect[1];
        detectMonitorHz(x + w / 2, y + h / 2);
        if (trackDebugCount++ < 5)
            System.out.printf("[overlay] target window bounds=%d,%d %dx%d (%dHz)%n", x, y, w, h, state.monitorHz);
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
            System.out.println("[overlay] click-through failed: " + t);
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

    // ---- rendering ----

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
        // Pixel-crisp Minecraft bitmap-style text rendering
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);

        List<EspState.OreHit> visible = state.visibleOres();
        drawHud(g2, visible);

        if (!state.hasPos) return;

        try {
            if (state.showEsp) drawEsp(g2, visible);
            if (state.showRadar) drawRadar(g2, visible);
            if (menuOpen) drawMenu(g2);
        } catch (Exception e) {
            System.out.println("[overlay] paint error: " + e);
        }
    }

    private static String facingName(double yaw) {
        double y = EspState.normalizeYaw(yaw);
        if (y >= -45 && y < 45) return "S (+Z)";
        if (y >= 45 && y < 135) return "W (-X)";
        if (y >= -135 && y < -45) return "E (+X)";
        return "N (-Z)";
    }

    private static final String[] DIR_ARROWS = { "↑", "↗", "→", "↘", "↓", "↙", "←", "↖" };

    private String relativeArrow(double tx, double tz) {
        double yawRad = Math.PI * state.yaw / 180.0;
        double fx = -Math.sin(yawRad), fz = Math.cos(yawRad);
        double rx = -Math.cos(yawRad), rz = -Math.sin(yawRad);
        double dx = tx - state.px, dz = tz - state.pz;
        double forward = dx * fx + dz * fz;
        double right = dx * rx + dz * rz;
        double deg = Math.toDegrees(Math.atan2(right, forward));
        int idx = ((int) Math.round(deg / 45.0)) & 7;
        return DIR_ARROWS[idx];
    }

    private void drawHud(Graphics2D g2, List<EspState.OreHit> visible) {
        int sw = getWidth();

        // 1) Top-Center Bold Dark-Red #ActiveTurks Title Banner
        if (sw > 200) {
            String brand = "#ActiveTurks";
            g2.setFont(TITLE_FONT);
            FontMetrics tfm = g2.getFontMetrics();
            int bw = tfm.stringWidth(brand) + 28;
            int bh = tfm.getHeight() + 8;
            int bx = (sw - bw) / 2;
            int by = 8;
            drawMcTooltipBox(g2, bx, by, bw, bh,
                    new Color(14, 2, 6, 232),
                    new Color(165, 12, 18, 235),
                    new Color(80, 4, 8, 235));
            int tx = bx + (bw - tfm.stringWidth(brand)) / 2;
            int ty = by + tfm.getAscent() + 4;
            // Deep crimson pixel outline + drop shadow + bold dark red foreground
            g2.setColor(new Color(20, 0, 0, 245));
            g2.drawString(brand, tx + 2, ty + 2);
            g2.drawString(brand, tx - 1, ty);
            g2.drawString(brand, tx + 1, ty);
            g2.drawString(brand, tx, ty - 1);
            g2.drawString(brand, tx, ty + 1);
            g2.setColor(MC_DARK_RED);
            g2.drawString(brand, tx, ty);
        }

        // 2) Top-Left Compact Minecraft Tooltip HUD
        List<EspState.OreHit> all = state.ores;
        int cDia = 0, cGold = 0, cEmr = 0, cIron = 0, cLava = 0, cSpw = 0, cChest = 0;
        for (EspState.OreHit o : all) {
            switch (o.def.id) {
                case 56:  cDia++; break;
                case 14:  cGold++; break;
                case 129: cEmr++; break;
                case 11:  cLava++; break;
                case 52:  cSpw++; break;
                case 54:  cChest++; break;
                case 15:  cIron++; break;
            }
        }

        // Find nearest valuable target (Diamond > Emerald > Spawner > Gold > Lava Lake)
        EspState.OreHit nearestVal = null;
        double nearestD2 = Double.POSITIVE_INFINITY;
        int bestPri = 99;
        double eyeY = state.py + EspState.EYE_HEIGHT;
        for (EspState.OreHit o : visible) {
            int id = o.def.id;
            int pri = (id == 56) ? 0 : (id == 129) ? 1 : (id == 52) ? 2 : (id == 14) ? 3 : (id == 11) ? 4 : -1;
            if (pri < 0 || pri > bestPri) continue;
            double dx = (o.x + 0.5) - state.px, dy = (o.y + 0.5) - eyeY, dz = (o.z + 0.5) - state.pz;
            double d2 = dx * dx + dy * dy + dz * dz;
            if (pri < bestPri || d2 < nearestD2) {
                bestPri = pri;
                nearestD2 = d2;
                nearestVal = o;
            }
        }

        g2.setFont(HUD_FONT);
        FontMetrics fm = g2.getFontMetrics();
        String posLine = String.format(java.util.Locale.US, "XYZ: %.1f / %.1f / %.1f  [%s]",
                state.px, state.py, state.pz, facingName(state.yaw));
        String yTag = "";
        Color yCol = MC_GRAY;
        if (state.hasPos && state.py <= 60.0) {
            int iy = (int) Math.floor(state.py);
            if (iy >= 9 && iy <= 13) { yTag = "  [DIAMOND LV]"; yCol = MC_AQUA; }
            else if (iy > 13) { yTag = "  [Y11:-" + (iy - 11) + "]"; yCol = MC_YELLOW; }
        }
        String hzTag = String.format("  %d/%dHz", state.actualFps, state.monitorHz);

        String row2 = String.format("Dia:%d  Gold:%d  Emr:%d  Spw:%d  Chest:%d  Lava:%d  Iron:%d",
                cDia, cGold, cEmr, cSpw, cChest, cLava, cIron);
        String targetTag = "";
        if (nearestVal != null) {
            double d = Math.sqrt(nearestD2);
            targetTag = String.format(java.util.Locale.US, "   ★ %s %.1fm %s",
                    nearestVal.def.name, d, relativeArrow(nearestVal.x + 0.5, nearestVal.z + 0.5));
        }

        int w1 = fm.stringWidth(posLine + yTag + hzTag) + 18;
        int w2 = fm.stringWidth(row2 + targetTag) + 18;
        int cardW = Math.max(w1, w2);
        int cardH = 44;
        int x = 12, y = 10;

        drawMcTooltipBox(g2, x, y, cardW, cardH);

        int cx = x + 9;
        int ry1 = y + 16;
        drawMcText(g2, posLine, cx, ry1, Color.WHITE);
        cx += fm.stringWidth(posLine);
        if (!yTag.isEmpty()) {
            drawMcText(g2, yTag, cx, ry1, yCol);
            cx += fm.stringWidth(yTag);
        }
        drawMcText(g2, hzTag, cx, ry1, MC_GREEN);

        // Row 2: color-coded chips
        int cx2 = x + 9;
        int ry2 = y + 34;
        int[] chipIds = { 56, 14, 129, 52, 54, 11, 15 };
        String[] chipLabels = {
            "Dia:" + cDia, "Gold:" + cGold, "Emr:" + cEmr,
            "Spw:" + cSpw, "Ch:" + cChest, "Lava:" + cLava, "Ir:" + cIron
        };
        for (int i = 0; i < chipIds.length; i++) {
            OreDefs.OreDef d = OreDefs.byId(chipIds[i]);
            Color cc = d != null ? colorOf(d.rgb) : Color.WHITE;
            drawMcText(g2, chipLabels[i], cx2, ry2, cc);
            cx2 += fm.stringWidth(chipLabels[i] + "  ");
        }
        if (nearestVal != null) {
            drawMcText(g2, targetTag.trim(), cx2, ry2, colorOf(nearestVal.def.rgb));
        }

        String alert = state.alertText;
        if (alert != null && System.currentTimeMillis() < state.alertUntilMs) {
            int aw = fm.stringWidth(alert) + 20;
            int ay = y + cardH + 6;
            Color ac = colorOf(state.alertRgb);
            drawMcTooltipBox(g2, x, ay, aw, 24, MC_BG_OBSIDIAN, ac, ac.darker());
            drawMcText(g2, alert, x + 10, ay + 16, ac);
        }
    }

    private static final class ProjectedBox {
        final Path2D.Float wireframe;
        final Path2D.Float faces;
        final float minX, maxX, minY, maxY;
        final float dist;
        final Color color;
        final String name;
        final int oreId;

        ProjectedBox(Path2D.Float wireframe, Path2D.Float faces,
                     float minX, float maxX, float minY, float maxY,
                     Color color, String name, int oreId, float dist) {
            this.wireframe = wireframe;
            this.faces = faces;
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.color = color;
            this.name = name;
            this.oreId = oreId;
            this.dist = dist;
        }
    }

    private static long packBlockKey(long bx, long by, long bz) {
        return ((bx & 0x3FFFFFFL) << 38) | ((bz & 0x3FFFFFFL) << 12) | (by & 0xFFFL);
    }

    private static boolean isTracerId(int id) {
        return id == 56 || id == 129 || id == 14 || id == 52;
    }

    private static boolean isImportantId(int id) {
        return id == 56 || id == 129 || id == 14 || id == 52 || id == 54 || id == 11;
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

        // MC 1.8.9 camera axes: yaw 0 = +Z (south), +90 = -X (west); positive pitch = looking down
        double fx = -sinY * cosP, fy = -sinP, fz = cosY * cosP;   // forward (camZ)
        double rx = -cosY, rz = -sinY;                            // right   (camX)
        double ux = -sinY * sinP, uy = cosP, uz = cosY * sinP;    // up      (camY)

        double fovY = Math.PI * clamp(state.fovDegrees, 30, 110) / 180.0;
        double scale = sh / (2.0 * Math.tan(fovY / 2.0));
        double halfW = sw / 2.0, halfH = sh / 2.0;

        List<OreVein> veins = buildVeins(ores);
        List<ProjectedBox> boxes = new ArrayList<>(veins.size());
        double[] cx = new double[8], cy = new double[8], cz = new double[8];
        float[] scX = new float[8], scY = new float[8];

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

        boolean doFill = state.boxFill;

        for (OreVein v : veins) {
            double dcx = (v.minX + v.maxX) * 0.5 - state.px;
            double dcy = (v.minY + v.maxY) * 0.5 - eyeY;
            double dcz = (v.minZ + v.maxZ) * 0.5 - state.pz;
            double dist2 = dcx * dcx + dcy * dcy + dcz * dcz;
            if (!Double.isFinite(dist2)) continue;
            float dist = (float) Math.sqrt(dist2);

            boolean anyFront = false;
            boolean allFront = true;
            for (int c = 0; c < 8; c++) {
                double wx = ((c & 1) != 0 ? v.maxX : v.minX) - state.px;
                double wy = ((c & 2) != 0 ? v.maxY : v.minY) - eyeY;
                double wz = ((c & 4) != 0 ? v.maxZ : v.minZ) - state.pz;
                cx[c] = wx * rx + wz * rz;
                cy[c] = wx * ux + wy * uy + wz * uz;
                cz[c] = wx * fx + wy * fy + wz * fz;
                if (cz[c] > Z_NEAR) {
                    anyFront = true;
                    scX[c] = (float) (halfW + cx[c] * scale / cz[c]);
                    scY[c] = (float) (halfH - cy[c] * scale / cz[c]);
                } else {
                    allFront = false;
                }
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
            if (maxX < -200 || minX > sw + 200 || maxY < -200 || minY > sh + 200) continue;

            Path2D.Float facePath = null;
            if (doFill && allFront && dist <= 48f) {
                facePath = new Path2D.Float();
                for (int[] f : CUBE_FACES) {
                    facePath.moveTo(scX[f[0]], scY[f[0]]);
                    facePath.lineTo(scX[f[1]], scY[f[1]]);
                    facePath.lineTo(scX[f[2]], scY[f[2]]);
                    facePath.lineTo(scX[f[3]], scY[f[3]]);
                    facePath.closePath();
                }
            }

            String labelName = v.count > 1 ? (v.def.name + " x" + v.count) : v.def.name;
            boxes.add(new ProjectedBox(path, facePath, minX, maxX, minY, maxY,
                    colorOf(v.def.rgb), labelName, v.def.id, dist));
        }

        // Draw far boxes first so closer boxes stay on top (Painter's Algorithm)
        boxes.sort((a, b) -> Float.compare(b.dist, a.dist));

        for (ProjectedBox b : boxes) {
            Color c = b.color;
            if (b.faces != null) {
                int fillAlpha = isImportantId(b.oreId) ? 24 : 11;
                g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), fillAlpha));
                g2.fill(b.faces);
            }

            float strokeW = (float) clamp(3.0 - b.dist * 0.04, 1.2, 3.0);
            int alpha = (int) clamp(245 - b.dist * 1.2, 150, 245);

            // Outer dark outline for contrast
            g2.setStroke(new BasicStroke(strokeW + 1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.setColor(new Color(0, 0, 0, 125));
            g2.draw(b.wireframe);

            // Main 3D wireframe box
            g2.setStroke(new BasicStroke(strokeW, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), alpha));
            g2.draw(b.wireframe);
        }

        // Smart anti-overlapping Minecraft tooltip labels (closest & highest priority first)
        g2.setFont(LABEL_FONT);
        FontMetrics fm = g2.getFontMetrics();
        List<int[]> placedLabels = new ArrayList<>(32);
        for (int idx = boxes.size() - 1; idx >= 0; idx--) {
            ProjectedBox b = boxes.get(idx);
            boolean imp = isImportantId(b.oreId);
            if (!imp && b.dist > 20f) continue;
            if (!imp && placedLabels.size() >= 18) continue;

            String distStr = b.dist < 10f
                    ? String.format(java.util.Locale.US, "%.1fm", b.dist)
                    : ((int) Math.round(b.dist) + "m");
            String label = b.name + " " + distStr;
            int tw = fm.stringWidth(label);
            int boxW = tw + 10;
            int boxH = fm.getHeight() + 3;

            int lx = (int) clampFloat((b.minX + b.maxX) * 0.5f - boxW * 0.5f, 12f, sw - boxW - 12f);
            int ly = (int) clampFloat(b.maxY + 3f, 36f, sh - boxH - 12f);

            // Nudge vertically if overlapping an existing closer label
            for (int tries = 0; tries < 3; tries++) {
                boolean hit = false;
                for (int[] r : placedLabels) {
                    if (lx < r[0] + r[2] && lx + boxW > r[0] && ly < r[1] + r[3] && ly + boxH > r[1]) {
                        ly = r[1] + r[3] + 2;
                        hit = true;
                        break;
                    }
                }
                if (!hit) break;
            }
            if (ly + boxH > sh - 8) continue;
            placedLabels.add(new int[]{ lx, ly, boxW, boxH });

            Color c = b.color;
            drawMcTooltipBox(g2, lx, ly, boxW, boxH,
                    new Color(14, 0, 14, 205),
                    new Color(c.getRed(), c.getGreen(), c.getBlue(), 165),
                    new Color(c.getRed() / 2, c.getGreen() / 2, c.getBlue() / 2, 165));
            drawMcText(g2, label, lx + 5, ly + fm.getAscent() + 1, c);
        }
    }

    private void drawRadar(Graphics2D g2, List<EspState.OreHit> ores) {
        int cx = getWidth() - RADAR_RADIUS - RADAR_MARGIN;
        int cy = getHeight() - RADAR_RADIUS - RADAR_MARGIN;
        double scale = state.radarScale;
        double rangeBlocks = RADAR_RADIUS / scale;
        double yawRad = Math.PI * state.yaw / 180.0;
        double cosY = Math.cos(yawRad), sinY = Math.sin(yawRad);

        // Obsidian radar disc
        g2.setColor(new Color(12, 2, 14, 195));
        g2.fill(new Ellipse2D.Double(cx - RADAR_RADIUS, cy - RADAR_RADIUS, RADAR_RADIUS * 2.0, RADAR_RADIUS * 2.0));

        // FOV View Cone (pointing straight up = 90 deg in Java2D Arc2D)
        double fov = clamp(state.fovDegrees, 30, 110);
        Arc2D.Double cone = new Arc2D.Double(
                cx - RADAR_RADIUS, cy - RADAR_RADIUS,
                RADAR_RADIUS * 2.0, RADAR_RADIUS * 2.0,
                90.0 - fov * 0.5, fov, Arc2D.PIE);
        g2.setColor(new Color(180, 30, 40, 34));
        g2.fill(cone);
        g2.setColor(new Color(220, 60, 60, 85));
        g2.setStroke(THIN);
        g2.draw(cone);

        // Range rings
        g2.setColor(new Color(255, 255, 255, 55));
        for (double r : new double[]{ RADAR_RADIUS / 3.0, 2 * RADAR_RADIUS / 3.0 })
            g2.draw(new Ellipse2D.Double(cx - r, cy - r, r * 2, r * 2));

        // Double beveled dark-red/obsidian outer rim
        g2.setStroke(new BasicStroke(2.4f));
        g2.setColor(new Color(12, 0, 12, 235));
        g2.draw(new Ellipse2D.Double(cx - RADAR_RADIUS - 1, cy - RADAR_RADIUS - 1,
                (RADAR_RADIUS + 1) * 2.0, (RADAR_RADIUS + 1) * 2.0));
        g2.setStroke(THICK);
        g2.setColor(MC_BORDER_TOP);
        g2.draw(new Ellipse2D.Double(cx - RADAR_RADIUS, cy - RADAR_RADIUS, RADAR_RADIUS * 2.0, RADAR_RADIUS * 2.0));

        // Ore blips (crisp pixel squares for Minecraft aesthetic)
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
                float k = (float) ((RADAR_RADIUS - 6) / (d * scale));
                px2 = cx + (sx - cx) * k;
                py2 = cy + (sy - cy) * k;
            }
            Color c = colorOf(ore.def.rgb);
            int size = (ore.def.id == 56 || ore.def.id == 52) ? 6 : 4;
            int bx = Math.round(px2 - size / 2f);
            int by = Math.round(py2 - size / 2f);
            g2.setColor(new Color(0, 0, 0, d > rangeBlocks ? 110 : 220));
            g2.fillRect(bx - 1, by - 1, size + 2, size + 2);
            g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), d > rangeBlocks ? 115 : 245));
            g2.fillRect(bx, by, size, size);
        }

        // Rotating Cardinal Compass Letters (N, E, S, W)
        g2.setFont(LABEL_FONT);
        FontMetrics fm = g2.getFontMetrics();
        String[] cardinals = { "S", "W", "N", "E" };
        double[] cardAngles = { 0.0, 90.0, 180.0, -90.0 };
        double compR = RADAR_RADIUS - 11.0;
        for (int i = 0; i < 4; i++) {
            double relRad = Math.toRadians(cardAngles[i] - state.yaw);
            int lx = (int) Math.round(cx + Math.sin(relRad) * compR - fm.stringWidth(cardinals[i]) / 2.0);
            int ly = (int) Math.round(cy - Math.cos(relRad) * compR + fm.getAscent() / 2.0 - 1);
            Color cc = cardinals[i].equals("N") ? MC_BRIGHT_RED : MC_GRAY;
            drawMcText(g2, cardinals[i], lx, ly, cc);
        }

        // Player arrow at radar center
        g2.setColor(Color.BLACK);
        int[] axOut = { cx, cx - 6, cx, cx + 6 };
        int[] ayOut = { cy - 8, cy + 7, cy + 4, cy + 7 };
        g2.fillPolygon(axOut, ayOut, 4);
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
        if (counts.isEmpty()) return;

        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> {
            boolean aDia = a.getKey().equals("Diamond");
            boolean bDia = b.getKey().equals("Diamond");
            if (aDia != bDia) return aDia ? -1 : 1;
            int c = Integer.compare(b.getValue(), a.getValue());
            return c != 0 ? c : a.getKey().compareTo(b.getKey());
        });
        if (entries.size() > 7) entries.subList(7, entries.size()).clear();

        g2.setFont(LEGEND_FONT);
        FontMetrics fm = g2.getFontMetrics();
        int rowH = 16;
        int maxW = fm.stringWidth("NEARBY TARGETS") + 20;
        for (Map.Entry<String, Integer> e : entries) {
            int w = fm.stringWidth(e.getKey() + " x" + e.getValue()) + 26;
            if (w > maxW) maxW = w;
        }
        int boxH = (entries.size() + 1) * rowH + 10;
        int lx = cx - RADAR_RADIUS;
        int ly = cy - RADAR_RADIUS - boxH - 8;

        drawMcTooltipBox(g2, lx, ly, maxW, boxH);
        drawMcText(g2, "NEARBY TARGETS", lx + 8, ly + 15, MC_GOLD);

        int y = ly + 16 + rowH;
        for (Map.Entry<String, Integer> e : entries) {
            Color c = null;
            for (EspState.OreHit o : ores) {
                if (o.def.name.equals(e.getKey())) { c = colorOf(o.def.rgb); break; }
            }
            if (c == null) continue;
            g2.setColor(new Color(10, 10, 14, 240));
            g2.fillRect(lx + 7, y - 10, 10, 10);
            g2.setColor(c);
            g2.fillRect(lx + 8, y - 9, 8, 8);
            drawMcText(g2, e.getKey() + " x" + e.getValue(), lx + 22, y - 1, Color.WHITE);
            y += rowH;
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
