package il.kavext.transitous;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

import org.json.JSONArray;
import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// A trip planner that asks Transitous (api.transitous.org, MOTIS 2) instead of Kav's server, shown as a results tab of
// its own beside Kav's. Transitous has Israel's ministry timetable and no live times, so its routes carry scheduled
// times only. A search sends its two points and the time to Transitous (and the phone's address, as any request does).
// Converted from a planner first written for inside Kav (Kav pull request 114), which Noam asked to be an extension.
public class Transitous implements KavExtension {
    static final String BASE = "https://api.transitous.org";
    static final String PREFIX = "il-Israel-MOT_";

    @Override public void start(final Kav kav) {
        kav.provide("plan.provide", in -> plan(in, kav));
        kav.log("Transitous planner ready");
    }

    // GTFS route types to MOTIS modes.
    private static String mode(int type) {
        switch (type) {
            case 0: return "TRAM";
            case 1: return "SUBWAY";
            case 2: return "RAIL";
            case 3: return "BUS";
            case 4: return "FERRY";
            case 5: return "CABLE_CAR";
            case 6: return "AERIAL_LIFT";
            case 7: return "FUNICULAR";
            default: return null;
        }
    }

    static String url(JSONObject q, long nowS) throws Exception {
        JSONArray from = q.getJSONArray("from"), to = q.getJSONArray("to");
        long at = q.optLong("at", 0);
        String when = Instant.ofEpochSecond(at > 0 ? at : nowS).truncatedTo(ChronoUnit.SECONDS).toString();
        boolean arrive = "a".equals(q.optString("way", "d"));
        String settings = q.optString("settings", "nnnn");
        char pace = settings.length() > 0 ? settings.charAt(0) : 'n';
        char changes = settings.length() > 2 ? settings.charAt(2) : 'n';
        String speed = pace == 's' ? "&pedestrianSpeed=1.0" : pace == 'f' ? "&pedestrianSpeed=1.6" : "";
        TreeSet<String> modes = new TreeSet<>();
        JSONArray types = q.optJSONArray("modes");
        if (types != null) for (int i = 0; i < types.length(); i++) { String m = mode(types.optInt(i, -1)); if (m != null) modes.add(m); }
        return String.format(Locale.US, "%s/api/v5/plan?fromPlace=%.6f,%.6f&toPlace=%.6f,%.6f&time=%s&arriveBy=%s&numItineraries=8&maxTransfers=%d%s%s",
            BASE, from.getDouble(0), from.getDouble(1), to.getDouble(0), to.getDouble(1), when, arrive, changes == 'f' ? 1 : 2, speed,
            modes.isEmpty() ? "" : "&transitModes=" + String.join(",", modes));
    }

    private static String plan(String in, Kav kav) throws Exception {
        JSONObject q = new JSONObject(in);
        String address = url(q, System.currentTimeMillis() / 1000);
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(20_000);
        c.setRequestProperty("User-Agent", "Kav transitous-planner extension");
        c.setRequestProperty("Accept", "application/json");
        String body;
        try {
            int code = c.getResponseCode();
            if (code < 200 || code > 299) { kav.log("Transitous answered HTTP " + code); return "null"; }
            StringBuilder s = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[8192]; int n;
                while ((n = r.read(buf)) > 0) s.append(buf, 0, n);
            }
            body = s.toString();
        } finally { c.disconnect(); }
        String plan = convert(body);
        return new JSONObject(plan).getJSONArray("it").length() == 0 ? "null" : plan;
    }

    private static long epoch(String s) {
        try { return Instant.parse(s).getEpochSecond(); } catch (Exception e) { return 0L; }
    }

    private static boolean isNumber(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return true;
    }

    // Changes that buy nothing are left out: more than one change beyond the fewest, or a route with changes that gets
    // there less than 5 minutes sooner than one with fewer, leaving about then. Fewer changes first among departures
    // close together, at most 6 kept.
    static List<JSONObject> tidy(List<JSONObject> list) {
        if (list.isEmpty()) return list;
        int fewest = Integer.MAX_VALUE;
        for (JSONObject x : list) fewest = Math.min(fewest, x.optInt("transfers", 0));
        List<JSONObject> kept = new ArrayList<>();
        for (JSONObject x : list) {
            boolean worse = false;
            for (JSONObject f : list)
                if (f.optInt("transfers", 0) < x.optInt("transfers", 0) && epoch(f.optString("startTime")) >= epoch(x.optString("startTime")) - 600
                    && epoch(f.optString("endTime")) <= epoch(x.optString("endTime")) + 300) { worse = true; break; }
            if (x.optInt("transfers", 0) <= fewest + 1 && !worse) kept.add(x);
        }
        Collections.sort(kept, (a, b) -> {
            long da = epoch(a.optString("startTime")), db = epoch(b.optString("startTime"));
            int c = Long.compare(da / 300, db / 300);
            if (c != 0) return c;
            c = Integer.compare(a.optInt("transfers", 0), b.optInt("transfers", 0));
            return c != 0 ? c : Long.compare(da, db);
        });
        return kept.size() > 6 ? new ArrayList<>(kept.subList(0, 6)) : kept;
    }

    private static String code(JSONObject p, JSONObject stops) throws Exception {
        if (p == null) return null;
        String code = p.optString("stopCode");
        if (!isNumber(code)) return null;
        if (!stops.has(code)) stops.put(code, new JSONArray().put(code).put(p.optString("name")).put(p.optDouble("lat")).put(p.optDouble("lon")));
        return code;
    }

    // MOTIS's answer as a plan in Kav's plan format. An itinerary with a ride that has no ministry numbers is left out whole.
    static String convert(String body) throws Exception {
        JSONObject o = new JSONObject(body);
        JSONObject stops = new JSONObject(), lines = new JSONObject(), agencies = new JSONObject();
        JSONArray routes = new JSONArray();
        List<JSONObject> found = new ArrayList<>();
        JSONArray its = o.optJSONArray("itineraries");
        if (its != null) {
            List<JSONObject> all = new ArrayList<>();
            for (int i = 0; i < its.length(); i++) all.add(its.getJSONObject(i));
            found.addAll(tidy(all));
        }
        JSONArray direct = o.optJSONArray("direct");
        if (direct != null && direct.length() > 0) found.add(direct.getJSONObject(0));
        for (JSONObject it : found) {
            JSONArray legs = new JSONArray();
            boolean ok = true;
            JSONArray parts = it.optJSONArray("legs");
            if (parts == null) parts = new JSONArray();
            for (int j = 0; j < parts.length(); j++) {
                JSONObject l = parts.getJSONObject(j);
                long dep = epoch(l.optString("startTime")), arr = epoch(l.optString("endTime"));
                JSONObject geo = l.optJSONObject("legGeometry");
                String shape = geo == null ? "" : geo.optString("points");
                int precision = geo == null ? 6 : geo.optInt("precision", 6);
                String number = l.optString("routeShortName");
                if (number.isEmpty() && !l.has("routeId")) {
                    legs.put(new JSONObject().put("k", "w").put("dep", dep).put("arr", arr).put("m", (int) l.optDouble("distance", 0.0))
                        .put("shape", shape).put("precision", precision));
                    continue;
                }
                String route = afterPrefix(l.optString("routeId")), trip = afterPrefix(l.optString("tripId")), agency = l.optString("agencyId");
                String from = code(l.optJSONObject("from"), stops), to = code(l.optJSONObject("to"), stops);
                if (!isNumber(route) || trip.isEmpty() || from == null || to == null || !isNumber(agency)) { ok = false; break; }
                JSONArray calls = new JSONArray().put(from);
                JSONArray mid = l.optJSONArray("intermediateStops");
                if (mid != null) for (int k = 0; k < mid.length(); k++) { String c = code(mid.getJSONObject(k), stops); if (c != null) calls.put(c); }
                calls.put(to);
                int type = l.optInt("routeType", 3);
                agencies.put(agency, l.optString("agencyName"));
                String head = l.optString("headsign");
                JSONObject fromObj = l.optJSONObject("from");
                String fromName = fromObj == null ? "" : fromObj.optString("name");
                if (!lines.has(route)) lines.put(route, new JSONArray().put(number).put(head).put("").put(fromName).put("").put(Integer.parseInt(agency)).put(type).put(l.optString("routeLongName")));
                long sched = epoch(l.optString("scheduledStartTime"));
                legs.put(new JSONObject().put("k", "r").put("line", route).put("trip", trip).put("dep", dep).put("arr", arr).put("sdep", sched > 0 ? sched : dep)
                    .put("head", head).put("stops", calls).put("shape", shape).put("precision", precision));
            }
            if (!ok || legs.length() == 0) continue;
            routes.put(new JSONObject().put("dep", epoch(it.optString("startTime"))).put("arr", epoch(it.optString("endTime"))).put("legs", legs));
        }
        return new JSONObject().put("it", routes).put("stops", stops).put("lines", lines).put("agencies", agencies).put("errors", new JSONArray()).toString();
    }

    private static String afterPrefix(String s) {
        int i = s.indexOf(PREFIX);
        return i < 0 ? s : s.substring(i + PREFIX.length());
    }
}
