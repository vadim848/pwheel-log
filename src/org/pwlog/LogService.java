package org.pwlog;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Environment;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Foreground service: keeps the BLE link, polls read-only commands, writes CSV to Download/PWheel. */
public class LogService extends Service {
    static final String PREFIX = "PWheel";
    static final int LOW_MV = 16000;            // 3.2 V per cell under load -> alarm
    static final String CH_RUN = "run", CH_EVT = "evt";

    // ---- state shared with the activity (read on the UI thread, written by the worker) ----
    static volatile LogService instance;
    static volatile String status = "";
    static volatile Telemetry tel = new Telemetry();
    static volatile String lastFile = "";
    static volatile String infoReply = "";
    static final List<String> events = new ArrayList<>();
    static volatile String pendingInfo;          // one-shot info command requested by the UI
    static volatile String marker = "";
    static volatile long startedAt;

    private volatile boolean quit;
    private Thread worker;
    private PowerManager.WakeLock wl;
    private OutputStream csv;
    private final ArrayDeque<String> ring = new ArrayDeque<>();
    private final SimpleDateFormat tsFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
    private String stamp;
    private int eventCount;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (worker != null) return START_STICKY;
        L.init(this);
        instance = this;
        makeChannels();
        Notification n = notif(L.t("Запуск…", "Starting…"));
        try {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } catch (RuntimeException e) { // e.g. restarted by the system without Bluetooth permission
            instance = null; stopSelf(); return START_NOT_STICKY;
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pwlog:ride");
        wl.acquire();
        tel = new Telemetry();
        synchronized (events) { events.clear(); }
        quit = false;
        worker = new Thread(this::run, "pwlog");
        worker.start();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        quit = true;
        if (worker != null) { try { worker.join(4000); } catch (InterruptedException ignored) { } }
        if (wl != null && wl.isHeld()) wl.release();
        instance = null;
        status = "";
        super.onDestroy();
    }

    static void stop(Context c) { c.stopService(new Intent(c, LogService.class)); }

    // ------------------------------------------------------------------ worker
    private void run() {
        SharedPreferences pr = getSharedPreferences("pw", MODE_PRIVATE);
        stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        csv = openDownload(this, "ride-" + stamp + ".csv");
        lastFile = "Download/PWheel/ride-" + stamp + ".csv";
        write(csv, Telemetry.CSV_HEADER + "\n");
        startedAt = SystemClock.elapsedRealtime();
        Ble ble = new Ble(this);
        String addr = pr.getString("addr", null);
        int fails = 0;
        boolean wasCharging = false;
        int prevAssist = 0, prevMs = 0;
        String prevOcc = "0000", prevCur = "0000";
        long lastLowAlarm = 0;

        while (!quit) {
            if (!ble.adapterOn()) { status = L.t("Bluetooth выключен", "Bluetooth is off"); row(false, ""); sleep(3000); continue; }
            if (addr == null || fails % 3 == 2) {
                status = L.t("поиск ", "searching ") + PREFIX + "…";
                String f = ble.find(PREFIX, addr, 20000);
                if (f != null) { addr = f; pr.edit().putString("addr", f).apply(); }
                else if (addr == null) { status = L.t("не найдено, повтор", "not found, retrying"); fails++; row(false, ""); sleep(3000); continue; }
            } else status = L.t("подключение…", "connecting…");
            if (!ble.connect(addr, 15000)) { fails++; status = L.t("нет связи (", "no link (") + fails + ")"; row(false, ""); sleep(2000); continue; }
            fails = 0;
            status = L.t("на связи", "connected");
            int misses = 0, cycle = 0;
            while (!quit && misses < 5 && ble.ready()) {
                long t0 = SystemClock.elapsedRealtime();
                String info = pendingInfo;
                if (info != null) { pendingInfo = null; infoReply = ble.ask(info).replace("\r", ""); }
                int got = tel.parse(ble.ask("set show real"));
                if (cycle % 10 == 0) got += tel.parse(ble.ask("set show battery"));
                if (cycle % 5 == 2) got += tel.parse(ble.ask("set motor state"));
                cycle++;
                if (got == 0) { misses++; status = L.t("нет ответа (", "no reply (") + misses + ")"; row(false, ""); }
                else {
                    misses = 0; status = L.t("на связи", "connected");
                    tel.derive(SystemClock.elapsedRealtime());

                    // ---- events
                    String ev = "";
                    int ms = tel.i("MState");
                    String occ = tel.s("OccFaults"), cur = tel.s("CurFaults");
                    if ((ms == 10 || ms == 11) && prevMs != ms) ev = "FAULT_state" + ms + "_occ" + occ;
                    else if (!cur.isEmpty() && !cur.equals(prevCur) && !cur.equals("0000") && !cur.equals("0")) ev = "FAULT_cur" + cur;
                    if (ev.isEmpty() && !occ.isEmpty() && !occ.equals(prevOcc) && !occ.equals("0000") && !occ.equals("0")) ev = "FAULT_occ" + occ;
                    int assist = tel.i("Assist"), speed = tel.i("Speed");
                    if (ev.isEmpty() && prevAssist != 0 && assist == 0 && speed > 8000) ev = "ASSIST_OFF_at_" + (speed / 1000) + "kmh";
                    int v = tel.i("Voltage");
                    long now = SystemClock.elapsedRealtime();
                    if (ev.isEmpty() && v > 0 && v < LOW_MV && tel.i("Power") > 30 && now - lastLowAlarm > 60000) { ev = "LOW_V_" + v + "mV"; lastLowAlarm = now; }
                    prevAssist = assist; prevMs = ms; if (!occ.isEmpty()) prevOcc = occ; if (!cur.isEmpty()) prevCur = cur;

                    // ---- charging end
                    boolean ch = tel.charging();
                    if (wasCharging && !ch && tel.last.containsKey("State")) {
                        String rec = new SimpleDateFormat("dd.MM HH:mm", Locale.US).format(new Date()) + "  " + tel.i("Voltage") + " mV";
                        pr.edit().putString("charges", (rec + "\n" + pr.getString("charges", "")).trim()).apply();
                        if (ev.isEmpty()) ev = "CHARGE_END_" + tel.i("Voltage") + "mV";
                    }
                    wasCharging = ch;

                    String line = row(true, ev);
                    if (!ev.isEmpty()) onEvent(ev, line);
                    if (cycle % 5 == 0) updateNotif();
                }
                long wait = 1000 - (SystemClock.elapsedRealtime() - t0);
                if (wait > 0) sleep(wait);
            }
            ble.close();
            if (!quit) status = L.t("связь потеряна, переподключение", "link lost, reconnecting");
        }
        ble.close();
        saveSession(pr);
        try { if (csv != null) csv.close(); } catch (IOException ignored) { }
    }

    private String row(boolean ok, String ev) {
        StringBuilder sb = new StringBuilder();
        sb.append(tsFmt.format(new Date())).append(',')
          .append(String.format(Locale.US, "%.1f", (SystemClock.elapsedRealtime() - startedAt) / 1000.0)).append(',')
          .append(ok ? 1 : 0);
        for (String c : Telemetry.COLS) sb.append(',').append(ok ? tel.s(c) : "");
        sb.append(',').append(ok ? tel.derivedCsv() : ",,,,");
        String m = marker; marker = "";
        sb.append(',').append(ev).append(',').append(m);
        String line = sb.toString();
        write(csv, line + "\n");
        synchronized (ring) { ring.addLast(line); while (ring.size() > 120) ring.removeFirst(); }
        return line;
    }

    /** Vibrate, notify, and save the last ~2 minutes before the event into a separate file. */
    private void onEvent(String ev, String line) {
        eventCount++;
        String t = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (events) { events.add(0, t + "  " + ev); if (events.size() > 30) events.remove(events.size() - 1); }
        if (ev.startsWith("CHARGE_END")) { notifyEvent(L.t("Зарядка закончилась", "Charging finished"), ev); return; }
        OutputStream o = openDownload(this, "event-" + stamp + "-" + t.replace(":", "") + "-" + ev.replaceAll("[^A-Za-z0-9_]", "") + ".csv");
        StringBuilder sb = new StringBuilder(Telemetry.CSV_HEADER).append('\n');
        synchronized (ring) { for (String r : ring) sb.append(r).append('\n'); }
        write(o, sb.toString());
        try { if (o != null) o.close(); } catch (IOException ignored) { }
        Vibrator vb = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (vb != null) vb.vibrate(VibrationEffect.createWaveform(new long[]{0, 400, 200, 400, 200, 400}, -1));
        notifyEvent(L.t("Событие: ", "Event: ") + ev, L.t("Сохранены последние 2 мин перед событием", "Last 2 min before the event saved"));
    }

    private void saveSession(SharedPreferences pr) {
        Telemetry t = tel;
        if (t.km < 0.05 && t.wh < 0.5) return;
        long min = (SystemClock.elapsedRealtime() - startedAt) / 60000;
        String rec = String.format(Locale.US, "%s  %d min  %.1f km  ~%.0f Wh  Umin %s  R≈%.0f mΩ  ev %d",
                new SimpleDateFormat("dd.MM HH:mm", Locale.US).format(new Date()), min, t.km, t.wh,
                t.minMv == Integer.MAX_VALUE ? "-" : String.format(Locale.US, "%.2f V", t.minMv / 1000.0),
                t.rEstMohm, eventCount);
        String all = (rec + "\n" + pr.getString("sessions", "")).trim();
        String[] lines = all.split("\n");
        if (lines.length > 30) all = String.join("\n", java.util.Arrays.copyOf(lines, 30));
        pr.edit().putString("sessions", all).apply();
    }

    // ------------------------------------------------------------------ helpers
    static OutputStream openDownload(Context c, String name) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PWheel");
            ContentResolver r = c.getContentResolver();
            Uri u = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            return u == null ? null : r.openOutputStream(u, "wa");
        } catch (Exception e) {
            return null;
        }
    }

    private static void write(OutputStream o, String s) {
        if (o == null) return;
        try { o.write(s.getBytes(StandardCharsets.UTF_8)); o.flush(); } catch (IOException ignored) { }
    }

    private static void sleep(long ms) { SystemClock.sleep(ms); }

    private void makeChannels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH_RUN, L.t("Запись поездки", "Ride logging"), NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(CH_EVT, L.t("События", "Events"), NotificationManager.IMPORTANCE_HIGH));
    }

    private Notification notif(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH_RUN)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(L.t("P.Wheel Log: запись", "P.Wheel Log: recording"))
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotif() {
        Telemetry t = tel;
        String txt = String.format(Locale.US, L.t("%.2f В  %d%%  %s", "%.2f V  %d%%  %s"), t.i("Voltage") / 1000.0, t.i("Percent") / 100, status);
        getSystemService(NotificationManager.class).notify(1, notif(txt));
    }

    private void notifyEvent(String title, String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CH_EVT)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(title).setContentText(text).setContentIntent(pi).setAutoCancel(true).build();
        getSystemService(NotificationManager.class).notify((int) (System.currentTimeMillis() & 0xffff) + 10, n);
    }
}
