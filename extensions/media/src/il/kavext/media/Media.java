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
import android.widget.ImageView;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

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
        {"com.google.android.apps.youtube.music", "YouTube Music"},
        {"com.soundcloud.android", "SoundCloud"},
    };

    private String shown = "";
    private static Bitmap art;
    private static MediaController ctl;

    @Override public void start(final Kav kav) {
        final Context app = kav.context();
        final Handler ui = new Handler(Looper.getMainLooper());
        kav.settingsScreen((c, about) -> settings(c));
        kav.part("nav.banner", "replace", (Context c, String about) -> {
            final String[] now = current(app);
            if (now == null) return null;
            return kav.ui().card(c, view(c, now));
        });
        ui.post(new Runnable() {
            @Override public void run() {
                String[] now = current(app);
                String key = now == null ? "" : String.join("|", now) + (art == null ? "|noart" : "|art");
                if (!key.equals(shown)) {
                    shown = key;
                    // Same name and place again: Kav asks for the view again where the part shows.
                    kav.part("nav.banner", "replace", (Context c, String about) -> {
                        final String[] n = current(app);
                        return n == null ? null : kav.ui().card(c, view(c, n));
                    });
                }
                ui.postDelayed(this, 2000);
            }
        });
    }

    // {app, title, artist, "playing" | "paused"} of the first known app's session, or null.
    private static String[] current(Context app) {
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
                CharSequence title = md.getText(MediaMetadata.METADATA_KEY_TITLE);
                if (title == null || title.length() == 0) continue;
                Bitmap b = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                art = b;
                ctl = mc;
                CharSequence artist = md.getText(MediaMetadata.METADATA_KEY_ARTIST);
                return new String[] {label, title.toString(), artist == null ? "" : artist.toString(),
                    st == PlaybackState.STATE_PLAYING ? "playing" : "paused"};
            }
        } catch (SecurityException e) {
            // no notification access yet
        } catch (RuntimeException e) {
            // anything else: draw nothing
        }
        return null;
    }

    private static boolean hebrew(String t) {
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch >= 0x0590 && ch <= 0x05FF) return true;
        }
        return false;
    }

    private static View view(Context c, String[] n) {
        float d = c.getResources().getDisplayMetrics().density;
        boolean rtl = hebrew(n[1]) || hebrew(n[2]);
        int dir = rtl ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR;
        int side = (int) (48 * d);
        // Children in order: art, the song's text, the play/pause mark. A left-to-right row has the art on the left and
        // the mark at the right edge; a right-to-left row (Hebrew) is the mirror.
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setLayoutDirection(rtl ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        if (art != null) {
            ImageView img = new ImageView(c);
            img.setImageBitmap(art);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            row.addView(img, new LinearLayout.LayoutParams(side, side));
        } else {
            row.addView(new View(c), new LinearLayout.LayoutParams(side, side));
        }
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(android.view.Gravity.CENTER);
        int p = (int) (4 * d);
        col.setPadding(p, p, p, p);
        TextView title = new TextView(c);
        title.setText(n[1]);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setGravity(android.view.Gravity.CENTER);
        title.setTextColor(0xFFFFFFFF);
        title.setTextDirection(dir);
        TextView sub = new TextView(c);
        sub.setText(n[2].isEmpty() ? n[0] : n[2] + " \u00B7 " + n[0]);
        sub.setTextSize(13);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sub.setGravity(android.view.Gravity.CENTER);
        sub.setTextColor(0xFFB0B0B8);
        sub.setTextDirection(dir);
        col.addView(title, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(sub, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView mark = new TextView(c);
        final boolean playing = n[3].equals("playing");
        // The button shows what a tap does: pause while playing, play while paused.
        mark.setText(playing ? "\u275A\u275A" : "\u25B6");
        mark.setClickable(true);
        mark.setOnClickListener(v -> {
            try {
                MediaController m = ctl;
                if (m == null) return;
                if (playing) m.getTransportControls().pause(); else m.getTransportControls().play();
            } catch (RuntimeException e) {
                // the player went away: the next check draws nothing or the new state
            }
        });
        mark.setTextSize(22);
        mark.setTextColor(0xFFFFFFFF);
        mark.setGravity(android.view.Gravity.CENTER);
        row.addView(mark, new LinearLayout.LayoutParams(side, side));
        return row;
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
