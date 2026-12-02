package sk.acecyklo;

import java.util.Calendar;
import java.util.Locale;

/** The list of values that can be shown in the dashboard cells. */
final class Fields {
    private Fields() {}

    static final String[] IDS = {
        "spd", "avg", "avgt", "max", "dist", "tmov", "ttot", "clock",
        "alt", "asc", "desc", "slope", "head", "acc", "sat", "bat", "rem", "wpt", "pace", "apace",
        "brt", "wifi"
    };
    static final int[] LABELS = {
        R.string.f_spd, R.string.f_avg, R.string.f_avgt, R.string.f_max, R.string.f_dist, R.string.f_tmov,
        R.string.f_ttot, R.string.f_clock, R.string.f_alt, R.string.f_asc, R.string.f_desc, R.string.f_slope,
        R.string.f_head, R.string.f_acc, R.string.f_sat, R.string.f_bat, R.string.f_rem, R.string.f_wpt,
        R.string.f_pace, R.string.f_apace, R.string.f_brt, R.string.f_wifi
    };
    static final String[] UNITS = {
        "km/h", "km/h", "km/h", "km/h", "km", "", "", "",
        "m", "m", "m", "%", "", "m", "", "%", "km", "m", "min/km", "min/km", "h", ""
    };

    static final String DEFAULT_MAP = "spd,dist|tmov,avg";
    static final String DEFAULT_FULL = "spd|dist,tmov|avg,max|asc,alt|clock,bat";
    /** walking mode has its own layout (pace instead of speed) */
    static final String DEFAULT_MAP_WALK = "pace,dist|tmov,wpt";
    static final String DEFAULT_FULL_WALK = "pace|dist,tmov|apace,clock|acc,bat";

    static int index(String id) {
        for (int i = 0; i < IDS.length; i++) if (IDS[i].equals(id)) return i;
        return 0;
    }

    static String label(String id) { return App.s(LABELS[index(id)]); }

    /** All labels in the order of IDS (for a choice list). */
    static String[] labels() {
        String[] out = new String[LABELS.length];
        for (int i = 0; i < out.length; i++) out[i] = App.s(LABELS[i]);
        return out;
    }
    static String unit(String id) { return UNITS[index(id)]; }

    /** Unit by the value (To point: m/km). */
    static String unit(String id, Tracker t) {
        if ("wpt".equals(id)) return !Float.isNaN(t.wDist) && t.wDist >= 1000 ? "km" : "m";
        return unit(id);
    }

    /** Distance to a point as text with a unit, e.g. "350 m" / "2.4 km". */
    static String dist(float m) {
        if (Float.isNaN(m)) return NA;
        if (m < 1000) return Math.round(m / (m < 100 ? 5f : 10f)) * (m < 100 ? 5 : 10) + " m";
        return (m < 10000 ? String.format(Locale.US, "%.1f", m / 1000f) : String.valueOf(Math.round(m / 1000f))) + " km";
    }

    static String dir(float brg) { return dirs()[((Math.round(brg) % 360 + 22) / 45) % 8]; }

    private static final String NA = "--";
    private static String[] dirs;

    /** Compass points N, NE, ... in the language of the phone. */
    private static String[] dirs() {
        if (dirs == null) dirs = App.s(R.string.compass_points).split(",");
        return dirs;
    }

    static String value(String id, Tracker t) {
        boolean fix = t.hasFix();
        if ("spd".equals(id)) return fix && t.speed >= 0 ? f1(t.speed * 3.6) : NA;
        if ("avg".equals(id)) {
            long ms = t.movingMs();
            return ms > 5000 ? f1(t.distance / (ms / 1000.0) * 3.6) : NA;
        }
        if ("avgt".equals(id)) {
            long ms = t.totalMs();
            return ms > 5000 ? f1(t.distance / (ms / 1000.0) * 3.6) : NA;
        }
        if ("max".equals(id)) return t.state != Tracker.IDLE || t.maxSpeed > 0 ? f1(t.maxSpeed * 3.6) : NA;
        if ("dist".equals(id)) {
            double km = t.distance / 1000.0;
            return km < 100 ? String.format(Locale.US, "%.2f", km) : f1(km);
        }
        if ("tmov".equals(id)) return time(t.movingMs());
        if ("ttot".equals(id)) return time(t.totalMs());
        if ("clock".equals(id)) {
            Calendar c = Calendar.getInstance();
            return String.format(Locale.US, "%d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
        }
        if ("alt".equals(id)) return Double.isNaN(t.alt) ? NA : String.valueOf(Math.round(t.alt));
        if ("asc".equals(id)) return String.valueOf(Math.round(t.ascent));
        if ("desc".equals(id)) return String.valueOf(Math.round(t.descent));
        if ("slope".equals(id)) {
            if (Double.isNaN(t.slope) || !t.moving) return NA;
            long s = Math.round(t.slope);
            return s > 0 ? "+" + s : String.valueOf(s);
        }
        if ("head".equals(id)) {
            if (t.bearing < 0 || !fix) return NA;
            int b = Math.round(t.bearing) % 360;
            return dirs()[((b + 22) / 45) % 8] + " " + b + "°";
        }
        if ("acc".equals(id)) return fix ? String.valueOf(Math.round(t.fix.getAccuracy())) : NA;
        if ("sat".equals(id)) return t.satUsed + "/" + t.satSeen;
        if ("bat".equals(id)) return t.battery >= 0 ? t.battery + (t.charging ? "+" : "") : NA;
        if ("rem".equals(id)) return Double.isNaN(t.remaining) ? NA : f1(t.remaining / 1000.0);
        if ("pace".equals(id)) return fix && t.moving ? pace(t.speed) : NA;
        if ("apace".equals(id)) {
            long ms = t.movingMs();
            return ms > 5000 && t.distance > 20 ? pace(t.distance / (ms / 1000.0)) : NA;
        }
        if ("brt".equals(id)) {
            long ms = t.batteryLeftMs();
            if (ms < 0) return t.charging ? "+" : NA;
            long m = ms / 60000;
            return m >= 100 * 60 ? String.valueOf(m / 60) : String.format(Locale.US, "%d:%02d", m / 60, m % 60);
        }
        if ("wifi".equals(id)) return t.wigle.enabled ? String.valueOf(t.wigle.networks) : NA;
        if ("wpt".equals(id)) {
            String d = dist(t.wDist);
            int sp = d.indexOf(' ');
            return sp > 0 ? d.substring(0, sp) : d;
        }
        return NA;
    }

    /** Pace m:ss per km from a speed in m/s (over 60 min/km = standing). */
    private static String pace(double mps) {
        if (mps <= 0.28) return NA;
        long s = Math.round(1000 / mps);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private static String f1(double v) { return String.format(Locale.US, "%.1f", v); }

    static String time(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
    }
}
