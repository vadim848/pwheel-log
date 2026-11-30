package org.pwlog;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parsed console values plus estimates derived from them (the device reports no battery current). */
final class Telemetry {
    static final String[] COLS = {"Voltage", "Percent", "Assist", "RPM", "Speed", "Power", "Torque", "KV",
            "RealVoltage", "Level", "State", "MState", "OccFaults", "CurFaults", "SpdUnrel"};
    static final String CSV_HEADER = "time,t_s,connected," + String.join(",", COLS)
            + ",rest_mV,sag_mV,r_est_mOhm,wh_est,km,event,marker";

    /** Assumed motor+controller efficiency to turn mechanical power into battery power. Estimate only. */
    static final double EFF = 0.75;

    private static final Pattern KV = Pattern.compile("(\\w+):\\s*(-?[0-9A-Fa-f]+)");
    private static final Pattern MS = Pattern.compile("Motor state:\\s*(\\d+)");
    private static final Pattern OC = Pattern.compile("Occured faults:\\s*([0-9A-Fa-f]+)");
    private static final Pattern CU = Pattern.compile("Current faults:\\s*([0-9A-Fa-f]+)");

    final Map<String, String> last = new HashMap<>();

    // derived
    int restMv;          // voltage at rest (no power for a few samples)
    int sagMv;           // rest - now, under load
    double rEstMohm;     // smoothed pack resistance estimate
    double wh;           // battery energy used (estimate)
    double km;           // distance from speed
    int minMv = Integer.MAX_VALUE;
    double maxPower;
    private int idleCount;
    private long lastT;

    int parse(String r) {
        if (r == null || r.isEmpty()) return 0;
        int n = 0;
        if (r.contains("Motor state:")) {
            Matcher m = MS.matcher(r), o = OC.matcher(r), c = CU.matcher(r);
            if (m.find()) { last.put("MState", m.group(1)); n++; }
            if (o.find()) last.put("OccFaults", o.group(1));
            if (c.find()) last.put("CurFaults", c.group(1));
            last.put("SpdUnrel", r.contains("unreliable") ? "1" : "0");
            return n;
        }
        Matcher m = KV.matcher(r);
        while (m.find()) {
            String k = m.group(1);
            for (String col : COLS) if (col.equals(k)) { last.put(k, m.group(2)); n++; break; }
        }
        return n;
    }

    int i(String k) {
        String v = last.get(k);
        if (v == null) return 0;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return 0; }
    }

    String s(String k) { String v = last.get(k); return v == null ? "" : v; }

    boolean charging() { return "01".equals(last.get("State")) || "1".equals(last.get("State")); }

    /** Update estimates after a successful poll. nowMs = elapsed realtime. */
    void derive(long nowMs) {
        int v = i("Voltage");
        int p = i("Power");
        int spd = i("Speed");
        double dt = lastT == 0 ? 0 : Math.min((nowMs - lastT) / 1000.0, 5.0);
        lastT = nowMs;
        if (v <= 0) return;
        if (p < 5 && i("RPM") == 0) {
            if (++idleCount >= 3) restMv = v;
        } else idleCount = 0;
        sagMv = (restMv > 0 && p > 30) ? Math.max(0, restMv - v) : 0;
        if (p > 80 && sagMv > 0) {
            double amps = p / EFF / (v / 1000.0);
            double r = sagMv / amps; // mV / A = mOhm
            rEstMohm = rEstMohm == 0 ? r : rEstMohm * 0.9 + r * 0.1;
        }
        if (p > 0) wh += p / EFF * dt / 3600.0;
        km += spd * dt / 3600.0 / 1000.0;
        if (p > 30) minMv = Math.min(minMv, v);
        maxPower = Math.max(maxPower, p);
    }

    String derivedCsv() {
        return String.format(Locale.US, "%d,%d,%.0f,%.2f,%.3f", restMv, sagMv, rEstMohm, wh, km);
    }
}
