package org.pwlog;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** Shares this app's CSV logs from Download/PWheel via the Android share sheet (e.g. to a Google Drive folder). */
final class LogShare {
    private static final String KEY = "sent";

    /**
     * @param all false: only files not shared before; true: every log.
     * @return number of files offered, 0 if nothing to send.
     */
    static int share(Activity a, boolean all) {
        SharedPreferences pr = a.getSharedPreferences("pw", Activity.MODE_PRIVATE);
        Set<String> sent = new HashSet<>(pr.getStringSet(KEY, new HashSet<String>()));
        String current = LogService.instance != null ? LogService.lastFile : "";
        ArrayList<Uri> uris = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        Uri base = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String[] cols = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME};
        String sel = MediaStore.MediaColumns.RELATIVE_PATH + "=?";
        String[] args = {Environment.DIRECTORY_DOWNLOADS + "/PWheel/"};
        try (Cursor c = a.getContentResolver().query(base, cols, sel, args, MediaStore.MediaColumns.DISPLAY_NAME)) {
            if (c != null) {
                while (c.moveToNext()) {
                    String name = c.getString(1);
                    if (name == null || !name.endsWith(".csv")) continue;
                    if (!current.isEmpty() && current.endsWith("/" + name)) continue; // still being written
                    if (!all && sent.contains(name)) continue;
                    uris.add(ContentUris.withAppendedId(base, c.getLong(0)));
                    names.add(name);
                }
            }
        }
        if (uris.isEmpty()) return 0;

        Intent i = new Intent(Intent.ACTION_SEND_MULTIPLE);
        i.setType("text/csv");
        i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        i.putExtra(Intent.EXTRA_SUBJECT, "P.Wheel logs (" + uris.size() + ")");
        ClipData clip = ClipData.newRawUri(names.get(0), uris.get(0));
        for (int k = 1; k < uris.size(); k++) clip.addItem(new ClipData.Item(uris.get(k)));
        i.setClipData(clip);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        a.startActivity(Intent.createChooser(i, L.t("Отправить логи", "Send logs")));

        // the share sheet does not report success, so remember them as sent now ("send all" re-sends everything)
        sent.addAll(names);
        pr.edit().putStringSet(KEY, sent).apply();
        return uris.size();
    }
}
