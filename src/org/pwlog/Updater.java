package org.pwlog;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * In-app update from the public GitHub repo: reads the latest release, compares versions,
 * downloads the .apk asset and hands it to PackageInstaller (Android always asks the user to confirm).
 */
final class Updater {
    static final String REPO = BuildConfig.REPO; // "owner/name"
    static final String LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";

    static final class Release {
        String version;   // e.g. "0.2"
        String apkUrl;
        String notes;
    }

    /** Network call: run off the UI thread. Returns null if nothing newer or on error. */
    static Release checkNewer(Context c) throws Exception {
        JSONObject j = new JSONObject(get(LATEST));
        String tag = j.optString("tag_name", "");
        String ver = tag.startsWith("v") ? tag.substring(1) : tag;
        if (compare(ver, currentVersion(c)) <= 0) return null;
        JSONArray assets = j.optJSONArray("assets");
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            if (a.optString("name").endsWith(".apk")) {
                Release r = new Release();
                r.version = ver;
                r.apkUrl = a.getString("browser_download_url");
                r.notes = j.optString("body", "");
                return r;
            }
        }
        return null;
    }

    static String currentVersion(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return p.versionName;
        } catch (Exception e) { return "0"; }
    }

    /** -1, 0, 1 for dotted numeric versions ("0.10" > "0.9"). */
    static int compare(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    private static int num(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); } catch (Exception e) { return 0; }
    }

    /** True if the user still has to allow "install unknown apps" for this app. */
    static boolean needsInstallPermission(Context c) {
        return !c.getPackageManager().canRequestPackageInstalls();
    }

    static void openInstallPermission(Activity a) {
        a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
    }

    /** Network + install session: run off the UI thread. Android then shows its own confirmation dialog. */
    static void downloadAndInstall(Context c, Release r) throws Exception {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        sp.setAppPackageName(c.getPackageName());
        int id = pi.createSession(sp);
        PackageInstaller.Session s = pi.openSession(id);
        try {
            HttpURLConnection h = open(r.apkUrl);
            try (InputStream in = h.getInputStream(); OutputStream out = s.openWrite("app.apk", 0, -1)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            } finally { h.disconnect(); }
            Intent i = new Intent(c, InstallReceiver.class);
            PendingIntent p = PendingIntent.getBroadcast(c, id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(p.getIntentSender());
        } catch (Exception e) {
            s.abandon();
            throw e;
        } finally {
            s.close();
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(30000);
        h.setInstanceFollowRedirects(true);
        h.setRequestProperty("User-Agent", "PWheelLog-updater");
        h.setRequestProperty("Accept", "application/vnd.github+json");
        int code = h.getResponseCode();
        if (code / 100 != 2) { h.disconnect(); throw new Exception("HTTP " + code); }
        return h;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection h = open(url);
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } finally { h.disconnect(); }
    }

    /** Receives PackageInstaller status; shows the system confirmation when the user has to approve. */
    public static class InstallReceiver extends BroadcastReceiver {
        static volatile String lastStatus = "";

        @Override public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    c.startActivity(confirm);
                }
                lastStatus = "ожидает подтверждения";
            } else if (st == PackageInstaller.STATUS_SUCCESS) {
                lastStatus = "обновлено";
            } else {
                lastStatus = "ошибка установки: " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            }
        }
    }
}
