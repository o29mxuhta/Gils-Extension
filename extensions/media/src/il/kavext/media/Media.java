package il.kavext.media;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.widget.Button;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.HandlerThread;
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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// Shows what is playing in navigation, under the row of step dots, over the map. Any app with a media session is
// picked up, not a fixed list: the name shown is the app's own name, or a readable form of its package when Android
// hides the app from Kav. When several sessions exist, a playing one wins over a paused one.
// Reads the phone's media sessions through Kav dev's notification-listener service (MediaListener, in the fork):
// Android only lets an app with notification access list other apps' sessions. Without that access, or when nothing
// plays, no view is drawn and navigation looks as it always did.
// Updates are event driven: Android tells the extension when sessions start or stop and when the track or the
// play/pause state changes, so there is no per-second polling. A slow tick (every 15 seconds) stays as a safety net,
// shortened to 3 seconds for the first few checks of a track whose artwork has not arrived yet. All session, artwork
// and app-name work happens on one background thread; the map's UI thread only draws the card.
public class Media implements KavExtension {
    private static final String LISTENER = "uk.noammm.kav.MediaListener";

    private static final long SAFETY_TICK_MS = 15000;
    private static final long ART_RETRY_MS = 3000;

    // Display names for common players, so they read the same as before. This is not a filter: any app with a media
    // session shows; these only keep the familiar names where the app's own name is hidden from Kav or reads oddly.
    private static final String[][] NAMES = {
        {"com.spotify.music", "Spotify"},
        {"com.google.android.youtube", "YouTube"},
        {"app.morphe.android.youtube", "YouTube Morphe"},
        {"com.google.android.apps.youtube.music", "YouTube Music"},
        {"com.soundcloud.android", "SoundCloud"},
        {"com.apple.android.music", "Apple Music"},
        {"deezer.android.app", "Deezer"},
        {"com.aspiro.tidal", "Tidal"},
        {"com.audible.application", "Audible"},
        {"com.kshirsagar.musicolet", "Musicolet"},
    };

    private static final class NowPlaying {
        final String label, title, sub, track;
        final boolean playing;
        final Bitmap art;
        final MediaController controller;

        NowPlaying(String label, String title, String sub, String track, boolean playing, Bitmap art,
                MediaController controller) {
            this.label = label;
            this.title = title;
            this.sub = sub;
            this.track = track;
            this.playing = playing;
            this.art = art;
            this.controller = controller;
        }

        boolean sameBanner(NowPlaying other) {
            return other != null && label.equals(other.label) && title.equals(other.title) && sub.equals(other.sub)
                && track.equals(other.track) && playing == other.playing && art == other.art;
        }
    }

    // One background thread carries every session read, artwork scale and app-name lookup; it also receives Android's
    // session and player callbacks. The UI thread only draws the card, so the map never waits on media work.
    private final HandlerThread thread = new HandlerThread("Kav media", android.os.Process.THREAD_PRIORITY_BACKGROUND);
    // The worker publishes immutable snapshots; the card and its redraw notification run on the UI thread.
    private volatile NowPlaying latest;

    private Kav kav;
    private Context app;
    private Handler ui;
    private Handler bg;
    private Kav.Card banner;
    private int artPx;
    private MediaSessionManager manager;
    private ComponentName listenerComponent;
    private MediaController.Callback playerChanged;
    // Sessions with a registered callback, by token; re-registered only when the set of sessions changes.
    private final Map<MediaSession.Token, MediaController> watched = new HashMap<>();
    // App names by package, so they are looked up once, not on every change.
    private final Map<String, String> labels = new HashMap<>();
    // Artwork is retried a few times after a track appears, then given up on until the track changes.
    private int artRetries;
    private final Runnable tick = this::refresh;

    @Override public void start(final Kav kav) {
        this.kav = kav;
        this.app = kav.context();
        this.ui = new Handler(Looper.getMainLooper());
        this.artPx = Math.max(1, Math.round(48 * app.getResources().getDisplayMetrics().density));
        this.banner = (c, about) -> {
            final NowPlaying now = latest;
            return now == null ? null : kav.ui().card(c, view(c, now));
        };
        kav.settingsScreen((c, about) -> settings(c));
        kav.part("nav.banner", "replace", banner);
        thread.setDaemon(true);
        thread.start();
        bg = new Handler(thread.getLooper());
        manager = (MediaSessionManager) app.getSystemService(Context.MEDIA_SESSION_SERVICE);
        listenerComponent = new ComponentName(app.getPackageName(), LISTENER);
        playerChanged = new MediaController.Callback() {
            @Override public void onPlaybackStateChanged(PlaybackState state) { bg.post(tick); }
            @Override public void onMetadataChanged(MediaMetadata metadata) { bg.post(tick); }
            @Override public void onSessionDestroyed() { bg.post(tick); }
        };
        try {
            manager.addOnActiveSessionsChangedListener(controllers -> bg.post(tick), listenerComponent, bg);
        } catch (RuntimeException e) {
            // No notification access (yet): the tick below still picks the sessions up once it is granted.
        }
        bg.post(tick);
    }

    // Runs on the background thread: sync callbacks with the live sessions, pick what to show, redraw on a change.
    private void refresh() {
        List<MediaController> sessions = null;
        try {
            sessions = manager.getActiveSessions(listenerComponent);
        } catch (RuntimeException e) {
            // Notification access is missing or Android did not return a usable session list.
        }
        Map<MediaSession.Token, MediaController> live = new HashMap<>();
        if (sessions != null) {
            for (MediaController mc : sessions) {
                if (mc == null) continue;
                try {
                    live.put(mc.getSessionToken(), mc);
                } catch (RuntimeException e) {
                    // A session that died while listed; skip it.
                }
            }
        }
        for (Map.Entry<MediaSession.Token, MediaController> e : watched.entrySet()) {
            if (!live.containsKey(e.getKey())) {
                try {
                    e.getValue().unregisterCallback(playerChanged);
                } catch (RuntimeException ignored) {
                }
            }
        }
        watched.entrySet().removeIf(e -> !live.containsKey(e.getKey()));
        for (Map.Entry<MediaSession.Token, MediaController> e : live.entrySet()) {
            if (!watched.containsKey(e.getKey())) {
                try {
                    e.getValue().registerCallback(playerChanged, bg);
                    watched.put(e.getKey(), e.getValue());
                } catch (RuntimeException e2) {
                    // The session died as it was registered; the next change or tick catches its successor.
                }
            }
        }

        final NowPlaying previous = latest;
        final NowPlaying next = describe(pick(sessions), previous);
        latest = next;
        if (next == null || previous == null || !next.track.equals(previous.track)) artRetries = 0;
        if (next == null ? previous != null : !next.sameBanner(previous)) {
            ui.post(() -> kav.part("nav.banner", "replace", banner));
        }
        // Until a track's artwork arrives, look again a few times soon; otherwise drift back to the slow safety tick.
        boolean waitingForArt = next != null && next.art == null && artRetries < 5;
        if (waitingForArt) artRetries++;
        bg.removeCallbacks(tick);
        bg.postDelayed(tick, waitingForArt ? ART_RETRY_MS : SAFETY_TICK_MS);
    }

    // How active a playback state is: 2 playing, 1 moving between tracks (buffering, seeking, skipping), 0 paused,
    // -1 anything else (stopped, idle, error, connecting): nothing playing, nothing to show.
    static int rankOf(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING: return 2;
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM: return 1;
            case PlaybackState.STATE_PAUSED: return 0;
            default: return -1;
        }
    }

    // The session most worth showing: playing beats buffering/skipping, which beats paused; ties go to the session
    // whose playback position moved most recently. A session without a playback state gives no evidence of playback
    // and is left out; one with an active state but no metadata still counts and shows the app's name. Null when no
    // session qualifies.
    private static MediaController pick(List<MediaController> sessions) {
        if (sessions == null) return null;
        MediaController best = null;
        int bestRank = -1;
        long bestTime = Long.MIN_VALUE;
        for (MediaController mc : sessions) {
            if (mc == null) continue;
            final PlaybackState ps;
            try {
                ps = mc.getPlaybackState();
            } catch (RuntimeException e) {
                continue;
            }
            if (ps == null) continue;
            int rank = rankOf(ps.getState());
            if (rank < 0) continue;
            long moved = ps.getLastPositionUpdateTime();
            if (rank > bestRank || (rank == bestRank && moved > bestTime)) {
                best = mc;
                bestRank = rank;
                bestTime = moved;
            }
        }
        return best;
    }

    // The banner's snapshot of one session, reusing the previous artwork while the same track is on.
    private NowPlaying describe(MediaController mc, NowPlaying previous) {
        if (mc == null) return null;
        try {
            PlaybackState ps = mc.getPlaybackState();
            if (ps == null || rankOf(ps.getState()) < 0) return null;
            int st = ps.getState();
            // A player can report an active state with no metadata at all: show the app's name and keep the controls.
            MediaMetadata md = mc.getMetadata();
            String pkg = mc.getPackageName();
            String label = labelFor(pkg);
            // Some players report no title: take the display title or album, then the app's name, so every active
            // session can show something.
            String title = null;
            String artist = "";
            String id = "";
            if (md != null) {
                title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                if (title == null || title.isEmpty()) title = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                if (title == null || title.isEmpty()) title = md.getString(MediaMetadata.METADATA_KEY_ALBUM);
                artist = Objects.toString(md.getString(MediaMetadata.METADATA_KEY_ARTIST), "");
                id = Objects.toString(md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID), "");
            }
            String sub;
            if (title == null || title.isEmpty()) {
                title = label;
                sub = artist;
            } else {
                sub = artist.isEmpty() ? label : artist + " · " + label;
            }
            String track = pkg + "\n" + id + "\n" + title + "\n" + artist;
            Bitmap art = previous != null && track.equals(previous.track) ? previous.art : null;
            // Retry artwork that was not ready when the song appeared; never scale a cover again for the same track.
            if (art == null && md != null) {
                Bitmap b = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                art = smallArt(b, artPx);
            }
            return new NowPlaying(label, title, sub, track, st == PlaybackState.STATE_PLAYING, art, mc);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // The player app's name, once per package: the familiar name for a common player, else the app's own name,
    // else a readable form of its package when Android hides the app from Kav.
    private String labelFor(String pkg) {
        String label = labels.get(pkg);
        if (label != null) return label;
        for (String[] n : NAMES) {
            if (n[0].equals(pkg)) label = n[1];
        }
        if (label == null) {
            try {
                CharSequence l = app.getPackageManager().getApplicationLabel(app.getPackageManager().getApplicationInfo(pkg, 0));
                if (l != null && l.length() > 0) label = l.toString();
            } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
                // Android 11+ can hide other apps from Kav; fall through to the package name.
            }
        }
        if (label == null) label = packageLabel(pkg);
        labels.put(pkg, label);
        return label;
    }

    // "com.google.android.apps.pocketcasts" -> "Pocketcasts": the first segment that is not a company or store prefix.
    static String packageLabel(String pkg) {
        for (String part : pkg.split("\\.")) {
            if (part.isEmpty() || part.equals("com") || part.equals("org") || part.equals("net")
                || part.equals("app") || part.equals("apps") || part.equals("android") || part.equals("google")
                || part.equals("il") || part.equals("co") || part.equals("me") || part.equals("io") || part.equals("uk") || part.equals("fm") || part.equals("tv")) {
                continue;
            }
            return Character.toUpperCase(part.charAt(0)) + part.substring(1);
        }
        return pkg;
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
        boolean rtl = hebrew(n.title) || hebrew(n.sub);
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
        sub.setText(n.sub);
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
            bg.post(() -> {
                try {
                    final NowPlaying current = latest;
                    if (current == null || !n.track.equals(current.track)) return;
                    if (playing) current.controller.getTransportControls().pause();
                    else current.controller.getTransportControls().play();
                } catch (RuntimeException e) {
                    // The player went away; the next change draws nothing or the new state.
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
