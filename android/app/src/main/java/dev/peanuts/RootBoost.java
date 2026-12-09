package dev.peanuts;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Process;
import android.util.Log;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class RootBoost {
    private static final String TAG = "peanuts.root";
    public static final String[] PROFILE_NAMES = {
        "Off (Stock)", "Balanced (Safe)", "Performance",
        "Overdrive", "Extreme (Unsafe)", "Custom"
    };
    private static volatile Thread monitorThread;
    private static volatile boolean running;
    private static volatile boolean throttled;

    private static File cfgFile(Context c) {
        return new File(c.getApplicationContext().getFilesDir(), "peanuts_root_boost.txt");
    }

    public static final class Config {
        public boolean prio, gpu, cpu, extreme, thermal45;
        public int profile;      // 0..5
        public int niceVal = -5; // -5, -10, -15
        public int gpuPct = 70;  // 50, 70, 85, 100
        public int tempCut = 45; // 42, 45, 48
    }

    public static Config loadConfig(Context c) {
        Config cfg = new Config();
        cfg.thermal45 = true;
        File f = cfgFile(c);
        if (!f.isFile()) return cfg;
        try {
            String[] p = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split(",");
            if (p.length >= 6) {
                cfg.prio = "1".equals(p[0].trim());
                cfg.gpu = "1".equals(p[1].trim());
                cfg.cpu = "1".equals(p[2].trim());
                cfg.extreme = "1".equals(p[3].trim());
                cfg.thermal45 = "1".equals(p[4].trim());
                cfg.profile = Integer.parseInt(p[5].trim());
            }
            if (p.length >= 9) {
                cfg.niceVal = Integer.parseInt(p[6].trim());
                cfg.gpuPct = Integer.parseInt(p[7].trim());
                cfg.tempCut = Integer.parseInt(p[8].trim());
            } else {
                cfg.niceVal = cfg.extreme ? -15 : -5;
                cfg.gpuPct = cfg.extreme ? 100 : (cfg.profile == 3 ? 85 : 70);
                cfg.tempCut = 45;
            }
        } catch (Exception ignored) {}
        return cfg;
    }

    private static int detectProfile(Config c) {
        if (!c.prio && !c.gpu && !c.cpu && !c.extreme && c.thermal45 && c.tempCut == 45) return 0;
        if (c.prio && !c.gpu && !c.cpu && !c.extreme && c.thermal45 && c.niceVal == -5 && c.tempCut == 45) return 1;
        if (c.prio && c.gpu && !c.cpu && !c.extreme && c.thermal45 && c.niceVal == -5 && c.gpuPct == 70 && c.tempCut == 45) return 2;
        if (c.prio && c.gpu && c.cpu && !c.extreme && c.thermal45 && c.niceVal == -5 && c.gpuPct == 85 && c.tempCut == 45) return 3;
        if (c.prio && c.gpu && c.cpu && c.extreme && !c.thermal45 && c.niceVal == -15 && c.gpuPct == 100) return 4;
        return 5;
    }

    public static void saveConfig(Context c, Config cfg) {
        try {
            String out = (cfg.prio ? "1" : "0") + "," + (cfg.gpu ? "1" : "0") + "," +
                         (cfg.cpu ? "1" : "0") + "," + (cfg.extreme ? "1" : "0") + "," +
                         (cfg.thermal45 ? "1" : "0") + "," + cfg.profile + "," +
                         cfg.niceVal + "," + cfg.gpuPct + "," + cfg.tempCut;
            Files.write(cfgFile(c).toPath(), out.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    public static void applyProfile(Context c, int idx) {
        Config cfg = new Config();
        cfg.profile = idx;
        if (idx == 0) { cfg.thermal45 = true; }
        else if (idx == 1) { cfg.prio = true; cfg.thermal45 = true; }
        else if (idx == 2) { cfg.prio = true; cfg.gpu = true; cfg.gpuPct = 70; cfg.thermal45 = true; }
        else if (idx == 3) { cfg.prio = true; cfg.gpu = true; cfg.gpuPct = 85; cfg.cpu = true; cfg.thermal45 = true; }
        else if (idx == 4) { cfg.prio = true; cfg.niceVal = -15; cfg.gpu = true; cfg.gpuPct = 100; cfg.cpu = true; cfg.extreme = true; }
        else if (idx == 5) { cfg = loadConfig(c); cfg.profile = 5; }
        saveConfig(c, cfg);
        if (idx == 0) stop();
    }

    public static void setToggle(Context c, int idx, boolean val) {
        Config cfg = loadConfig(c);
        if (idx == 0) cfg.prio = val;
        else if (idx == 1) cfg.gpu = val;
        else if (idx == 2) cfg.cpu = val;
        else if (idx == 3) {
            cfg.extreme = val;
            if (val) { cfg.prio = true; cfg.gpu = true; cfg.cpu = true; cfg.gpuPct = 100; cfg.niceVal = -15; }
        } else if (idx == 4) cfg.thermal45 = val;
        cfg.profile = detectProfile(cfg);
        saveConfig(c, cfg);
        if (!val) revertSingle(idx);
    }

    public static void setCustomParams(Context c, int niceVal, int gpuPct, int tempCut) {
        Config cfg = loadConfig(c);
        cfg.niceVal = niceVal;
        cfg.gpuPct = gpuPct;
        cfg.tempCut = tempCut;
        cfg.profile = detectProfile(cfg);
        saveConfig(c, cfg);
    }

    public static boolean testRoot() {
        try {
            return new ProcessBuilder("su", "-c", "id").start().waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    public static void revertSingle(int idx) {
        if (idx == 0) {
            execSu("for p in $(pidof dev.nxnative.android:game 2>/dev/null); do " +
                   "renice -n 0 -p $p 2>/dev/null; ionice -c 2 -n 4 -p $p 2>/dev/null; done;");
        } else if (idx == 1) {
            execSu("KGSL=/sys/class/kgsl/kgsl-3d0/devfreq; " +
                   "[ -f \"$KGSL/.peanuts_min\" ] && cat \"$KGSL/.peanuts_min\" > \"$KGSL/min_freq\" 2>/dev/null && rm -f \"$KGSL/.peanuts_min\";");
        } else if (idx == 2 || idx == 3) {
            execSu(restoreScript());
        }
    }

    private static File gameFile(Context c, String tid) {
        String clean = (tid == null || tid.trim().isEmpty()) ? "none" : tid.trim().toLowerCase();
        return new File(c.getApplicationContext().getFilesDir(), "peanuts_root_" + clean + ".txt");
    }

    public static int loadGameProfile(Context c, String tid) {
        File f = gameFile(c, tid);
        if (!f.isFile()) return -1; // -1 = Default (Global)
        try {
            return Integer.parseInt(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim());
        } catch (Exception e) { return -1; }
    }

    public static void saveGameProfile(Context c, String tid, int profileIdx) {
        File f = gameFile(c, tid);
        try {
            if (profileIdx < 0) { if (f.exists()) f.delete(); }
            else Files.write(f.toPath(), String.valueOf(profileIdx).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    public static Config effectiveConfig(Context c, String tid) {
        int ov = loadGameProfile(c, tid);
        if (ov < 0) return loadConfig(c);
        Config cfg = new Config();
        cfg.profile = ov;
        if (ov == 0) { cfg.thermal45 = true; }
        else if (ov == 1) { cfg.prio = true; cfg.thermal45 = true; }
        else if (ov == 2) { cfg.prio = true; cfg.gpu = true; cfg.gpuPct = 70; cfg.thermal45 = true; }
        else if (ov == 3) { cfg.prio = true; cfg.gpu = true; cfg.gpuPct = 85; cfg.cpu = true; cfg.thermal45 = true; }
        else if (ov == 4) { cfg.prio = true; cfg.niceVal = -15; cfg.gpu = true; cfg.gpuPct = 100; cfg.cpu = true; cfg.extreme = true; }
        else { cfg = loadConfig(c); }
        return cfg;
    }

    public static boolean isThrottled() { return throttled; }

    public static String liveGpuClk() {
        try {
            File f = new File("/sys/class/kgsl/kgsl-3d0/gpuclk");
            if (f.canRead()) {
                long hz = Long.parseLong(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim());
                if (hz > 0) return (hz / 1000000L) + "MHz";
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static synchronized void start(Context c) { start(c, null); }

    public static synchronized void start(Context c, String tid) {
        Config cfg = effectiveConfig(c, tid);
        if (!cfg.prio && !cfg.gpu && !cfg.cpu && !cfg.extreme) { stop(); return; }
        stop();
        running = true;
        throttled = false;
        final Context appCtx = c.getApplicationContext();
        final int pid = Process.myPid();
        applyBoost(pid, cfg, true);

        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(5000);
                    if (!running) break;
                    Config cur = effectiveConfig(appCtx, tid);
                    if (!cur.thermal45) {
                        if (throttled) { throttled = false; applyBoost(pid, cur, false); }
                        continue;
                    }
                    float tempC = batteryTempC(appCtx);
                    float limit = (float) cur.tempCut;
                    if (!throttled && tempC >= limit) {
                        throttled = true;
                        execSu(restoreScript());
                    } else if (throttled && tempC <= (limit - 2.5f)) {
                        throttled = false;
                        applyBoost(pid, cur, false);
                    }
                } catch (InterruptedException e) { break; } catch (Exception ignored) {}
            }
        }, "peanuts-root-thermal");
        t.setDaemon(true);
        monitorThread = t;
        t.start();
    }

    public static synchronized void stop() {
        running = false;
        throttled = false;
        Thread t = monitorThread;
        monitorThread = null;
        if (t != null) t.interrupt();
        execSu(restoreScript());
    }

    private static float batteryTempC(Context c) {
        try {
            Intent i = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) return i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0f;
        } catch (Exception ignored) {}
        return 0f;
    }

    private static String restoreScript() {
        return "for p in $(pidof dev.nxnative.android:game 2>/dev/null); do " +
               "renice -n 0 -p $p 2>/dev/null; ionice -c 2 -n 4 -p $p 2>/dev/null; done; " +
               "for g in /sys/devices/system/cpu/cpufreq/policy*; do " +
               "[ -f \"$g/.peanuts_gov\" ] && cat \"$g/.peanuts_gov\" > \"$g/scaling_governor\" 2>/dev/null && rm -f \"$g/.peanuts_gov\"; done; " +
               "KGSL=/sys/class/kgsl/kgsl-3d0/devfreq; " +
               "[ -f \"$KGSL/.peanuts_min\" ] && cat \"$KGSL/.peanuts_min\" > \"$KGSL/min_freq\" 2>/dev/null && rm -f \"$KGSL/.peanuts_min\"; ";
    }

    private static void applyBoost(int pid, Config cfg, boolean watchdog) {
        StringBuilder sh = new StringBuilder();
        if (cfg.prio || cfg.extreme) {
            sh.append("renice -n ").append(cfg.niceVal).append(" -p ").append(pid).append(" 2>/dev/null; ");
            sh.append("ionice -c 1 -n 0 -p ").append(pid).append(" 2>/dev/null; ");
        }
        if (cfg.gpu || cfg.extreme) {
            int pct = cfg.gpuPct;
            sh.append("KGSL=/sys/class/kgsl/kgsl-3d0/devfreq; if [ -d \"$KGSL\" ]; then ")
              .append("[ ! -f \"$KGSL/.peanuts_min\" ] && cat \"$KGSL/min_freq\" > \"$KGSL/.peanuts_min\" 2>/dev/null; ")
              .append("MAX=$(cat \"$KGSL/max_freq\" 2>/dev/null); if [ -n \"$MAX\" ]; then ")
              .append("T=$((MAX * ").append(pct).append(" / 100)); ")
              .append("B=$(cat \"$KGSL/available_frequencies\" 2>/dev/null | tr ' ' '\\n' | sort -n | awk -v t=\"$T\" '$1>=t{print $1; exit}'); ")
              .append("[ -z \"$B\" ] && B=$MAX; [ -n \"$B\" ] && echo \"$B\" > \"$KGSL/min_freq\" 2>/dev/null; fi; fi; ");
        }
        if (cfg.cpu || cfg.extreme) {
            sh.append("for g in /sys/devices/system/cpu/cpufreq/policy*; do BASE=$(basename \"$g\"); ")
              .append(cfg.extreme ? "if [ -f \"$g/scaling_governor\" ]; then " : "if [ \"$BASE\" != \"policy0\" ] && [ -f \"$g/scaling_governor\" ]; then ")
              .append("[ ! -f \"$g/.peanuts_gov\" ] && cat \"$g/scaling_governor\" > \"$g/.peanuts_gov\" 2>/dev/null; ")
              .append("echo performance > \"$g/scaling_governor\" 2>/dev/null; fi; done; ");
        }
        if (watchdog && (cfg.gpu || cfg.cpu || cfg.extreme)) {
            sh.append("( while kill -0 ").append(pid).append(" 2>/dev/null; do sleep 2; done; ").append(restoreScript()).append(" ) >/dev/null 2>&1 & ");
        }
        execSu(sh.toString());
    }

    private static void execSu(final String cmd) {
        if (cmd == null || cmd.isEmpty()) return;
        Thread t = new Thread(() -> {
            try {
                java.lang.Process p = new ProcessBuilder("su").start();
                try (OutputStream os = p.getOutputStream()) {
                    os.write((cmd + "\nexit\n").getBytes(StandardCharsets.UTF_8));
                }
                p.waitFor();
            } catch (Exception e) { Log.w(TAG, "su err: " + e.getMessage()); }
        }, "peanuts-su");
        t.setDaemon(true);
        t.start();
    }
}
