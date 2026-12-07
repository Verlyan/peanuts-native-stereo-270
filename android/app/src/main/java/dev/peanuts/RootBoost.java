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
    private static volatile Thread monitorThread;
    private static volatile boolean running;
    private static volatile boolean throttled;

    private static File cfgFile(Context c) {
        return new File(c.getApplicationContext().getFilesDir(), "peanuts_root_boost.txt");
    }

    public static boolean[] load(Context c) {
        boolean[] flags = new boolean[]{false, false, false, true}; // [prio, gpu, cpu, thermal45]
        File f = cfgFile(c);
        if (!f.isFile()) return flags;
        try {
            String[] p = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split(",");
            for (int i = 0; i < Math.min(flags.length, p.length); i++) {
                flags[i] = "1".equals(p[i].trim());
            }
        } catch (Exception ignored) {}
        return flags;
    }

    public static void save(Context c, int idx, boolean val) {
        boolean[] flags = load(c);
        if (idx >= 0 && idx < flags.length) flags[idx] = val;
        try {
            String out = (flags[0] ? "1" : "0") + "," + (flags[1] ? "1" : "0") + "," +
                         (flags[2] ? "1" : "0") + "," + (flags[3] ? "1" : "0");
            Files.write(cfgFile(c).toPath(), out.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    public static boolean testRoot() {
        try {
            java.lang.Process p = new ProcessBuilder("su", "-c", "id").start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static synchronized void start(Context c) {
        boolean[] f = load(c);
        if (!f[0] && !f[1] && !f[2]) { stop(); return; }
        stop();
        running = true;
        throttled = false;
        final Context appCtx = c.getApplicationContext();
        final int pid = Process.myPid();
        applyBoost(pid, f[0], f[1], f[2], true);

        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(5000);
                    if (!running) break;
                    boolean[] cur = load(appCtx);
                    if (!cur[3]) {
                        if (throttled) {
                            throttled = false;
                            applyBoost(pid, cur[0], cur[1], cur[2], false);
                        }
                        continue;
                    }
                    float tempC = batteryTempC(appCtx);
                    if (!throttled && tempC >= 45.0f) {
                        throttled = true;
                        Log.w(TAG, "Battery hit " + tempC + "C (>=45C), reverting clocks to stock");
                        restoreClocksOnly();
                    } else if (throttled && tempC <= 42.5f) {
                        throttled = false;
                        Log.i(TAG, "Battery cooled to " + tempC + "C, re-applying GPU/CPU boost");
                        applyBoost(pid, cur[0], cur[1], cur[2], false);
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Exception ignored) {}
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
            if (i != null) {
                int tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                return tenths / 10.0f;
            }
        } catch (Exception ignored) {}
        return 0f;
    }

    private static void restoreClocksOnly() {
        execSu(restoreScript());
    }

    public static void revertSingle(int idx) {
        if (idx == 0) {
            execSu("for p in $(pidof dev.nxnative.android:game 2>/dev/null); do " +
                   "  renice -n 0 -p $p 2>/dev/null; ionice -c 2 -n 4 -p $p 2>/dev/null; " +
                   "done;");
        } else if (idx == 1) {
            execSu("KGSL=/sys/class/kgsl/kgsl-3d0/devfreq; " +
                   "if [ -f \"$KGSL/.peanuts_min\" ]; then " +
                   "  cat \"$KGSL/.peanuts_min\" > \"$KGSL/min_freq\" 2>/dev/null; " +
                   "  rm -f \"$KGSL/.peanuts_min\" 2>/dev/null; " +
                   "fi;");
        } else if (idx == 2) {
            execSu("for g in /sys/devices/system/cpu/cpufreq/policy*; do " +
                   "  if [ -f \"$g/.peanuts_gov\" ]; then " +
                   "    cat \"$g/.peanuts_gov\" > \"$g/scaling_governor\" 2>/dev/null; " +
                   "    rm -f \"$g/.peanuts_gov\" 2>/dev/null; " +
                   "  fi; " +
                   "done;");
        }
    }

    private static String restoreScript() {
        return "for p in $(pidof dev.nxnative.android:game 2>/dev/null); do " +
               "  renice -n 0 -p $p 2>/dev/null; ionice -c 2 -n 4 -p $p 2>/dev/null; " +
               "done; " +
               "for g in /sys/devices/system/cpu/cpufreq/policy*; do " +
               "  if [ -f \"$g/.peanuts_gov\" ]; then " +
               "    cat \"$g/.peanuts_gov\" > \"$g/scaling_governor\" 2>/dev/null; " +
               "    rm -f \"$g/.peanuts_gov\" 2>/dev/null; " +
               "  fi; " +
               "done; " +
               "KGSL=/sys/class/kgsl/kgsl-3d0/devfreq; " +
               "if [ -f \"$KGSL/.peanuts_min\" ]; then " +
               "  cat \"$KGSL/.peanuts_min\" > \"$KGSL/min_freq\" 2>/dev/null; " +
               "  rm -f \"$KGSL/.peanuts_min\" 2>/dev/null; " +
               "fi; ";
    }

    private static void applyBoost(int pid, boolean prio, boolean gpu, boolean cpu, boolean spawnWatchdog) {
        StringBuilder sh = new StringBuilder();
        if (prio) {
            sh.append("renice -n -5 -p ").append(pid).append(" 2>/dev/null; ");
            sh.append("ionice -c 1 -n 0 -p ").append(pid).append(" 2>/dev/null; ");
        }
        if (gpu) {
            sh.append("KGSL=/sys/class/kgsl/kgsl-3d0/devfreq; ");
            sh.append("if [ -d \"$KGSL\" ]; then ");
            sh.append("  [ ! -f \"$KGSL/.peanuts_min\" ] && cat \"$KGSL/min_freq\" > \"$KGSL/.peanuts_min\" 2>/dev/null; ");
            sh.append("  MAX=$(cat \"$KGSL/max_freq\" 2>/dev/null); ");
            sh.append("  if [ -n \"$MAX\" ]; then ");
            sh.append("    TARGET=$((MAX * 70 / 100)); ");
            sh.append("    BEST=$(cat \"$KGSL/available_frequencies\" 2>/dev/null | tr ' ' '\\n' | sort -n | awk -v t=\"$TARGET\" '$1>=t{print $1; exit}'); ");
            sh.append("    [ -n \"$BEST\" ] && echo \"$BEST\" > \"$KGSL/min_freq\" 2>/dev/null; ");
            sh.append("  fi; ");
            sh.append("fi; ");
        }
        if (cpu) {
            sh.append("for g in /sys/devices/system/cpu/cpufreq/policy*; do ");
            sh.append("  BASE=$(basename \"$g\"); ");
            sh.append("  if [ \"$BASE\" != \"policy0\" ] && [ -f \"$g/scaling_governor\" ]; then ");
            sh.append("    [ ! -f \"$g/.peanuts_gov\" ] && cat \"$g/scaling_governor\" > \"$g/.peanuts_gov\" 2>/dev/null; ");
            sh.append("    echo performance > \"$g/scaling_governor\" 2>/dev/null; ");
            sh.append("  fi; ");
            sh.append("done; ");
        }
        if (spawnWatchdog && (gpu || cpu)) {
            sh.append("( while kill -0 ").append(pid).append(" 2>/dev/null; do sleep 2; done; ")
              .append(restoreScript()).append(" ) >/dev/null 2>&1 & ");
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
                    os.flush();
                }
                p.waitFor();
            } catch (Exception e) {
                Log.w(TAG, "su exec err: " + e.getMessage());
            }
        }, "peanuts-su");
        t.setDaemon(true);
        t.start();
    }
}
