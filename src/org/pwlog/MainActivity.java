package org.pwlog;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private TextView status, big, battery, motor, ride, eventsTv, info, history;
    private Button startStop;
    private final Handler h = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        L.init(this);
        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true); // Android 15+: keep content out from under the status bar
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        l.setPadding(pad, pad, pad, pad);
        sv.addView(l);
        setContentView(sv);

        status = tv(l, 14, false);
        startStop = btn(l, L.t("Старт записи", "Start logging"), v -> toggle());
        LinearLayout row = new LinearLayout(this);
        l.addView(row);
        btnIn(row, L.t("Метка", "Mark"), v -> { LogService.marker = "M"; toast(L.t("метка", "marked")); });
        btnIn(row, L.t("Пробег", "Mileage"), v -> askInfo("set show mileage"));
        btnIn(row, L.t("Рекорды", "Records"), v -> askInfo("set show record"));
        btnIn(row, L.t("Инфо", "Info"), v -> askInfo("set show info"));
        Button share = btn(l, L.t("Отправить новые логи", "Send new logs"), v -> sendLogs(false));
        share.setOnLongClickListener(v -> { sendLogs(true); return true; }); // long press: all logs again

        big = tv(l, 26, true);
        battery = section(l, L.t("Батарея", "Battery"));
        motor = section(l, L.t("Мотор", "Motor"));
        ride = section(l, L.t("Поездка", "Ride"));
        eventsTv = section(l, L.t("События", "Events"));
        history = section(l, L.t("История (зарядки и поездки)", "History (charges and rides)"));
        info = section(l, L.t("Ответ устройства", "Device reply"));
        info.setTypeface(Typeface.MONOSPACE);
        btn(l, L.t("Разрешить работу в фоне (батарея)", "Allow background work (battery)"), v -> askBatteryExemption());
        btn(l, L.t("Проверить обновления", "Check for updates"), v -> checkUpdate(true));
        btn(l, L.en ? "Язык: Русский" : "Language: English", v -> { L.set(this, !L.en); recreate(); });
        TextView note = tv(l, 12, false);
        note.setText(L.t("Версия ", "Version ") + BuildConfig.VERSION + ".\n"
                + L.t("Только чтение: приложение не меняет настройки устройства.\n", "Read-only: the app never changes device settings.\n")
                + L.t("Устройство держит одно BLE-соединение: перед запуском закройте оригинальное приложение.\n", "The device allows one BLE connection: close the original app before starting.\n")
                + L.t("Файлы: Download/PWheel. Для HyperOS: Настройки → Приложения → P.Wheel Log → Автозапуск ВКЛ, Контроль активности: Нет ограничений.", "Files: Download/PWheel. On HyperOS: Settings → Apps → P.Wheel Log → Autostart ON, Battery saver: No restrictions."));
        askPermissions();
        checkUpdate(false);
    }

    // ---------------------------------------------------------------- update from GitHub releases
    private void checkUpdate(boolean manual) {
        new Thread(() -> {
            try {
                Updater.Release r = Updater.checkNewer(this);
                runOnUiThread(() -> {
                    if (r == null) { if (manual) toast(L.t("установлена последняя версия ", "latest version installed: ") + BuildConfig.VERSION); return; }
                    new android.app.AlertDialog.Builder(this)
                            .setTitle(L.t("Доступна версия ", "Version available: ") + r.version)
                            .setMessage((r.notes.isEmpty() ? "" : r.notes + "\n\n") + L.t("Сейчас ", "Installed ") + BuildConfig.VERSION + L.t(". Обновить?", ". Update?"))
                            .setPositiveButton(L.t("Обновить", "Update"), (d, w) -> installUpdate(r))
                            .setNegativeButton(L.t("Позже", "Later"), null)
                            .show();
                });
            } catch (Exception e) {
                if (manual) runOnUiThread(() -> toast(L.t("проверка не удалась: ", "check failed: ") + e.getMessage()));
            }
        }).start();
    }

    private void installUpdate(Updater.Release r) {
        if (Updater.needsInstallPermission(this)) {
            toast(L.t("Разрешите установку из P.Wheel Log, затем нажмите «Проверить обновления»", "Allow installs from P.Wheel Log, then tap “Check for updates”"));
            Updater.openInstallPermission(this);
            return;
        }
        toast(L.t("загрузка версии ", "downloading version ") + r.version + "…");
        new Thread(() -> {
            try { Updater.downloadAndInstall(this, r); }
            catch (Exception e) { runOnUiThread(() -> toast(L.t("обновление не удалось: ", "update failed: ") + e.getMessage())); }
        }).start();
    }

    @Override protected void onResume() { super.onResume(); h.post(tick); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(tick); }

    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); h.postDelayed(this, 500); }
    };

    private void refresh() {
        boolean running = LogService.instance != null;
        startStop.setText(running ? L.t("Стоп записи", "Stop logging") : L.t("Старт записи", "Start logging"));
        String up = Updater.InstallReceiver.lastStatus;
        status.setText(L.t("Статус: ", "Status: ") + (running ? LogService.status : L.t("остановлено", "stopped")) + (running ? L.t("\nФайл: ", "\nFile: ") + LogService.lastFile : "")
                + (up.isEmpty() ? "" : L.t("\nОбновление: ", "\nUpdate: ") + up));
        Telemetry t = LogService.tel;
        int v = t.i("Voltage");
        big.setText(String.format(Locale.US, L.t("%.2f В   %d %%\n%.1f км/ч   %d Вт", "%.2f V   %d %%\n%.1f km/h   %d W"),
                v / 1000.0, t.i("Percent") / 100, t.i("Speed") / 1000.0, t.i("Power")));
        int cell = v / 5;
        battery.setText(String.format(Locale.US,
                L.t("Среднее на банку: %.3f В\nПокой: %s   Просадка: %d мВ\nСопротивление (оценка): %s\nМин. под нагрузкой: %s\nУровень: %s   Зарядка: %s", "Average per cell: %.3f V\nAt rest: %s   Sag: %d mV\nResistance (estimate): %s\nMin under load: %s\nLevel: %s   Charging: %s"),
                cell / 1000.0,
                t.restMv > 0 ? String.format(Locale.US, L.t("%.2f В", "%.2f V"), t.restMv / 1000.0) : "-",
                t.sagMv,
                t.rEstMohm > 0 ? String.format(Locale.US, L.t("%.0f мОм", "%.0f mΩ"), t.rEstMohm) : "-",
                t.minMv == Integer.MAX_VALUE ? "-" : String.format(Locale.US, L.t("%.2f В", "%.2f V"), t.minMv / 1000.0),
                t.s("Level"), t.charging() ? L.t("идёт", "yes") : L.t("нет", "no")));
        String ms = t.s("MState");
        motor.setText(String.format(Locale.US,
                L.t("Режим помощи: %s   RPM: %d   Момент: %.2f Нм\nСостояние: %s   Ошибки: было %s / сейчас %s%s", "Assist: %s   RPM: %d   Torque: %.2f Nm\nState: %s   Faults: past %s / now %s%s"),
                assistName(t.i("Assist")), t.i("RPM"), t.i("Torque") / 1000.0,
                stateName(ms), t.s("OccFaults"), t.s("CurFaults"),
                "1".equals(t.s("SpdUnrel")) ? L.t("\nДатчик скорости ненадёжен", "\nSpeed sensor unreliable") : ""));
        long sec = running ? (SystemClock.elapsedRealtime() - LogService.startedAt) / 1000 : 0;
        ride.setText(String.format(Locale.US, L.t("Время: %d:%02d   Путь: %.2f км\nЭнергия (оценка): %.1f Wh   Макс. мощность: %.0f Вт", "Time: %d:%02d   Distance: %.2f km\nEnergy (estimate): %.1f Wh   Max power: %.0f W"),
                sec / 60, sec % 60, t.km, t.wh, t.maxPower));
        List<String> ev;
        synchronized (LogService.events) { ev = new ArrayList<>(LogService.events); }
        eventsTv.setText(ev.isEmpty() ? L.t("нет", "no") : String.join("\n", ev));
        SharedPreferences pr = getSharedPreferences("pw", MODE_PRIVATE);
        history.setText(L.t("Конец зарядки (норма ~20,3–20,4 В):\n", "End of charge (normal ~20.3–20.4 V):\n") + pr.getString("charges", "—")
                + L.t("\n\nПоездки:\n", "\n\nRides:\n") + pr.getString("sessions", "—"));
        info.setText(LogService.infoReply.isEmpty() ? "—" : LogService.infoReply);
    }

    private static String assistName(int a) {
        if (a == 0) return L.t("выкл", "off");
        if (a == 5350) return "High";
        if (a == 6500) return "Boost";
        return String.valueOf(a);
    }

    private static String stateName(String s) {
        switch (s) {
            case "": return "-";
            case "0": return "IDLE";
            case "6": return "RUN";
            case "8": return "STOP";
            case "10": return "FAULT_NOW";
            case "11": return "FAULT_OVER";
            default: return s;
        }
    }

    private void toggle() {
        if (LogService.instance != null) { LogService.stop(this); return; }
        if (!permsOk()) { askPermissions(); toast(L.t("нужны разрешения Bluetooth и уведомлений", "Bluetooth and notification permissions are needed")); return; }
        startForegroundService(new Intent(this, LogService.class));
    }

    private void askInfo(String cmd) {
        if (LogService.instance == null) { toast(L.t("сначала старт записи", "start logging first")); return; }
        LogService.infoReply = L.t("запрос: ", "request: ") + cmd + " …";
        LogService.pendingInfo = cmd;
    }

    private String[] needed() {
        List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) { p.add(Manifest.permission.BLUETOOTH_SCAN); p.add(Manifest.permission.BLUETOOTH_CONNECT); }
        else p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        return p.toArray(new String[0]);
    }

    private boolean permsOk() {
        for (String p : needed()) {
            if (p.equals(Manifest.permission.POST_NOTIFICATIONS)) continue; // optional
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void askPermissions() {
        List<String> miss = new ArrayList<>();
        for (String p : needed()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) miss.add(p);
        if (!miss.isEmpty()) requestPermissions(miss.toArray(new String[0]), 1);
    }

    private void askBatteryExemption() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) { toast(L.t("уже разрешено", "already allowed")); return; }
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
        try { startActivity(i); } catch (Exception e) { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
    }

    // ---------------------------------------------------------------- tiny UI helpers
    private int dp(int x) { return (int) (x * getResources().getDisplayMetrics().density + 0.5f); }

    private TextView tv(LinearLayout parent, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(4), 0, dp(4));
        parent.addView(t);
        return t;
    }

    private TextView section(LinearLayout parent, String title) {
        TextView h = tv(parent, 13, true);
        h.setText(title);
        h.setTextColor(Color.rgb(0x1E, 0x6F, 0xD9));
        h.setPadding(0, dp(12), 0, 0);
        return tv(parent, 15, false);
    }

    private void sendLogs(boolean all) {
        int n;
        try { n = LogShare.share(this, all); }
        catch (Exception e) { toast(L.t("не удалось: ", "failed: ") + e.getMessage()); return; }
        if (n == 0) toast(L.t("новых логов нет (долгое нажатие — отправить все)", "no new logs (long press sends all)"));
    }

    private Button btn(LinearLayout parent, String text, View.OnClickListener c) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(c);
        parent.addView(b);
        return b;
    }

    private void btnIn(LinearLayout row, String text, View.OnClickListener c) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(c);
        b.setAllCaps(false);
        row.addView(b, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    }

    private void toast(String s) { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show(); }
}
