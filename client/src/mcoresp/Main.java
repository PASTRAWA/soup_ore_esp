package mcoresp;

import java.util.Scanner;

/**
 * #ACTIVETURKS client — mcoscan-server'a bağlanır, MC penceresine overlay çizer.
 * Kullanım: dist\run-client.bat (mcoscan-server.exe önceden çalışıyor olmalı)
 */
public final class Main {

    public static void main(String[] args) {
        try {
            com.sun.jna.platform.win32.Kernel32.INSTANCE.SetConsoleOutputCP(65001);
            System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"));
        } catch (Throwable ignore) { }

        System.out.println("==================================================");
        System.out.println("   #ACTIVETURKS — Minecraft 1.8.9 Ore ESP");
        System.out.println("==================================================");
        System.out.println("Dikkat: yalnızca kendi dünyalarında/sunucularında test için.");
        System.out.println("Oyun içi menü: INSERT (↑↓ seç, ←→/ENTER değiştir)");
        System.out.println("Komutlar: esp | radar | fov N | scale N | status | quit");

        EspState state = new EspState();
        CompanionClient client = new CompanionClient(state);
        new OverlayWindow(state);
        client.start();

        Scanner in = new Scanner(System.in);
        boolean quit = false;
        while (in.hasNextLine()) {
            String[] p = in.nextLine().trim().split("\\s+");
            if (p[0].isEmpty()) continue;
            String cmd = p[0].toLowerCase();
            if (cmd.equals("quit") || cmd.equals("exit")) {
                quit = true;
                break;
            } else if (cmd.equals("esp")) {
                state.showEsp = !state.showEsp;
                System.out.println("ESP = " + (state.showEsp ? "AÇIK" : "KAPALI"));
            } else if (cmd.equals("radar")) {
                state.showRadar = !state.showRadar;
                System.out.println("radar = " + (state.showRadar ? "AÇIK" : "KAPALI"));
            } else if (cmd.equals("status")) {
                System.out.printf("status: %s | pos: (%.2f, %.2f, %.2f) yaw: %.1f pitch: %.1f%n",
                        state.status, state.px, state.py, state.pz, state.yaw, state.pitch);
            } else if (p.length == 2 && (cmd.equals("fov") || cmd.equals("scale"))) {
                double n;
                try { n = Double.parseDouble(p[1].replace(',', '.')); }
                catch (NumberFormatException e) { System.out.println("sayı geçersiz"); continue; }
                if (cmd.equals("fov")) {
                    state.fovDegrees = Math.max(30, Math.min(110, n));
                    System.out.println("fov = " + state.fovDegrees);
                } else {
                    state.radarScale = Math.max(0.3, Math.min(4, n));
                    System.out.println("scale = " + state.radarScale);
                }
            } else {
                System.out.println("bilinmeyen komut");
            }
        }
        if (quit) {
            client.stop();
            System.exit(0);
        }
        // konsolsuz (uygulama) modda stdin biter; program menüden kapatılana kadar çalışmaya devam eder
        try { Thread.sleep(Long.MAX_VALUE); } catch (InterruptedException ignore) { }
    }

    private Main() { }
}
