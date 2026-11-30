package il.kavext.privacy;

import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// Extra Privacy: fewer requests to Kav's server from a line's page.
//
// Every live-data request of Kav's goes through KavLive.get(path, quick, at): "shape/<route>" is a line's road
// shape and "line/<number>" is its live bus positions. This extension hooks that one method:
//
//  - shape/: a shape the server answered is kept on the phone. A kept shape younger than the rider's setting
//    answers the request with no network at all, and a kept shape of any age answers it when the server can't be
//    reached, so a line opened offline no longer falls back to straight stop-to-stop lines.
//  - line/: when the line has no more service today, by the weekly timetable Kav keeps on the phone (no network
//    needed to tell), the request is answered without asking the server: no buses, but the line's routes as the
//    server last listed them (kept from the last answer), so the page still finds the route's kept road shape and
//    draws it. A line/ request that fails (no internet) is answered the same way from the kept routes.
//
// The timetable is read from Kav's loaded Net by reflection; anything an update renames turns the gating off
// rather than breaking Kav.
public class ExtraPrivacy implements KavExtension {
    private static final String GET_CLASS = "uk.noammm.kav.data.KavLive";
    private static final String[] GET_PARAMS = {"java.lang.String", "boolean", "java.lang.String"};
    private static final String EMPTY_AREA = "{\"v\":[],\"lines\":{},\"next\":0}";
    private static final long DAY_S = 86_400L;
    private static final long START_GRACE_S = 15 * 60;  // a line counts as running from 15 min before its first departure
    private static final long END_GRACE_S = 30 * 60;    // and until 30 min after its last arrival

    private Kav kav;
    private File shapesDir;
    private File linesDir;

    private volatile boolean offlineShapes = true;
    private volatile boolean serviceHours = true;
    private volatile long shapeMaxAgeMs = 30L * DAY_S * 1000L;

    // The body the before-hook just answered with, so the after-hook doesn't rewrite its file: a file's age is the
    // server's last answer, not the last look at it.
    private final ThreadLocal<String> served = new ThreadLocal<>();

    // Kav's loaded timetable, reflected once; tripsByLine is rebuilt when it changes.
    private Field loadedInstance;
    private Method getNet, runsOn, getRShort, getTripRoute, getTripStart, getStDep;
    private boolean reflectFailed;
    private Object net;
    private final Map<String, int[]> tripsByLine = new HashMap<>();

    @Override public void start(Kav kav) {
        this.kav = kav;
        shapesDir = new File(kav.context().getFilesDir(), "extra-privacy/shapes");
        linesDir = new File(kav.context().getFilesDir(), "extra-privacy/lines");
        readSettings(kav.settings());
        kav.onSettings(this::readSettings);
        try {
            ClassLoader cl = kav.kavClassLoader();
            Class<?> loaded = Class.forName("uk.noammm.kav.Loaded", false, cl);
            loadedInstance = loaded.getField("INSTANCE");
            getNet = loaded.getMethod("getNet");
            Class<?> netClass = Class.forName("uk.noammm.kav.data.Net", false, cl);
            runsOn = netClass.getMethod("runsOn", int.class, int.class);
            getRShort = netClass.getMethod("getRShort");
            getTripRoute = netClass.getMethod("getTripRoute");
            getTripStart = netClass.getMethod("getTripStart");
            getStDep = netClass.getMethod("getStDep");
        } catch (Throwable t) {
            reflectFailed = true;
            kav.log("Extra Privacy: Kav's timetable isn't readable in this Kav (" + t + "); service-hours gating is off");
        }
        kav.hook(GET_CLASS, "get", GET_PARAMS, call -> {
            Object[] args = call.args();
            if (args == null || args.length == 0 || !(args[0] instanceof String)) return;
            String path = (String) args[0];
            if (path.startsWith("shape/")) {
                if (!offlineShapes) return;
                String body = readShape(cacheFile(shapesDir, path, args), shapeMaxAgeMs);
                if (body != null) { served.set(body); call.setResult(body); }
            } else if (path.startsWith("line/") && serviceHours && outOfService(decode(path.substring(5)))) {
                String body = areaOf(readShape(cacheFile(linesDir, path, args), shapeMaxAgeMs));
                if (body == null) body = EMPTY_AREA; else served.set(body);
                call.setResult(body);
            }
        }, call -> {
            try {
                Object[] args = call.args();
                if (args == null || args.length == 0 || !(args[0] instanceof String)) return;
                String path = (String) args[0];
                boolean shape = path.startsWith("shape/"), line = path.startsWith("line/");
                if (!(shape || line) || !offlineShapes) return;
                File f = cacheFile(shape ? shapesDir : linesDir, path, args);
                Object r = call.result();
                if (r instanceof String) {
                    String body = (String) r;
                    if (body.equals(served.get())) return;
                    if (shape) writeShape(f, body); else writeLines(f, body);
                } else if (call.error() != null) {
                    String body = readShape(f, -1);
                    if (line) body = areaOf(body);
                    if (body != null) call.setResult(body);
                }
            } finally {
                served.remove();
            }
        });
        kav.log(kav.hooked(GET_CLASS, "get", GET_PARAMS)
            ? "Extra Privacy: hooked Kav's requests" : "Extra Privacy: Kav's request method isn't in this Kav");
    }

    private void readSettings(String all) {
        JSONObject s;
        try { s = new JSONObject(all == null || all.isEmpty() ? "{}" : all); } catch (Exception e) { return; }
        offlineShapes = s.optBoolean("offline_shapes", true);
        serviceHours = s.optBoolean("service_hours", true);
        long days = s.optLong("shape_days", 30);
        shapeMaxAgeMs = (days < 1 ? 30 : days) * DAY_S * 1000L;
    }

    // One file per shape request path and server, under Kav's files dir.
    private File cacheFile(File dir, String path, Object[] args) {
        String at = args.length > 2 && args[2] instanceof String ? (String) args[2] : "";
        return new File(dir, path.replace('/', '_') + "_" + at.hashCode() + ".json");
    }

    // A kept shape's body, null when there is none or it's too old (maxAgeMs < 0 takes any age).
    private String readShape(File f, long maxAgeMs) {
        try {
            if (!f.isFile()) return null;
            if (maxAgeMs >= 0 && System.currentTimeMillis() - f.lastModified() > maxAgeMs) return null;
            String body = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            return body.isEmpty() ? null : body;
        } catch (Throwable t) {
            return null;
        }
    }

    private void writeShape(File f, String body) {
        try {
            if (new JSONObject(body).optString("shape").isEmpty()) return;
            File dir = f.getParentFile();
            if (dir != null) dir.mkdirs();
            Files.write(f.toPath(), body.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) { }
    }

    // Of a line/ answer only its routes ("lines": their ids and names) are kept: the buses are of that moment.
    private void writeLines(File f, String body) {
        try {
            JSONObject lines = new JSONObject(body).optJSONObject("lines");
            if (lines == null || lines.length() == 0) return;
            File dir = f.getParentFile();
            if (dir != null) dir.mkdirs();
            Files.write(f.toPath(), lines.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) { }
    }

    // A line/ answer with no buses and the kept routes, null when none are kept.
    private static String areaOf(String keptLines) {
        return keptLines == null ? null : "{\"v\":[],\"lines\":" + keptLines + ",\"next\":0}";
    }

    private static String decode(String s) {
        try { return URLDecoder.decode(s, "UTF-8").trim(); } catch (Exception e) { return s.trim(); }
    }

    // True when the line is in Kav's timetable and none of its trips run now, so asking for its live positions
    // tells the server something for nothing. False when the line isn't the timetable's: the request is left alone.
    private boolean outOfService(String number) {
        int[] trips = tripsFor(number);
        if (trips == null) return false;
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Jerusalem"));
        int today = cal.get(Calendar.DAY_OF_WEEK) - 1;  // 0 is Sunday
        int yesterday = (today + 6) % 7;
        long now = cal.get(Calendar.HOUR_OF_DAY) * 3600L + cal.get(Calendar.MINUTE) * 60L + cal.get(Calendar.SECOND);
        try {
            Object net = this.net;
            int[] tripStart = (int[]) getTripStart.invoke(net);
            int[] stDep = (int[]) getStDep.invoke(net);
            for (int t : trips) {
                int from = tripStart[t];
                int to = t + 1 < tripStart.length ? tripStart[t + 1] : stDep.length;
                if (to <= from || from < 0 || to > stDep.length) continue;
                long first = stDep[from], last = stDep[to - 1];
                if ((Boolean) runsOn.invoke(net, t, today)
                    && now >= first - START_GRACE_S && now <= last + END_GRACE_S) return false;
                // Yesterday's trips still running after midnight (their stops past it are timed over a day).
                if ((Boolean) runsOn.invoke(net, t, yesterday) && last >= DAY_S
                    && now >= first - DAY_S - START_GRACE_S && now <= last - DAY_S + END_GRACE_S) return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // The timetable's trips of the rider-facing line number, cached while the same timetable is loaded. Null when
    // the timetable isn't loaded or has no route with this number.
    private int[] tripsFor(String number) {
        if (reflectFailed || number.isEmpty()) return null;
        try {
            Object current = getNet.invoke(loadedInstance.get(null));
            if (current == null) return null;
            synchronized (tripsByLine) {
                if (current != net) { net = current; tripsByLine.clear(); }
                if (tripsByLine.containsKey(number)) return tripsByLine.get(number);
                int[] found = findTrips(current, number);
                tripsByLine.put(number, found);
                return found;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private int[] findTrips(Object net, String number) throws Exception {
        String[] rShort = (String[]) getRShort.invoke(net);
        int[] tripRoute = (int[]) getTripRoute.invoke(net);
        BitSet routes = new BitSet(rShort.length);
        boolean known = false;
        for (int r = 0; r < rShort.length; r++) {
            if (number.equals(rShort[r] == null ? null : rShort[r].trim())) { routes.set(r); known = true; }
        }
        if (!known) return null;
        int[] tmp = new int[tripRoute.length];
        int n = 0;
        for (int t = 0; t < tripRoute.length; t++) {
            int r = tripRoute[t];
            if (r >= 0 && r < rShort.length && routes.get(r)) tmp[n++] = t;
        }
        return Arrays.copyOf(tmp, n);
    }
}
