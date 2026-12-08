package il.kavext.lime;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.net.Uri;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// A small floating scooter button over Kav's navigation map. One tap asks which scooter app to open, Dott or Lime, in a
// small panel drawn beside the button. The chosen app is started directly by its package name, which works even though Android hides other
// apps from Kav; if that fails, its Play Store page opens. It shows only while the rider follows a trip and navigation
// is open on a card with a walking leg (Start or Walk), unless the "only while following a trip" setting is off.
// (The extension keeps its old name, lime, so that its settings and place in Kav stay.)
public class LimeOpen implements KavExtension {
    static final String LIME = "com.limebike";
    static final String DOTT = "com.ridedott.rider";

    private Kav kav;
    private volatile boolean showing; // a trip is followed and navigation is open
    private volatile boolean onlyInTrip = true;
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

    // 1. the app itself, by package (no lookup, so Android's package hiding doesn't matter), 2. its store page.
    private void open(String p) {
        Context ctx = kav.context();
        if (launch(ctx, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(p))) return;
        if (launch(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + p)))) return;
        if (!launch(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + p))))
            kav.log("nothing could open " + p);
    }

    private final class Button extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d = getResources().getDisplayMetrics().density;
        private final float r = 26 * d;
        private boolean down;
        private boolean asking; // the Dott / Lime panel is open
        private final android.graphics.RectF panel = new android.graphics.RectF();
        private final boolean he = String.valueOf(kav.locale()).startsWith("he");

        Button(Context ctx) { super(ctx); }

        private float cx() { return getWidth() - 16 * d - r; }
        private float cy() { return getHeight() * 0.45f; }

        private boolean visible() { return showing || !onlyInTrip; }

        private boolean inside(float x, float y) {
            float dx = x - cx(), dy = y - cy();
            return dx * dx + dy * dy <= (r + 8 * d) * (r + 8 * d);
        }

        // The panel sits to the left of the button: two rows, Dott over Lime.
        private void layoutPanel() {
            float w = 120 * d, h = 104 * d;
            float right = cx() - r - 10 * d;
            panel.set(right - w, cy() - h / 2f, right, cy() + h / 2f);
        }

        private String rowName(int row) { return row == 0 ? "Dott" : (he ? "\u05dc\u05d9\u05d9\u05dd" : "Lime"); }

        @Override protected void onDraw(Canvas c) {
            if (!visible()) { asking = false; return; }
            float x = cx(), y = cy();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(90, 0, 0, 0));
            c.drawCircle(x, y + 2 * d, r + 1 * d, p);
            p.setColor(Color.BLACK);
            c.drawCircle(x, y, r, p);
            scooter(c, x, y);
            if (down) { p.setColor(Color.argb(60, 0, 0, 0)); c.drawCircle(x, y, r, p); }
            if (asking) {
                layoutPanel();
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.BLACK);
                c.drawRoundRect(panel, 16 * d, 16 * d, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(1 * d);
                p.setColor(Color.argb(120, 255, 255, 255));
                c.drawRoundRect(panel, 16 * d, 16 * d, p);
                c.drawLine(panel.left + 12 * d, panel.centerY(), panel.right - 12 * d, panel.centerY(), p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.WHITE);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTextSize(18 * d);
                for (int row = 0; row < 2; row++) {
                    float ry = panel.top + panel.height() * (row + 0.5f) / 2f;
                    c.drawText(rowName(row), panel.centerX(), ry - (p.ascent() + p.descent()) / 2f, p);
                }
            }
        }

        // A scooter in white: the deck, the stem up to the handlebar, and two wheels, about 20 dp wide.
        private void scooter(Canvas c, float x, float y) {
            float k = r / 26f; // pixels for one unit
            p.setColor(Color.WHITE);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(2.2f * k);
            Path path = new Path();
            path.moveTo(x - 10 * k, y + 4 * k);   // back of the deck
            path.lineTo(x + 6 * k, y + 4 * k);    // to the front wheel
            path.lineTo(x + 8 * k, y - 9 * k);    // the stem up
            path.lineTo(x + 4 * k, y - 10 * k);   // the handlebar
            c.drawPath(path, p);
            p.setStrokeWidth(1.8f * k);
            c.drawCircle(x - 10 * k, y + 8 * k, 2.8f * k, p);   // back wheel
            c.drawCircle(x + 6 * k, y + 8 * k, 2.8f * k, p);    // front wheel
            p.setStyle(Paint.Style.FILL);
        }

        // A touch off the button and the panel isn't taken, so it goes on to Kav's map.
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!visible()) return false;
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (asking) {
                        layoutPanel();
                        if (panel.contains(x, y)) { down = false; return true; }
                    }
                    if (!inside(x, y)) {
                        if (asking) { asking = false; invalidate(); }
                        return false;
                    }
                    down = true; invalidate(); return true;
                case MotionEvent.ACTION_UP:
                    if (asking && panel.contains(x, y)) {
                        int row = y < panel.centerY() ? 0 : 1;
                        asking = false; invalidate();
                        open(row == 0 ? DOTT : LIME);
                        return true;
                    }
                    boolean tap = down && inside(x, y);
                    down = false;
                    if (tap) asking = !asking;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    down = false; invalidate(); return true;
                default:
                    return down || (asking && panel.contains(x, y));
            }
        }
    }
}
