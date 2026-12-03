package il.kavext.lime;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// A small floating button over Kav's navigation map that opens the Lime app, or Lime's Play Store page when it
// isn't installed. It shows only while the rider follows a trip and navigation is open. The button wears Lime's own
// icon, read from the installed app at run time (nothing of Lime's is bundled); without it, a lemon is drawn.
public class LimeOpen implements KavExtension {
    static final String LIME = "com.limebike";

    private Kav kav;
    private volatile boolean showing; // a trip is followed and navigation is open
    private volatile Button view;

    @Override public void start(Kav kav) {
        this.kav = kav;
        kav.onTrip(event -> {
            if (event == null) return;
            try {
                JSONObject e = new JSONObject(event);
                String kind = e.optString("event");
                if (kind.equals("end")) showing = false;
                else if (e.has("step")) showing = e.getJSONObject("step").optInt("shown", -1) >= 0;
            } catch (Exception ignored) { }
            Button v = view;
            if (v != null) v.post(v::invalidate);
        });
        kav.part("screen.overlay", "after", (ctx, about) -> { view = new Button(ctx); return view; });
        kav.log("lime ready");
    }

    private void open() {
        Context ctx = kav.context();
        Intent i = ctx.getPackageManager().getLaunchIntentForPackage(LIME);
        if (i == null) i = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + LIME));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(i);
        } catch (ActivityNotFoundException e) {
            try {
                ctx.startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=" + LIME))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException e2) { kav.log("nothing could open Lime"); }
        }
    }

    private Bitmap icon(int px) {
        try {
            Drawable d = kav.context().getPackageManager().getApplicationIcon(LIME);
            Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            d.setBounds(0, 0, px, px);
            d.draw(c);
            return b;
        } catch (Exception e) {
            return null; // not installed, or hidden from Kav
        }
    }

    private final class Button extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d = getResources().getDisplayMetrics().density;
        private final float r = 26 * d;
        private Bitmap pic;
        private boolean down;

        Button(Context ctx) { super(ctx); }

        private float cx() { return getWidth() - 16 * d - r; }
        private float cy() { return getHeight() * 0.65f; }

        private boolean inside(float x, float y) {
            float dx = x - cx(), dy = y - cy();
            return dx * dx + dy * dy <= (r + 8 * d) * (r + 8 * d);
        }

        @Override protected void onDraw(Canvas c) {
            if (!showing) return;
            float x = cx(), y = cy();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(90, 0, 0, 0));
            c.drawCircle(x, y + 2 * d, r + 1 * d, p);
            if (pic == null) pic = icon((int) (r * 2));
            if (pic != null) {
                p.setColor(Color.WHITE);
                c.drawCircle(x, y, r, p);
                Path clip = new Path();
                clip.addCircle(x, y, r, Path.Direction.CW);
                c.save();
                c.clipPath(clip);
                c.drawBitmap(pic, x - r, y - r, p);
                c.restore();
            } else {
                lemon(c, x, y);
            }
            if (down) { p.setColor(Color.argb(60, 0, 0, 0)); c.drawCircle(x, y, r, p); }
        }

        private void lemon(Canvas c, float x, float y) {
            p.setColor(Color.rgb(30, 30, 30));
            c.drawCircle(x, y, r, p);
            p.setColor(Color.rgb(250, 219, 20));
            c.save();
            c.rotate(-30, x, y);
            c.drawOval(x - r * 0.72f, y - r * 0.5f, x + r * 0.72f, y + r * 0.5f, p);
            c.drawCircle(x + r * 0.72f, y, r * 0.1f, p);
            c.drawCircle(x - r * 0.72f, y, r * 0.1f, p);
            c.restore();
            p.setColor(Color.rgb(76, 175, 80));
            Path leaf = new Path();
            leaf.moveTo(x + r * 0.35f, y - r * 0.55f);
            leaf.quadTo(x + r * 0.75f, y - r * 0.95f, x + r * 0.85f, y - r * 0.55f);
            leaf.quadTo(x + r * 0.55f, y - r * 0.4f, x + r * 0.35f, y - r * 0.55f);
            c.drawPath(leaf, p);
        }

        // A touch off the button isn't taken, so it goes on to Kav's map.
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!showing) return false;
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
