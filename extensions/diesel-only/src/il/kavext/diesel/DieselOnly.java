package il.kavext.diesel;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// Hides routes that ride a bus line whose buses are mostly electric (soft) or include an electric one (strict).
// Fuel type: data.gov.il, dataset "vehicles over 3.5 tonnes" (resource cd3acc5c-...), field sug_delek_nm, by plate
// (mispar_rechev). Which buses a line has: kav.vehicles for that line, live. The rule itself only reads memory, as a
// route rule must answer within 150 ms; a line not looked at yet passes this time and is checked in the background.
public class DieselOnly implements KavExtension {
    private static final String REGISTRY = "https://data.gov.il/api/3/action/datastore_search";
    private static final String RESOURCE = "cd3acc5c-03c3-4c89-9c54-d40f93c0d790";
    private static final long FRESH_MS = 20 * 60 * 1000L;

    // A line's picture: how many of its live buses with a known fuel are electric, and how many are known.
    private static final class LineInfo {
        final int electric, known;
        final long at;
        LineInfo(int electric, int known, long at) { this.electric = electric; this.known = known; this.at = at; }
    }

    private Kav kav;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Map<Long, Boolean> electricPlate = new ConcurrentHashMap<>(); // plate number -> is electric
    private final Set<Long> notInRegistry = ConcurrentHashMap.newKeySet();
    private final Map<String, LineInfo> lines = new ConcurrentHashMap<>();
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private volatile boolean enabled = true;
    private volatile boolean strict = false;

    @Override public void start(Kav kav) {
        this.kav = kav;
        read(kav.settings());
        kav.onSettings(this::read);
        kav.provide("results.filter", this::filter);
        kav.log("diesel only ready");
    }

    private void read(String json) {
        try {
            JSONObject s = new JSONObject(json == null || json.equals("null") ? "{}" : json);
            enabled = s.optBoolean("enabled", true);
            strict = "strict".equals(s.optString("mode", "soft"));
        } catch (Exception ignored) { }
    }

    // Answer per route: false/a reason string drops it, true keeps it.
    private String filter(String input) throws Exception {
        JSONArray routes = new JSONObject(input).getJSONArray("routes");
        JSONArray out = new JSONArray();
        long now = System.currentTimeMillis();
        for (int i = 0; i < routes.length(); i++) {
            Object answer = Boolean.TRUE;
            if (enabled) {
                JSONArray legs = routes.getJSONObject(i).optJSONArray("legs");
                for (int j = 0; legs != null && j < legs.length(); j++) {
                    JSONObject leg = legs.optJSONObject(j);
                    if (leg == null || !"ride".equals(leg.optString("kind")) || leg.optInt("mode", 3) != 3) continue;
                    String number = leg.optString("lineNumber", "").trim();
                    if (number.isEmpty()) continue;
                    LineInfo info = lines.get(number);
                    if (info == null || now - info.at > FRESH_MS) enqueue(number);
                    if (info == null || info.known == 0) continue;
                    boolean hide = strict ? info.electric > 0 : info.electric * 2 > info.known;
                    if (hide) {
                        answer = "Line " + number + ": " + info.electric + " of " + info.known + " buses on the road now are electric";
                        break;
                    }
                }
            }
            out.put(answer);
        }
        return out.toString();
    }

    private void enqueue(String number) {
        if (!queued.add(number)) return;
        pool.execute(() -> {
            try { check(number); }
            catch (Throwable t) { kav.log("line " + number + ": " + t); }
            finally { queued.remove(number); }
        });
    }

    // The line's live buses, their fuel from the cache or the registry, and the line's counts.
    private void check(String number) throws Exception {
        String json = kav.vehicles(new JSONObject().put("line", number).toString());
        if (json == null || json.equals("null")) return; // Kav's live source can't be reached: look again later
        JSONArray buses = new JSONArray(json);
        List<Long> plates = new ArrayList<>();
        for (int i = 0; i < buses.length(); i++) {
            long p = plate(buses.getJSONObject(i).optString("plate", ""));
            if (p > 0 && !plates.contains(p)) plates.add(p);
        }
        List<Long> ask = new ArrayList<>();
        for (long p : plates) if (!electricPlate.containsKey(p) && !notInRegistry.contains(p)) ask.add(p);
        for (int i = 0; i < ask.size(); i += 50) lookup(ask.subList(i, Math.min(ask.size(), i + 50)));
        int electric = 0, known = 0;
        for (long p : plates) {
            Boolean e = electricPlate.get(p);
            if (e == null) continue;
            known++;
            if (e) electric++;
        }
        lines.put(number, new LineInfo(electric, known, System.currentTimeMillis()));
    }

    // "12-345-67" -> 1234567; 0 when it is not a plate.
    private static long plate(String s) {
        String d = s.replaceAll("[^0-9]", "");
        if (d.isEmpty() || d.length() > 9) return 0;
        return Long.parseLong(d);
    }

    private void lookup(List<Long> plates) throws Exception {
        JSONArray list = new JSONArray();
        for (long p : plates) list.put(p);
        String filters = new JSONObject().put("mispar_rechev", list).toString();
        String url = REGISTRY + "?resource_id=" + RESOURCE + "&limit=" + plates.size()
            + "&fields=mispar_rechev,sug_delek_nm&filters=" + URLEncoder.encode(filters, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(12000);
        c.setRequestProperty("Accept", "application/json");
        try {
            if (c.getResponseCode() != 200) throw new Exception("data.gov.il answered " + c.getResponseCode());
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            JSONArray rec = new JSONObject(sb.toString()).getJSONObject("result").getJSONArray("records");
            Set<Long> found = new HashSet<>();
            for (int i = 0; i < rec.length(); i++) {
                JSONObject o = rec.getJSONObject(i);
                long p = o.optLong("mispar_rechev");
                electricPlate.put(p, "חשמל".equals(o.optString("sug_delek_nm", "").trim()));
                found.add(p);
            }
            for (long p : plates) if (!found.contains(p)) notInRegistry.add(p);
        } finally {
            c.disconnect();
        }
    }
}
