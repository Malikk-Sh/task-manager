package dev.malikk.taskmanager;

import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import android.system.Os;
import android.system.OsConstants;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Служба, которую Shizuku запускает в отдельном процессе с правами adb (uid shell).
 * Умеет только три вещи: отдать снимок метрик, остановить приложение и показать память процесса.
 */
public class ShellService extends Binder {
    static final int TX_SNAPSHOT = FIRST_CALL_TRANSACTION + 1;
    static final int TX_FORCE_STOP = FIRST_CALL_TRANSACTION + 2;
    static final int TX_DETAILS = FIRST_CALL_TRANSACTION + 3;
    /** Код, которым Shizuku просит службу завершиться. */
    private static final int TX_DESTROY = 16777115;

    /** Остановка этих пакетов ломает телефон или сам диспетчер. */
    static final Set<String> CRITICAL = new HashSet<String>(Arrays.asList(
            "android",
            "com.android.systemui",
            "com.android.shell",
            "com.android.phone",
            "com.android.providers.settings",
            "com.android.server.telecom",
            "com.samsung.android.incallui",
            "com.sec.android.app.launcher",
            "moe.shizuku.privileged.api",
            "dev.malikk.taskmanager",
            "dev.malikk.taskmanager.preview"));

    private final Collector collector = new Collector("",
            Os.sysconf(OsConstants._SC_PAGESIZE), Os.sysconf(OsConstants._SC_CLK_TCK), true);

    public ShellService() {
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == TX_DESTROY) {
            System.exit(0);
            return true;
        }
        if (code == TX_SNAPSHOT) {
            reply.writeString(collector.snapshot());
            return true;
        }
        if (code == TX_FORCE_STOP) {
            reply.writeString(forceStop(data.readString()));
            return true;
        }
        if (code == TX_DETAILS) {
            int pid = data.readInt();
            if (pid <= 0) {
                reply.writeString("Некорректный PID");
                return true;
            }
            String out = Collector.command("dumpsys", "meminfo", Integer.toString(pid));
            if (out == null) out = "Не удалось получить данные о памяти. Повторите запрос.";
            reply.writeString(out.length() > 20000 ? out.substring(0, 20000) : out);
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    /** @return пустая строка при успехе, иначе текст ошибки */
    private String forceStop(String pkg) {
        if (pkg == null || !pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) return "Некорректное имя пакета";
        if (CRITICAL.contains(pkg)) return "Это критичный системный компонент, останавливать его нельзя";
        // Не затрагиваем другие профили с тем же пакетом.
        String user = Integer.toString(Binder.getCallingUid() / 100000);
        String out = Collector.command("am", "force-stop", "--user", user, pkg);
        if (out == null) return "Не удалось подтвердить остановку приложения";
        return out.trim();
    }
}
