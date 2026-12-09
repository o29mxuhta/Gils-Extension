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

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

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
// stops, not a specific one. Everything comes from Kav itself (its stops, boards, live vehicles and planner); the
// extension downloads nothing.
public class ManualPlan implements KavExtension {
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
    private List<List<Stop>> dirs;     // per direction (the boards' "to"): the line's stops found in Kav
    private String[] dirNames;         // per direction: where it goes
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
            () -> kav.pickPlace(p -> new Thread(() -> { draftBoard = resolve(p); refreshUI(); }).start())));
        body.addView(kav.ui().row(ctx, "pin", S("תחנת ירידה", "Alighting stop"),
            draftAlight == null ? S("לחץ לבחירה", "Tap to pick") : draftAlight.name,
            () -> kav.pickPlace(p -> new Thread(() -> { draftAlight = resolve(p); refreshUI(); }).start())));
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

    // The place the rider picked, resolved to a stop in Kav's own data: the nearest one whose board lists the line
    // (when a line number is typed), else the nearest stop. Asks the network, so never on the main thread.
    private Stop resolve(String placeJson) {
        if (placeJson == null) return null;
        try {
            JSONObject p = new JSONObject(placeJson);
            double lat = p.getDouble("lat"), lon = p.getDouble("lon");
            JSONArray a = stopsNear(lat, lon, 8);
            if (a.length() > 0) {
                String line = draftLine == null ? "" : draftLine.trim();
                if (!line.isEmpty()) {
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject s = a.getJSONObject(i);
                        if (serves(s.getString("stop"), line)) return stopOf(s);
                    }
                }
                return stopOf(a.getJSONObject(0));
            }
            Stop st = new Stop();
            st.ref = ""; st.name = p.optString("name", "?"); st.lat = lat; st.lon = lon;
            return st;
        } catch (Exception e) { kav.log("resolve: " + e); return null; }
    }

    private boolean serves(String stopRef, String line) {
        try {
            String r = kav.departures(new JSONObject().put("stop", stopRef).put("limit", 100).toString());
            if (r == null) return false;
            JSONArray a = new JSONArray(r);
            for (int i = 0; i < a.length(); i++) if (line.equalsIgnoreCase(a.getJSONObject(i).optString("line", "").trim())) return true;
        } catch (Exception e) { kav.log("serves: " + e); }
        return false;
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
    // Everything comes from Kav itself: its stops, its departure boards, its live vehicles and its planner.

    private void caseB() {
        try {
            status = S("טוען…", "Loading…"); results.clear(); refreshUI();
            String number = destLine.trim();
            if (number.isEmpty()) { status = S("כתוב מספר קו קודם.", "Type a line number first."); refreshUI(); return; }
            double[] at = fromPoint();
            if (at == null) { status = S("אין מיקום נוכחי; בחר מוצא בשורה למעלה.", "No current location; pick a start point above."); refreshUI(); return; }
            if (dirs == null || !number.equals(lastNumber)) {
                status = S("מחפש את תחנות הקו ב-Kav…", "Finding the line's stops in Kav…"); refreshUI();
                findDirections(number, at);
                lastNumber = number;
            }
            if (dirs == null || dirs.isEmpty()) { status = S("Kav לא מצאה תחנות של הקו.", "Kav found no stops for that line."); refreshUI(); return; }
            if (dirs.size() > 1 && chosenDir < 0) { status = S("בחר כיוון.", "Pick a direction."); refreshUI(); return; }
            List<Stop> seq = new ArrayList<>(dirs.get(Math.max(0, chosenDir)));
            // The line's stops nearest the start, at most 6, each planned with Kav's own planner.
            final double[] from0 = at;
            Collections.sort(seq, (x, y) -> Double.compare(metres(from0[0], from0[1], x.lat, x.lon), metres(from0[0], from0[1], y.lat, y.lon)));
            status = S("בודק מסלולים…", "Checking routes…"); refreshUI();
            List<JSONObject> found = new ArrayList<>();
            for (int i = 0; i < Math.min(6, seq.size()); i++) {
                JSONObject best = planTo(at, seq.get(i));
                if (best != null) found.add(best);
            }
            Collections.sort(found, (x, y) -> Long.compare(x.optLong("arr"), y.optLong("arr")));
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

    private Stop stopOf(JSONObject s) {
        Stop st = new Stop();
        st.ref = s.optString("stop"); st.name = stopName(s); st.lat = s.optDouble("lat"); st.lon = s.optDouble("lon");
        return st;
    }

    private JSONArray stopsNear(double lat, double lon, int limit) {
        try {
            String r = kav.stops(new JSONObject().put("near", new JSONArray().put(lat).put(lon)).put("limit", limit).toString());
            return r == null ? new JSONArray() : new JSONArray(r);
        } catch (Exception e) { kav.log("stopsNear: " + e); return new JSONArray(); }
    }

    // Kav has no "stops of a line" call, so the line's stops are found from Kav's own boards: the stops around the
    // start and around the line's live vehicles, kept when their departure board lists the line. Direction = the
    // board's "to".
    private void findDirections(String number, double[] at) {
        dirs = new ArrayList<>(); dirNames = null; chosenDir = -1;
        java.util.LinkedHashMap<String, JSONObject> cand = new java.util.LinkedHashMap<>();
        JSONArray near = stopsNear(at[0], at[1], 12);
        for (int i = 0; i < near.length(); i++) { JSONObject o = near.optJSONObject(i); if (o != null) cand.put(o.optString("stop"), o); }
        try {
            String v = kav.vehicles(new JSONObject().put("line", number).toString());
            if (v != null) {
                JSONArray va = new JSONArray(v);
                int step = Math.max(1, va.length() / 20);
                for (int i = 0; i < va.length() && cand.size() < 60; i += step) {
                    JSONObject o = va.getJSONObject(i);
                    JSONArray ns = stopsNear(o.getDouble("lat"), o.getDouble("lon"), 3);
                    for (int k = 0; k < ns.length(); k++) { JSONObject n = ns.optJSONObject(k); if (n != null) cand.put(n.optString("stop"), n); }
                }
            }
        } catch (Exception e) { kav.log("vehicles: " + e); }
        java.util.LinkedHashMap<String, java.util.LinkedHashMap<String, Stop>> byDir = new java.util.LinkedHashMap<>();
        for (JSONObject c : cand.values()) {
            try {
                String r = kav.departures(new JSONObject().put("stop", c.getString("stop")).put("limit", 100).toString());
                if (r == null) continue;
                JSONArray a = new JSONArray(r);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject d = a.getJSONObject(i);
                    if (!number.equalsIgnoreCase(d.optString("line", "").trim())) continue;
                    String to = d.optString("to", "").trim();
                    if (to.isEmpty()) to = "?";
                    java.util.LinkedHashMap<String, Stop> m = byDir.get(to);
                    if (m == null) { m = new java.util.LinkedHashMap<>(); byDir.put(to, m); }
                    if (!m.containsKey(c.getString("stop"))) m.put(c.getString("stop"), stopOf(c));
                }
            } catch (Exception e) { kav.log("board: " + e); }
        }
        List<String> names = new ArrayList<>();
        for (java.util.Map.Entry<String, java.util.LinkedHashMap<String, Stop>> e : byDir.entrySet()) {
            names.add(e.getKey());
            dirs.add(new ArrayList<>(e.getValue().values()));
        }
        dirNames = names.toArray(new String[0]);
        if (dirs.size() == 1) chosenDir = 0;
    }

    private JSONObject planTo(double[] at, Stop s) {
        try {
            String ans = kav.plan(new JSONObject()
                .put("from", new JSONArray().put(at[0]).put(at[1]))
                .put("to", new JSONArray().put(s.lat).put(s.lon))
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
                    r.put("stopName", s.name).put("chain", chain.toString());
                    best = r;
                }
            }
            return best;
        } catch (Exception e) { kav.log("planTo: " + e); return null; }
    }

    static double metres(double a1, double o1, double a2, double o2) {
        double dy = (a2 - a1) * 111_320.0, dx = (o2 - o1) * 111_320.0 * Math.cos(Math.toRadians((a1 + a2) / 2));
        return Math.sqrt(dx * dx + dy * dy);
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
}
