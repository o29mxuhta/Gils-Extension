package il.kavext.leaveearly;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationManager;
import android.view.View;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;
import kav.kavapp.api.KavUi;

// "Leave early" (צא מוקדם): under a stop's line alerts, a switch that tells the rider when to leave to catch the next
// departure from that stop, by the minutes it takes to walk there. Written from scratch as an extension, from the idea
// of Kav pull request 123 (leave now by walking time), with none of that pull request's code. One alarm per stop (Kav's
// own alarm, which wakes Kav with it closed too); when it rings the extension asks Kav for the stop's departures as its
// board shows them (live time when there is one), and sends one notification a few minutes' walk plus a minute before
// the next one. A live time that moves the departure moves the alarm. Each departure notifies once.
public class LeaveEarly implements KavExtension {
    static final String PREFS = "leave_early";
    static final String CHANNEL = "leave-early";
    static final TimeZone IL = TimeZone.getTimeZone("Asia/Jerusalem");
    static final long MARGIN_MS = 60_000L;          // leave a minute before the walk needs; "extra" adds the rider's own minutes on top
    static final long RECHECK_MS = 10 * 60_000L;    // look again at least this often, so a live time that moved is followed

    private Kav kav;

    @Override public void start(final Kav k) {
        kav = k;
        kav.onAlarm(id -> ring(id));
        kav.onSettings(changed -> new Thread(() -> { for (JSONObject a : all()) if (a.optBoolean("on")) schedule(a.optString("stop")); }).start());
        kav.part("stop.alerts", "after", (Context c, String about) -> view(c, about));
        // Alarms don't survive a restart of the phone: set them again each time Kav starts.
        new Thread(() -> { for (JSONObject a : all()) if (a.optBoolean("on")) schedule(a.optString("stop")); }).start();
        kav.log("Leave early ready");
    }

    // ---- storage: one JSON object per stop, in a JSON array under "alerts"; notified departures under "done" ----

    private SharedPreferences prefs() { return kav.context().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    private synchronized List<JSONObject> all() {
        List<JSONObject> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs().getString("alerts", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getJSONObject(i));
        } catch (Exception e) { kav.log("alerts unreadable: " + e); }
        return out;
    }

    private synchronized JSONObject find(String stop) {
        for (JSONObject a : all()) if (stop.equals(a.optString("stop"))) return a;
        return null;
    }

    private synchronized void save(JSONObject alert) {
        try {
            JSONArray next = new JSONArray();
            boolean put = false;
            for (JSONObject a : all()) {
                if (alert.optString("stop").equals(a.optString("stop"))) { next.put(alert); put = true; } else next.put(a);
            }
            if (!put) next.put(alert);
            prefs().edit().putString("alerts", next.toString()).apply();
        } catch (Exception e) { kav.log("could not save: " + e); }
    }

    private synchronized boolean notified(String key) {
        return prefs().getString("done", "").contains("|" + key + "|");
    }

    private synchronized void markNotified(String key) {
        String d = prefs().getString("done", "") + "|" + key + "|";
        String[] parts = d.split("\\|\\|");
        if (parts.length > 60) {
            StringBuilder sb = new StringBuilder();
            for (int i = parts.length - 40; i < parts.length; i++) sb.append("|").append(parts[i].replace("|", "")).append("|");
            d = sb.toString();
        }
        prefs().edit().putString("done", d).apply();
    }

    private static JSONObject fresh(String stop, String name) throws Exception {
        return new JSONObject().put("stop", stop).put("name", name).put("on", false).put("walk", 8).put("measured", false)
            .put("lines", "").put("days", 127).put("from", 0).put("to", 1439);
    }

    // The rider's own extra minutes, one setting for every stop, on the extension's page in Settings > Extensions.
    private int extra() {
        try { return (int) Math.round(new JSONObject(kav.settings()).optDouble("extra", 0)); } catch (Exception e) { return 0; }
    }

    // When the notification should fire for departure n: its time minus the walk, the minute's margin and the rider's own extra minutes.
    private static long fireAt(JSONObject a, JSONObject n, int extra) {
        return n.optLong("at") - a.optInt("walk") * 60_000L - MARGIN_MS - extra * 60_000L;
    }

    // ---- the view under a stop's line alerts ----

    private boolean he() { String l = kav.locale(); return l != null && l.startsWith("he"); }
    private String t(String en, String heb) { return he() ? heb : en; }

    private View view(final Context c, String about) {
        try {
            JSONObject o = new JSONObject(about);
            String stop = o.optString("stop"), name = o.optString("name");
            if (stop.isEmpty()) return null;
            LinearLayout box = new LinearLayout(c);
            box.setOrientation(LinearLayout.VERTICAL);
            render(c, box, stop, name);
            return box;
        } catch (Exception e) { kav.log("view: " + e); return null; }
    }

    private void render(final Context c, final LinearLayout box, final String stop, final String name) {
        box.removeAllViews();
        final KavUi ui = kav.ui();
        JSONObject a = find(stop);
        if (a == null) { try { a = fresh(stop, name); } catch (Exception e) { return; } }
        final JSONObject alert = a;
        final boolean on = alert.optBoolean("on");
        box.addView(ui.switchRow(c, t("Leave early", "צא מוקדם"),
            t("Tell me when to leave, by how long it takes me to walk to this stop", "תגידו לי מתי לצאת, לפי זמן ההליכה לתחנה הזאת"), on, v -> {
                try { alert.put("on", v.booleanValue()); } catch (Exception e) { return; }
                save(alert);
                again(c, box, stop, name);
                if (v) schedule(stop); else kav.alarm(alarmId(stop), 0);
            }));
        if (!on) return;
        box.addView(ui.textField(c, String.valueOf(alert.optInt("walk", 8)), t("Walking minutes", "דקות הליכה"), v -> {
            try {
                int m = Integer.parseInt(v.trim());
                if (m >= 0 && m <= 120) { alert.put("walk", m).put("measured", false); save(alert); soon(stop); }
            } catch (Exception ignored) { }
        }));
        box.addView(ui.button(c, t("Measure from my location", "מדוד מהמיקום שלי"), false, () -> measure(c, box, stop, name)));
        String how = alert.optBoolean("measured")
            ? t("Measured from your location when you set it: about " + alert.optInt("walk") + " min", "נמדד מהמיקום שלכם כשקבעתם: בערך " + alert.optInt("walk") + " דקות")
            : t("Set by you: " + alert.optInt("walk") + " min", "נקבע על ידכם: " + alert.optInt("walk") + " דקות");
        box.addView(ui.row(c, "info", how, null, null));
        box.addView(ui.textField(c, alert.optString("lines"), t("Only these lines (numbers, commas)", "רק הקווים האלה (מספרים, פסיקים)"), v -> {
            try { alert.put("lines", v.trim()); save(alert); soon(stop); } catch (Exception ignored) { }
        }));
        box.addView(ui.textField(c, clock(alert.optInt("from")), t("From (HH:MM)", "משעה (HH:MM)"), v -> {
            int m = parseClock(v);
            if (m >= 0) { try { alert.put("from", m); save(alert); soon(stop); } catch (Exception ignored) { } }
        }));
        box.addView(ui.textField(c, clock(alert.optInt("to")), t("Until (HH:MM)", "עד שעה (HH:MM)"), v -> {
            int m = parseClock(v);
            if (m >= 0) { try { alert.put("to", m); save(alert); soon(stop); } catch (Exception ignored) { } }
        }));
        LinearLayout days = new LinearLayout(c);
        days.setOrientation(LinearLayout.HORIZONTAL);
        String[] en = {"Su", "Mo", "Tu", "We", "Th", "Fr", "Sa"}, hb = {"א", "ב", "ג", "ד", "ה", "ו", "ש"};
        for (int i = 0; i < 7; i++) {
            final int bit = 1 << i;
            days.addView(ui.chip(c, he() ? hb[i] : en[i], (alert.optInt("days", 127) & bit) != 0, () -> {
                try { alert.put("days", alert.optInt("days", 127) ^ bit); save(alert); again(c, box, stop, name); soon(stop); } catch (Exception ignored) { }
            }));
        }
        box.addView(days);
    }

    private void again(final Context c, final LinearLayout box, final String stop, final String name) {
        box.post(() -> render(c, box, stop, name));
    }

    // A change to a setting moves the alarm after a short while, not on each key typed.
    private final java.util.Map<String, Long> pending = new java.util.HashMap<>();

    private void soon(final String stop) {
        final long stamp = System.currentTimeMillis();
        synchronized (pending) { pending.put(stop, stamp); }
        new Thread(() -> {
            try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
            synchronized (pending) { if (!pending.get(stop).equals(stamp)) return; }
            schedule(stop);
        }).start();
    }

    private static String clock(int minutes) { return String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60); }

    private static int parseClock(String s) {
        try {
            String[] p = s.trim().split(":");
            int h = Integer.parseInt(p[0].trim()), m = Integer.parseInt(p[1].trim());
            return h >= 0 && h < 24 && m >= 0 && m < 60 ? h * 60 + m : -1;
        } catch (Exception e) { return -1; }
    }

    // The walking minutes from the phone's last known location to the stop, as the crow flies made 30% longer, at 1.2 m/s.
    private void measure(final Context c, final LinearLayout box, final String stop, final String name) {
        new Thread(() -> {
            String say;
            try {
                Location here = lastLocation();
                double[] at = stopAt(stop);
                if (here == null) say = t("No location available. Set the minutes by hand.", "אין מיקום זמין. קבעו את הדקות ביד.");
                else if (at == null) say = t("Kav doesn't know this stop yet. Set the minutes by hand.", "Kav עוד לא מכיר את התחנה. קבעו את הדקות ביד.");
                else {
                    double m = haversine(here.getLatitude(), here.getLongitude(), at[0], at[1]) * 1.3;
                    int minutes = (int) Math.max(1, Math.min(45, Math.ceil(m / 1.2 / 60.0)));
                    JSONObject a = find(stop);
                    if (a == null) a = fresh(stop, name);
                    a.put("walk", minutes).put("measured", true);
                    save(a);
                    schedule(stop);
                    say = null;
                }
            } catch (Exception e) { say = t("Could not measure: ", "המדידה נכשלה: ") + e.getMessage(); }
            final String msg = say;
            box.post(() -> {
                render(c, box, stop, name);
                if (msg != null) box.addView(kav.ui().row(c, "info", msg, null, null));
            });
        }).start();
    }

    private Location lastLocation() {
        try {
            LocationManager lm = (LocationManager) kav.context().getSystemService(Context.LOCATION_SERVICE);
            Location best = null;
            for (String p : new String[] {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                } catch (SecurityException ignored) { }
            }
            return best;
        } catch (Exception e) { return null; }
    }

    private double[] stopAt(String stop) {
        try {
            String code = stop.substring(stop.lastIndexOf('/') + 1);
            String r = kav.stops(new JSONObject().put("code", code).put("limit", 5).toString());
            if (r == null) return null;
            JSONArray a = new JSONArray(r);
            for (int i = 0; i < a.length(); i++) {
                JSONObject s = a.getJSONObject(i);
                if (stop.equals(s.optString("stop")) || code.equals(s.optString("code"))) return new double[] {s.getDouble("lat"), s.getDouble("lon")};
            }
        } catch (Exception e) { kav.log("stop place: " + e); }
        return null;
    }

    private static double haversine(double la1, double lo1, double la2, double lo2) {
        double r = 6371000.0, dLa = Math.toRadians(la2 - la1), dLo = Math.toRadians(lo2 - lo1);
        double a = Math.sin(dLa / 2) * Math.sin(dLa / 2) + Math.cos(Math.toRadians(la1)) * Math.cos(Math.toRadians(la2)) * Math.sin(dLo / 2) * Math.sin(dLo / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    // ---- the alarms ----

    private static String alarmId(String stop) { return "leave:" + stop; }

    private static boolean open(JSONObject a, long now) {
        Calendar c = Calendar.getInstance(IL);
        c.setTimeInMillis(now);
        int bit = 1 << (c.get(Calendar.DAY_OF_WEEK) - 1);
        int min = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        return (a.optInt("days", 127) & bit) != 0 && min >= a.optInt("from") && min <= a.optInt("to");
    }

    // When the next day and time the alerts are on begins; a day on from this minute, else tomorrow's start.
    private static long nextOpen(JSONObject a, long now) {
        Calendar c = Calendar.getInstance(IL);
        for (int d = 0; d < 8; d++) {
            c.setTimeInMillis(now);
            c.add(Calendar.DAY_OF_MONTH, d);
            int bit = 1 << (c.get(Calendar.DAY_OF_WEEK) - 1);
            if ((a.optInt("days", 127) & bit) == 0) continue;
            c.set(Calendar.HOUR_OF_DAY, a.optInt("from") / 60);
            c.set(Calendar.MINUTE, a.optInt("from") % 60);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            if (c.getTimeInMillis() > now) return c.getTimeInMillis();
        }
        return now + 6 * 3600_000L;
    }

    private boolean wanted(JSONObject a, String line) {
        String lines = a.optString("lines").trim();
        if (lines.isEmpty()) return true;
        for (String l : lines.split(",")) if (l.trim().equalsIgnoreCase(line.trim())) return true;
        return false;
    }

    // The next departure the rider can still make and hasn't been told about: {key, line, at (ms)} or null.
    private JSONObject next(JSONObject a, long now) throws Exception {
        String r = kav.departures(new JSONObject().put("stop", a.optString("stop")).put("limit", 40).toString());
        if (r == null) return null;
        JSONArray ds = new JSONArray(r);
        long walk = a.optInt("walk") * 60_000L;
        JSONObject best = null;
        for (int i = 0; i < ds.length(); i++) {
            JSONObject d = ds.getJSONObject(i);
            if (d.optBoolean("cancelled")) continue;
            String line = d.optString("line");
            if (!wanted(a, line)) continue;
            long sched = d.optLong("at") * 1000L;
            long live = d.isNull("live") ? 0 : d.optLong("live") * 1000L;
            long at = live > 0 ? live : sched;
            String key = a.optString("stop") + "@" + line + "@" + sched;
            if (notified(key)) continue;
            if (at - walk <= now) continue;          // can't be made on foot any more
            if (best == null || at < best.optLong("at")) best = new JSONObject().put("key", key).put("line", line).put("at", at).put("to", d.optString("to"));
        }
        return best;
    }

    // Sets the stop's alarm for the next notification; from any thread but the main one.
    private void schedule(String stop) {
        try {
            JSONObject a = find(stop);
            if (a == null || !a.optBoolean("on")) { kav.alarm(alarmId(stop), 0); return; }
            long now = System.currentTimeMillis();
            if (!open(a, now)) { kav.alarm(alarmId(stop), nextOpen(a, now)); return; }
            JSONObject n = next(a, now);
            long recheck = now + RECHECK_MS;
            if (n == null) { kav.alarm(alarmId(stop), recheck); return; }
            kav.alarm(alarmId(stop), Math.min(Math.max(fireAt(a, n, extra()), now + 3000L), recheck));
        } catch (Exception e) { kav.log("schedule " + stop + ": " + e); }
    }

    private void ring(String id) {
        if (!id.startsWith("leave:")) return;
        String stop = id.substring("leave:".length());
        try {
            JSONObject a = find(stop);
            if (a == null || !a.optBoolean("on")) return;
            long now = System.currentTimeMillis();
            if (open(a, now)) {
                JSONObject n = next(a, now);
                if (n != null) {
                    if (fireAt(a, n, extra()) - now <= 90_000L) {  // a live time that moved it later has not got here yet: look again
                        markNotified(n.optString("key"));
                        notify(a, n, now);
                    }
                }
            }
        } catch (Exception e) { kav.log("ring " + stop + ": " + e); }
        schedule(stop);
    }

    private void notify(JSONObject a, JSONObject n, long now) {
        Context c = kav.context();
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, t("Leave early", "צא מוקדם"), NotificationManager.IMPORTANCE_HIGH));
        int minutes = (int) Math.max(0, Math.round((n.optLong("at") - now) / 60000.0));
        SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.US);
        f.setTimeZone(IL);
        String clock = f.format(new Date(n.optLong("at")));
        String walk = a.optBoolean("measured")
            ? t("Walk measured as about " + a.optInt("walk") + " min from your location when you set it.", "ההליכה נמדדה כ־" + a.optInt("walk") + " דקות מהמיקום שלכם כשהתראה נקבעה.")
            : t("Walk set by you: " + a.optInt("walk") + " min.", "ההליכה נקבעה על ידכם: " + a.optInt("walk") + " דקות.");
        String title = t("Leave now for " + a.optString("name"), "צאו עכשיו אל " + a.optString("name"));
        String text = t("Line " + n.optString("line") + " leaves at " + clock + " (in " + minutes + " min). ", "קו " + n.optString("line") + " יוצא ב־" + clock + " (בעוד " + minutes + " דקות). ") + walk;
        Intent open = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        Notification.Builder b = new Notification.Builder(c, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true);
        if (open != null) b.setContentIntent(PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        nm.notify(("leave:" + a.optString("stop")).hashCode(), b.build());
    }
}
