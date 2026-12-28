package dev.malikk.taskmanager;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.TrafficStats;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;

import rikka.shizuku.Shizuku;

/** Показывает интерфейс из assets/index.html и раз в интервал передаёт ему свежие метрики. */
public class MainActivity extends Activity {
    private static final String TAG = "TaskManager";
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final int PERMISSION_REQUEST = 1;

    private WebView web;
    private HandlerThread thread;
    private Handler background;
    private Collector local;
    private volatile IBinder shell;
    private volatile int intervalMs = 2000;
    private volatile boolean paused;
    private volatile boolean visible;
    private volatile long bindStartedAt;
    private volatile boolean destroyed;
    private Map<String, JSONObject> apps = new HashMap<String, JSONObject>();

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (binder != null && binder.pingBinder()) {
                shell = binder;
                refreshNow();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shell = null;
            bindStartedAt = 0;
        }
    };

    private final Shizuku.OnBinderReceivedListener onBinder = new Shizuku.OnBinderReceivedListener() {
        @Override
        public void onBinderReceived() {
            refreshNow();
        }
    };

    private final Shizuku.OnBinderDeadListener onBinderDead = new Shizuku.OnBinderDeadListener() {
        @Override
        public void onBinderDead() {
            shell = null;
            bindStartedAt = 0;
            refreshNow();
        }
    };

    private final Shizuku.OnRequestPermissionResultListener onPermission = new Shizuku.OnRequestPermissionResultListener() {
        @Override
        public void onRequestPermissionResult(int requestCode, int grantResult) {
            refreshNow();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!visible || paused) return;
            try {
                publish();
            } catch (Throwable t) {
                Log.e(TAG, "snapshot failed", t);
            }
            if (visible && !paused) background.postDelayed(this, intervalMs);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        local = new Collector("", Os.sysconf(OsConstants._SC_PAGESIZE), Os.sysconf(OsConstants._SC_CLK_TCK), false);
        thread = new HandlerThread("metrics");
        thread.start();
        background = new Handler(thread.getLooper());

        web = new WebView(this);
        web.setBackgroundColor(0xFF101419);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowContentAccess(false);
        settings.setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                refreshNow();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return true; // интерфейс локальный, переходить никуда не нужно
            }
        });
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        Shizuku.addBinderReceivedListenerSticky(onBinder);
        Shizuku.addBinderDeadListener(onBinderDead);
        Shizuku.addRequestPermissionResultListener(onPermission);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        web.onResume();
        refreshNow();
    }

    @Override
    protected void onPause() {
        visible = false; // в фоне ничего не опрашиваем, чтобы не тратить батарею
        background.removeCallbacks(tick);
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        Shizuku.removeBinderReceivedListener(onBinder);
        Shizuku.removeBinderDeadListener(onBinderDead);
        Shizuku.removeRequestPermissionResultListener(onPermission);
        if (shell != null) {
            try {
                Shizuku.unbindUserService(serviceArgs(), connection, true);
            } catch (Throwable t) {
                Log.w(TAG, "unbind failed", t);
            }
        }
        thread.quit();
        web.destroy();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("!!(window.onBack && window.onBack())", new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String handled) {
                if (!"true".equals(handled)) finish();
            }
        });
    }

    // Только поток metrics планирует следующий снимок. Если запрос пришёл
    // во время publish(), удаляем отложенный tick уже ПОСЛЕ его завершения.
    private final Runnable reschedule = new Runnable() {
        @Override public void run() {
            background.removeCallbacks(tick);
            if (visible && !paused) background.post(tick);
        }
    };

    private void refreshNow() {
        if (background == null || destroyed) return;
        background.removeCallbacks(reschedule);
        background.post(reschedule);
    }

    // ---------------------------------------------------------------- Shizuku

    private Shizuku.UserServiceArgs serviceArgs() {
        return new Shizuku.UserServiceArgs(new ComponentName(getPackageName(), ShellService.class.getName()))
                .daemon(false)
                .processNameSuffix("shell")
                .version(2);
    }

    private String shizukuState() {
        try {
            if (!Shizuku.pingBinder()) {
                return isInstalled(SHIZUKU_PACKAGE) ? "stopped" : "absent";
            }
            if (Shizuku.isPreV11()) return "old";
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) return "permission";
            if (shell != null && shell.pingBinder()) return "ready";
            long now = SystemClock.elapsedRealtime();
            if (bindStartedAt == 0 || now - bindStartedAt > 8000) {
                bindStartedAt = now;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Shizuku.bindUserService(serviceArgs(), connection);
                        } catch (Throwable t) {
                            Log.e(TAG, "bind failed", t);
                        }
                    }
                });
            }
            return "connecting";
        } catch (Throwable t) {
            Log.e(TAG, "Shizuku state", t);
            return "stopped";
        }
    }

    private boolean isInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Вызов службы: arg это String, Integer или null. */
    private String callShell(int code, Object arg) {
        IBinder binder = shell;
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            if (arg instanceof String) data.writeString((String) arg);
            if (arg instanceof Integer) data.writeInt((Integer) arg);
            binder.transact(code, data, reply, 0);
            return reply.readString();
        } catch (Exception e) {
            Log.e(TAG, "shell call " + code, e);
            if (!binder.pingBinder()) {
                shell = null;
                bindStartedAt = 0;
            }
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // ---------------------------------------------------------------- Метрики

    private void publish() throws JSONException {
        if (paused) return;
        String state = shizukuState();
        String system = "ready".equals(state) ? callShell(ShellService.TX_SNAPSHOT, null) : null;
        if (system == null) {
            if ("ready".equals(state)) state = "failed";
            system = local.snapshot();
        }
        JSONObject labels = resolveApps(system);
        final String js = "window.onSnapshot && window.onSnapshot({\"state\":\"" + state + "\",\"app\":"
                + appMetrics() + ",\"apps\":" + labels + ",\"sys\":" + system + "})";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (visible && !paused && !destroyed) web.evaluateJavascript(js, null);
            }
        });
    }

    /** То, что доступно любому приложению без особых прав. */
    private JSONObject appMetrics() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("time", SystemClock.elapsedRealtime());
        o.put("uptime", SystemClock.elapsedRealtime());
        o.put("awake", SystemClock.uptimeMillis());

        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ((ActivityManager) getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(memory);
        o.put("ramTotal", memory.totalMem);
        o.put("ramAvailable", memory.availMem);

        Intent battery = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) {
            int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
            o.put("batteryLevel", 100 * battery.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) / Math.max(1, scale));
            o.put("batteryTemp", battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
            o.put("batteryMv", battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0));
            o.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
        }
        BatteryManager manager = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
        int current = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        if (current != Integer.MIN_VALUE) {
            // по документации микроамперы, но Samsung отдаёт миллиамперы
            double ma = Math.abs((double) current) > 30000 ? current / 1000.0 : current;
            o.put("batteryMa", ma);
        }

        // методы API 29 и 30: компилируемся с более старым android.jar, поэтому через reflection
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        try {
            o.put("thermalStatus", PowerManager.class.getMethod("getCurrentThermalStatus").invoke(power));
            float headroom = (Float) PowerManager.class.getMethod("getThermalHeadroom", int.class).invoke(power, 10);
            if (!Float.isNaN(headroom)) o.put("headroom", headroom);
        } catch (Exception ignored) {
            // старый Android
        }

        o.put("rx", TrafficStats.getTotalRxBytes());
        o.put("tx", TrafficStats.getTotalTxBytes());

        StatFs disk = new StatFs(Environment.getDataDirectory().getPath());
        o.put("diskTotal", disk.getTotalBytes());
        o.put("diskFree", disk.getAvailableBytes());
        return o;
    }

    // ---------------------------------------------------------------- Мост в JavaScript

    private String defaultKeyboard() {
        String id = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        if (id == null) return "";
        int slash = id.indexOf('/');
        return slash > 0 ? id.substring(0, slash) : id;
    }

    private String defaultLauncher() {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo info = getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return info == null || info.activityInfo == null ? "" : info.activityInfo.packageName;
    }

    /** Разрешаем имена на потоке метрик, без синхронных обращений из каждой строки WebView.
     * Кэш живёт, пока процесс виден в соседних снимках. */
    private JSONObject resolveApps(String system) throws JSONException {
        JSONObject labels = new JSONObject();
        JSONArray procs = new JSONObject(system).optJSONArray("procs");
        if (procs == null) {
            apps.clear();
            return labels;
        }
        Map<String, JSONObject> current = new HashMap<String, JSONObject>();
        String keyboard = defaultKeyboard(), launcher = defaultLauncher();
        for (int i = 0; i < procs.length(); i++) {
            JSONArray proc = procs.getJSONArray(i);
            int uid = proc.getInt(1);
            // Не связываем процессы другого профиля с приложениями этого пользователя.
            if (uid < 1000 || uid / 100000 != android.os.Process.myUid() / 100000) continue;
            String name = proc.getString(3);
            int colon = name.indexOf(':');
            if (colon > 0) name = name.substring(0, colon);
            if (uid % 100000 < 10000 && !name.contains(".")) continue;
            String key = uid + "|" + name;
            if (current.containsKey(key)) continue;
            JSONObject app;
            try {
                app = apps.containsKey(key) ? apps.get(key) : findApp(uid, name);
            } catch (RuntimeException e) {
                // Ошибка чтения одного пакета не должна прерывать весь снимок.
                Log.w(TAG, "application lookup failed", e);
                continue;
            }
            current.put(key, app);
            if (app != null) {
                String pkg = app.getString("pkg");
                app.put("critical", ShellService.CRITICAL.contains(pkg)
                        || pkg.equals(keyboard) || pkg.equals(launcher));
                labels.put(key, app);
            }
        }
        apps = current;
        return labels;
    }

    private JSONObject findApp(int uid, String name) throws JSONException {
        PackageManager pm = getPackageManager();
        String[] packages = pm.getPackagesForUid(uid);
        String chosen = null;
        if (packages == null || packages.length == 0) {
            if (uid % 100000 >= 90000 && isInstalled(name)) chosen = name;
        } else {
            for (String candidate : packages) {
                if (candidate.equals(name)) chosen = candidate;
            }
            // При общем UID нельзя выбирать произвольный пакет для остановки.
            if (chosen == null && packages.length == 1 && uid % 100000 >= 10000) chosen = packages[0];
        }
        if (chosen == null) return null;
        try {
            ApplicationInfo info = pm.getApplicationInfo(chosen, 0);
            JSONObject o = new JSONObject();
            o.put("pkg", chosen);
            o.put("label", String.valueOf(pm.getApplicationLabel(info)));
            o.put("system", (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
            o.put("launch", pm.getLaunchIntentForPackage(chosen) != null);
            return o;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    /** Ответ привязан к запросу: закрытое окно не должно перезаписать следующее. */
    private void request(final int id, final int code, final Object arg) {
        background.post(new Runnable() {
            @Override public void run() {
                if (destroyed) return;
                String result = null;
                try {
                    if (code == ShellService.TX_FORCE_STOP &&
                            (arg.equals(defaultKeyboard()) || arg.equals(defaultLauncher()))) {
                        result = "Нельзя останавливать клавиатуру или главный экран";
                    } else if ("ready".equals(shizukuState())) {
                        result = callShell(code, arg);
                    }
                } catch (RuntimeException e) {
                    Log.e(TAG, "request failed", e);
                }
                final StringBuilder js = new StringBuilder("window.onAction && window.onAction(");
                js.append(id).append(',');
                Collector.quote(js, result == null ? "Нет связи со службой Shizuku" : result);
                js.append(')');
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (!destroyed) web.evaluateJavascript(js.toString(), null);
                    }
                });
                if (code == ShellService.TX_FORCE_STOP) refreshNow();
            }
        });
    }

    public class Bridge {
        @JavascriptInterface
        public String getIcon(String pkg) {
            try {
                Drawable icon = getPackageManager().getApplicationIcon(pkg);
                Bitmap bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
                icon.setBounds(0, 0, 96, 96);
                icon.draw(new Canvas(bitmap));
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
                bitmap.recycle();
                return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String deviceInfo() {
            try {
                JSONObject o = new JSONObject();
                o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                o.put("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
                o.put("hardware", Build.HARDWARE);
                try {
                    o.put("soc", String.valueOf(Build.class.getField("SOC_MODEL").get(null)));
                } catch (Exception ignored) {
                    // API < 31
                }
                return o.toString();
            } catch (JSONException e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void setInterval(int ms) {
            intervalMs = Math.max(1000, Math.min(10000, ms));
            refreshNow();
        }

        @JavascriptInterface
        public void setPaused(boolean value) {
            paused = value;
            refreshNow();
        }

        @JavascriptInterface
        public void requestPermission() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (Shizuku.shouldShowRequestPermissionRationale()) {
                            openShizuku(); // ранее отклонено: разрешение выдаётся внутри Shizuku
                        } else {
                            Shizuku.requestPermission(PERMISSION_REQUEST);
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "permission", t);
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean openShizuku() {
            Intent intent = getPackageManager().getLaunchIntentForPackage(SHIZUKU_PACKAGE);
            if (intent == null) return false;
            startActivity(intent);
            return true;
        }

        @JavascriptInterface
        public void openAppSettings(String pkg) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)));
        }

        @JavascriptInterface
        public void forceStop(int id, String pkg) {
            request(id, ShellService.TX_FORCE_STOP, pkg);
        }

        @JavascriptInterface
        public void details(int id, int pid) {
            request(id, ShellService.TX_DETAILS, pid);
        }
    }
}
