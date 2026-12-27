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

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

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
    private long bindStartedAt;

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
            if (!visible) return;
            try {
                publish();
            } catch (Throwable t) {
                Log.e(TAG, "snapshot failed", t);
            }
            background.postDelayed(this, intervalMs);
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
        web.setBackgroundColor(0xFF1C1C1C);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowContentAccess(false);
        settings.setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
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

    private void refreshNow() {
        if (background == null || !visible) return;
        background.removeCallbacks(tick);
        background.post(tick);
    }

    // ---------------------------------------------------------------- Shizuku

    private Shizuku.UserServiceArgs serviceArgs() {
        return new Shizuku.UserServiceArgs(new ComponentName(getPackageName(), ShellService.class.getName()))
                .daemon(false)
                .processNameSuffix("shell")
                .version(1);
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
        if (system == null) system = local.snapshot();
        final String js = "window.onSnapshot && window.onSnapshot({\"state\":\"" + state + "\",\"app\":"
                + appMetrics() + ",\"sys\":" + system + "})";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (visible) web.evaluateJavascript(js, null);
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

    public class Bridge {
        /** Приложение, которому принадлежит процесс, или "null". */
        @JavascriptInterface
        public String getApp(int uid, String processName) {
            PackageManager pm = getPackageManager();
            String pkg = processName;
            int colon = pkg.indexOf(':');
            if (colon > 0) pkg = pkg.substring(0, colon);

            String[] ofUid = pm.getPackagesForUid(uid);
            String chosen = null;
            if (ofUid == null || ofUid.length == 0) {
                // изолированные процессы (вкладки браузера, WebView): свой uid, пакет виден по имени
                if (uid % 100000 >= 90000 && isInstalled(pkg)) chosen = pkg;
            } else {
                for (String candidate : ofUid) {
                    if (candidate.equals(pkg)) chosen = candidate;
                }
                // процесс с нестандартным именем: для обычных приложений uid однозначен
                if (chosen == null && uid % 100000 >= 10000) chosen = ofUid[0];
            }
            if (chosen == null) return "null";

            try {
                ApplicationInfo info = pm.getApplicationInfo(chosen, 0);
                JSONObject o = new JSONObject();
                o.put("pkg", chosen);
                o.put("label", String.valueOf(pm.getApplicationLabel(info)));
                o.put("system", (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
                o.put("launch", pm.getLaunchIntentForPackage(chosen) != null);
                o.put("critical", ShellService.CRITICAL.contains(chosen)
                        || chosen.equals(defaultKeyboard()) || chosen.equals(defaultLauncher()));
                return o.toString();
            } catch (PackageManager.NameNotFoundException e) {
                return "null";
            } catch (JSONException e) {
                return "null";
            }
        }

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
            if (!value) refreshNow();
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

        /** @return пустая строка при успехе, иначе текст ошибки */
        @JavascriptInterface
        public String forceStop(String pkg) {
            if (pkg.equals(defaultKeyboard()) || pkg.equals(defaultLauncher())) {
                return "Это ваша клавиатура или главный экран, останавливать их не стоит";
            }
            String result = callShell(ShellService.TX_FORCE_STOP, pkg);
            refreshNow();
            return result == null ? "Нет связи со службой Shizuku" : result;
        }

        @JavascriptInterface
        public String details(int pid) {
            String result = callShell(ShellService.TX_DETAILS, pid);
            return result == null ? "Нет связи со службой Shizuku" : result;
        }
    }
}
