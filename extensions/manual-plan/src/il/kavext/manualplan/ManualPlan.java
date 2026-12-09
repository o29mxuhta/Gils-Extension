package il.kavext.manualplan;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.zip.GZIPInputStream;

import org.json.JSONArray;
import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;
import kav.kavapp.api.KavMap;

// Manual plan (תכנון ידני): plan a route yourself, line by line, from Kav issue 129.
//
// Case 1, a chain of your own: add the lines you want to take, each with the stop you get on and the stop you
// get off at. The page shows the next departures of your line at the boarding stop and everything leaving the
// transfer stop, with live times where Kav has them, so a bus that came off-schedule can be checked against what
// it connects to. "Show on the map" marks the stops and links them on Kav's Live map; a line's row opens Kav's own
// line page with the line's real shape.
//
// Case 2, destination = a line: pick a line (and direction) and the extension finds the best way to any of its
// stops, not a specific one. The line's stops come from Kav's public weekly timetable file (KAV6, the same file
// Kav downloads from GitHub, checked against its published checksum, refreshed about weekly); the routes to its
// stops come from Kav's own planner, so those searches go to Kav's server as any Kav search does.
public class ManualPlan implements KavExtension {
    static final String BASE = "https://github.com/ImNoammm/kav/releases/download/timetable/";
    static final long REFRESH_S = 6L * 86_400, STALE_S = 21L * 86_400;

    private Kav kav;
    private boolean he;
    private final Handler main = new Handler(Looper.getMainLooper());

    // The chain (case 1).
    static final class Stop { String ref, name; double lat, lon; }
    static final class Leg { String line; Stop board, alight; }
    private final List<Leg> legs = new ArrayList<>();

    // Destination = a line (case 2).
    private Stop from;                 // null: the phone's current location
    private String destLine = "";
    private List<int[]> dirs;          // per direction: ordered stop indices of a representative trip
    private String[] dirNames;         // per direction: its last stop's name
    private int chosenDir = -1;
    private final List<JSONObject> results = new ArrayList<>(); // {stopName, lat, lon, arr, dep, chain}
    private String status = "";

    // Departures loaded off the main thread: leg index -> lines to show.
    private final HashMap<Integer, List<String>> boardDeps = new HashMap<>();
    private final HashMap<Integer, List<String>> alightDeps = new HashMap<>();

    private LinearLayout body;
    private Context bodyCtx;
    private boolean wizard = false;
    private String draftLine = "";
    private Stop draftBoard, draftAlight;

    private String S(String heb, String en) { return he ? heb : en; }

    @Override public void start(final Kav kav) {
        this.kav = kav;
        this.he = "he".equals(kav.locale());
        loadLegs();
        kav.screen("plan", (ctx, args) -> openBody(ctx));
        kav.card("home", (ctx, about) -> kav.ui().card(ctx, kav.ui().row(ctx, "list",
            S("תכנון ידני", "Manual plan"),
            legs.isEmpty() ? S("בנה מסלול בעצמך, קו אחרי קו", "Build a route yourself, line by line")
                           : legs.size() + (legs.size() == 1 ? S(" קו במסלול", " line in the route") : S(" קווים במסלול", " lines in the route")),
            () -> kav.ui().sheet(ctx, S("תכנון ידני", "Manual plan"), openBody(ctx)))));
        kav.log("Manual plan ready");
    }

    // The planner body, for the page and for the Home row's sheet. Built fast; departures load in the background.
    private View openBody(Context ctx) {
        ScrollView scroll = new ScrollView(ctx);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) kav.ui().dp("gap4");
        box.setPadding(pad, pad / 2, pad, pad);
        scroll.addView(box);
        this.body = box;
        this.bodyCtx = ctx;
        this.wizard = false;
        buildMain();
        refreshDepartures();
        return scroll;
    }

    private void refreshUI() {
        main.post(() -> { if (body != null) { if (wizard) buildWizard(); else buildMain(); } });
    }

    private TextView note(Context ctx, String text) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextColor(kav.ui().color("textSecondary"));
        t.setTextSize(ui2("caption"));
        int g = (int) kav.ui().dp("gap2");
        t.setPadding(g, g / 2, g, g / 2);
        return t;
    }

    private float ui2(String size) { return kav.ui().textSize(size); }

    // ---- main body ----

    private void buildMain() {
        final Context ctx = bodyCtx;
        body.removeAllViews();
        if (legs.isEmpty()) {
            body.addView(note(ctx, S("בנה מסלול בעצמך, קו אחרי קו, בלי להסתמך על תכנון אוטומטי. מוסיפים קו, בוחרים תחנת עלייה וירידה, ורואים את היציאות הקרובות שלו.",
                "Build a route yourself, line by line, without relying on automatic planning. Add a line, pick where you get on and off, and see its next departures.")));
        }
        for (int i = 0; i < legs.size(); i++) body.addView(legCard(ctx, i));
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        addBtn(btns, kav.ui().button(ctx, S("הוסף קו", "Add a line"), true, () -> { wizard = true; draftLine = ""; draftBoard = null; draftAlight = null; refreshUI(); }), 3);
        if (!legs.isEmpty()) {
            addBtn(btns, kav.ui().button(ctx, S("הצג על המפה", "Show on the map"), false, this::drawOnMap), 3);
            addBtn(btns, kav.ui().button(ctx, S("נקה", "Clear"), false, () -> {
                legs.clear(); saveLegs(); kav.map().clear(); refreshUI();
            }), 2);
        }
        addRow(btns);

        body.addView(kav.ui().header(ctx, S("יעד: קו", "Destination: a line")));
        body.addView(note(ctx, S("מוצאים מסלול לתחנה כלשהי של הקו, לא לתחנה ספציפית (למשל הרק\"ל).", "Find a route to any stop of a line, not a specific one (the light rail, say).")));
        body.addView(kav.ui().row(ctx, "pin", S("מוצא", "From"), from == null ? S("המיקום הנוכחי", "My current location") : from.name, () ->
            kav.pickPlace(p -> { if (p != null) { try { JSONObject j = new JSONObject(p); from = named(j.getString("name"), j.getDouble("lat"), j.getDouble("lon")); } catch (Exception e) { kav.log("from: " + e); } refreshUI(); } })));
        body.addView(kav.ui().textField(ctx, destLine, S("מספר קו יעד", "Destination line number"), false, "done", t -> destLine = t.trim()));
        LinearLayout dbtns = new LinearLayout(ctx);
        dbtns.setOrientation(LinearLayout.HORIZONTAL);
        addBtn(dbtns, kav.ui().button(ctx, S("מצא מסלול", "Find a route"), true, () -> new Thread(this::caseB).start()), 2);
        addBtn(dbtns, kav.ui().button(ctx, S("נקה", "Clear"), false, () -> {
            destLine = ""; from = null; results.clear(); status = "";
            dirs = null; dirNames = null; chosenDir = -1;
            refreshUI();
        }), 1);
        addRow(dbtns);
        if (dirNames != null && dirNames.length > 1) {
            LinearLayout chips = new LinearLayout(ctx);
            chips.setOrientation(LinearLayout.HORIZONTAL);
            for (int d = 0; d < dirNames.length; d++) {
                final int di = d;
                View chip = kav.ui().chip(ctx, S("כיוון: ", "To: ") + dirNames[d], chosenDir == d, () -> { chosenDir = di; new Thread(this::caseB).start(); });
                chips.addView(chip);
            }
            HorizontalScrollView hs = new HorizontalScrollView(ctx);
            hs.setHorizontalScrollBarEnabled(false);
            hs.addView(chips);
            body.addView(hs);
        }
        if (!status.isEmpty()) body.addView(note(ctx, status));
        for (final JSONObject r : results) {
            body.addView(kav.ui().row(ctx, "bus", r.optString("chain"),
                S("ירידה ב", "Get off at ") + r.optString("stopName") + " · " + minutes(r.optLong("arr") - r.optLong("dep")), () -> openKavPlan(ctx, r)));
        }
    }

    // Button rows get extra room above them, so they sit clear of the fields.
    private void addRow(LinearLayout row) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) kav.ui().dp("gap4");
        row.setLayoutParams(lp);
        body.addView(row);
    }

    private void addBtn(LinearLayout row, View b, int weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        int g = (int) kav.ui().dp("gap2");
        lp.setMargins(g, g, g, g);
        b.setLayoutParams(lp);
        row.addView(b);
    }

    private String minutes(long sec) {
        long m = Math.max(1, Math.round(sec / 60.0));
        return m + " " + S("דק׳", "min");
    }

    private View legCard(final Context ctx, final int i) {
        final Leg leg = legs.get(i);
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        View row = kav.ui().row(ctx, "bus", S("קו ", "Line ") + leg.line,
            S("עלייה: ", "On: ") + leg.board.name + S(" · ירידה: ", " · Off: ") + leg.alight.name,
            () -> openLine(ctx, leg.line));
        row.setLayoutParams(wp);
        top.addView(row);
        top.addView(kav.ui().iconButton(ctx, "delete", S("מחק", "Delete"), () -> { legs.remove(i); saveLegs(); refreshUI(); }));
        col.addView(top);
        List<String> bd = boardDeps.get(i);
        col.addView(kav.ui().row(ctx, "clock", S("יציאות קרובות", "Next departures"),
            bd == null ? S("טוען…", "Loading…") : bd.isEmpty() ? S("אין יציאות קרובות של הקו", "No departures of this line soon") : join(bd), null));
        List<String> ad = alightDeps.get(i);
        col.addView(kav.ui().row(ctx, "walk", S("מה שיוצא מ", "Leaving ") + leg.alight.name,
            ad == null ? S("טוען…", "Loading…") : ad.isEmpty() ? S("אין יציאות קרובות", "Nothing leaving soon") : join(ad), null));
        return kav.ui().card(ctx, col);
    }

    private static String join(List<String> xs) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < xs.size(); i++) { if (i > 0) s.append("  ·  "); s.append(xs.get(i)); }
        return s.toString();
    }

    private void openLine(Context ctx, String number) {
        try { kav.kavAction("line.open", ctx, new JSONObject().put("number", number).toString()); }
        catch (Exception e) { kav.log("line.open: " + e); }
    }

    // ---- the add-a-line wizard (inline, replacing the body) ----

    private void buildWizard() {
        final Context ctx = bodyCtx;
        body.removeAllViews();
        body.addView(kav.ui().header(ctx, S("הוסף קו", "Add a line")));
        body.addView(kav.ui().textField(ctx, draftLine, S("מספר קו", "Line number"), false, "done", t -> draftLine = t.trim()));
        body.addView(kav.ui().row(ctx, "pin", S("תחנת עלייה", "Boarding stop"),
            draftBoard == null ? S("לחץ לבחירה", "Tap to pick") : draftBoard.name,
            () -> kav.pickPlace(p -> { draftBoard = resolve(p); refreshUI(); })));
        body.addView(kav.ui().row(ctx, "pin", S("תחנת ירידה", "Alighting stop"),
            draftAlight == null ? S("לחץ לבחירה", "Tap to pick") : draftAlight.name,
            () -> kav.pickPlace(p -> { draftAlight = resolve(p); refreshUI(); })));
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        addBtn(btns, kav.ui().button(ctx, S("הוסף", "Add"), true, () -> {
            if (draftLine.isEmpty() || draftBoard == null || draftAlight == null) {
                missingDialog(ctx);
                return;
            }
            Leg leg = new Leg(); leg.line = draftLine; leg.board = draftBoard; leg.alight = draftAlight;
            legs.add(leg); saveLegs();
            wizard = false; refreshUI(); refreshDepartures();
        }), 2);
        addBtn(btns, kav.ui().button(ctx, S("ביטול", "Cancel"), false, () -> { wizard = false; refreshUI(); }), 1);
        addRow(btns);
    }

    // Kav's own dialog keeps its texts left-aligned in Hebrew, so this one is drawn here: the texts follow the
    // locale (right in Hebrew), in Kav's colours, with Kav's own buttons.
    private void missingDialog(final Context ctx) {
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) kav.ui().dp("gap4");
        col.setPadding(pad, pad, pad, pad / 2);

        TextView title = new TextView(ctx);
        title.setText(S("חסר", "Missing"));
        title.setTextColor(kav.ui().color("text"));
        title.setTextSize(ui2("headline"));
        title.setGravity(Gravity.END);
        col.addView(title);

        TextView msg = new TextView(ctx);
        msg.setText(S("צריך מספר קו ושתי תחנות.", "A line number and both stops are needed."));
        msg.setTextColor(kav.ui().color("textSecondary"));
        msg.setTextSize(ui2("body"));
        msg.setGravity(Gravity.END);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mp.topMargin = (int) kav.ui().dp("gap2");
        msg.setLayoutParams(mp);
        col.addView(msg);

        final AlertDialog dialog = new AlertDialog.Builder(ctx).setView(col).create();
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        addBtn(btns, kav.ui().button(ctx, S("ביטול", "Cancel"), false, dialog::dismiss), 1);
        addBtn(btns, kav.ui().button(ctx, S("אישור", "OK"), true, dialog::dismiss), 1);
        col.addView(btns);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(kav.ui().color("surfaceRaised"));
        bg.setCornerRadius(kav.ui().dp("rCard"));
        if (dialog.getWindow() != null) dialog.getWindow().setBackgroundDrawable(bg);
        dialog.show();
    }

    // The place the rider picked, resolved to the nearest stop in Kav's timetable.
    private Stop resolve(String placeJson) {
        if (placeJson == null) return null;
        try {
            JSONObject p = new JSONObject(placeJson);
            double lat = p.getDouble("lat"), lon = p.getDouble("lon");
            String near = kav.stops(new JSONObject().put("near", new JSONArray().put(lat).put(lon)).put("limit", 1).toString());
            if (near != null) {
                JSONArray a = new JSONArray(near);
                if (a.length() > 0) {
                    JSONObject s = a.getJSONObject(0);
                    Stop st = new Stop();
                    st.ref = s.getString("stop");
                    st.name = stopName(s);
                    st.lat = s.getDouble("lat"); st.lon = s.getDouble("lon");
                    return st;
                }
            }
            Stop st = new Stop();
            st.ref = ""; st.name = p.optString("name", "?"); st.lat = lat; st.lon = lon;
            return st;
        } catch (Exception e) { kav.log("resolve: " + e); return null; }
    }

    private String stopName(JSONObject s) {
        String pref = he ? "he" : "en";
        try { if (kav.apiVersion() >= 5 && kav.prefs() != null) pref = new JSONObject(kav.prefs()).optString("stopNames", pref); } catch (Exception e) { kav.log("prefs: " + e); }
        String n = "he".equals(pref) ? s.optString("nameHe", "") : "";
        if (n.isEmpty()) n = s.optString("name", "");
        return n;
    }

    // ---- departures ----

    private void refreshDepartures() {
        boardDeps.clear(); alightDeps.clear();
        if (legs.isEmpty()) { refreshUI(); return; }
        new Thread(() -> {
            for (int i = 0; i < legs.size(); i++) {
                Leg leg = legs.get(i);
                boardDeps.put(i, departures(leg.board, leg.line, 3));
                alightDeps.put(i, departures(leg.alight, null, 4));
            }
            refreshUI();
        }).start();
    }

    // Times at a stop, "line at HH:MM" or just "HH:MM" when one line is asked for; live time where Kav has one.
    private List<String> departures(Stop stop, String onlyLine, int limit) {
        List<String> out = new ArrayList<>();
        if (stop.ref == null || stop.ref.isEmpty()) return out;
        try {
            String r = kav.departures(new JSONObject().put("stop", stop.ref).put("limit", 30).toString());
            if (r == null) return out;
            JSONArray a = new JSONArray(r);
            SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.US);
            hm.setTimeZone(TimeZone.getTimeZone("Asia/Jerusalem"));
            long now = System.currentTimeMillis() / 1000;
            for (int i = 0; i < a.length() && out.size() < limit; i++) {
                JSONObject d = a.getJSONObject(i);
                if (d.optBoolean("cancelled")) continue;
                String line = d.optString("line", "");
                if (onlyLine != null && !onlyLine.equalsIgnoreCase(line.trim())) continue;
                long t = d.has("live") && !d.isNull("live") ? d.getLong("live") : d.getLong("at");
                if (t < now - 120) continue;
                long in = Math.max(0, (t - now) / 60);
                String label = (onlyLine == null ? line + "  " : "") + hm.format(new Date(t * 1000));
                out.add(label + "  (" + S("בעוד ", "in ") + in + S(" דק׳", " min") + ")");
            }
        } catch (Exception e) { kav.log("departures: " + e); }
        return out;
    }

    // ---- the map ----

    private void drawOnMap() {
        try {
            KavMap map = kav.map();
            map.clear();
            int color = kav.ui().color("accent");
            if (color == 0) color = 0xFF00897B;
            List<Stop> pts = new ArrayList<>();
            for (Leg leg : legs) { pts.add(leg.board); pts.add(leg.alight); }
            for (int i = 0; i < pts.size(); i++)
                map.marker("mp-s" + i, "live", pts.get(i).lat, pts.get(i).lon, color, null);
            for (int i = 0; i + 1 < pts.size(); i++)
                map.line("mp-l" + i, "live", new double[] {pts.get(i).lat, pts.get(i).lon, pts.get(i + 1).lat, pts.get(i + 1).lon}, color, 5f);
            if (bodyCtx != null) kav.kavAction("tab.open", bodyCtx, new JSONObject().put("tab", "live").toString());
        } catch (Exception e) { kav.log("map: " + e); }
    }

    // ---- case 2: destination = a line ----

    private void caseB() {
        try {
            status = S("טוען…", "Loading…"); results.clear(); refreshUI();
            String number = destLine.trim();
            if (number.isEmpty()) { status = S("כתוב מספר קו קודם.", "Type a line number first."); refreshUI(); return; }
            double[] at = fromPoint();
            if (at == null) { status = S("אין מיקום נוכחי; בחר מוצא בשורה למעלה.", "No current location; pick a start point above."); refreshUI(); return; }
            Timetable tt = timetable(bodyCtx, kav);
            if (dirs == null || !number.equals(lastNumber)) {
                findDirections(tt, number);
                lastNumber = number;
            }
            if (dirs == null || dirs.isEmpty()) { status = S("הקו לא נמצא בלוח הזמנים.", "The line isn't in the timetable."); refreshUI(); return; }
            if (dirs.size() > 1 && chosenDir < 0) { status = S("בחר כיוון.", "Pick a direction."); refreshUI(); return; }
            int[] seq = dirs.get(Math.max(0, chosenDir));
            // The stops nearest the start, at most 6, each planned with Kav's own planner.
            List<int[]> cand = new ArrayList<>();
            for (int s : seq) cand.add(new int[] {s, (int) metres(at[0], at[1], tt.lat[s], tt.lon[s])});
            Collections.sort(cand, (a, b) -> Integer.compare(a[1], b[1]));
            status = S("בודק מסלולים…", "Checking routes…"); refreshUI();
            List<JSONObject> found = new ArrayList<>();
            for (int i = 0; i < Math.min(6, cand.size()); i++) {
                int s = cand.get(i)[0];
                JSONObject best = planTo(tt, at, s);
                if (best != null) found.add(best);
            }
            Collections.sort(found, (a, b) -> Long.compare(a.optLong("arr"), b.optLong("arr")));
            results.clear();
            for (int i = 0; i < Math.min(3, found.size()); i++) results.add(found.get(i));
            status = found.isEmpty() ? S("לא נמצא מסלול לתחנות הקו.", "No route found to the line's stops.") : "";
            refreshUI();
        } catch (Exception e) {
            kav.log("caseB: " + e);
            status = S("לא הצלחתי: ", "Failed: ") + e.getMessage();
            refreshUI();
        }
    }

    private String lastNumber = "";

    private double[] fromPoint() {
        if (from != null) return new double[] {from.lat, from.lon};
        try {
            LocationManager lm = (LocationManager) kav.context().getSystemService(Context.LOCATION_SERVICE);
            Location l = null;
            try { l = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER); } catch (SecurityException se) { kav.log("gps: " + se); }
            if (l == null) try { l = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER); } catch (SecurityException se) { kav.log("net: " + se); }
            if (l != null) return new double[] {l.getLatitude(), l.getLongitude()};
        } catch (Exception e) { kav.log("fromPoint: " + e); }
        return null;
    }

    // The line's trips, clustered by direction (their last stop): the longest stop sequence of each.
    private void findDirections(Timetable tt, String number) {
        dirs = new ArrayList<>(); dirNames = null; chosenDir = -1;
        HashMap<Integer, int[]> byLast = new HashMap<>();
        for (int r = 0; r < tt.rShort.length; r++) {
            if (!tt.rShort[r].trim().equalsIgnoreCase(number)) continue;
            for (int i = 0; i < tt.tripRoute.length; i++) {
                if (tt.tripRoute[i] != r) continue;
                int a = tt.tripStart[i], b = tt.tripStart[i + 1];
                if (b - a < 2) continue;
                int last = tt.stStop[b - 1];
                int[] old = byLast.get(last);
                if (old == null || b - a > old.length) byLast.put(last, Arrays.copyOfRange(tt.stStop, a, b));
            }
        }
        for (HashMap.Entry<Integer, int[]> e : byLast.entrySet()) {
            dirs.add(e.getValue());
        }
        dirNames = new String[dirs.size()];
        for (int i = 0; i < dirs.size(); i++) {
            int[] seq = dirs.get(i);
            dirNames[i] = tt.name[seq[seq.length - 1]];
        }
        if (dirs.size() == 1) chosenDir = 0;
    }

    private JSONObject planTo(Timetable tt, double[] at, int s) {
        try {
            String ans = kav.plan(new JSONObject()
                .put("from", new JSONArray().put(at[0]).put(at[1]))
                .put("to", new JSONArray().put(tt.lat[s]).put(tt.lon[s]))
                .put("at", 0).put("way", "d").toString());
            if (ans == null) return null;
            JSONArray routes = new JSONObject(ans).optJSONArray("routes");
            if (routes == null) return null;
            JSONObject best = null;
            for (int i = 0; i < routes.length(); i++) {
                JSONObject r = routes.getJSONObject(i);
                StringBuilder chain = new StringBuilder();
                JSONArray legsA = r.optJSONArray("legs");
                if (legsA == null) continue;
                int rides = 0;
                for (int j = 0; j < legsA.length(); j++) {
                    JSONObject l = legsA.getJSONObject(j);
                    if (!"ride".equals(l.optString("kind"))) continue;
                    rides++;
                    String n = l.optString("lineNumber", "");
                    if (chain.length() > 0) chain.append(" + ");
                    chain.append(n.isEmpty() ? "?" : n);
                }
                if (rides == 0) continue;
                if (best == null || r.optLong("arr") < best.optLong("arr")) {
                    r.put("stopName", tt.name[s]).put("chain", chain.toString());
                    best = r;
                }
            }
            return best;
        } catch (Exception e) { kav.log("planTo: " + e); return null; }
    }

    private void openKavPlan(Context ctx, JSONObject r) {
        try {
            double[] at = fromPoint();
            JSONObject f = new JSONObject();
            if (from != null) f.put("name", from.name).put("lat", from.lat).put("lon", from.lon);
            else f.put("name", S("המיקום הנוכחי", "My location")).put("lat", at[0]).put("lon", at[1]);
            JSONObject to = new JSONObject().put("name", r.getString("stopName")).put("lat", r.getDouble("lat")).put("lon", r.getDouble("lon"));
            kav.kavAction("plan", ctx, new JSONObject().put("from", f).put("to", to).put("at", 0).put("way", "depart").toString());
        } catch (Exception e) { kav.log("openKavPlan: " + e); }
    }

    private Stop named(String name, double lat, double lon) { Stop s = new Stop(); s.ref = ""; s.name = name; s.lat = lat; s.lon = lon; return s; }

    // ---- legs, kept on the phone ----

    private File legsFile() { return new File(kav.context().getFilesDir(), "manual-plan-legs.json"); }

    private void saveLegs() {
        try {
            JSONArray a = new JSONArray();
            for (Leg leg : legs) {
                a.put(new JSONObject().put("line", leg.line)
                    .put("b", new JSONObject().put("ref", leg.board.ref).put("name", leg.board.name).put("lat", leg.board.lat).put("lon", leg.board.lon))
                    .put("a", new JSONObject().put("ref", leg.alight.ref).put("name", leg.alight.name).put("lat", leg.alight.lat).put("lon", leg.alight.lon)));
            }
            try (FileOutputStream o = new FileOutputStream(legsFile())) { o.write(a.toString().getBytes(StandardCharsets.UTF_8)); }
        } catch (Exception e) { kav.log("saveLegs: " + e); }
    }

    private void loadLegs() {
        try {
            File f = legsFile();
            if (!f.isFile()) return;
            byte[] b = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) { int n = 0; while (n < b.length) { int g = in.read(b, n, b.length - n); if (g < 0) break; n += g; } }
            JSONArray a = new JSONArray(new String(b, StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) {
                JSONObject j = a.getJSONObject(i);
                Leg leg = new Leg(); leg.line = j.getString("line");
                leg.board = stopFrom(j.getJSONObject("b")); leg.alight = stopFrom(j.getJSONObject("a"));
                legs.add(leg);
            }
        } catch (Exception e) { kav.log("loadLegs: " + e); }
    }

    private static Stop stopFrom(JSONObject j) { Stop s = new Stop(); s.ref = j.optString("ref"); s.name = j.optString("name"); s.lat = j.optDouble("lat"); s.lon = j.optDouble("lon"); return s; }

    // ---- Kav's weekly timetable file (KAV6), as Kav itself takes it from GitHub ----

    static final class Timetable {
        int nS; double[] lat, lon; int[] code; String[] name;
        String[] agency; String[] rShort, rLong; int[] rType, rAgency;
        int[] tripRoute, tripStart, tripDays, stStop, stDep;
    }

    static final class In {
        final InputStream s; In(InputStream s) { this.s = s; }
        int vi() throws IOException {
            int sh = 0, r = 0, x;
            do {
                x = s.read();
                if (x < 0) throw new IOException("bundle ends early");
                r |= (x & 0x7f) << sh; sh += 7;
                if (sh > 35) throw new IOException("bad varint");
            } while ((x & 0x80) != 0);
            return (r >>> 1) ^ -(r & 1);
        }
        String vs() throws IOException {
            int n = vi();
            if (n < 0 || n > 100_000) throw new IOException("bad string");
            byte[] b = new byte[n];
            int at = 0;
            while (at < n) { int g = s.read(b, at, n - at); if (g < 0) throw new IOException("bundle ends early"); at += g; }
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    static Timetable parse(File f) throws Exception {
        try (InputStream raw = new BufferedInputStream(new GZIPInputStream(new BufferedInputStream(new FileInputStream(f), 1 << 16), 1 << 16), 1 << 16)) {
            byte[] m = new byte[4];
            if (raw.read(m) != 4 || !"KAV6".equals(new String(m, StandardCharsets.US_ASCII))) throw new IOException("not a KAV6 bundle");
            In in = new In(raw);
            Timetable t = new Timetable();
            int nS = in.vi(), nR = in.vi(), nT = in.vi(), nC = in.vi(), nST = in.vi();
            if (nS < 1 || nS > 1_000_000 || nR < 0 || nT < 1 || nT > 5_000_000 || nST < 1 || nST > 60_000_000) throw new IOException("bundle sizes look wrong");
            t.nS = nS;
            t.agency = new String[in.vi()];
            for (int i = 0; i < t.agency.length; i++) t.agency[i] = in.vs();
            for (int i = 0; i < nC; i++) in.vs();
            t.name = new String[nS]; t.lat = new double[nS]; t.lon = new double[nS]; t.code = new int[nS];
            long la = 0, lo = 0;
            for (int i = 0; i < nS; i++) {
                la += in.vi(); lo += in.vi();
                t.lat[i] = la / 1e5; t.lon[i] = lo / 1e5;
                t.code[i] = in.vi(); in.vi(); t.name[i] = in.vs();
            }
            t.rShort = new String[nR]; t.rLong = new String[nR]; t.rType = new int[nR]; t.rAgency = new int[nR];
            for (int i = 0; i < nR; i++) { t.rShort[i] = in.vs(); t.rLong[i] = in.vs(); t.rType[i] = in.vi(); t.rAgency[i] = in.vi(); }
            t.tripRoute = new int[nT]; t.tripStart = new int[nT + 1]; t.tripDays = new int[nT];
            t.stStop = new int[nST]; t.stDep = new int[nST];
            int k = 0;
            for (int i = 0; i < nT; i++) {
                t.tripRoute[i] = in.vi(); t.tripDays[i] = in.vi();
                int n = in.vi();
                if (n < 0 || k + n > nST) throw new IOException("trip sizes look wrong");
                int pt = in.vi(), ps = 0;
                t.tripStart[i] = k;
                for (int j = 0; j < n; j++) {
                    int d = pt + in.vi() + in.vi(); int s = ps + in.vi();
                    if (s < 0 || s >= nS) throw new IOException("stop out of range");
                    t.stDep[k] = d; t.stStop[k] = s; k++;
                    pt = d; ps = s;
                }
            }
            t.tripStart[nT] = k;
            if (k != nST) throw new IOException("stop time count differs");
            return t;
        }
    }

    static double metres(double a1, double o1, double a2, double o2) {
        double dy = (a2 - a1) * 111_320.0, dx = (o2 - o1) * 111_320.0 * Math.cos(Math.toRadians((a1 + a2) / 2));
        return Math.sqrt(dx * dx + dy * dy);
    }

    private static Timetable tt;
    private static String ttStamp = "";

    // The timetable in memory, fetched or refreshed when it is a week old and the phone is online.
    static synchronized Timetable timetable(Context ctx, Kav kav) throws Exception {
        File dir = new File(ctx.getFilesDir(), "manual-plan");
        dir.mkdirs();
        File body = new File(dir, "il.kav.gz"), man = new File(dir, "manifest.json");
        long now = System.currentTimeMillis() / 1000;
        boolean have = body.isFile() && man.isFile();
        if (!have || now - body.lastModified() / 1000 > REFRESH_S) {
            try { refresh(dir, body, man, have, kav); } catch (Exception e) { kav.log("refresh failed: " + e); }
        }
        if (!body.isFile() || !man.isFile()) throw new IOException("no timetable yet and no way to get one (offline?)");
        if (now - body.lastModified() / 1000 > STALE_S) throw new IOException("the saved timetable is more than 3 weeks old");
        String stamp = body.lastModified() + ":" + body.length();
        if (tt == null || !stamp.equals(ttStamp)) { tt = null; tt = parse(body); ttStamp = stamp; kav.log("timetable read: " + tt.nS + " stops"); }
        return tt;
    }

    static byte[] get(String url, int limit) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000); c.setReadTimeout(25_000);
        c.setRequestProperty("User-Agent", "Kav manual-plan extension");
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try (InputStream s = c.getInputStream()) {
                byte[] b = new byte[1 << 16]; int n;
                while ((n = s.read(b)) > 0) { out.write(b, 0, n); if (out.size() > limit) throw new IOException("too big"); }
            }
            return out.toByteArray();
        } finally { c.disconnect(); }
    }

    static String hex(byte[] d) { StringBuilder s = new StringBuilder(); for (byte x : d) s.append(String.format("%02x", x)); return s.toString(); }

    static void refresh(File dir, File body, File man, boolean have, Kav kav) throws Exception {
        byte[] m = get(BASE + "manifest.json", 4096);
        JSONObject j = new JSONObject(new String(m, StandardCharsets.UTF_8));
        if (!"KAV6".equals(j.optString("format")) || j.optInt("days") != 7) throw new IOException("manifest not as expected");
        String sha = j.getString("sha256");
        long size = j.getLong("size");
        if (have) {
            JSONObject old = new JSONObject(new String(java.nio.file.Files.readAllBytes(man.toPath()), StandardCharsets.UTF_8));
            if (sha.equals(old.optString("sha256"))) { body.setLastModified(System.currentTimeMillis()); return; }
        }
        if (size < 1000 || size > 60_000_000) throw new IOException("size looks wrong");
        byte[] b = get(BASE + "il.kav.gz", 60_000_000);
        if (b.length != size || !sha.equals(hex(MessageDigest.getInstance("SHA-256").digest(b)))) throw new IOException("checksum differs");
        File tmp = new File(dir, "il.kav.gz.part");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(b); }
        Timetable check = parse(tmp); // refuse a file that doesn't read
        if (check.nS < 1) throw new IOException("empty");
        if (!tmp.renameTo(body)) throw new IOException("can't save");
        try (FileOutputStream o = new FileOutputStream(man)) { o.write(m); }
        kav.log("timetable refreshed " + j.optString("from"));
    }
}
