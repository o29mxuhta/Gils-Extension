package il.kavext.lime;

import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.net.Uri;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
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
    private volatile boolean debug = false;
    private volatile View view;

    @Override public void start(Kav kav) {
        this.kav = kav;
        readSettings(kav.settings());
        kav.onSettings(all -> {
            readSettings(all);
            View v = view;
            if (v != null) v.post(() -> { v.invalidate(); if (v.getParent() instanceof View) ((View) v.getParent()).requestLayout(); });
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
            View v = view;
            if (v != null) v.post(() -> { v.invalidate(); if (v.getParent() instanceof View) ((View) v.getParent()).requestLayout(); });
        });
        kav.part("screen.overlay", "after", (ctx, about) -> { Holder h = new Holder(ctx); view = h.button; return h; });
        kav.log("app button ready");
    }

    private void readSettings(String json) {
        try {
            JSONObject s = new JSONObject(json == null || json.equals("null") ? "{}" : json);
            onlyInTrip = s.optBoolean("only_in_trip", true);
            debug = s.optBoolean("debug_touches", false);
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

    // 1. the app itself (Dott by its activity's name, else by package), 2. its store page.
    private void open(String p) {
        Context ctx = kav.context();
        // Dott's launcher activity by name: an explicit intent isn't subject to Android's package hiding, which makes the
        // package-only intent below fail for an app Kav isn't declared to see.
        if (p.equals(DOTT) && launch(ctx, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(new ComponentName(DOTT, "com.ridedott.rider.MainActivity")))) return;
        if (launch(ctx, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(p))) return;
        if (launch(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + p)))) return;
        if (!launch(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + p))))
            kav.log("nothing could open " + p);
    }

    // The view Kav puts over its screen: a see-through layer holding the button and, when it is open, the panel. They are
    // ordinary Android views with ordinary click listeners, placed in the right corner; a touch on neither one is not
    // taken (a plain FrameLayout answers false to it), so it goes on to Kav's map.
    private final class Holder extends FrameLayout {
        final Button button;
        final LinearLayout panel;
        private final float d = getResources().getDisplayMetrics().density;

        Holder(Context ctx) {
            super(ctx);
            setClipChildren(false);
            panel = new LinearLayout(ctx);
            panel.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.BLACK);
            bg.setCornerRadius(16 * d);
            bg.setStroke((int) d, Color.argb(120, 255, 255, 255));
            panel.setBackground(bg);
            panel.addView(row("Dott", DOTT), new LinearLayout.LayoutParams((int) (120 * d), (int) (52 * d)));
            boolean he = String.valueOf(kav.locale()).startsWith("he");
            panel.addView(row(he ? "\u05dc\u05d9\u05d9\u05dd" : "Lime", LIME), new LinearLayout.LayoutParams((int) (120 * d), (int) (52 * d)));
            button = new Button(ctx);
            button.setClickable(true);
            button.setOnClickListener(v -> {
                if (debug) Toast.makeText(getContext(), "scooter: tap", Toast.LENGTH_SHORT).show();
                panel.setVisibility(panel.getVisibility() == VISIBLE ? GONE : VISIBLE);
            });
            addView(button, new LayoutParams((int) (52 * d), (int) (52 * d), Gravity.TOP | Gravity.END));
            panel.setVisibility(GONE);
            addView(panel, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));
        }

        private TextView row(String text, String pkg) {
            TextView t = new TextView(getContext());
            t.setText(text);
            t.setTextColor(Color.WHITE);
            t.setTextSize(18);
            t.setGravity(Gravity.CENTER);
            t.setClickable(true);
            t.setOnClickListener(v -> { panel.setVisibility(GONE); open(pkg); });
            return t;
        }

        // The button sits 16 dp from the right and at 45% of the screen's height, as the old Lime button did.
        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int h = b - t;
            LayoutParams bp = (LayoutParams) button.getLayoutParams();
            bp.rightMargin = (int) (16 * d);
            bp.topMargin = (int) (h * 0.45f - 26 * d);
            LayoutParams pp = (LayoutParams) panel.getLayoutParams();
            pp.rightMargin = (int) ((16 + 52 + 10) * d);
            pp.topMargin = (int) (h * 0.45f - 52 * d);
            super.onLayout(changed, l, t, r, b);
            if (!visible()) { panel.setVisibility(GONE); }
            button.setVisibility(visible() ? VISIBLE : GONE);
        }

        private boolean visible() { return showing || !onlyInTrip; }

        private boolean mine; // the touch in progress started on the button or the panel

        private boolean in(View v, float x, float y, float slop) {
            return x >= v.getLeft() - slop && x <= v.getRight() + slop && y >= v.getTop() - slop && y <= v.getBottom() + slop;
        }

        private void note(String s) {
            if (debug) Toast.makeText(getContext(), "scooter: " + s, Toast.LENGTH_SHORT).show();
        }

        // The Holder decides every touch itself, from where the button and the panel are, and takes one only when it starts
        // on one of them; any other touch goes on to Kav's map. The toggle happens at once on the finger's touch down.
        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            int act = e.getActionMasked();
            if (act != MotionEvent.ACTION_DOWN) return mine;
            mine = false;
            boolean open = panel.getVisibility() == VISIBLE;
            note("touch " + (int) x + "," + (int) y + " button " + button.getLeft() + "," + button.getTop() + "," + button.getRight()
                    + "," + button.getBottom() + (button.getVisibility() == VISIBLE ? " shown" : " hidden"));
            if (button.getVisibility() == VISIBLE && in(button, x, y, 8 * d)) {
                note("tap");
                panel.setVisibility(open ? GONE : VISIBLE);
                mine = true;
                return true;
            }
            if (open && in(panel, x, y, 0)) {
                boolean dott = y < (panel.getTop() + panel.getBottom()) / 2f;
                panel.setVisibility(GONE);
                note(dott ? "Dott" : "Lime");
                open(dott ? DOTT : LIME);
                mine = true;
                return true;
            }
            if (open) panel.setVisibility(GONE);
            return false;
        }
    }

    // The black circle with the white scooter, about 20 dp wide in a 52 dp circle.
    private final class Button extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d = getResources().getDisplayMetrics().density;

        Button(Context ctx) { super(ctx); }

        @Override protected void onDraw(Canvas c) {
            float r = Math.min(getWidth(), getHeight()) / 2f, x = getWidth() / 2f, y = getHeight() / 2f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(90, 0, 0, 0));
            c.drawCircle(x, y + 2 * d, r, p);
            p.setColor(Color.BLACK);
            c.drawCircle(x, y, r - 1 * d, p);
            float k = r / 26f;
            p.setColor(Color.WHITE);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(2.2f * k);
            Path path = new Path();
            path.moveTo(x - 10 * k, y + 4 * k);
            path.lineTo(x + 6 * k, y + 4 * k);
            path.lineTo(x + 8 * k, y - 9 * k);
            path.lineTo(x + 4 * k, y - 10 * k);
            c.drawPath(path, p);
            p.setStrokeWidth(1.8f * k);
            c.drawCircle(x - 10 * k, y + 8 * k, 2.8f * k, p);
            c.drawCircle(x + 6 * k, y + 8 * k, 2.8f * k, p);
            p.setStyle(Paint.Style.FILL);
        }
    }
}
