package il.kavext.media;

import android.content.ComponentName;
import android.content.Context;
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

    @Override public void start(final Kav kav) {
        final Context app = kav.context();
        final Handler ui = new Handler(Looper.getMainLooper());
        kav.part("nav.banner", "replace", (Context c, String about) -> {
            final String[] now = current(app);
            if (now == null) return null;
            return kav.ui().card(c, view(c, now));
        });
        ui.post(new Runnable() {
            @Override public void run() {
                String[] now = current(app);
                String key = now == null ? "" : String.join("|", now) + (art == null ? "" : "|art" + art.getGenerationId());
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

    private static View view(Context c, String[] n) {
        float d = c.getResources().getDisplayMetrics().density;
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        if (art != null) {
            ImageView img = new ImageView(c);
            img.setImageBitmap(art);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            int s = (int) (48 * d);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s);
            lp.setMarginEnd((int) (12 * d));
            row.addView(img, lp);
        }
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (4 * d);
        col.setPadding(p, p, p, p);
        TextView title = new TextView(c);
        title.setText((n[3].equals("playing") ? "\u25B6  " : "\u23F8  ") + n[1]);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setTextColor(0xFFFFFFFF);
        TextView sub = new TextView(c);
        sub.setText(n[2].isEmpty() ? n[0] : n[2] + " \u00B7 " + n[0]);
        sub.setTextSize(13);
        sub.setSingleLine(true);
        sub.setTextColor(0xFFB0B0B8);
        col.addView(title, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(sub, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }
}
