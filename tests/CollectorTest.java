package dev.malikk.taskmanager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** Проверки разбора на обычной JVM: ./tests/run.sh */
public class CollectorTest {
    private static File root;

    public static void main(String[] args) throws Exception {
        thermal();
        gpu();
        commands();
        fakeDevice();
        // настоящий /proc этой машины: два снимка, чтобы появились проценты
        Collector real = new Collector("", 4096, 100, true);
        real.snapshot();
        Thread.sleep(1000);
        String json = real.snapshot();
        if (args.length > 0) write(new File(args[0]), json);
        System.out.println("OK");
    }

    private static void commands() {
        equal(Collector.command("echo", "ok"), "ok\n");
        equal(Collector.command("false"), null);
        long start = System.nanoTime();
        equal(Collector.command(100, "sleep", "5"), null);
        if (System.nanoTime() - start > 3000000000L) throw new AssertionError("command timeout");
    }

    private static void thermal() {
        String dump = "IsStatusOverride: false\nThermal Status: 1\nCached temperatures:\n"
                + "\tTemperature{mValue=30.5, mType=0, mName=AP, mStatus=0}\n"
                + "HAL Ready: true\nCurrent temperatures from HAL:\n"
                + "\tTemperature{mValue=41.2, mType=0, mName=AP, mStatus=0}\n"
                + "\tTemperature{mValue=NaN, mType=1, mName=GPU, mStatus=0}\n"
                + "\tTemperature{mValue=36.0, mType=3, mName=SKIN, mStatus=1}\n"
                + "Current cooling devices from HAL:\n\tCoolingDevice{mValue=0, mType=2, mName=cpu}\n";
        equal(Collector.parseThermal(dump), "{\"status\":1,\"temps\":[[\"AP\",0,41.2,0],[\"SKIN\",3,36.0,1]]}");
        // без свежих значений берём кэш
        equal(Collector.parseThermal("Thermal Status: 0\nCached temperatures:\n"
                        + "\tTemperature{mValue=30.5, mType=2, mName=BAT, mStatus=0}\nHAL Ready: false\n"),
                "{\"status\":0,\"temps\":[[\"BAT\",2,30.5,0]]}");
        equal(Collector.parseThermal(null), "null");
    }

    private static void gpu() {
        equal(Collector.parseGpuMem("Memory snapshot for GPU 0:\nGlobal total: 900\nProc 12 total: 400\nProc 34 total: 500\n"),
                "{\"total\":900,\"procs\":{\"12\":400,\"34\":500}}");
        equal(Collector.parseGpuMem("Failed to initialize GPU memory eBPF"), "null");
        equal(Collector.parseGpuLoad("/x/gpu_busy", "23 %"), 23.0);
        equal(Collector.parseGpuLoad("/x/gpubusy", "  250 1000"), 25.0);
        equal(Collector.parseGpuLoad("/x/load", "45@500000000Hz"), 45.0);
        equal(Collector.parseGpuLoad("/x/gpu_busy", "n/a"), null);
        equal(Collector.toMhz(680000000L), 680.0);
        equal(Collector.toMhz(903000L), 903.0);
        equal(Collector.toMhz(903L), 903.0);
    }

    private static void fakeDevice() throws Exception {
        root = new File(System.getProperty("java.io.tmpdir"), "fake-" + System.nanoTime());
        put("sys/kernel/gpu/gpu_busy", "37 %");
        put("sys/kernel/gpu/gpu_clock", "1095");
        Collector local = new Collector(root.getPath(), 4096, 100, false);
        contains(local.snapshot(), "\"zones\":[]");
        put("sys/class/thermal/thermal_zone0/type", "G3D");
        put("sys/class/thermal/thermal_zone0/temp", "47500");
        // В базовом режиме не опрашиваем недоступный каталог повторно.
        // Привилегированный сборщик ниже всё равно увидит датчик G3D.
        contains(local.snapshot(), "\"zones\":[]");
        contains(new Collector(root.getPath(), 4096, 100, false).snapshot(), "[\"G3D\",47.5]");
        put("sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq", "1950000");
        put("sys/devices/system/cpu/cpu1/online", "0");
        put("proc/meminfo", "MemTotal: 1000 kB\nMemAvailable: 400 kB\n");
        put("proc/stat", "cpu 100 0 100 800 0 0 0 0\ncpu0 100 0 100 800 0 0 0 0\n");
        put("proc/77/stat", stat(1000));
        put("proc/77/cmdline", "com.example.game\0--flag\0");
        put("proc/77/status", "Name:\tx\nUid:\t10123\t10123\t10123\t10123\n");

        Collector c = new Collector(root.getPath(), 4096, 100, true);
        String first = c.snapshot();
        contains(first, "\"total\":null");
        contains(first, "[77,10123,1,\"com.example.game\",\"S\",null,8192,5]");

        put("proc/stat", "cpu 200 0 200 1000 0 0 0 0\ncpu0 200 0 200 1000 0 0 0 0\n");
        put("proc/77/stat", stat(1050));
        Thread.sleep(500);
        String second = c.snapshot();
        contains(second, "\"total\":50.0");
        contains(second, "{\"load\":50.0,\"freq\":1950000,\"max\":0,\"online\":true},{\"load\":null,\"freq\":0,\"max\":0,\"online\":false}");
        contains(second, "\"gpu\":{\"load\":37.0,\"mhz\":1095,");
        contains(second, "\"zones\":[[\"G3D\",47.5]]");
        // 50 тиков = 0,5 с одного ядра из двух за ~0,5 с: около 50% всего процессора
        double cpu = Double.parseDouble(second.split("\"S\",")[1].split(",")[0]);
        if (cpu < 35 || cpu > 51) throw new AssertionError("process cpu " + cpu);

        // PID переиспользован: нельзя приписывать новому процессу нагрузку старого.
        put("proc/77/stat", stat(3000).replace("999 123456", "1001 123456"));
        put("proc/77/cmdline", "com.other\0");
        put("proc/meminfo", "MemTotal: 1000 kB\n");
        String third = c.snapshot();
        contains(third, "[77,10123,1,\"com.other\",\"S\",null,8192,5]");
        contains(third, "\"mem\":null");
    }

    /** Строка /proc/pid/stat с именем, в котором есть пробел и скобки. */
    private static String stat(long utime) {
        return "77 (my (odd) name) S 1 77 0 0 -1 0 0 0 0 0 " + utime + " 0 0 0 20 0 5 0 999 123456 2 0 0";
    }

    private static void put(String path, String text) throws IOException {
        File f = new File(root, path);
        f.getParentFile().mkdirs();
        write(f, text);
    }

    private static void write(File f, String text) throws IOException {
        FileOutputStream out = new FileOutputStream(f);
        out.write(text.getBytes("UTF-8"));
        out.close();
    }

    private static void equal(Object actual, Object expected) {
        if (actual == null ? expected != null : !actual.equals(expected)) {
            throw new AssertionError("expected " + expected + " but got " + actual);
        }
    }

    private static void contains(String text, String part) {
        if (!text.contains(part)) throw new AssertionError("missing " + part + " in " + text);
    }
}
