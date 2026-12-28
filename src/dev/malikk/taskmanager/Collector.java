package dev.malikk.taskmanager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Чтение /proc, /sys и dumpsys. Без зависимостей от Android, чтобы проверять на обычной JVM.
 *
 * Внутри службы Shizuku (uid shell) видны все процессы. Внутри самого приложения
 * тот же класс отдаёт только то, что Android разрешает обычным приложениям.
 */
public class Collector {
    private final String root;
    private final long pageSize;
    private final long clockTicks;
    private final boolean privileged;

    private final Map<Integer, long[]> prevCores = new HashMap<Integer, long[]>();
    private final Map<Integer, Proc> procs = new HashMap<Integer, Proc>();
    private long prevProcNanos;
    private long thermalAt;
    private String thermalJson = "null";
    private long gpuMemAt;
    private String gpuMemJson = "null";
    private GpuPaths gpuPaths;
    private boolean localZonesUnavailable;

    private static final class Proc {
        long start;
        long ticks;
        int uid = -1;
        String name;
        boolean seen;
    }

    private static final class GpuPaths {
        String load, freq, max, model;
    }

    /**
     * @param root       префикс путей: "" на телефоне, временная папка в тестах
     * @param privileged можно ли читать список процессов и вызывать dumpsys
     */
    public Collector(String root, long pageSize, long clockTicks, boolean privileged) {
        this.root = root;
        this.pageSize = pageSize;
        this.clockTicks = clockTicks;
        this.privileged = privileged;
    }

    public synchronized String snapshot() {
        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append('{');
        int cores = countCores();
        sb.append("\"cpu\":");
        appendCpu(sb, cores);
        sb.append(",\"mem\":");
        appendMem(sb);
        sb.append(",\"gpu\":");
        appendGpu(sb);
        sb.append(",\"zones\":");
        appendZones(sb);
        if (privileged) {
            sb.append(",\"procs\":");
            appendProcs(sb, cores);
            long now = System.nanoTime();
            if (thermalAt == 0 || now - thermalAt > 3000000000L) {
                thermalJson = parseThermal(command("dumpsys", "thermalservice"));
                thermalAt = now;
            }
            if (gpuMemAt == 0 || now - gpuMemAt > 6000000000L) {
                gpuMemJson = parseGpuMem(command("dumpsys", "gpu", "--gpumem"));
                gpuMemAt = now;
            }
            sb.append(",\"thermal\":").append(thermalJson);
            sb.append(",\"gpuMem\":").append(gpuMemJson);
        }
        sb.append('}');
        return sb.toString();
    }

    // ---------------------------------------------------------------- CPU

    private int countCores() {
        int n = 0;
        while (n < 64 && new File(root + "/sys/devices/system/cpu/cpu" + n).exists()) {
            n++;
        }
        return n > 0 ? n : Runtime.getRuntime().availableProcessors();
    }

    private void appendCpu(StringBuilder sb, int cores) {
        Map<Integer, Double> load = new HashMap<Integer, Double>();
        for (String line : readLines(root + "/proc/stat")) {
            if (!line.startsWith("cpu")) continue;
            String[] p = line.trim().split("\\s+");
            if (p.length < 6) continue;
            int index = p[0].length() == 3 ? -1 : (int) parseLong(p[0].substring(3), -2);
            if (index == -2) continue;
            long total = 0;
            for (int i = 1; i < p.length && i <= 8; i++) total += parseLong(p[i], 0);
            long busy = total - parseLong(p[4], 0) - parseLong(p[5], 0);
            long[] prev = prevCores.get(index);
            if (prev != null && total > prev[1]) {
                double v = 100.0 * (busy - prev[0]) / (total - prev[1]);
                load.put(index, Math.max(0, Math.min(100, v)));
            }
            prevCores.put(index, new long[]{busy, total});
        }
        sb.append("{\"total\":").append(num(load.get(-1))).append(",\"cores\":[");
        for (int i = 0; i < cores; i++) {
            String dir = root + "/sys/devices/system/cpu/cpu" + i;
            if (i > 0) sb.append(',');
            String online = readFirst(dir + "/online");
            sb.append("{\"load\":").append(num(load.get(i)))
                    .append(",\"freq\":").append(readLong(dir + "/cpufreq/scaling_cur_freq"))
                    .append(",\"max\":").append(readLong(dir + "/cpufreq/cpuinfo_max_freq"))
                    .append(",\"online\":").append(!"0".equals(online))
                    .append('}');
        }
        sb.append("]}");
    }

    // ---------------------------------------------------------------- Память

    private void appendMem(StringBuilder sb) {
        Map<String, Long> m = new HashMap<String, Long>();
        for (String line : readLines(root + "/proc/meminfo")) {
            String[] p = line.split("[:\\s]+");
            if (p.length >= 2) m.put(p[0], parseLong(p[1], 0) * 1024);
        }
        if (!m.containsKey("MemTotal") || m.get("MemTotal") <= 0 || !m.containsKey("MemAvailable")) {
            sb.append("null");
            return;
        }
        String[][] keys = {
                {"total", "MemTotal"}, {"available", "MemAvailable"}, {"free", "MemFree"},
                {"cached", "Cached"}, {"buffers", "Buffers"},
                {"swapTotal", "SwapTotal"}, {"swapFree", "SwapFree"}};
        sb.append('{');
        for (int i = 0; i < keys.length; i++) {
            if (i > 0) sb.append(',');
            Long v = m.get(keys[i][1]);
            sb.append('"').append(keys[i][0]).append("\":").append(v == null ? 0 : v);
        }
        sb.append('}');
    }

    // ---------------------------------------------------------------- Процессы

    private void appendProcs(StringBuilder sb, int cores) {
        long now = System.nanoTime();
        double seconds = prevProcNanos == 0 ? 0 : (now - prevProcNanos) / 1e9;
        prevProcNanos = now;
        for (Proc p : procs.values()) p.seen = false;

        sb.append('[');
        boolean first = true;
        String[] entries = new File(root + "/proc").list();
        if (entries != null) {
            for (String entry : entries) {
                if (entry.isEmpty() || !Character.isDigit(entry.charAt(0))) continue;
                int pid = (int) parseLong(entry, -1);
                if (pid <= 0) continue;
                String base = root + "/proc/" + entry;
                String stat = readFirst(base + "/stat");
                if (stat == null) continue;
                // имя в скобках может само содержать пробелы и скобки
                int open = stat.indexOf('(');
                int close = stat.lastIndexOf(')');
                if (open < 0 || close < open || close + 2 >= stat.length()) continue;
                String[] f = stat.substring(close + 2).split(" ");
                if (f.length < 22) continue;
                long ticks = parseLong(f[11], 0) + parseLong(f[12], 0);
                long start = parseLong(f[19], 0);

                Proc p = procs.get(pid);
                boolean fresh = p == null || p.start != start;
                if (fresh) {
                    p = new Proc();
                    p.start = start;
                    procs.put(pid, p);
                }
                // процессы приложений сначала выглядят как zygote и переименовываются позже
                if (p.name == null || isZygoteName(p.name)) {
                    p.name = processName(base, stat.substring(open + 1, close));
                    p.uid = readUid(base);
                }
                Double cpu = null;
                if (!fresh && seconds > 0) {
                    cpu = 100.0 * (ticks - p.ticks) / clockTicks / seconds / cores;
                    cpu = Math.max(0, Math.min(100, cpu));
                }
                p.ticks = ticks;
                p.seen = true;

                if (!first) sb.append(',');
                first = false;
                // [pid, uid, ppid, имя, состояние, cpu%, rss, потоки]
                sb.append('[').append(pid).append(',').append(p.uid).append(',')
                        .append(parseLong(f[1], 0)).append(',');
                quote(sb, p.name);
                sb.append(',');
                quote(sb, f[0]);
                sb.append(',').append(num(cpu)).append(',')
                        .append(Math.max(0, parseLong(f[21], 0)) * pageSize).append(',')
                        .append(parseLong(f[17], 0)).append(']');
            }
        }
        sb.append(']');

        for (Iterator<Proc> it = procs.values().iterator(); it.hasNext(); ) {
            if (!it.next().seen) it.remove();
        }
    }

    private static boolean isZygoteName(String name) {
        return name.startsWith("zygote") || name.startsWith("usap") || name.endsWith("_zygote")
                || name.equals("<pre-initialized>");
    }

    private static String processName(String base, String comm) {
        String cmd = readWhole(base + "/cmdline");
        if (cmd != null) {
            int end = cmd.indexOf('\0');
            if (end >= 0) cmd = cmd.substring(0, end);
            cmd = cmd.trim();
            if (!cmd.isEmpty()) return cmd;
        }
        return "[" + comm + "]";
    }

    private static int readUid(String base) {
        for (String line : readLines(base + "/status")) {
            if (line.startsWith("Uid:")) {
                String[] p = line.split("\\s+");
                if (p.length > 1) return (int) parseLong(p[1], -1);
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- GPU

    private GpuPaths findGpu() {
        GpuPaths g = new GpuPaths();
        List<String> load = new ArrayList<String>();
        List<String> freq = new ArrayList<String>();
        List<String> max = new ArrayList<String>();
        List<String> model = new ArrayList<String>();

        // Samsung
        load.add("/sys/kernel/gpu/gpu_busy");
        freq.add("/sys/kernel/gpu/gpu_clock");
        max.add("/sys/kernel/gpu/gpu_max_clock");
        model.add("/sys/kernel/gpu/gpu_model");
        // Adreno (Snapdragon)
        String kgsl = "/sys/class/kgsl/kgsl-3d0";
        load.add(kgsl + "/gpu_busy_percentage");
        load.add(kgsl + "/gpubusy");
        freq.add(kgsl + "/gpuclk");
        max.add(kgsl + "/max_gpuclk");
        model.add(kgsl + "/gpu_model");
        // Xclipse (Exynos) и Mali
        load.add("/sys/class/drm/card0/device/gpu_busy_percent");
        load.add("/sys/class/drm/card1/device/gpu_busy_percent");
        load.add("/sys/class/misc/mali0/device/utilization");
        String[] devfreq = new File(root + "/sys/class/devfreq").list();
        if (devfreq != null) {
            for (String d : devfreq) {
                String n = d.toLowerCase();
                if (n.contains("gpu") || n.contains("mali") || n.contains("kgsl")) {
                    String dir = "/sys/class/devfreq/" + d;
                    load.add(dir + "/load");
                    freq.add(dir + "/cur_freq");
                    max.add(dir + "/max_freq");
                }
            }
        }
        String[] platform = new File(root + "/sys/devices/platform").list();
        if (platform != null) {
            for (String d : platform) {
                String n = d.toLowerCase();
                if (n.contains("gpu") || n.contains("mali")) {
                    load.add("/sys/devices/platform/" + d + "/gpu_busy_percent");
                    load.add("/sys/devices/platform/" + d + "/utilization");
                }
            }
        }

        g.load = firstReadable(load);
        g.freq = firstReadable(freq);
        g.max = firstReadable(max);
        g.model = firstReadable(model);
        return g;
    }

    private String firstReadable(List<String> paths) {
        for (String path : paths) {
            if (readFirst(root + path) != null) return path;
        }
        return null;
    }

    private void appendGpu(StringBuilder sb) {
        if (gpuPaths == null) gpuPaths = findGpu();
        GpuPaths g = gpuPaths;
        Double load = g.load == null ? null : parseGpuLoad(g.load, readFirst(root + g.load));
        double freq = g.freq == null ? 0 : toMhz(readLong(root + g.freq));
        double max = g.max == null ? 0 : toMhz(readLong(root + g.max));
        String model = g.model == null ? null : readFirst(root + g.model);
        sb.append("{\"load\":").append(num(load))
                .append(",\"mhz\":").append(Math.round(freq))
                .append(",\"maxMhz\":").append(Math.round(max))
                .append(",\"model\":");
        if (model == null) sb.append("null");
        else quote(sb, model);
        sb.append(",\"source\":");
        if (g.load == null) sb.append("null");
        else quote(sb, g.load);
        sb.append('}');
    }

    static Double parseGpuLoad(String path, String value) {
        if (value == null) return null;
        String[] p = value.trim().split("[\\s%@]+");
        if (p.length == 0 || p[0].isEmpty()) return null;
        double v;
        if (path.endsWith("/gpubusy")) {
            // "занято всего" в тактах
            if (p.length < 2) return null;
            long busy = parseLong(p[0], -1);
            long total = parseLong(p[1], -1);
            if (busy < 0 || total < 0) return null;
            v = total == 0 ? 0 : 100.0 * busy / total;
        } else {
            long n = parseLong(p[0], -1);
            if (n < 0) return null;
            v = n;
        }
        return v > 100 ? null : v;
    }

    /** Разные драйверы отдают Гц, кГц или МГц. */
    static double toMhz(long raw) {
        if (raw <= 0) return 0;
        if (raw >= 10000000L) return raw / 1e6;
        if (raw >= 10000L) return raw / 1e3;
        return raw;
    }

    // ---------------------------------------------------------------- Температуры

    private void appendZones(StringBuilder sb) {
        sb.append('[');
        // На некоторых прошивках SELinux закрывает каталог для обычного приложения.
        // Запоминаем отказ до перезапуска. У службы Shizuku свой экземпляр Collector.
        String[] zones = localZonesUnavailable ? null : new File(root + "/sys/class/thermal").list();
        if (!privileged && zones == null) localZonesUnavailable = true;
        boolean first = true;
        if (zones != null) {
            for (String z : zones) {
                if (!z.startsWith("thermal_zone")) continue;
                String dir = root + "/sys/class/thermal/" + z;
                String type = readFirst(dir + "/type");
                String temp = readFirst(dir + "/temp");
                if (type == null || temp == null) continue;
                double v = parseLong(temp.trim(), Long.MIN_VALUE);
                if (Math.abs(v) >= 1000) v /= 1000.0;
                if (v <= -30 || v >= 150 || v == 0) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append('[');
                quote(sb, type);
                sb.append(',').append(num(v)).append(']');
            }
        }
        sb.append(']');
    }

    private static final Pattern TEMPERATURE = Pattern.compile(
            "Temperature\\{mValue=([^,}]+), mType=(-?\\d+), mName=([^,}]+), mStatus=(\\d+)");
    private static final Pattern STATUS = Pattern.compile("Thermal Status: (\\d+)");

    /** Разбор вывода "dumpsys thermalservice": свежие значения из HAL, иначе кэш. */
    static String parseThermal(String dump) {
        if (dump == null) return "null";
        List<String> current = new ArrayList<String>();
        List<String> cached = new ArrayList<String>();
        List<String> section = null;
        for (String line : dump.split("\n")) {
            String t = line.trim();
            if (t.startsWith("Current temperatures from HAL")) {
                section = current;
            } else if (t.startsWith("Cached temperatures")) {
                section = cached;
            } else if (section != null && t.startsWith("Temperature{")) {
                Matcher m = TEMPERATURE.matcher(t);
                if (!m.find()) continue;
                double v;
                try {
                    v = Double.parseDouble(m.group(1));
                } catch (NumberFormatException e) {
                    continue;
                }
                if (Double.isNaN(v) || v <= -30 || v >= 150) continue;
                StringBuilder item = new StringBuilder("[");
                quote(item, m.group(3));
                item.append(',').append(m.group(2)).append(',').append(num(v)).append(',').append(m.group(4)).append(']');
                section.add(item.toString());
            } else {
                section = null;
            }
        }
        List<String> use = current.isEmpty() ? cached : current;
        Matcher s = STATUS.matcher(dump);
        StringBuilder sb = new StringBuilder("{\"status\":").append(s.find() ? s.group(1) : "null").append(",\"temps\":[");
        for (int i = 0; i < use.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(use.get(i));
        }
        return sb.append("]}").toString();
    }

    private static final Pattern GPU_TOTAL = Pattern.compile("Global total: (\\d+)");
    private static final Pattern GPU_PROC = Pattern.compile("Proc (\\d+) total: (\\d+)");

    /** Разбор вывода "dumpsys gpu --gpumem": память GPU по процессам. */
    static String parseGpuMem(String dump) {
        if (dump == null) return "null";
        Matcher total = GPU_TOTAL.matcher(dump);
        if (!total.find()) return "null";
        StringBuilder sb = new StringBuilder("{\"total\":").append(total.group(1)).append(",\"procs\":{");
        Matcher m = GPU_PROC.matcher(dump);
        boolean first = true;
        while (m.find()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(m.group(1)).append("\":").append(m.group(2));
        }
        return sb.append("}}").toString();
    }

    // ---------------------------------------------------------------- Утилиты

    // У старого android.jar нет Process.waitFor(timeout). Ограничиваем и чтение
    // stdout: dumpsys может зависнуть ещё до возврата из readStream.
    private static class Watchdog {
        static final Timer TIMER = new Timer("command-timeout", true);
    }

    static String command(String... args) {
        return command(5000, args);
    }

    static String command(long timeoutMs, String... args) {
        try {
            final Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
            TimerTask timeout = new TimerTask() {
                @Override public void run() { process.destroy(); }
            };
            try {
                Watchdog.TIMER.schedule(timeout, timeoutMs);
                process.getOutputStream().close();
                String out = readStream(process.getInputStream(), 512 * 1024);
                int exit = process.waitFor();
                if (!timeout.cancel() || (exit != 0 && out.trim().isEmpty())) return null;
                return out;
            } finally {
                timeout.cancel();
                process.destroy();
            }
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static String readStream(InputStream in, int limit) throws IOException {
        try {
            byte[] buf = new byte[8192];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() < limit) out.write(buf, 0, Math.min(n, limit - out.size()));
            }
            return out.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    static String readWhole(String path) {
        try {
            return readStream(new FileInputStream(path), 64 * 1024);
        } catch (IOException e) {
            return null;
        } catch (SecurityException e) {
            return null;
        }
    }

    static List<String> readLines(String path) {
        List<String> lines = new ArrayList<String>();
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(path), "UTF-8"));
            try {
                String line;
                while ((line = r.readLine()) != null) lines.add(line);
            } finally {
                r.close();
            }
        } catch (IOException ignored) {
            // нет файла или нет доступа
        } catch (SecurityException ignored) {
        }
        return lines;
    }

    static String readFirst(String path) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(path), "UTF-8"), 512)) {
            String line = r.readLine();
            return line == null ? null : line.trim();
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static long readLong(String path) {
        String s = readFirst(path);
        return s == null ? 0 : parseLong(s, 0);
    }

    static long parseLong(String s, long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static String num(Double v) {
        if (v == null || Double.isNaN(v) || Double.isInfinite(v)) return "null";
        return Double.toString(Math.round(v * 10) / 10.0);
    }

    static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20 || c == '\u2028' || c == '\u2029') sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        sb.append('"');
    }
}
