package il.kavext.onmyway;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// A button on the trip page and on Home that opens WhatsApp with a ready "on my way" message: the line the rider is
// on and how many stops are left, from the trip Kav is following. The rider picks who gets it in WhatsApp and sends
// it there - the extension sends nothing itself. Counting the stops left uses the phone's last known location.
public class OnMyWay implements KavExtension {
    static final String DEFAULT_WORK = "אני בדרך לעבודה (ויש פקקים, אני על קו {line} ו-{stops} תחנות מהעבודה)";
    static final String DEFAULT_HOME = "אני בדרך הביתה (ויש פקקים, אני על קו {line} ו-{stops} תחנות מהבית)";

    private Kav kav;
    private volatile String lastTrip; // the trip under way, as onTrip last told it

    @Override public void start(Kav kav) {
        this.kav = kav;
        kav.onTrip(event -> { if (event != null) lastTrip = event; });
        kav.card("trip", (ctx, about) -> button(ctx));
        kav.log("on-my-way ready");
    }

    // The button alone, centred, with no card frame around it.
    private View button(Context ctx) {
        boolean he = "he".equals(kav.locale());
        View b = kav.ui().button(ctx,
            he ? "שליחת ״אני בדרך״ בוואטסאפ" : "Send \"On my way\" in WhatsApp", false, () -> choose(ctx));
        android.widget.LinearLayout wrap = new android.widget.LinearLayout(ctx);
        wrap.setOrientation(android.widget.LinearLayout.VERTICAL);
        wrap.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        wrap.addView(b);
        return wrap;
    }

    // The rider picks where the message says they are going, in a sheet over the trip page; the pick opens WhatsApp.
    private void choose(Context ctx) {
        boolean he = "he".equals(kav.locale());
        float density = ctx.getResources().getDisplayMetrics().density;
        int gap = Math.round(kav.ui().dp("gap3") * density);
        // Two buttons side by side, both primary so both take the rider's accent color. The row follows the
        // language direction, so in Hebrew the first (home) sits on the right.
        android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setLayoutDirection(he ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        row.setPadding(0, gap * 2, 0, gap);
        View homeB = kav.ui().button(ctx, he ? "אני בדרך הביתה" : "On my way home", true, () -> send(true));
        View workB = kav.ui().button(ctx, he ? "אני בדרך לעבודה" : "On my way to work", true, () -> send(false));
        android.widget.LinearLayout.LayoutParams lp1 =
            new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp1.setMarginEnd(gap / 2);
        android.widget.LinearLayout.LayoutParams lp2 =
            new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMarginStart(gap / 2);
        row.addView(homeB, lp1);
        row.addView(workB, lp2);
        // A right-to-left mark first makes the Hebrew title read right to left, so the question mark ends it.
        kav.ui().sheet(ctx, he ? "\u200F\u05dc\u05d0\u05df \u05d0\u05ea\u05d4 \u05d1\u05d3\u05e8\u05da?" : "Where are you heading?", row);
    }

    private void send(boolean home) {
        String text = message(home);
        Context ctx = kav.context();
        String to = digits(settings("to"));
        if (to.startsWith("0")) to = "972" + to.substring(1);
        Intent i;
        if (!to.isEmpty()) {
            i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + to + "?text=" + Uri.encode(text)));
        } else {
            i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text);
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            i.setPackage("com.whatsapp");
            ctx.startActivity(i);
        } catch (ActivityNotFoundException e) {
            try {
                i.setPackage(null);
                ctx.startActivity(i);
            } catch (ActivityNotFoundException e2) {
                kav.log("no app could share the message");
            }
        }
    }

    private String settings(String key) {
        try {
            return new JSONObject(kav.settings()).optString(key, "");
        } catch (Exception e) { return ""; }
    }

    private static String digits(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) { char c = s.charAt(i); if (c >= '0' && c <= '9') out.append(c); }
        return out.toString();
    }

    // The message: the rider's template with {line} and {stops} filled from the trip under way. What isn't known
    // (no trip followed, or no location for the stop count) leaves its clause out of the default wording.
    private String message(boolean home) {
        // The work message keeps the old single "text" setting when the rider had changed it.
        String tpl = home ? settings("text-home").trim() : settings("text-work").trim();
        if (tpl.isEmpty() && !home) tpl = settings("text").trim();
        if (tpl.isEmpty()) tpl = home ? DEFAULT_HOME : DEFAULT_WORK;
        String line = "";
        int stops = -1;
        try {
            if (lastTrip != null) {
                JSONObject e = new JSONObject(lastTrip);
                JSONObject step = e.optJSONObject("step");
                JSONObject leg = step == null ? null : step.optJSONObject("leg");
                if (leg != null && "ride".equals(leg.optString("kind"))) {
                    line = leg.optString("lineNumber", "");
                    stops = stopsLeft(leg);
                }
                if (line.isEmpty()) {
                    // Not on a ride (yet): the trip's next ride leg, from the step the rider is on.
                    JSONObject trip = e.optJSONObject("trip");
                    JSONArray legs = trip == null ? null : trip.optJSONArray("legs");
                    int from = step == null ? 0 : Math.max(0, step.optInt("legIndex", 0));
                    if (legs != null) for (int i = from; i < legs.length(); i++) {
                        JSONObject l = legs.optJSONObject(i);
                        if (l != null && "ride".equals(l.optString("kind"))) {
                            line = l.optString("lineNumber", "");
                            stops = l.optInt("stops", -1);
                            break;
                        }
                    }
                }
            }
        } catch (Exception ignored) { }
        String msg = tpl;
        if (line.isEmpty()) {
            msg = msg.replace("אני על קו {line} ו-", "").replace("קו {line}", "").replace("{line}", "");
        } else {
            msg = msg.replace("{line}", line);
        }
        if (stops < 0) {
            msg = msg.replace(" ו-{stops} תחנות מהעבודה", "").replace(" ו-{stops} תחנות מהבית", "").replace("{stops}", "");
        } else {
            msg = msg.replace("{stops}", String.valueOf(stops));
        }
        return msg.replaceAll("  +", " ").replace(" ,", ",").trim();
    }

    // Stops left on the ride leg: the stop in its list nearest the phone's last known location, then those after it.
    // The leg's whole count when there's no location.
    private int stopsLeft(JSONObject leg) {
        int total = leg.optInt("stops", -1);
        try {
            JSONArray list = leg.optJSONArray("stopList");
            Location loc = lastLocation();
            if (list == null || list.length() < 2 || loc == null) return total;
            int best = -1;
            double bd = Double.MAX_VALUE;
            for (int i = 0; i < list.length(); i++) {
                JSONObject p = list.optJSONObject(i);
                if (p == null) continue;
                double d = haversine(loc.getLatitude(), loc.getLongitude(), p.optDouble("lat"), p.optDouble("lon"));
                if (d < bd) { bd = d; best = i; }
            }
            return best < 0 ? total : Math.max(0, list.length() - 1 - best);
        } catch (Exception e) { return total; }
    }

    private Location lastLocation() {
        try {
            LocationManager lm = (LocationManager) kav.context().getSystemService(Context.LOCATION_SERVICE);
            Location best = null;
            for (String p : new String[] { LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER }) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                } catch (SecurityException ignored) { }
            }
            return best;
        } catch (Exception e) { return null; }
    }

    private static double haversine(double la1, double lo1, double la2, double lo2) {
        double r = 6371000.0, dLa = Math.toRadians(la2 - la1), dLo = Math.toRadians(lo2 - lo1);
        double a = Math.sin(dLa / 2) * Math.sin(dLa / 2)
            + Math.cos(Math.toRadians(la1)) * Math.cos(Math.toRadians(la2)) * Math.sin(dLo / 2) * Math.sin(dLo / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}
