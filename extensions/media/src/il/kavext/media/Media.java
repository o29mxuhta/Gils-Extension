package il.kavext.media;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.widget.Button;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Bitmap;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.graphics.Outline;
import android.view.ViewOutlineProvider;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// Shows what is playing (Spotify, YouTube, SoundCloud) in navigation, under the row of step dots, over the map.
// Reads the phone's media sessions through Kav dev's notification-listener service (MediaListener, in the fork):
// Android only lets an app with notification access list other apps' sessions. Without that access, or when nothing
// plays, no view is drawn and navigation looks as it always did.
public class Media implements KavExtension {
    private static final String LISTENER = "uk.noammm.kav.MediaListener";
    private static final String[][] APPS = {
        {"com.spotify.music", "Spotify"},
        {"com.google.android.youtube", "YouTube"},
        {"app.morphe.android.youtube", "YouTube Morphe"},
        {"com.google.android.apps.youtube.music", "YouTube Music"},
        {"com.soundcloud.android", "SoundCloud"},
    };

    private static final int POLL_SECONDS = 2;

    private static final class NowPlaying {
        final String label, title, artist, track;
        final boolean playing;
        final Bitmap art;
        final MediaController controller;

        NowPlaying(String label, String title, String artist, String track, boolean playing, Bitmap art,
                MediaController controller) {
            this.label = label;
            this.title = title;
            this.artist = artist;
            this.track = track;
            this.playing = playing;
            this.art = art;
            this.controller = controller;
        }

        boolean sameBanner(NowPlaying other) {
            return other != null && label.equals(other.label) && title.equals(other.title) && artist.equals(other.artist)
                && track.equals(other.track) && playing == other.playing && art == other.art;
        }
    }

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "Kav media");
        t.setDaemon(true);
        return t;
    });
    // The worker publishes immutable snapshots; the card and its redraw notification run on the UI thread.
    private volatile NowPlaying latest;

    @Override public void start(final Kav kav) {
        final Context app = kav.context();
        final Handler ui = new Handler(Looper.getMainLooper());
        final int artPx = Math.max(1, Math.round(48 * app.getResources().getDisplayMetrics().density));
        final Kav.Card banner = (c, about) -> {
            final NowPlaying now = latest;
            return now == null ? null : kav.ui().card(c, view(c, now));
        };
        kav.settingsScreen((c, about) -> settings(c));
        kav.part("nav.banner", "replace", banner);
        worker.scheduleWithFixedDelay(() -> {
            final NowPlaying previous = latest;
            final NowPlaying next = current(app, previous, artPx);
            latest = next;
            if (next == null ? previous != null : !next.sameBanner(previous)) {
                ui.post(() -> kav.part("nav.banner", "replace", banner));
            }
        }, 0, POLL_SECONDS, TimeUnit.SECONDS);
    }

    private static NowPlaying current(Context app, NowPlaying previous, int artPx) {
        try {
            MediaSessionManager m = (MediaSessionManager) app.getSystemService(Context.MEDIA_SESSION_SERVICE);
            List<MediaController> list = m.getActiveSessions(new ComponentName(app.getPackageName(), LISTENER));
            for (MediaController mc : list) {
                String label = null;
                for (String[] a : APPS) if (a[0].equals(mc.getPackageName())) label = a[1];
                if (label == null) continue;
                MediaMetadata md = mc.getMetadata();
                PlaybackState ps = mc.getPlaybackState();
                if (md == null || ps == null) continue;
                int st = ps.getState();
                if (st != PlaybackState.STATE_PLAYING && st != PlaybackState.STATE_PAUSED) continue;
                String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                if (title == null || title.isEmpty()) continue;
                String artist = Objects.toString(md.getString(MediaMetadata.METADATA_KEY_ARTIST), "");
                String id = Objects.toString(md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID), "");
                String track = mc.getPackageName() + "\n" + id + "\n" + title + "\n" + artist;
                Bitmap art = previous != null && track.equals(previous.track) ? previous.art : null;
                // Retry artwork that was not ready when the song appeared; never scale a cover again for the same track.
                if (art == null) {
                    Bitmap b = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                    if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                    if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                    art = smallArt(b, artPx);
                }
                return new NowPlaying(label, title, artist, track, st == PlaybackState.STATE_PLAYING, art, mc);
            }
        } catch (RuntimeException e) {
            // Notification access is missing or Android did not return a usable session.
        }
        return null;
    }

    private static Bitmap smallArt(Bitmap b, int size) {
        if (b == null) return null;
        int w = b.getWidth(), h = b.getHeight();
        int max = Math.max(w, h);
        if (max <= size) return b;
        return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * (float) size / max)),
            Math.max(1, Math.round(h * (float) size / max)), true);
    }

    private static boolean hebrew(String t) {
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch >= 0x0590 && ch <= 0x05FF) return true;
        }
        return false;
    }

    private View view(Context c, NowPlaying n) {
        float d = c.getResources().getDisplayMetrics().density;
        boolean rtl = hebrew(n.title) || hebrew(n.artist);
        int dir = rtl ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR;
        int side = (int) (48 * d);
        int gap = (int) (8 * d);
        // The art sits at the start edge, the button at the end edge (a Hebrew banner is the mirror), and the song's text
        // is centered on the whole box, with room kept clear of both so nothing overlaps.
        FrameLayout box = new FrameLayout(c);
        box.setLayoutDirection(rtl ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        box.setMinimumHeight(side + 2 * gap);
        // Kav's card wraps its view, and a card in a right-to-left screen puts a narrow view at the right: take the whole
        // width, so the art and the button sit at the box's own edges.
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.setMinimumWidth(c.getResources().getDisplayMetrics().widthPixels - (int) (80 * d));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(android.view.Gravity.CENTER);
        TextView title = new TextView(c);
        title.setText(n.title);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setGravity(android.view.Gravity.CENTER);
        title.setTextColor(0xFFFFFFFF);
        title.setTextDirection(dir);
        TextView sub = new TextView(c);
        sub.setText(n.artist.isEmpty() ? n.label : n.artist + " \u00B7 " + n.label);
        sub.setTextSize(13);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sub.setGravity(android.view.Gravity.CENTER);
        sub.setTextColor(0xFFB0B0B8);
        sub.setTextDirection(dir);
        col.addView(title, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(sub, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.CENTER);
        cp.setMarginStart(side + gap);
        cp.setMarginEnd(side + gap);
        box.addView(col, cp);

        if (n.art != null) {
            ImageView img = new ImageView(c);
            img.setImageBitmap(n.art);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            final float rad = 10 * c.getResources().getDisplayMetrics().density;
            img.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), rad); }
            });
            img.setClipToOutline(true);
            box.addView(img, new FrameLayout.LayoutParams(side, side, android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL));
        }

        final boolean playing = n.playing;
        // The button shows what a tap does: pause bars while playing, play triangle while paused. Drawn at a fixed size
        // (about 29dp wide and 31dp high, two bars of 13dp with a 3dp gap) so it matches Gil's chosen pause icon.
        final float dd = d;
        View mark = new View(c) {
            @Override protected void onDraw(android.graphics.Canvas cv) {
                android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                p.setColor(0xFFFFFFFF);
                float w = 29 * dd, h = 31 * dd;
                float x0 = (getWidth() - w) / 2f, y0 = (getHeight() - h) / 2f;
                if (playing) {
                    cv.drawRect(x0, y0, x0 + 13 * dd, y0 + h, p);
                    cv.drawRect(x0 + 16 * dd, y0, x0 + w, y0 + h, p);
                } else {
                    android.graphics.Path t = new android.graphics.Path();
                    t.moveTo(x0 + 2 * dd, y0);
                    t.lineTo(x0 + w, y0 + h / 2f);
                    t.lineTo(x0 + 2 * dd, y0 + h);
                    t.close();
                    cv.drawPath(t, p);
                }
            }
        };
        mark.setClickable(true);
        mark.setOnClickListener(v -> {
            worker.execute(() -> {
                try {
                    final NowPlaying current = latest;
                    if (current == null || !n.track.equals(current.track)) return;
                    if (playing) current.controller.getTransportControls().pause();
                    else current.controller.getTransportControls().play();
                } catch (RuntimeException e) {
                    // The player went away; the next check draws nothing or the new state.
                }
            });
        });
        box.addView(mark, new FrameLayout.LayoutParams(side, side, android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL));
        return box;
    }

    private static boolean granted(Context app) {
        try {
            String on = Settings.Secure.getString(app.getContentResolver(), "enabled_notification_listeners");
            return on != null && on.contains(app.getPackageName() + "/" + LISTENER);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void open(Context c, Intent i) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(i);
    }

    // The extension's own settings view: whether Kav may see what is playing, and the buttons to get there.
    private static View settings(final Context c) {
        final Context app = c.getApplicationContext();
        float d = c.getResources().getDisplayMetrics().density;
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (8 * d);
        col.setPadding(p, p, p, p);
        final TextView status = new TextView(c);
        status.setTextSize(16);
        status.setTextColor(0xFFFFFFFF);
        status.setText(granted(app) ? "Notification access: on" : "Notification access: off (Media shows nothing until it is on)");
        col.addView(status);
        Button access = new Button(c);
        access.setText("Open notification access for Kav media");
        access.setOnClickListener(v -> {
            try {
                Intent i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS);
                i.putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    new ComponentName(app.getPackageName(), LISTENER).flattenToString());
                open(c, i);
            } catch (RuntimeException e) {
                try {
                    open(c, new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                } catch (RuntimeException e2) {
                    status.setText("Could not open the screen. Open it by hand: Settings, Notifications, Device & app notifications.");
                }
            }
        });
        col.addView(access);
        Button info = new Button(c);
        info.setText("Open this app's settings (Allow restricted settings)");
        info.setOnClickListener(v -> {
            try {
                open(c, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.getPackageName())));
            } catch (RuntimeException e) {
                status.setText("Could not open the app's settings.");
            }
        });
        col.addView(info);
        Button again = new Button(c);
        again.setText("Check again");
        again.setOnClickListener(v -> status.setText(granted(app) ? "Notification access: on" : "Notification access: off (Media shows nothing until it is on)"));
        col.addView(again);
        TextView help = new TextView(c);
        help.setTextSize(13);
        help.setTextColor(0xFFB0B0B8);
        help.setText("Android only tells Kav what other apps play when Kav has notification access. It reads no notifications. "
            + "If the switch is greyed out or you get a message that the setting is restricted (the app was installed from a file, not a store): "
            + "open this app's settings, tap the three dots at the top right, choose Allow restricted settings, then come back and use the first button. "
            + "If the screen does not list Kav media, it is under Settings, Notifications, Device & app notifications (Samsung: Settings, Apps, three dots, Special access).");
        col.addView(help);
        return col;
    }
}
