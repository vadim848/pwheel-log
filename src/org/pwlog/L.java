package org.pwlog;

import android.content.Context;

import java.util.Locale;

/** Two-language UI text (Russian / English). Choice is stored in prefs "lang"; default follows the phone language. */
final class L {
    static volatile boolean en;

    static void init(Context c) {
        String p = c.getSharedPreferences("pw", Context.MODE_PRIVATE).getString("lang", "");
        if (p.equals("en")) en = true;
        else if (p.equals("ru")) en = false;
        else en = !"ru".equals(Locale.getDefault().getLanguage());
    }

    static void set(Context c, boolean english) {
        en = english;
        c.getSharedPreferences("pw", Context.MODE_PRIVATE).edit().putString("lang", english ? "en" : "ru").apply();
    }

    static String t(String ru, String english) { return en ? english : ru; }
}
