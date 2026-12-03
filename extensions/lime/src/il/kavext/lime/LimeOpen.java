package il.kavext.lime;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// A small floating button over Kav's navigation map that opens an app you choose (Lime by default). One tap starts
// the app directly by its package name, which works even though Android hides other apps from Kav. If that fails
// it tries the deeplink you set, and last the app's Play Store page. The button is a lemon on black for Lime, or the
// first letter of the label on black for any other app. It shows only while the rider follows a trip and navigation
// is open on a card with a walking leg (Start or Walk), unless the "only while following a trip" setting is off.
public class LimeOpen implements KavExtension {
    static final String LIME = "com.limebike";

    private Kav kav;
    private volatile boolean showing; // a trip is followed and navigation is open
    private volatile boolean onlyInTrip = true;
    private volatile String pkg = LIME;
    private volatile String label = "Lime";
    private volatile String deeplink = "";
    private volatile Button view;

    @Override public void start(Kav kav) {
        this.kav = kav;
        readSettings(kav.settings());
        kav.onSettings(all -> {
            readSettings(all);
            Button v = view;
            if (v != null) v.post(v::invalidate);
        });
        kav.onTrip(event -> {
            if (event == null) return;
            try {
                JSONObject e = new JSONObject(event);
                String kind = e.optString("event");
                if (kind.equals("end")) showing = false;
                else if (e.has("step")) {
                    // Only over a card with a walking leg (Start or Walk), the one shown, not the trip's current step.
                    int shown = e.getJSONObject("step").optInt("shown", -1);
                    org.json.JSONArray steps = e.optJSONArray("steps");
                    String k = shown >= 0 && steps != null && shown < steps.length() ? steps.getJSONObject(shown).optString("kind") : "";
                    showing = k.equals("walk") || k.equals("start");
                }
            } catch (Exception ignored) { }
            Button v = view;
            if (v != null) v.post(v::invalidate);
        });
        kav.part("screen.overlay", "after", (ctx, about) -> { view = new Button(ctx); return view; });
        kav.log("app button ready");
    }

    private void readSettings(String json) {
        try {
            JSONObject s = new JSONObject(json == null || json.equals("null") ? "{}" : json);
            String p = s.optString("package", LIME).trim();
            pkg = p.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+") ? p : LIME;
            String l = s.optString("label", "Lime").trim();
            label = l.isEmpty() ? "Lime" : l;
            deeplink = s.optString("deeplink", "").trim();
            onlyInTrip = s.optBoolean("only_in_trip", true);
        } catch (Exception ignored) { }
    }

    private boolean launch(Context ctx, Intent i) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Exception e) { // not installed, or nothing there takes it
            return false;
        }
    }

    // 1. the app itself, by package (no lookup, so Android's package hiding doesn't matter), 2. the deeplink, 3. the store.
    private void open() {
        Context ctx = kav.context();
        String p = pkg;
        if (launch(ctx, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(p))) return;
        String d = deeplink;
        if (!d.isEmpty()) {
            try {
                if (launch(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse(d)).setPackage(p))) return;
            } catch (Exception ignored) { }
        }
        if (launch(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + p)))) return;
        if (!launch(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + p))))
            kav.log("nothing could open " + p);
    }

    private final class Button extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d = getResources().getDisplayMetrics().density;
        private final float r = 26 * d;
        private boolean down;

        Button(Context ctx) { super(ctx); }

        private float cx() { return getWidth() - 16 * d - r; }
        private float cy() { return getHeight() * 0.45f; }

        private boolean visible() { return showing || !onlyInTrip; }

        private boolean inside(float x, float y) {
            float dx = x - cx(), dy = y - cy();
            return dx * dx + dy * dy <= (r + 8 * d) * (r + 8 * d);
        }

        @Override protected void onDraw(Canvas c) {
            if (!visible()) return;
            float x = cx(), y = cy();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(90, 0, 0, 0));
            c.drawCircle(x, y + 2 * d, r + 1 * d, p);
            p.setColor(Color.BLACK);
            c.drawCircle(x, y, r, p);
            String mark = pkg.equals(LIME) ? "\uD83C\uDF4B" : firstLetter(label);
            p.setColor(Color.WHITE);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(r * (pkg.equals(LIME) ? 1.15f : 1.1f));
            c.drawText(mark, x, y - (p.ascent() + p.descent()) / 2f, p);
            if (down) { p.setColor(Color.argb(60, 0, 0, 0)); c.drawCircle(x, y, r, p); }
        }

        private String firstLetter(String s) {
            int cp = s.codePointAt(0);
            return new String(Character.toChars(Character.toUpperCase(cp)));
        }

        // A touch off the button isn't taken, so it goes on to Kav's map.
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!visible()) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (!inside(e.getX(), e.getY())) return false;
                    down = true; invalidate(); return true;
                case MotionEvent.ACTION_UP:
                    boolean tap = down && inside(e.getX(), e.getY());
                    down = false; invalidate();
                    if (tap) open();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    down = false; invalidate(); return true;
                default:
                    return down;
            }
        }
    }
}
