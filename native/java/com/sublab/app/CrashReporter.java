package com.sublab.app;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import com.getcapacitor.JSObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Laporan crash SubLab. Tiga sumber:
 * 1) crash native (sinyal SIGSEGV/SIGILL/SIGABRT...) ditulis oleh sublab_crash.cpp ke native.txt,
 * 2) exception Java yang tak tertangkap ditulis ke java.txt,
 * 3) penanda run_active.txt: bila masih ada saat app dibuka lagi, proses mati tanpa jejak
 *    (mis. dimatikan sistem karena RAM habis); penyebabnya dibaca dari ApplicationExitInfo.
 * Semua disimpan lokal di filesDir/crash/reports dan tidak dikirim ke mana pun.
 */
final class CrashReporter {
    private static final int MAX_REPORTS = 12;
    private static Context app;
    private static File dir, repDir;
    private static volatile boolean enabled = true;
    private static boolean installed = false;
    private static Thread.UncaughtExceptionHandler prevHandler;

    private CrashReporter() {}

    // ---------- util ----------

    private static byte[] b(String s) { return (s == null ? "" : s).getBytes(StandardCharsets.UTF_8); }

    private static SharedPreferences prefs() { return app.getSharedPreferences("sublab_crash", Context.MODE_PRIVATE); }

    private static String ts(long ms) { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ms)); }

    private static void write(File f, String text, boolean append) {
        try (FileOutputStream o = new FileOutputStream(f, append)) { o.write(b(text)); } catch (Throwable ignored) {}
    }

    private static String read(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return "";
        }
    }

    // ---------- init ----------

    static synchronized void init(Context c) {
        if (app != null) return;
        app = c.getApplicationContext();
        dir = new File(app.getFilesDir(), "crash");
        repDir = new File(dir, "reports");
        repDir.mkdirs();
        enabled = prefs().getBoolean("enabled", true);
        if (!enabled) return;
        install();
        try { collectPrevious(); } catch (Throwable ignored) {}
    }

    private static void install() {
        if (installed) return;
        installed = true;
        try { WhisperEngine.nativeCrashInstall(b(new File(dir, "native.txt").getAbsolutePath())); } catch (Throwable ignored) {}
        prevHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                if (enabled) {
                    StringWriter sw = new StringWriter();
                    e.printStackTrace(new PrintWriter(sw));
                    write(new File(dir, "java.txt"), "THREAD=" + t.getName() + "\n" + sw, false);
                }
            } catch (Throwable ignored) {}
            if (prevHandler != null) prevHandler.uncaughtException(t, e);
            else {
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        });
    }

    static synchronized void setEnabled(boolean on) {
        if (app == null) return;
        enabled = on;
        prefs().edit().putBoolean("enabled", on).apply();
        if (on) install();
    }

    // ---------- jejak & penanda run ----------

    static void crumb(String s) {
        if (!enabled || app == null) return;
        try { WhisperEngine.nativeCrumb(b(s)); } catch (Throwable ignored) {}
    }

    /** Dipanggil saat transkripsi dimulai. `state` = parameter run (satu "kunci=nilai" per baris). */
    static void runBegin(String state) {
        if (!enabled || app == null) return;
        write(new File(dir, "run_active.txt"), state + memLine() + "\n", false);
    }

    static void runAppend(String line) {
        if (!enabled || app == null) return;
        write(new File(dir, "run_active.txt"), line + "\n", true);
    }

    /** Dipanggil bila transkripsi berakhir normal atau dengan galat yang tertangkap. */
    static void runEnd() {
        if (app == null) return;
        new File(dir, "run_active.txt").delete();
    }

    /** Galat yang tertangkap (app tidak crash) tetap dicatat agar penyebabnya bisa dilihat. */
    static void logError(String where, String msg) {
        if (!enabled || app == null) return;
        try {
            String run = read(new File(dir, "run_active.txt"));
            saveReport("GALAT TERTANGKAP (app tidak crash) di " + where, msg + "\n", "", run, "");
        } catch (Throwable ignored) {}
    }

    static String memLine() {
        try {
            ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return "ramTotalMB=" + mi.totalMem / 1048576 + " ramFreeMB=" + mi.availMem / 1048576
                    + " lowMemory=" + mi.lowMemory + " thresholdMB=" + mi.threshold / 1048576;
        } catch (Throwable e) {
            return "";
        }
    }

    // ---------- kumpulkan laporan dari proses sebelumnya ----------

    private static void collectPrevious() {
        File nat = new File(dir, "native.txt"), jv = new File(dir, "java.txt"), run = new File(dir, "run_active.txt");
        boolean hasNat = nat.exists() && nat.length() > 0;
        boolean hasJv = jv.exists() && jv.length() > 0;
        boolean hasRun = run.exists();
        if (!hasNat && !hasJv && !hasRun) return;

        String[] exit = exitInfo();  // [0]=teks, [1]="benign" bila penutupan normal
        boolean benign = "benign".equals(exit[1]);
        if (!hasNat && !hasJv && benign) {
            run.delete();
            return;
        }
        String kind;
        if (hasNat) kind = "CRASH NATIVE (sinyal)";
        else if (hasJv) kind = "CRASH JAVA (exception tak tertangkap)";
        else kind = "PROSES BERHENTI MENDADAK SAAT TRANSKRIPSI (tanpa sinyal crash: kemungkinan dimatikan sistem karena RAM habis)";
        saveReport(kind, hasNat ? read(nat) : "", hasJv ? read(jv) : "", hasRun ? read(run) : "", exit[0]);
        nat.delete();
        jv.delete();
        run.delete();
    }

    private static String reasonName(int r) {
        switch (r) {
            case 1: return "EXIT_SELF";
            case 2: return "SIGNALED";
            case 3: return "LOW_MEMORY";
            case 4: return "CRASH (Java)";
            case 5: return "CRASH_NATIVE";
            case 6: return "ANR";
            case 7: return "INITIALIZATION_FAILURE";
            case 8: return "PERMISSION_CHANGE";
            case 9: return "EXCESSIVE_RESOURCE_USAGE";
            case 10: return "USER_REQUESTED";
            case 11: return "USER_STOPPED";
            case 12: return "DEPENDENCY_DIED";
            case 13: return "OTHER";
            case 14: return "FREEZER";
            case 15: return "PACKAGE_STATE_CHANGE";
            case 16: return "PACKAGE_UPDATED";
            default: return "?" + r;
        }
    }

    private static String[] exitInfo() {
        if (Build.VERSION.SDK_INT < 30) return new String[]{"Android < 11: sistem tidak menyimpan alasan kematian proses.", "unknown"};
        try {
            ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            List<ApplicationExitInfo> l = am.getHistoricalProcessExitReasons(app.getPackageName(), 0, 4);
            long seen = prefs().getLong("exit_ts", 0);
            ApplicationExitInfo pick = null;
            for (ApplicationExitInfo i : l) {
                if (i.getTimestamp() > seen) { pick = i; break; }
            }
            if (pick == null) return new String[]{"Tidak ada catatan keluar baru dari sistem.", "unknown"};
            prefs().edit().putLong("exit_ts", pick.getTimestamp()).apply();
            int r = pick.getReason();
            StringBuilder s = new StringBuilder();
            s.append("reason=").append(reasonName(r)).append(" status=").append(pick.getStatus())
                    .append(" importance=").append(pick.getImportance())
                    .append(" pssKB=").append(pick.getPss()).append(" rssKB=").append(pick.getRss())
                    .append(" waktu=").append(ts(pick.getTimestamp()));
            if (pick.getDescription() != null) s.append("\ndescription=").append(pick.getDescription());
            boolean benign = r == 1 || r == 8 || r == 10 || r == 11 || r == 15 || r == 16;
            return new String[]{s.toString(), benign ? "benign" : "bad"};
        } catch (Throwable e) {
            return new String[]{"Gagal membaca ApplicationExitInfo: " + e, "unknown"};
        }
    }

    // ---------- info perangkat ----------

    private static String cpuName(String impl, String part) {
        if ("0x41".equals(impl)) {
            switch (part) {
                case "0xd03": return "Cortex-A53";
                case "0xd04": return "Cortex-A35";
                case "0xd05": return "Cortex-A55";
                case "0xd07": return "Cortex-A57";
                case "0xd08": return "Cortex-A72";
                case "0xd09": return "Cortex-A73";
                case "0xd0a": return "Cortex-A75";
                case "0xd0b": return "Cortex-A76";
                case "0xd0d": return "Cortex-A77";
                case "0xd41": return "Cortex-A78";
                case "0xd44": return "Cortex-X1";
                case "0xd46": return "Cortex-A510";
                case "0xd47": return "Cortex-A710";
                case "0xd48": return "Cortex-X2";
                case "0xd4d": return "Cortex-A715";
                case "0xd4e": return "Cortex-X3";
                case "0xd80": return "Cortex-A520";
                case "0xd81": return "Cortex-A720";
                case "0xd82": return "Cortex-X4";
                default: break;
            }
        }
        return "impl " + impl + " part " + part;
    }

    private static String cpuInfo() {
        StringBuilder out = new StringBuilder();
        Map<String, Integer> cores = new LinkedHashMap<>();
        String features = "", hardware = "", impl = "", part = "";
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/cpuinfo"))) {
            String l;
            while ((l = br.readLine()) != null) {
                int c = l.indexOf(':');
                if (c < 0) {
                    if (!impl.isEmpty() || !part.isEmpty()) {
                        cores.merge(cpuName(impl, part), 1, Integer::sum);
                        impl = "";
                        part = "";
                    }
                    continue;
                }
                String k = l.substring(0, c).trim(), v = l.substring(c + 1).trim();
                if (k.equals("Features") && features.isEmpty()) features = v;
                else if (k.equals("Hardware")) hardware = v;
                else if (k.equals("CPU implementer")) impl = v;
                else if (k.equals("CPU part")) part = v;
            }
            if (!impl.isEmpty() || !part.isEmpty()) cores.merge(cpuName(impl, part), 1, Integer::sum);
        } catch (Throwable e) {
            out.append("(/proc/cpuinfo tidak terbaca: ").append(e).append(")\n");
        }
        if (!hardware.isEmpty()) out.append("cpuinfo Hardware: ").append(hardware).append("\n");
        if (!cores.isEmpty()) out.append("Inti CPU: ").append(cores.toString().replace("{", "").replace("}", "")).append("\n");
        if (!features.isEmpty()) {
            out.append("Features: ").append(features).append("\n");
            java.util.List<String> f = Arrays.asList(features.split("\\s+"));
            out.append("  fp16(asimdhp)=").append(f.contains("asimdhp")).append(" fphp=").append(f.contains("fphp"))
                    .append(" dotprod=").append(f.contains("asimddp")).append(" i8mm=").append(f.contains("i8mm"))
                    .append(" bf16=").append(f.contains("bf16")).append("\n");
        }
        return out.toString();
    }

    private static String deviceInfo() {
        StringBuilder s = new StringBuilder();
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            s.append("Versi app: ").append(pi.versionName).append("\n");
        } catch (Throwable ignored) {}
        s.append("Perangkat: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        String soc = "";
        if (Build.VERSION.SDK_INT >= 31) soc = Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL;
        s.append("Chipset: ").append(soc.trim().isEmpty() ? "-" : soc).append(" | hardware=").append(Build.HARDWARE)
                .append(" board=").append(Build.BOARD).append("\n");
        s.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        s.append("ABI: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append("\n");
        s.append("Inti (availableProcessors): ").append(Runtime.getRuntime().availableProcessors()).append("\n");
        s.append("RAM sekarang: ").append(memLine()).append("\n");
        s.append(cpuInfo());
        try { s.append("Kemampuan native: ").append(WhisperEngine.nativeCpuCaps()).append("\n"); } catch (Throwable e) { s.append("Kemampuan native: tidak terbaca (").append(e).append(")\n"); }
        try { s.append("whisper.cpp: ").append(WhisperEngine.nativeInfo()).append("\n"); } catch (Throwable ignored) {}
        return s.toString();
    }

    // ---------- simpan & baca laporan ----------

    private static void saveReport(String kind, String nativeTxt, String javaTxt, String runTxt, String exitTxt) {
        long now = System.currentTimeMillis();
        StringBuilder r = new StringBuilder();
        r.append("=== SubLab laporan crash ===\n");
        r.append("Waktu laporan: ").append(ts(now)).append("\n");
        r.append("Jenis: ").append(kind).append("\n\n");
        r.append("[Perangkat]\n").append(deviceInfo()).append("\n");
        if (!runTxt.isEmpty()) r.append("[Parameter run terakhir]\n").append(runTxt.trim()).append("\n\n");
        if (!exitTxt.isEmpty()) r.append("[Catatan sistem tentang matinya proses]\n").append(exitTxt).append("\n\n");
        if (!nativeTxt.isEmpty()) r.append("[Crash native]\n").append(nativeTxt.trim()).append("\n\n");
        if (!javaTxt.isEmpty()) r.append("[Crash Java]\n").append(javaTxt.trim()).append("\n\n");
        write(new File(repDir, "r_" + now + ".txt"), r.toString(), false);
        File[] all = repDir.listFiles();
        if (all != null && all.length > MAX_REPORTS) {
            Arrays.sort(all);
            for (int i = 0; i < all.length - MAX_REPORTS; i++) all[i].delete();
        }
    }

    private static File[] reports() {
        File[] a = repDir == null ? null : repDir.listFiles();
        if (a == null) return new File[0];
        Arrays.sort(a);
        return a;
    }

    private static long stamp(File f) {
        try { return Long.parseLong(f.getName().replaceAll("[^0-9]", "")); } catch (Exception e) { return 0; }
    }

    static JSObject status() {
        JSObject o = new JSObject();
        boolean on = app != null && enabled;
        File[] a = app == null ? new File[0] : reports();
        long seen = app == null ? 0 : prefs().getLong("seen_ts", 0);
        int unseen = 0;
        for (File f : a) if (stamp(f) > seen) unseen++;
        o.put("enabled", on);
        o.put("count", a.length);
        o.put("unseen", unseen);
        return o;
    }

    /** Gabungan semua laporan (terbaru dulu). Sekaligus menandai semuanya sudah dilihat. */
    static String allText() {
        if (app == null) return "";
        File[] a = reports();
        if (a.length == 0) return "";
        StringBuilder s = new StringBuilder();
        s.append("SubLab: ").append(a.length).append(" laporan (terbaru dulu)\n\n");
        long max = 0;
        for (int i = a.length - 1; i >= 0; i--) {
            s.append("#").append(a.length - i).append("\n").append(read(a[i])).append("\n");
            max = Math.max(max, stamp(a[i]));
        }
        prefs().edit().putLong("seen_ts", max).apply();
        return s.toString();
    }

    static void clear() {
        if (app == null) return;
        for (File f : reports()) f.delete();
        new File(dir, "native.txt").delete();
        new File(dir, "java.txt").delete();
    }
}
