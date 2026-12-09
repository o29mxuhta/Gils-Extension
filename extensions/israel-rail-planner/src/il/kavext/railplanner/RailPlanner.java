package il.kavext.railplanner;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.json.JSONArray;
import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// A trip planner for trains only, from Israel Railways' own timetable service (rail-api.rail.co.il, the public key its
// website sends), shown as a results tab of its own beside Kav's. It takes the stations nearest to the start and the end,
// walks to and from them in a straight line, and joins that to the railway's trains between each pair of stations.
// Scheduled times only. Every id in the plan is this extension's own.
public class RailPlanner implements KavExtension {
    static final String URL_SEARCH = "https://rail-api.rail.co.il/rjpa/api/v1/timetable/searchTrain";
    static final String KEY = "5e64d66cf03f4547bcac5de2de06b566";
    static final ZoneId ISRAEL = ZoneId.of("Asia/Jerusalem");
    static final double NEAR_M = 6000;     // farthest a station can be from a point
    static final int NEAR_N = 3;           // stations tried at each end
    static final int KEEP = 6;             // routes shown
    static final int NONE = Integer.MIN_VALUE;
    static final String AGENCY = "2";
    static final String RAIL = "\u05e8\u05db\u05d1\u05ea \u05d9\u05e9\u05e8\u05d0\u05dc";
    static final String STATIONS = "[[300,\"\\u05e4\\u05d0\\u05ea\\u05d9 \\u05de\\u05d5\\u05d3\\u05d9\\u05e2\\u05d9\\u05df\",31.893662,34.960791],[400,\"\\u05de\\u05d5\\u05d3\\u05d9\\u05e2\\u05d9\\u05df - \\u05de\\u05e8\\u05db\\u05d6\",31.901192,35.005744],[680,\"\\u05d9\\u05e8\\u05d5\\u05e9\\u05dc\\u05d9\\u05dd - \\u05d9\\u05e6\\u05d7\\u05e7 \\u05e0\\u05d1\\u05d5\\u05df\",31.78818,35.202444],[700,\"\\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05d7\\u05d9\\u05d9\\u05dd\",32.824874,35.064297],[1220,\"\\u05de\\u05e8\\u05db\\u05d6\\u05d9\\u05ea \\u05d4\\u05de\\u05e4\\u05e8\\u05e5\",32.793892,35.037152],[1240,\"\\u05d9\\u05d5\\u05e7\\u05e0\\u05e2\\u05dd - \\u05db\\u05e4\\u05e8 \\u05d9\\u05d4\\u05d5\\u05e9\\u05e2\",32.681534,35.124919],[1250,\"\\u05de\\u05d2\\u05d3\\u05dc \\u05d4\\u05e2\\u05de\\u05e7 - \\u05db\\u05e4\\u05e8 \\u05d1\\u05e8\\u05d5\\u05da\",32.64816,35.208421],[1260,\"\\u05e2\\u05e4\\u05d5\\u05dc\\u05d4\",32.621368,35.294197],[1280,\"\\u05d1\\u05d9\\u05ea \\u05e9\\u05d0\\u05df - \\u05d3\\u05d5\\u05d3 \\u05dc\\u05d5\\u05d9\",32.515045,35.488278],[1300,\"\\u05d7\\u05d5\\u05e6\\u05d5\\u05ea \\u05d4\\u05de\\u05e4\\u05e8\\u05e5\",32.80944,35.054525],[1400,\"\\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05de\\u05d5\\u05e6\\u05e7\\u05d9\\u05df\",32.833081,35.069947],[1500,\"\\u05e2\\u05db\\u05d5\",32.928293,35.08296],[1600,\"\\u05e0\\u05d4\\u05e8\\u05d9\\u05d4\",33.005017,35.098722],[1820,\"\\u05d0\\u05d7\\u05d9\\u05d4\\u05d5\\u05d3\",32.862271,35.122318],[1840,\"\\u05db\\u05e8\\u05de\\u05d9\\u05d0\\u05dc\",32.923722,35.300116],[2100,\"\\u05d7\\u05d9\\u05e4\\u05d4 - \\u05de\\u05e8\\u05db\\u05d6 \\u05d4\\u05e9\\u05de\\u05d5\\u05e0\\u05d4\",32.822229,34.997103],[2200,\"\\u05d7\\u05d9\\u05e4\\u05d4 - \\u05d1\\u05ea \\u05d2\\u05dc\\u05d9\\u05dd\",32.83061,34.98187],[2300,\"\\u05d7\\u05d9\\u05e4\\u05d4 - \\u05d7\\u05d5\\u05e3 \\u05d4\\u05db\\u05e8\\u05de\\u05dc\",32.793539,34.957531],[2500,\"\\u05e2\\u05ea\\u05dc\\u05d9\\u05ea\",32.692895,34.94044],[2800,\"\\u05d1\\u05e0\\u05d9\\u05de\\u05d9\\u05e0\\u05d4\",32.514485,34.949991],[2820,\"\\u05e7\\u05d9\\u05e1\\u05e8\\u05d9\\u05d4 - \\u05e4\\u05e8\\u05d3\\u05e1 \\u05d7\\u05e0\\u05d4\",32.485367,34.954061],[2940,\"\\u05e8\\u05e2\\u05e0\\u05e0\\u05d4 - \\u05de\\u05e2\\u05e8\\u05d1\",32.180012,34.850805],[2960,\"\\u05e8\\u05e2\\u05e0\\u05e0\\u05d4 - \\u05d3\\u05e8\\u05d5\\u05dd\",32.172592,34.886196],[3100,\"\\u05d7\\u05d3\\u05e8\\u05d4 - \\u05de\\u05e2\\u05e8\\u05d1\",32.438221,34.899365],[3300,\"\\u05e0\\u05ea\\u05e0\\u05d9\\u05d4\",32.320032,34.869243],[3310,\"\\u05e0\\u05ea\\u05e0\\u05d9\\u05d4 - \\u05e1\\u05e4\\u05d9\\u05e8\",32.278789,34.865261],[3400,\"\\u05d1\\u05d9\\u05ea \\u05d9\\u05d4\\u05d5\\u05e9\\u05e2\",32.262489,34.860116],[3500,\"\\u05d4\\u05e8\\u05e6\\u05dc\\u05d9\\u05d4\",32.163804,34.818448],[3600,\"\\u05ea\\u05dc \\u05d0\\u05d1\\u05d9\\u05d1 \\u2013 \\u05d4\\u05d0\\u05d5\\u05e0\\u05d9\\u05d1\\u05e8\\u05e1\\u05d9\\u05d8\\u05d4 - \\u05d0\\u05e7\\u05e1\\u05e4\\u05d5\",32.103661,34.804613],[3700,\"\\u05ea\\u05dc \\u05d0\\u05d1\\u05d9\\u05d1 - \\u05e1\\u05d1\\u05d9\\u05d3\\u05d5\\u05e8 \\u05de\\u05e8\\u05db\\u05d6\",32.083883,34.798323],[3900,\"\\u05d7\\u05d3\\u05e8\\u05d4 - \\u05de\\u05d6\\u05e8\\u05d7\",32.443813,34.95123],[4100,\"\\u05d1\\u05e0\\u05d9 \\u05d1\\u05e8\\u05e7\",32.103099,34.830144],[4170,\"\\u05e4\\u05ea\\u05d7 \\u05ea\\u05e7\\u05d5\\u05d5\\u05d4 - \\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05d0\\u05e8\\u05d9\\u05d4\",32.106201,34.863173],[4250,\"\\u05e4\\u05ea\\u05d7 \\u05ea\\u05e7\\u05d5\\u05d5\\u05d4 - \\u05e1\\u05d2\\u05d5\\u05dc\\u05d4\",32.112065,34.901297],[4300,\"\\u05e9\\u05d5\\u05de\\u05e8\\u05d5\\u05df - \\u05d8\\u05d9\\u05d9\\u05d1\\u05d4\",32.276401,34.99666],[4310,\"\\u05d8\\u05d9\\u05e8\\u05d4 -  \\u05db\\u05d5\\u05db\\u05d1 \\u05d9\\u05d0\\u05d9\\u05e8\",32.229768,34.97707],[4600,\"\\u05ea\\u05dc \\u05d0\\u05d1\\u05d9\\u05d1 - \\u05d4\\u05e9\\u05dc\\u05d5\\u05dd\",32.073516,34.793212],[4640,\"\\u05e6\\u05d5\\u05de\\u05ea \\u05d7\\u05d5\\u05dc\\u05d5\\u05df\",32.037112,34.776479],[4660,\"\\u05d7\\u05d5\\u05dc\\u05d5\\u05df - \\u05d5\\u05d5\\u05dc\\u05e4\\u05e1\\u05d5\\u05df\",32.035412,34.759706],[4680,\"\\u05d1\\u05ea \\u05d9\\u05dd - \\u05d0\\u05dc\\u05d9 \\u05db\\u05d4\\u05df - \\u05d9\\u05d5\\u05e1\\u05e4\\u05d8\\u05dc\",32.014591,34.762116],[4690,\"\\u05d1\\u05ea \\u05d9\\u05dd - \\u05d4\\u05e7\\u05d5\\u05de\\u05de\\u05d9\\u05d5\\u05ea\",32.000934,34.759487],[4800,\"\\u05db\\u05e4\\u05e8 \\u05d7\\u05d1\\\"\\u05d3\",31.993193,34.853015],[4900,\"\\u05ea\\u05dc \\u05d0\\u05d1\\u05d9\\u05d1 - \\u05d4\\u05d4\\u05d2\\u05e0\\u05d4\",32.054145,34.784817],[5000,\"\\u05dc\\u05d5\\u05d3\",31.945268,34.875158],[5010,\"\\u05e8\\u05de\\u05dc\\u05d4\",31.928838,34.877257],[5150,\"\\u05dc\\u05d5\\u05d3 - \\u05d2\\u05e0\\u05d9 \\u05d0\\u05d1\\u05d9\\u05d1\",31.967008,34.878719],[5200,\"\\u05e8\\u05d7\\u05d5\\u05d1\\u05d5\\u05ea\",31.908648,34.806405],[5300,\"\\u05d1\\u05d0\\u05e8 \\u05d9\\u05e2\\u05e7\\u05d1\",31.932913,34.828617],[5410,\"\\u05d9\\u05d1\\u05e0\\u05d4 - \\u05de\\u05d6\\u05e8\\u05d7\",31.86186,34.744095],[5800,\"\\u05d0\\u05e9\\u05d3\\u05d5\\u05d3 - \\u05e2\\u05d3 \\u05d4\\u05dc\\u05d5\\u05dd - \\u05de\\u05d8\\u05e8\\u05d5\\u05e4\\u05d5\\u05dc\",31.774014,34.666072],[5900,\"\\u05d0\\u05e9\\u05e7\\u05dc\\u05d5\\u05df\",31.676739,34.604851],[6150,\"\\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05de\\u05dc\\u05d0\\u05db\\u05d9 - \\u05d9\\u05d5\\u05d0\\u05d1\",31.755331,34.823378],[6300,\"\\u05d1\\u05d9\\u05ea \\u05e9\\u05de\\u05e9\",31.757808,34.989519],[6500,\"\\u05d9\\u05e8\\u05d5\\u05e9\\u05dc\\u05d9\\u05dd - \\u05d2\\u05df \\u05d4\\u05d7\\u05d9\\u05d5\\u05ea \\u05d4\\u05ea\\u05e0\\\"\\u05db\\u05d9\",31.744953,35.178133],[6700,\"\\u05d9\\u05e8\\u05d5\\u05e9\\u05dc\\u05d9\\u05dd - \\u05de\\u05dc\\u05d7\\u05d4\",31.747813,35.188161],[6900,\"\\u05de\\u05d6\\u05db\\u05e8\\u05ea \\u05d1\\u05ea\\u05d9\\u05d4\",31.842165,34.855981],[7000,\"\\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05d2\\u05ea\",31.603481,34.777919],[7300,\"\\u05d1\\u05d0\\u05e8 \\u05e9\\u05d1\\u05e2 - \\u05e6\\u05e4\\u05d5\\u05df - \\u05d4\\u05d0\\u05d5\\u05e0\\u05d9\\u05d1\\u05e8\\u05e1\\u05d9\\u05d8\\u05d4\",31.262022,34.809284],[7320,\"\\u05d1\\u05d0\\u05e8 \\u05e9\\u05d1\\u05e2 - \\u05de\\u05e8\\u05db\\u05d6\",31.243285,34.798395],[7500,\"\\u05d3\\u05d9\\u05de\\u05d5\\u05e0\\u05d4\",31.069142,35.011876],[8550,\"\\u05dc\\u05d4\\u05d1\\u05d9\\u05dd - \\u05e8\\u05d4\\u05d8\",31.369865,34.798278],[8600,\"\\u05e0\\u05de\\u05dc \\u05d4\\u05ea\\u05e2\\u05d5\\u05e4\\u05d4 \\u05d1\\u05df \\u05d2\\u05d5\\u05e8\\u05d9\\u05d5\\u05df (\\u05e0\\u05ea\\u05d1\\\"\\u05d2)\",32.000734,34.870729],[8700,\"\\u05db\\u05e4\\u05e8 \\u05e1\\u05d1\\u05d0 - \\u05e0\\u05d5\\u05e8\\u05d3\\u05d0\\u05d5\",32.167476,34.917377],[8800,\"\\u05e8\\u05d0\\u05e9 \\u05d4\\u05e2\\u05d9\\u05df - \\u05e6\\u05e4\\u05d5\\u05df\",32.120814,34.934787],[9000,\"\\u05d9\\u05d1\\u05e0\\u05d4 - \\u05de\\u05e2\\u05e8\\u05d1\",31.891236,34.73154],[9100,\"\\u05e8\\u05d0\\u05e9\\u05d5\\u05df \\u05dc\\u05e6\\u05d9\\u05d5\\u05df - \\u05d4\\u05e8\\u05d0\\u05e9\\u05d5\\u05e0\\u05d9\\u05dd\",31.948947,34.802677],[9200,\"\\u05d4\\u05d5\\u05d3 \\u05d4\\u05e9\\u05e8\\u05d5\\u05df - \\u05e1\\u05d5\\u05e7\\u05d5\\u05dc\\u05d5\\u05d1\",32.170271,34.901554],[9600,\"\\u05e9\\u05d3\\u05e8\\u05d5\\u05ea\",31.51523,34.586183],[9650,\"\\u05e0\\u05ea\\u05d9\\u05d1\\u05d5\\u05ea\",31.410595,34.571191],[9700,\"\\u05d0\\u05d5\\u05e4\\u05e7\\u05d9\\u05dd\",31.321891,34.633948],[9800,\"\\u05e8\\u05d0\\u05e9\\u05d5\\u05df \\u05dc\\u05e6\\u05d9\\u05d5\\u05df - \\u05de\\u05e9\\u05d4 \\u05d3\\u05d9\\u05d9\\u05df\",31.987929,34.75745]]";

    static final Map<String, Object[]> stations = new HashMap<>();  // id -> {name, lat, lon}
    static final Map<String, Object[]> held = new HashMap<>();      // "from>to@date" -> {when ms, answer}
    static final ExecutorService pool = Executors.newFixedThreadPool(6);

    @Override public void start(final Kav kav) {
        try {
            JSONArray all = new JSONArray(STATIONS);
            for (int i = 0; i < all.length(); i++) {
                JSONArray s = all.getJSONArray(i);
                stations.put(String.valueOf(s.getInt(0)), new Object[] {s.getString(1), s.getDouble(2), s.getDouble(3)});
            }
        } catch (Exception e) { kav.log("stations unreadable: " + e); }
        kav.provide("plan.provide", in -> plan(in, kav));
        kav.log("Israel Railways planner ready");
    }

    static double meters(double la1, double lo1, double la2, double lo2) {
        double r = 6371000, p1 = Math.toRadians(la1), p2 = Math.toRadians(la2);
        double dp = p2 - p1, dl = Math.toRadians(lo2 - lo1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    // The ids of the stations nearest to a point, nearest first, none farther than NEAR_M.
    static List<String> nearest(double lat, double lon) {
        final Map<String, Double> d = new HashMap<>();
        for (Map.Entry<String, Object[]> e : stations.entrySet()) {
            double m = meters(lat, lon, (Double) e.getValue()[1], (Double) e.getValue()[2]);
            if (m <= NEAR_M) d.put(e.getKey(), m);
        }
        List<String> ids = new ArrayList<>(d.keySet());
        Collections.sort(ids, (a, b) -> Double.compare(d.get(a), d.get(b)));
        return ids.size() > NEAR_N ? new ArrayList<>(ids.subList(0, NEAR_N)) : ids;
    }

    static JSONObject ask(String from, String to, String date) throws Exception {
        String key = from + ">" + to + "@" + date;
        synchronized (held) {
            Object[] h = held.get(key);
            if (h != null && System.currentTimeMillis() - (Long) h[0] < 120_000L) return (JSONObject) h[1];
        }
        JSONObject body = new JSONObject().put("fromStation", from).put("toStation", to).put("date", date).put("hour", "00:00")
            .put("scheduleType", "ByDeparture").put("systemType", "2").put("languageId", "Hebrew");
        HttpURLConnection c = (HttpURLConnection) new URL(URL_SEARCH).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(20_000);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("ocp-apim-subscription-key", KEY);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Kav Israel Railways planner extension)");
        try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
        try {
            if (c.getResponseCode() != 200) throw new IllegalStateException("HTTP " + c.getResponseCode());
            StringBuilder s = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[16384]; int n;
                while ((n = r.read(buf)) > 0) s.append(buf, 0, n);
            }
            JSONObject answer = new JSONObject(s.toString());
            synchronized (held) { held.put(key, new Object[] {System.currentTimeMillis(), answer}); }
            return answer;
        } finally { c.disconnect(); }
    }

    static long epoch(String local) {
        return LocalDateTime.parse(local).atZone(ISRAEL).toEpochSecond();
    }

    // Google's polyline encoding at five decimals.
    static String encode(List<double[]> pts) {
        StringBuilder sb = new StringBuilder();
        long pla = 0, plo = 0;
        for (double[] p : pts) {
            long la = Math.round(p[0] * 1e5), lo = Math.round(p[1] * 1e5);
            put(sb, la - pla);
            put(sb, lo - plo);
            pla = la; plo = lo;
        }
        return sb.toString();
    }

    static void put(StringBuilder sb, long v) {
        long x = v < 0 ? ~(v << 1) : v << 1;
        while (x >= 0x20) { sb.append((char) ((0x20 | (x & 0x1f)) + 63)); x >>= 5; }
        sb.append((char) (x + 63));
    }

    static List<double[]> line(double... c) {
        List<double[]> l = new ArrayList<>();
        for (int i = 0; i + 1 < c.length; i += 2) l.add(new double[] {c[i], c[i + 1]});
        return l;
    }

    // The minutes late the railway reports for a train at a station, or NONE when it says nothing about that station.
    static int late(JSONObject train, String station) throws Exception {
        JSONArray eta = train.optJSONArray("etaDiffTimes");
        if (eta != null) for (int k = 0; k < eta.length(); k++)
            if (String.valueOf(eta.getJSONObject(k).optInt("stationId")).equals(station)) return eta.getJSONObject(k).optInt("difMin", 0);
        return NONE;
    }

    static String name(String id) { return (String) stations.get(id)[0]; }
    static double lat(String id) { return (Double) stations.get(id)[1]; }
    static double lon(String id) { return (Double) stations.get(id)[2]; }

    // One candidate route: the walk in, the trains of one travel from the railway, the walk out.
    static class Cand {
        JSONObject travel; String a, b; long dep, arr, walkIn, walkOut; double mIn, mOut;
    }

    static class Job {
        String a, b; Future<JSONObject> fut;
    }

    static String plan(String in, final Kav kav) throws Exception {
        JSONObject q = new JSONObject(in);
        JSONArray modes = q.optJSONArray("modes");
        if (modes != null && modes.length() > 0) {
            boolean rail = false;
            for (int i = 0; i < modes.length(); i++) if (modes.optInt(i, -1) == 2) rail = true;
            if (!rail) return "null";
        }
        JSONArray f = q.getJSONArray("from"), t = q.getJSONArray("to");
        double fla = f.getDouble(0), flo = f.getDouble(1), tla = t.getDouble(0), tlo = t.getDouble(1);
        long at = q.optLong("at", 0) > 0 ? q.optLong("at") : System.currentTimeMillis() / 1000;
        boolean arrive = "a".equals(q.optString("way", "d"));
        String settings = q.optString("settings", "nnnn");
        char pace = settings.length() > 0 ? settings.charAt(0) : 'n';
        char changes = settings.length() > 2 ? settings.charAt(2) : 'n';
        double speed = pace == 's' ? 0.9 : pace == 'f' ? 1.5 : 1.2;  // metres a second along the way, a straight line made 1.3 times longer
        List<String> starts = nearest(fla, flo), ends = nearest(tla, tlo);
        if (starts.isEmpty() || ends.isEmpty()) return "null";
        // The railway answers a whole day for a pair of stations: the day of the time given, and the next one when
        // leaving (the one before when arriving by), so a late night search still finds trains.
        List<String> days = new ArrayList<>();
        LocalDateTime base = LocalDateTime.ofInstant(java.time.Instant.ofEpochSecond(at), ISRAEL);
        days.add(base.toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE));
        days.add((arrive ? base.minusDays(1) : base.plusDays(1)).toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE));
        List<Job> jobs = new ArrayList<>();
        for (String a : starts) for (String b : ends) {
            if (a.equals(b)) continue;
            for (String day : days) {
                final String fa = a, fb = b, fd = day;
                Job j = new Job(); j.a = a; j.b = b;
                j.fut = pool.submit(new Callable<JSONObject>() {
                    @Override public JSONObject call() {
                        try { return ask(fa, fb, fd); } catch (Exception e) { kav.log("railway " + fa + ">" + fb + ": " + e); return null; }
                    }
                });
                jobs.add(j);
            }
        }
        boolean any = false;
        List<Cand> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Job j : jobs) {
            JSONObject answer = j.fut.get();
            if (answer == null) continue;
            any = true;
            JSONArray travels = answer.getJSONObject("result").optJSONArray("travels");
            if (travels == null) continue;
            double mIn = meters(fla, flo, lat(j.a), lon(j.a)) * 1.3, mOut = meters(lat(j.b), lon(j.b), tla, tlo) * 1.3;
            long wIn = Math.round(mIn / speed), wOut = Math.round(mOut / speed);
            for (int i = 0; i < travels.length(); i++) {
                JSONObject tr = travels.getJSONObject(i);
                JSONArray trains = tr.optJSONArray("trains");
                if (trains == null || trains.length() == 0) continue;
                if (trains.length() > (changes == 'f' ? 2 : 3)) continue;
                long dep = epoch(tr.getString("departureTime")), arr = epoch(tr.getString("arrivalTime"));
                if (arrive ? arr + wOut > at : dep - wIn < at) continue;
                if (!seen.add(j.a + ">" + j.b + "@" + dep)) continue;
                Cand c = new Cand();
                c.travel = tr; c.a = j.a; c.b = j.b; c.dep = dep; c.arr = arr; c.walkIn = wIn; c.walkOut = wOut; c.mIn = mIn; c.mOut = mOut;
                found.add(c);
            }
        }
        if (!any) throw new IllegalStateException("Israel Railways did not answer");
        // Leave out a route that another one beats: leaves no earlier, arrives no later, no more trains.
        List<Cand> kept = new ArrayList<>();
        for (Cand x : found) {
            boolean worse = false;
            for (Cand y : found) {
                if (y == x) continue;
                long xs = x.dep - x.walkIn, xe = x.arr + x.walkOut, ys = y.dep - y.walkIn, ye = y.arr + y.walkOut;
                int xt = x.travel.getJSONArray("trains").length(), yt = y.travel.getJSONArray("trains").length();
                boolean noWorse = ys >= xs && ye <= xe && yt <= xt;
                boolean strictly = ys > xs || ye < xe || yt < xt;
                if (noWorse && strictly) { worse = true; break; }
            }
            if (!worse) kept.add(x);
        }
        if (arrive) Collections.sort(kept, (a, b) -> Long.compare(b.arr, a.arr)); else Collections.sort(kept, (a, b) -> Long.compare(a.dep, b.dep));
        if (kept.size() > KEEP) kept = new ArrayList<>(kept.subList(0, KEEP));
        Collections.sort(kept, (a, b) -> Long.compare(a.dep - a.walkIn, b.dep - b.walkIn));
        if (kept.isEmpty()) return "null";
        JSONObject stops = new JSONObject(), lines = new JSONObject();
        JSONArray routes = new JSONArray();
        for (Cand c : kept) {
            JSONArray legs = new JSONArray();
            legs.put(new JSONObject().put("k", "w").put("dep", c.dep - c.walkIn).put("arr", c.dep).put("m", (int) c.mIn)
                .put("shape", encode(line(fla, flo, lat(c.a), lon(c.a)))));
            JSONArray trains = c.travel.getJSONArray("trains");
            // Live delays: each ride's times move by the minutes late the railway reports at its first and last station.
            // When that would make a change impossible (the next train leaves before this one arrives) the route keeps
            // its scheduled times.
            boolean live = true;
            long prevArr = 0;
            for (int i = 0; i < trains.length(); i++) {
                JSONObject tn = trains.getJSONObject(i);
                String from = String.valueOf(tn.getInt("orignStation")), to = String.valueOf(tn.getInt("destinationStation"));
                int dd = late(tn, from) == NONE ? 0 : Math.max(0, late(tn, from)), ad = late(tn, to) == NONE ? dd : late(tn, to);
                long dep = epoch(tn.getString("departureTime")) + dd * 60L;
                if (i > 0 && dep < prevArr) live = false;
                prevArr = epoch(tn.getString("arrivalTime")) + ad * 60L;
            }
            long lastArr = c.arr;
            for (int i = 0; i < trains.length(); i++) {
                JSONObject tn = trains.getJSONObject(i);
                String from = String.valueOf(tn.getInt("orignStation")), to = String.valueOf(tn.getInt("destinationStation"));
                if (!stations.containsKey(from) || !stations.containsKey(to)) throw new IllegalStateException("unknown station " + from + " or " + to);
                String number = String.valueOf(tn.getInt("trainNumber"));
                long sched = epoch(tn.getString("departureTime")), arrS = epoch(tn.getString("arrivalTime"));
                int dd = !live || late(tn, from) == NONE ? 0 : Math.max(0, late(tn, from));
                int ad = !live ? 0 : late(tn, to) == NONE ? dd : late(tn, to);
                long dep = sched + dd * 60L, arr = arrS + ad * 60L;
                lastArr = arr;
                JSONArray calls = new JSONArray().put(from);
                List<double[]> pts = line(lat(from), lon(from));
                JSONArray mid = tn.optJSONArray("stopStations");
                if (mid != null) for (int k = 0; k < mid.length(); k++) {
                    String sid = String.valueOf(mid.getJSONObject(k).optInt("stationId"));
                    if (!stations.containsKey(sid)) continue;
                    calls.put(sid); pts.add(new double[] {lat(sid), lon(sid)});
                }
                calls.put(to); pts.add(new double[] {lat(to), lon(to)});
                for (int k = 0; k < calls.length(); k++) {
                    String sid = calls.getString(k);
                    if (!stops.has(sid)) stops.put(sid, new JSONArray().put(sid).put(name(sid)).put(lat(sid)).put(lon(sid)));
                }
                String lineId = "t" + number;
                if (!lines.has(lineId)) lines.put(lineId, new JSONArray().put(number).put(name(to)).put("").put(name(from)).put("")
                    .put(Integer.parseInt(AGENCY)).put(2).put(RAIL));
                JSONObject ride = new JSONObject().put("k", "r").put("line", lineId).put("trip", number + "@" + sched).put("dep", dep).put("arr", arr)
                    .put("sdep", sched).put("head", name(to)).put("stops", calls).put("shape", encode(pts));
                // The railway's platforms at both ends of this ride, when it gives them: where to board and where it arrives.
                int fromPlat = tn.optInt("originPlatform", 0), toPlat = tn.optInt("destPlatform", 0);
                if (fromPlat > 0) ride.put("fp", String.valueOf(fromPlat));
                if (toPlat > 0) ride.put("tp", String.valueOf(toPlat));
                legs.put(ride);
            }
            legs.put(new JSONObject().put("k", "w").put("dep", lastArr).put("arr", lastArr + c.walkOut).put("m", (int) c.mOut)
                .put("shape", encode(line(lat(c.b), lon(c.b), tla, tlo))));
            routes.put(new JSONObject().put("dep", c.dep - c.walkIn).put("arr", lastArr + c.walkOut).put("legs", legs));
        }
        JSONObject agencies = new JSONObject().put(AGENCY, RAIL);
        return new JSONObject().put("it", routes).put("stops", stops).put("lines", lines).put("agencies", agencies).put("errors", new JSONArray()).toString();
    }
}
