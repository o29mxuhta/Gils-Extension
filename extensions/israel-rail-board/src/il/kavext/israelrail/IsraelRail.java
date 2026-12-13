package il.kavext.israelrail;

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
import java.util.concurrent.FutureTask;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.provider.Settings;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONArray;
import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;
import kav.kavapp.api.KavUi;

// Israel Railways' own times at the railway's stations, as a tab of its own, not as stops in Kav's Stops tab: the railway's platform
// and its delay in minutes for each train, from the railway's timetable service (rail-api.rail.co.il, the same public
// key its website sends). The railway gives each train's place only as the stations it last passed and comes to next, so
// there is no position on a map here, only times, platforms and delays. Stations are built in (the railway's own list,
// with its ids), so the stops don't depend on the network.
public class IsraelRail implements KavExtension {
    static final String URL_SEARCH = "https://rail-api.rail.co.il/rjpa/api/v1/timetable/searchTrain";
    static final String KEY = "5e64d66cf03f4547bcac5de2de06b566";
    static final ZoneId ISRAEL = ZoneId.of("Asia/Jerusalem");
    // One request answers a whole day for one pair of stations, so a station's board asks for the line's far ends and
    // keeps each answer for a while. These stations are the ends the trains of every line go toward.
    static final int[] ENDS = {1600, 1840, 7500, 5900, 680};
    static final long KEEP_MS = 120_000L;
    static final String STATIONS = "[[300,\"\\u05e4\\u05d0\\u05ea\\u05d9 \\u05de\\u05d5\\u05d3\\u05d9\\u05e2\\u05d9\\u05df\",31.893662,34.960791],[400,\"\\u05de\\u05d5\\u05d3\\u05d9\\u05e2\\u05d9\\u05df - \\u05de\\u05e8\\u05db\\u05d6\",31.901192,35.005744],[680,\"\\u05d9\\u05e8\\u05d5\\u05e9\\u05dc\\u05d9\\u05dd - \\u05d9\\u05e6\\u05d7\\u05e7 \\u05e0\\u05d1\\u05d5\\u05df\",31.78818,35.202444],[700,\"\\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05d7\\u05d9\\u05d9\\u05dd\",32.824874,35.064297],[1220,\"\\u05de\\u05e8\\u05db\\u05d6\\u05d9\\u05ea \\u05d4\\u05de\\u05e4\\u05e8\\u05e5\",32.793892,35.037152],[1240,\"\\u05d9\\u05d5\\u05e7\\u05e0\\u05e2\\u05dd - \\u05db\\u05e4\\u05e8 \\u05d9\\u05d4\\u05d5\\u05e9\\u05e2\",32.681534,35.124919],[1250,\"\\u05de\\u05d2\\u05d3\\u05dc \\u05d4\\u05e2\\u05de\\u05e7 - \\u05db\\u05e4\\u05e8 \\u05d1\\u05e8\\u05d5\\u05da\",32.64816,35.208421],[1260,\"\\u05e2\\u05e4\\u05d5\\u05dc\\u05d4\",32.621368,35.294197],[1280,\"\\u05d1\\u05d9\\u05ea \\u05e9\\u05d0\\u05df - \\u05d3\\u05d5\\u05d3 \\u05dc\\u05d5\\u05d9\",32.515045,35.488278],[1300,\"\\u05d7\\u05d5\\u05e6\\u05d5\\u05ea \\u05d4\\u05de\\u05e4\\u05e8\\u05e5\",32.80944,35.054525],[1400,\"\\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05de\\u05d5\\u05e6\\u05e7\\u05d9\\u05df\",32.833081,35.069947],[1500,\"\\u05e2\\u05db\\u05d5\",32.928293,35.08296],[1600,\"\\u05e0\\u05d4\\u05e8\\u05d9\\u05d4\",33.005017,35.098722],[1820,\"\\u05d0\\u05d7\\u05d9\\u05d4\\u05d5\\u05d3\",32.862271,35.122318],[1840,\"\\u05db\\u05e8\\u05de\\u05d9\\u05d0\\u05dc\",32.923722,35.300116],[2100,\"\\u05d7\\u05d9\\u05e4\\u05d4 - \\u05de\\u05e8\\u05db\\u05d6 \\u05d4\\u05e9\\u05de\\u05d5\\u05e0\\u05d4\",32.822229,34.997103],[2200,\"\\u05d7\\u05d9\\u05e4\\u05d4 - \\u05d1\\u05ea \\u05d2\\u05dc\\u05d9\\u05dd\",32.83061,34.98187],[2300,\"\\u05d7\\u05d9\\u05e4\\u05d4 - \\u05d7\\u05d5\\u05e3 \\u05d4\\u05db\\u05e8\\u05de\\u05dc\",32.793539,34.957531],[2500,\"\\u05e2\\u05ea\\u05dc\\u05d9\\u05ea\",32.692895,34.94044],[2800,\"\\u05d1\\u05e0\\u05d9\\u05de\\u05d9\\u05e0\\u05d4\",32.514485,34.949991],[2820,\"\\u05e7\\u05d9\\u05e1\\u05e8\\u05d9\\u05d4 - \\u05e4\\u05e8\\u05d3\\u05e1 \\u05d7\\u05e0\\u05d4\",32.485367,34.954061],[2940,\"\\u05e8\\u05e2\\u05e0\\u05e0\\u05d4 - \\u05de\\u05e2\\u05e8\\u05d1\",32.180012,34.850805],[2960,\"\\u05e8\\u05e2\\u05e0\\u05e0\\u05d4 - \\u05d3\\u05e8\\u05d5\\u05dd\",32.172592,34.886196],[3100,\"\\u05d7\\u05d3\\u05e8\\u05d4 - \\u05de\\u05e2\\u05e8\\u05d1\",32.438221,34.899365],[3300,\"\\u05e0\\u05ea\\u05e0\\u05d9\\u05d4\",32.320032,34.869243],[3310,\"\\u05e0\\u05ea\\u05e0\\u05d9\\u05d4 - \\u05e1\\u05e4\\u05d9\\u05e8\",32.278789,34.865261],[3400,\"\\u05d1\\u05d9\\u05ea \\u05d9\\u05d4\\u05d5\\u05e9\\u05e2\",32.262489,34.860116],[3500,\"\\u05d4\\u05e8\\u05e6\\u05dc\\u05d9\\u05d4\",32.163804,34.818448],[3600,\"\\u05ea\\u05dc \\u05d0\\u05d1\\u05d9\\u05d1 \\u2013 \\u05d4\\u05d0\\u05d5\\u05e0\\u05d9\\u05d1\\u05e8\\u05e1\\u05d9\\u05d8\\u05d4 - \\u05d0\\u05e7\\u05e1\\u05e4\\u05d5\",32.103661,34.804613],[3700,\"\\u05ea\\u05dc \\u05d0\\u05d1\\u05d9\\u05d1 - \\u05e1\\u05d1\\u05d9\\u05d3\\u05d5\\u05e8 \\u05de\\u05e8\\u05db\\u05d6\",32.083883,34.798323],[3900,\"\\u05d7\\u05d3\\u05e8\\u05d4 - \\u05de\\u05d6\\u05e8\\u05d7\",32.443813,34.95123],[4100,\"\\u05d1\\u05e0\\u05d9 \\u05d1\\u05e8\\u05e7\",32.103099,34.830144],[4170,\"\\u05e4\\u05ea\\u05d7 \\u05ea\\u05e7\\u05d5\\u05d5\\u05d4 - \\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05d0\\u05e8\\u05d9\\u05d4\",32.106201,34.863173],[4250,\"\\u05e4\\u05ea\\u05d7 \\u05ea\\u05e7\\u05d5\\u05d5\\u05d4 - \\u05e1\\u05d2\\u05d5\\u05dc\\u05d4\",32.112065,34.901297],[4300,\"\\u05e9\\u05d5\\u05de\\u05e8\\u05d5\\u05df - \\u05d8\\u05d9\\u05d9\\u05d1\\u05d4\",32.276401,34.99666],[4310,\"\\u05d8\\u05d9\\u05e8\\u05d4 -  \\u05db\\u05d5\\u05db\\u05d1 \\u05d9\\u05d0\\u05d9\\u05e8\",32.229768,34.97707],[4600,\"\\u05ea\\u05dc \\u05d0\\u05d1\\u05d9\\u05d1 - \\u05d4\\u05e9\\u05dc\\u05d5\\u05dd\",32.073516,34.793212],[4640,\"\\u05e6\\u05d5\\u05de\\u05ea \\u05d7\\u05d5\\u05dc\\u05d5\\u05df\",32.037112,34.776479],[4660,\"\\u05d7\\u05d5\\u05dc\\u05d5\\u05df - \\u05d5\\u05d5\\u05dc\\u05e4\\u05e1\\u05d5\\u05df\",32.035412,34.759706],[4680,\"\\u05d1\\u05ea \\u05d9\\u05dd - \\u05d0\\u05dc\\u05d9 \\u05db\\u05d4\\u05df - \\u05d9\\u05d5\\u05e1\\u05e4\\u05d8\\u05dc\",32.014591,34.762116],[4690,\"\\u05d1\\u05ea \\u05d9\\u05dd - \\u05d4\\u05e7\\u05d5\\u05de\\u05de\\u05d9\\u05d5\\u05ea\",32.000934,34.759487],[4800,\"\\u05db\\u05e4\\u05e8 \\u05d7\\u05d1\\\"\\u05d3\",31.993193,34.853015],[4900,\"\\u05ea\\u05dc \\u05d0\\u05d1\\u05d9\\u05d1 - \\u05d4\\u05d4\\u05d2\\u05e0\\u05d4\",32.054145,34.784817],[5000,\"\\u05dc\\u05d5\\u05d3\",31.945268,34.875158],[5010,\"\\u05e8\\u05de\\u05dc\\u05d4\",31.928838,34.877257],[5150,\"\\u05dc\\u05d5\\u05d3 - \\u05d2\\u05e0\\u05d9 \\u05d0\\u05d1\\u05d9\\u05d1\",31.967008,34.878719],[5200,\"\\u05e8\\u05d7\\u05d5\\u05d1\\u05d5\\u05ea\",31.908648,34.806405],[5300,\"\\u05d1\\u05d0\\u05e8 \\u05d9\\u05e2\\u05e7\\u05d1\",31.932913,34.828617],[5410,\"\\u05d9\\u05d1\\u05e0\\u05d4 - \\u05de\\u05d6\\u05e8\\u05d7\",31.86186,34.744095],[5800,\"\\u05d0\\u05e9\\u05d3\\u05d5\\u05d3 - \\u05e2\\u05d3 \\u05d4\\u05dc\\u05d5\\u05dd - \\u05de\\u05d8\\u05e8\\u05d5\\u05e4\\u05d5\\u05dc\",31.774014,34.666072],[5900,\"\\u05d0\\u05e9\\u05e7\\u05dc\\u05d5\\u05df\",31.676739,34.604851],[6150,\"\\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05de\\u05dc\\u05d0\\u05db\\u05d9 - \\u05d9\\u05d5\\u05d0\\u05d1\",31.755331,34.823378],[6300,\"\\u05d1\\u05d9\\u05ea \\u05e9\\u05de\\u05e9\",31.757808,34.989519],[6500,\"\\u05d9\\u05e8\\u05d5\\u05e9\\u05dc\\u05d9\\u05dd - \\u05d2\\u05df \\u05d4\\u05d7\\u05d9\\u05d5\\u05ea \\u05d4\\u05ea\\u05e0\\\"\\u05db\\u05d9\",31.744953,35.178133],[6700,\"\\u05d9\\u05e8\\u05d5\\u05e9\\u05dc\\u05d9\\u05dd - \\u05de\\u05dc\\u05d7\\u05d4\",31.747813,35.188161],[6900,\"\\u05de\\u05d6\\u05db\\u05e8\\u05ea \\u05d1\\u05ea\\u05d9\\u05d4\",31.842165,34.855981],[7000,\"\\u05e7\\u05e8\\u05d9\\u05d9\\u05ea \\u05d2\\u05ea\",31.603481,34.777919],[7300,\"\\u05d1\\u05d0\\u05e8 \\u05e9\\u05d1\\u05e2 - \\u05e6\\u05e4\\u05d5\\u05df - \\u05d4\\u05d0\\u05d5\\u05e0\\u05d9\\u05d1\\u05e8\\u05e1\\u05d9\\u05d8\\u05d4\",31.262022,34.809284],[7320,\"\\u05d1\\u05d0\\u05e8 \\u05e9\\u05d1\\u05e2 - \\u05de\\u05e8\\u05db\\u05d6\",31.243285,34.798395],[7500,\"\\u05d3\\u05d9\\u05de\\u05d5\\u05e0\\u05d4\",31.069142,35.011876],[8550,\"\\u05dc\\u05d4\\u05d1\\u05d9\\u05dd - \\u05e8\\u05d4\\u05d8\",31.369865,34.798278],[8600,\"\\u05e0\\u05de\\u05dc \\u05d4\\u05ea\\u05e2\\u05d5\\u05e4\\u05d4 \\u05d1\\u05df \\u05d2\\u05d5\\u05e8\\u05d9\\u05d5\\u05df (\\u05e0\\u05ea\\u05d1\\\"\\u05d2)\",32.000734,34.870729],[8700,\"\\u05db\\u05e4\\u05e8 \\u05e1\\u05d1\\u05d0 - \\u05e0\\u05d5\\u05e8\\u05d3\\u05d0\\u05d5\",32.167476,34.917377],[8800,\"\\u05e8\\u05d0\\u05e9 \\u05d4\\u05e2\\u05d9\\u05df - \\u05e6\\u05e4\\u05d5\\u05df\",32.120814,34.934787],[9000,\"\\u05d9\\u05d1\\u05e0\\u05d4 - \\u05de\\u05e2\\u05e8\\u05d1\",31.891236,34.73154],[9100,\"\\u05e8\\u05d0\\u05e9\\u05d5\\u05df \\u05dc\\u05e6\\u05d9\\u05d5\\u05df - \\u05d4\\u05e8\\u05d0\\u05e9\\u05d5\\u05e0\\u05d9\\u05dd\",31.948947,34.802677],[9200,\"\\u05d4\\u05d5\\u05d3 \\u05d4\\u05e9\\u05e8\\u05d5\\u05df - \\u05e1\\u05d5\\u05e7\\u05d5\\u05dc\\u05d5\\u05d1\",32.170271,34.901554],[9600,\"\\u05e9\\u05d3\\u05e8\\u05d5\\u05ea\",31.51523,34.586183],[9650,\"\\u05e0\\u05ea\\u05d9\\u05d1\\u05d5\\u05ea\",31.410595,34.571191],[9700,\"\\u05d0\\u05d5\\u05e4\\u05e7\\u05d9\\u05dd\",31.321891,34.633948],[9800,\"\\u05e8\\u05d0\\u05e9\\u05d5\\u05df \\u05dc\\u05e6\\u05d9\\u05d5\\u05df - \\u05de\\u05e9\\u05d4 \\u05d3\\u05d9\\u05d9\\u05df\",31.987929,34.75745]]";

    static final Map<String, String[]> names = new HashMap<>();
    static final Map<String, Object[]> held = new HashMap<>();  // "from>to" -> {when ms, JSONObject answer}
    static final ExecutorService pool = Executors.newFixedThreadPool(5);

    @Override public void start(final Kav kav) {
        try {
            JSONArray all = new JSONArray(STATIONS);
            for (int i = 0; i < all.length(); i++) {
                JSONArray s = all.getJSONArray(i);
                names.put(String.valueOf(s.getInt(0)), new String[] {s.getString(1)});
            }
        } catch (Exception e) { kav.log("stations unreadable: " + e); }
        // The rider's own tab (manifest page "board", "tab": true): Kav shows it only when the rider switches
        // "Show as a tab" on for it. It lists the railway's stations and opens one's board. Since 1.1.0 the extension
        // no longer adds stops to Kav's Stops tab or search (no board.provide), so Kav's own stations stand alone there.
        kav.screen("board", (ctx, args) -> new BoardScreen(kav, ctx).root());
        // A Home card for one station the rider picked themselves (settings view below). With none picked it shows a hint and
        // asks the railway for nothing.
        kav.card("home", (ctx, about) -> new HomeCard(kav, ctx).root());
        kav.settingsScreen((ctx, args) -> new StationPicker(kav, ctx).root());
        kav.log("Israel Railways boards ready");
    }

    static String stops() throws Exception {
        JSONArray all = new JSONArray(STATIONS), out = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONArray s = all.getJSONArray(i);
            out.put(new JSONObject().put("id", String.valueOf(s.getInt(0))).put("name", s.getString(1))
                .put("lat", s.getDouble(2)).put("lon", s.getDouble(3)).put("code", String.valueOf(s.getInt(0))).put("mode", 2));
        }
        JSONObject lines = new JSONObject().put("rail", new JSONObject().put("number", "\u05e8\u05db\u05d1\u05ea")
            .put("name", "\u05e8\u05db\u05d1\u05ea \u05d9\u05e9\u05e8\u05d0\u05dc").put("mode", 2));
        return new JSONObject().put("stops", out).put("lines", lines).toString();
    }

    // A request for a pair already on its way is joined, not repeated: a Home card or tab opened again while the first
    // answer is still coming adds no second request.
    static final Map<String, FutureTask<JSONObject>> inflight = new HashMap<>();

    static JSONObject ask(final int from, final int to) throws Exception {
        String key = from + ">" + to;
        synchronized (held) {
            Object[] h = held.get(key);
            if (h != null && System.currentTimeMillis() - (Long) h[0] < KEEP_MS) return (JSONObject) h[1];
        }
        FutureTask<JSONObject> task; boolean mine = false;
        synchronized (inflight) {
            task = inflight.get(key);
            if (task == null) {
                task = new FutureTask<JSONObject>(new Callable<JSONObject>() {
                    @Override public JSONObject call() throws Exception { return fetch(from, to); }
                });
                inflight.put(key, task);
                mine = true;
            }
        }
        if (mine) {
            try { task.run(); } finally { synchronized (inflight) { inflight.remove(key); } }
        }
        try { return task.get(); }
        catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            throw c instanceof Exception ? (Exception) c : e;
        }
    }

    static JSONObject fetch(int from, int to) throws Exception {
        String key = from + ">" + to;
        LocalDateTime now = LocalDateTime.now(ISRAEL);
        JSONObject body = new JSONObject().put("fromStation", String.valueOf(from)).put("toStation", String.valueOf(to))
            .put("date", now.format(DateTimeFormatter.ISO_LOCAL_DATE)).put("hour", now.format(DateTimeFormatter.ofPattern("HH:mm")))
            .put("scheduleType", "ByDeparture").put("systemType", "2").put("languageId", "Hebrew");
        HttpURLConnection c = (HttpURLConnection) new URL(URL_SEARCH).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(20_000);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("ocp-apim-subscription-key", KEY);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Kav Israel Railways boards extension)");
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

    // The railway's trains leaving a station from `from`: the first train of every route found, once per train and
    // departure, its platform at the station and, when the railway gives one, the delay at it.
    static String departures(JSONObject in, final Kav kav) throws Exception {
        final String stop = in.optString("stop");
        long from = in.optLong("from", System.currentTimeMillis() / 1000);
        int limit = in.optInt("limit", 20);
        final int station = Integer.parseInt(stop);
        List<Future<JSONObject>> asks = new ArrayList<>();
        for (final int end : ENDS) {
            if (end == station) continue;
            asks.add(pool.submit(new Callable<JSONObject>() {
                @Override public JSONObject call() {
                    try { return ask(station, end); } catch (Exception e) { kav.log("railway " + station + ">" + end + ": " + e); return null; }
                }
            }));
        }
        boolean any = false;
        Set<String> seen = new HashSet<>();
        JSONArray out = new JSONArray();
        List<JSONObject> rows = new ArrayList<>();
        for (Future<JSONObject> f : asks) {
            JSONObject answer = f.get();
            if (answer == null) continue;
            any = true;
            JSONArray travels = answer.getJSONObject("result").optJSONArray("travels");
            if (travels == null) continue;
            for (int i = 0; i < travels.length(); i++) {
                JSONArray trains = travels.getJSONObject(i).optJSONArray("trains");
                if (trains == null || trains.length() == 0) continue;
                JSONObject t = trains.getJSONObject(0);
                if (t.optInt("orignStation") != station) continue;
                long time = epoch(t.getString("departureTime"));
                String id = t.optString("trainNumber") + "@" + time;
                if (!seen.add(id)) continue;
                long delay = 0;
                JSONArray eta = t.optJSONArray("etaDiffTimes");
                if (eta != null) for (int k = 0; k < eta.length(); k++)
                    if (eta.getJSONObject(k).optInt("stationId") == station) delay = eta.getJSONObject(k).optLong("difMin") * 60L;
                JSONObject row = new JSONObject().put("line", "rail").put("time", time).put("trip", id);
                if (delay != 0) row.put("estimated", time + delay);
                int platform = t.optInt("originPlatform", 0);
                if (platform > 0) row.put("platform", String.valueOf(platform));
                JSONArray route = t.optJSONArray("routeStations");
                if (route != null && route.length() > 0) {
                    String[] last = names.get(String.valueOf(route.getJSONObject(route.length() - 1).optInt("stationId")));
                    if (last != null) row.put("headsign", last[0]);
                }
                if (time + delay >= from - 60) rows.add(row);
            }
        }
        if (!any) throw new IllegalStateException("Israel Railways did not answer");
        Collections.sort(rows, (a, b) -> Long.compare(a.optLong("estimated", a.optLong("time")), b.optLong("estimated", b.optLong("time"))));
        for (int i = 0; i < rows.size() && i < limit; i++) out.put(rows.get(i));
        return out.length() == 0 ? "null" : out.toString();
    }

    // The tab's screen: a station search, the stations, and one station's next trains with platform and delay.
    static final class BoardScreen {
        static final long REQUEST_MS = 12_000L;
        static final long MAX_FIX_NS = 20_000_000_000L;
        static final long SORT_MS = 10 * 60_000L;
        final Kav kav; final Context ctx; final KavUi ui; final Handler main = new Handler(Looper.getMainLooper());
        final LinearLayout list, locationRow; final KavUi.Pages pages; final View first;
        final Runnable timedOut = () -> finishLocation(null);
        final Runnable expired = () -> { byDistance = null; fill(); showLocationRow(null); };
        String filter = "";
        List<Station> byDistance;
        LocationManager manager;
        LocationListener listener;
        CancellationSignal signal;
        int request;
        boolean locating;

        BoardScreen(Kav kav, Context ctx) {
            this.kav = kav; this.ctx = ctx; this.ui = kav.ui();
            list = column(); locationRow = column(); LinearLayout top = column();
            ScrollView scroll = new ScrollView(ctx) {
                @Override protected void onWindowVisibilityChanged(int visibility) {
                    super.onWindowVisibilityChanged(visibility);
                    if (visibility != View.VISIBLE && locating) cancelLocation();
                    if (visibility == View.VISIBLE && isAttachedToWindow() && !locating) {
                        if (!locationAllowed() && byDistance != null) {
                            main.removeCallbacks(expired);
                            byDistance = null;
                            fill();
                        }
                        showLocationRow(null);
                    }
                }
            };
            top.addView(ui.header(ctx, "לוחות רכבת ישראל"));
            top.addView(ui.textField(ctx, "", "חיפוש תחנה", v -> { filter = v == null ? "" : v.trim(); fill(); }));
            top.addView(locationRow);
            top.addView(list); scroll.addView(top); first = scroll;
            pages = ui.pages(ctx, first);
            pages.view().addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { fill(); showLocationRow(null); }
                @Override public void onViewDetachedFromWindow(View v) {
                    cancelLocation();
                    main.removeCallbacks(expired);
                    byDistance = null;
                }
            });
            showLocationRow(null);
            fill();
        }

        View root() { return pages.view(); }

        LinearLayout column() { LinearLayout l = new LinearLayout(ctx); l.setOrientation(LinearLayout.VERTICAL); return l; }

        boolean locationAllowed() {
            return ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }

        void showLocationRow(String message) {
            locationRow.removeAllViews();
            if (locating) {
                locationRow.addView(ui.row(ctx, "clock", "מאתר את המיקום…", "הרשימה תתעדכן כשיימצא מיקום", null));
            } else if (!locationAllowed() && message != null) {
                locationRow.addView(ui.row(ctx, "settings", "הגדרות מיקום של Kav", message, this::openPermissionSettings));
            } else {
                String title = byDistance == null ? "מיין לפי המיקום שלי" : "עדכן מיון לפי המיקום שלי";
                locationRow.addView(ui.row(ctx, "pin", title, message, this::locate));
            }
        }

        void openPermissionSettings() {
            try {
                // This opens Android's app details, not a permission prompt; the rider decides under Permissions.
                ctx.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", ctx.getPackageName(), null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException ignored) {
                showLocationRow("פתח את הרשאות Kav בהגדרות Android, ואז חזור ונסה שוב");
            }
        }

        void locate() {
            if (locating || !first.isShown() || first.getWindowVisibility() != View.VISIBLE) return;
            if (!locationAllowed()) {
                showLocationRow("כדי למיין לפי קרבה, אפשר גישה למיקום תחת הרשאות, ואז חזור ונסה שוב");
                return;
            }
            byDistance = null;
            main.removeCallbacks(expired);
            fill();
            locating = true;
            int id = ++request;
            showLocationRow(null);
            try {
                manager = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
                String provider = provider(manager, ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED);
                if (provider == null) { finishLocation(null); return; }
                main.postDelayed(timedOut, REQUEST_MS);
                if (Build.VERSION.SDK_INT >= 30) {
                    signal = new CancellationSignal();
                    manager.getCurrentLocation(provider, signal, ctx.getMainExecutor(), fix -> {
                        if (locating && id == request) finishLocation(fix);
                    });
                } else {
                    listener = new LocationListener() {
                        @Override public void onLocationChanged(Location fix) { if (locating && id == request) finishLocation(fix); }
                        @Override public void onProviderDisabled(String p) { if (locating && id == request) finishLocation(null); }
                        @Override public void onProviderEnabled(String p) { }
                        @Override public void onStatusChanged(String p, int status, Bundle extras) { }
                    };
                    manager.requestSingleUpdate(provider, listener, Looper.getMainLooper());
                }
            } catch (RuntimeException ignored) { finishLocation(null); }
        }

        static String provider(LocationManager manager, boolean precise) {
            if (manager == null) return null;
            // Literal platform provider name works on Android 12+ without linking the API-31 constant on older phones.
            String[] order = precise ? new String[] {"fused", "gps", "network"} : new String[] {"fused", "network", "gps"};
            for (String p : order) {
                try {
                    if (manager.getAllProviders().contains(p) && manager.isProviderEnabled(p)) return p;
                } catch (RuntimeException ignored) { }
            }
            return null;
        }

        void cancelLocation() {
            ++request;
            locating = false;
            main.removeCallbacks(timedOut);
            if (signal != null) { signal.cancel(); signal = null; }
            if (listener != null && manager != null) {
                try { manager.removeUpdates(listener); } catch (RuntimeException ignored) { }
            }
            listener = null;
            manager = null;
        }

        void finishLocation(Location fix) {
            cancelLocation();
            if (!first.isShown() || first.getWindowVisibility() != View.VISIBLE) return;
            if (!locationAllowed()) {
                showLocationRow("כדי למיין לפי קרבה, אפשר גישה למיקום תחת הרשאות, ואז חזור ונסה שוב");
                return;
            }
            if (fix != null && fresh(SystemClock.elapsedRealtimeNanos(), fix.getElapsedRealtimeNanos(), fix.getLatitude(), fix.getLongitude())) {
                try {
                    byDistance = stations(fix.getLatitude(), fix.getLongitude());
                    long ageMs = (SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos()) / 1_000_000L;
                    main.postDelayed(expired, SORT_MS - ageMs);
                    fill();
                    showLocationRow("מסודר לפי מרחק בקו אווירי");
                    return;
                } catch (Exception ignored) { }
            }
            showLocationRow("לא נמצא מיקום עדכני. ודא שהמיקום במכשיר מופעל ונסה שוב");
        }

        static boolean fresh(long now, long when, double lat, double lon) {
            return when > 0 && when <= now && now - when <= MAX_FIX_NS
                && lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180;
        }

        static double metres(double a, double b, double c, double d) {
            double y = Math.sin(Math.toRadians(c - a) / 2), x = Math.sin(Math.toRadians(d - b) / 2);
            double h = y * y + Math.cos(Math.toRadians(a)) * Math.cos(Math.toRadians(c)) * x * x;
            return 12_742_000.0 * Math.asin(Math.sqrt(Math.min(1.0, h)));
        }

        static final class Station {
            final int id; final String name; final double distance;
            Station(int id, String name, double distance) { this.id = id; this.name = name; this.distance = distance; }
        }

        static List<Station> stations(Double lat, Double lon) throws Exception {
            List<Station> rows = new ArrayList<>();
            JSONArray all = new JSONArray(STATIONS);
            for (int i = 0; i < all.length(); i++) {
                JSONArray s = all.getJSONArray(i);
                rows.add(new Station(s.getInt(0), s.getString(1), lat == null ? -1 : metres(lat, lon, s.getDouble(2), s.getDouble(3))));
            }
            if (lat != null) Collections.sort(rows, (a, b) -> Double.compare(a.distance, b.distance));
            return rows;
        }

        void fill() {
            list.removeAllViews();
            try {
                for (Station s : byDistance != null ? byDistance : stations(null, null)) {
                    if (!filter.isEmpty() && !s.name.contains(filter)) continue;
                    list.addView(ui.row(ctx, "train", s.name, null, () -> {
                        if (locating) { cancelLocation(); showLocationRow(null); }
                        pages.forward(board(s.id, s.name));
                    }));
                }
            } catch (Exception e) { kav.log("board list: " + e); }
        }

        View board(final int id, String name) {
            final LinearLayout col = column(); ScrollView sv = new ScrollView(ctx); sv.addView(col);
            col.addView(ui.row(ctx, "list", "\u05d7\u05d6\u05e8\u05d4 \u05dc\u05e8\u05e9\u05d9\u05de\u05d4", null, () -> pages.back(first)));
            col.addView(ui.header(ctx, name));
            col.addView(ui.row(ctx, "clock", "\u05d8\u05d5\u05e2\u05df\u2026", null, null));
            new Thread(() -> {
                final List<String[]> rows = new ArrayList<>(); String err = null;
                try {
                    String out = departures(new JSONObject().put("stop", String.valueOf(id)).put("limit", 12), kav);
                    JSONArray a = "null".equals(out) ? new JSONArray() : new JSONArray(out);
                    DateTimeFormatter f = DateTimeFormatter.ofPattern("HH:mm");
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject r = a.getJSONObject(i);
                        long t = r.optLong("estimated", r.getLong("time"));
                        long late = r.has("estimated") ? (r.getLong("estimated") - r.getLong("time")) / 60 : 0;
                        String title = java.time.Instant.ofEpochSecond(t).atZone(ISRAEL).format(f)
                            + (late != 0 ? "  (" + (late > 0 ? "+" : "") + late + " \u05d3\u05e7\u05f3)" : "");
                        String sub = (r.has("platform") ? "\u05e8\u05e6\u05d9\u05e3 " + r.getString("platform") : "")
                            + (r.has("headsign") ? (r.has("platform") ? " \u00b7 " : "") + "\u05dc\u05db\u05d9\u05d5\u05d5\u05df " + r.getString("headsign") : "");
                        rows.add(new String[] {"train", title, sub});
                    }
                    if (rows.isEmpty()) rows.add(new String[] {"info", "\u05d0\u05d9\u05df \u05d9\u05e6\u05d9\u05d0\u05d5\u05ea \u05e7\u05e8\u05d5\u05d1\u05d5\u05ea", null});
                } catch (Exception e) { err = String.valueOf(e); kav.log("board " + id + ": " + e); }
                final String error = err;
                main.post(() -> {
                    col.removeViewAt(2);
                    if (error != null) col.addView(ui.row(ctx, "warning", "\u05e8\u05db\u05d1\u05ea \u05d9\u05e9\u05e8\u05d0\u05dc \u05dc\u05d0 \u05e2\u05e0\u05ea\u05d4", "\u05e0\u05e1\u05d4 \u05e9\u05d5\u05d1 \u05de\u05d0\u05d5\u05d7\u05e8 \u05d9\u05d5\u05ea\u05e8", null));
                    else for (String[] r : rows) col.addView(ui.row(ctx, r[0], r[1], r[2], null));  // KavUi only on the main thread
                });
            }, "israelrail-board").start();
            return sv;
        }
    }

    static final String PREFS = "israelrail";
    static final String KEY_ID = "homeStation", KEY_NAME = "homeStationName";
    // The Home card's last answer, kept so passive Home views within KEEP_HOME_MS make no request at all.
    static final long KEEP_HOME_MS = 180_000L;
    static final Map<Integer, Object[]> homeHeld = new HashMap<>();   // station -> {when ms, String[][] rows}

    static android.content.SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    // One row of the card: {title, subtitle}, from a departures() answer.
    static List<String[]> rowsOf(String out, int limit) throws Exception {
        List<String[]> rows = new ArrayList<>();
        JSONArray a = "null".equals(out) ? new JSONArray() : new JSONArray(out);
        DateTimeFormatter f = DateTimeFormatter.ofPattern("HH:mm");
        for (int i = 0; i < a.length() && rows.size() < limit; i++) {
            JSONObject r = a.getJSONObject(i);
            long t = r.optLong("estimated", r.getLong("time"));
            long late = r.has("estimated") ? (r.getLong("estimated") - r.getLong("time")) / 60 : 0;
            String title = java.time.Instant.ofEpochSecond(t).atZone(ISRAEL).format(f)
                + (late != 0 ? "  (" + (late > 0 ? "+" : "") + late + " \u05d3\u05e7\u05f3)" : "");
            String sub = (r.has("platform") ? "\u05e8\u05e6\u05d9\u05e3 " + r.getString("platform") : "")
                + (r.has("headsign") ? (r.has("platform") ? " \u00b7 " : "") + "\u05dc\u05db\u05d9\u05d5\u05d5\u05df " + r.getString("headsign") : "");
            rows.add(new String[] {title, sub});
        }
        return rows;
    }

    // The Home card. Made on the main thread and returned at once; the railway is asked on a worker thread and the rows are
    // added back on the main thread (KavUi only there). Nothing is asked until the rider has picked a station, and a
    // fresh enough answer is reused.
    static final class HomeCard {
        final Kav kav; final Context ctx; final KavUi ui; final Handler main = new Handler(Looper.getMainLooper());
        final LinearLayout col; final View root;

        HomeCard(Kav kav, Context ctx) {
            this.kav = kav; this.ctx = ctx; this.ui = kav.ui();
            col = new LinearLayout(ctx); col.setOrientation(LinearLayout.VERTICAL);
            android.content.SharedPreferences p = prefs(ctx);
            final int id = p.getInt(KEY_ID, 0); final String name = p.getString(KEY_NAME, "");
            if (id == 0) {
                col.addView(ui.row(ctx, "train", "\u05e8\u05db\u05d1\u05ea \u05d9\u05e9\u05e8\u05d0\u05dc",
                    "\u05d1\u05d7\u05e8 \u05ea\u05d7\u05e0\u05d4 \u05d1\u05d4\u05d2\u05d3\u05e8\u05d5\u05ea \u05d4\u05ea\u05d5\u05e1\u05e3", null));
                root = ui.card(ctx, col);
                return;
            }
            col.addView(ui.header(ctx, name));
            List<String[]> cached = null;
            synchronized (homeHeld) {
                Object[] h = homeHeld.get(id);
                if (h != null && System.currentTimeMillis() - (Long) h[0] < KEEP_HOME_MS) cached = (List<String[]>) h[1];
            }
            if (cached != null) show(cached, null);
            else {
                col.addView(ui.row(ctx, "clock", "\u05d8\u05d5\u05e2\u05df\u2026", null, null));
                new Thread(() -> {
                    List<String[]> rows = null; String err = null;
                    try {
                        rows = rowsOf(departures(new JSONObject().put("stop", String.valueOf(id)).put("limit", 3), kav), 3);
                        synchronized (homeHeld) { homeHeld.put(id, new Object[] {System.currentTimeMillis(), rows}); }
                    } catch (Exception e) { err = String.valueOf(e); kav.log("home card " + id + ": " + e); }
                    final List<String[]> r = rows; final String error = err;
                    main.post(() -> { col.removeViewAt(1); show(r, error); });
                }, "israelrail-home").start();
            }
            root = ui.card(ctx, col);
        }

        // Main thread only.
        void show(List<String[]> rows, String error) {
            if (error != null) { col.addView(ui.row(ctx, "warning", "\u05e8\u05db\u05d1\u05ea \u05d9\u05e9\u05e8\u05d0\u05dc \u05dc\u05d0 \u05e2\u05e0\u05ea\u05d4", "\u05e0\u05e1\u05d4 \u05e9\u05d5\u05d1 \u05de\u05d0\u05d5\u05d7\u05e8 \u05d9\u05d5\u05ea\u05e8", null)); return; }
            if (rows.isEmpty()) { col.addView(ui.row(ctx, "info", "\u05d0\u05d9\u05df \u05d9\u05e6\u05d9\u05d0\u05d5\u05ea \u05e7\u05e8\u05d5\u05d1\u05d5\u05ea", null, null)); return; }
            for (String[] r : rows) col.addView(ui.row(ctx, "train", r[0], r[1].isEmpty() ? null : r[1], null));
        }

        View root() { return root; }
    }

    // The settings view: the rider picks the Home card's station from the railway's own list, by its id. Nothing is guessed
    // from a place or a nearby stop.
    static final class StationPicker {
        final Kav kav; final Context ctx; final KavUi ui; final LinearLayout list; final LinearLayout status; final View root;
        String filter = "";

        StationPicker(Kav kav, Context ctx) {
            this.kav = kav; this.ctx = ctx; this.ui = kav.ui();
            LinearLayout top = new LinearLayout(ctx); top.setOrientation(LinearLayout.VERTICAL);
            status = new LinearLayout(ctx); status.setOrientation(LinearLayout.VERTICAL);
            list = new LinearLayout(ctx); list.setOrientation(LinearLayout.VERTICAL);
            top.addView(ui.header(ctx, "\u05ea\u05d7\u05e0\u05d4 \u05dc\u05db\u05e8\u05d8\u05d9\u05e1 \u05d1\u05de\u05e1\u05da \u05d4\u05d1\u05d9\u05ea"));
            top.addView(status);
            top.addView(ui.textField(ctx, "", "\u05d7\u05d9\u05e4\u05d5\u05e9 \u05ea\u05d7\u05e0\u05d4", v -> { filter = v == null ? "" : v.trim(); fill(); }));
            top.addView(list);
            root = top;
            refreshStatus(); fill();
        }

        View root() { return root; }

        void refreshStatus() {
            status.removeAllViews();
            android.content.SharedPreferences p = prefs(ctx);
            if (p.getInt(KEY_ID, 0) == 0) status.addView(ui.row(ctx, "info", "\u05dc\u05d0 \u05e0\u05d1\u05d7\u05e8\u05d4 \u05ea\u05d7\u05e0\u05d4", null, null));
            else {
                status.addView(ui.row(ctx, "check", "\u05e0\u05d1\u05d7\u05e8\u05d4: " + p.getString(KEY_NAME, ""), null, null));
                status.addView(ui.row(ctx, "delete", "\u05e0\u05d9\u05e7\u05d5\u05d9 \u05d4\u05d1\u05d7\u05d9\u05e8\u05d4", null, () -> {
                    prefs(ctx).edit().remove(KEY_ID).remove(KEY_NAME).apply(); refreshStatus();
                }));
            }
        }

        void fill() {
            list.removeAllViews();
            try {
                JSONArray all = new JSONArray(STATIONS);
                for (int i = 0; i < all.length(); i++) {
                    JSONArray s = all.getJSONArray(i);
                    final String name = s.getString(1); final int id = s.getInt(0);
                    if (!filter.isEmpty() && !name.contains(filter)) continue;
                    list.addView(ui.row(ctx, "train", name, null, () -> {
                        prefs(ctx).edit().putInt(KEY_ID, id).putString(KEY_NAME, name).apply(); refreshStatus();
                    }));
                }
            } catch (Exception e) { kav.log("picker: " + e); }
        }
    }
}
