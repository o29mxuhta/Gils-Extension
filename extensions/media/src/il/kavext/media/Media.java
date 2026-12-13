package il.kavext.media;

import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// Shows what is playing in navigation, under the row of step dots, over the map. Any app with a media session is
// picked up, not a fixed list: the name shown is the app's own name, or a readable form of its package when Android
// hides the app from Kav. When several sessions exist, a playing one wins over a paused one.
// Reads the phone's media sessions through Kav dev's notification-listener service (MediaListener, in the fork):
// Android only lets an app with notification access list other apps' sessions. Without that access, or when nothing
// plays, no view is drawn and navigation looks as it always did.
// Poll on one background worker with a fixed delay after each scan. Frequent player events cannot kick off early
// scans or queue redraws. Publish only visible changes to the map's UI thread.
public class Media implements KavExtension {
    private static final String LISTENER = "uk.noammm.kav.MediaListener";
    private static final int POLL_SECONDS = 2;
    private static final int MAX_ART_LOOKUPS = 6; // Initial lookup plus up to five retries per track.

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

    static final class NowPlaying {
        final String title, sub, track;
        final boolean playing;
        final Bitmap art;
        final MediaController controller;

        NowPlaying(String title, String sub, String track, boolean playing, Bitmap art,
                MediaController controller) {
            this.title = title;
            this.sub = sub;
            this.track = track;
            this.playing = playing;
            this.art = art;
            this.controller = controller;
        }

        boolean sameBanner(NowPlaying other) {
            return other != null && title.equals(other.title) && sub.equals(other.sub)
                && playing == other.playing && art == other.art;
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
    private volatile NowPlaying latest;
    private final AtomicBoolean redrawPending = new AtomicBoolean();
    // Only accessed on the UI thread. Tracks the snapshot for which a redraw was actually requested.
    private NowPlaying shown;

    private Kav kav;
    private Context app;
    private Handler ui;
    private Kav.Card banner;
    private int artPx;
    private MediaSessionManager manager;
    private ComponentName listenerComponent;
    private final Map<String, String> labels = new HashMap<>();
    private int artLookups;

    @Override public void start(final Kav kav) {
        this.kav = kav;
        this.app = kav.context();
        this.ui = new Handler(Looper.getMainLooper());
        this.artPx = Math.max(1, Math.round(48 * app.getResources().getDisplayMetrics().density));
        this.banner = (c, about) -> {
            final NowPlaying now = shown;
            return now == null ? null : kav.ui().card(c, view(c, now));
        };
        kav.part("nav.banner", "replace", banner);
        manager = (MediaSessionManager) app.getSystemService(Context.MEDIA_SESSION_SERVICE);
        listenerComponent = new ComponentName(app.getPackageName(), LISTENER);
        worker.scheduleWithFixedDelay(this::refresh, 0, POLL_SECONDS, TimeUnit.SECONDS);
    }

    private void refresh() {
        final NowPlaying previous = latest;
        NowPlaying next = null;
        try {
            if (hasAccess(app, listenerComponent)) {
                next = describe(pick(manager.getActiveSessions(listenerComponent)), previous);
            }
        } catch (RuntimeException e) {
            // Notification access is missing or Android did not return a usable session list.
        }
        latest = next;
        if (!sameDisplay(previous, next) && redrawPending.compareAndSet(false, true)) {
            if (!ui.post(this::redraw)) redrawPending.set(false);
        }
    }

    private void redraw() {
        // Release the slot before reading latest, so a concurrent change is either seen now or queues the next check.
        redrawPending.set(false);
        final NowPlaying next = latest;
        if (sameDisplay(shown, next)) return;
        shown = next;
        kav.part("nav.banner", "replace", banner);
    }

    static boolean sameDisplay(NowPlaying first, NowPlaying second) {
        return first == null ? second == null : first.sameBanner(second);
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
    private static final class Player {
        final MediaController controller;
        final int state;

        Player(MediaController controller, int state) {
            this.controller = controller;
            this.state = state;
        }
    }

    private static Player pick(List<MediaController> sessions) {
        if (sessions == null) return null;
        MediaController best = null;
        int bestRank = -1;
        int bestState = PlaybackState.STATE_NONE;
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
            int state = ps.getState();
            int rank = rankOf(state);
            if (rank < 0) continue;
            long moved = ps.getLastPositionUpdateTime();
            if (rank > bestRank || (rank == bestRank && moved > bestTime)) {
                best = mc;
                bestRank = rank;
                bestState = state;
                bestTime = moved;
            }
        }
        return best == null ? null : new Player(best, bestState);
    }

    // The banner's snapshot of one session, reusing the previous artwork while the same track is on.
    private NowPlaying describe(Player player, NowPlaying previous) {
        if (player == null) return null;
        try {
            MediaController mc = player.controller;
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
            final boolean sameTrack = previous != null && track.equals(previous.track);
            if (!sameTrack) artLookups = 0;
            Bitmap art = sameTrack ? previous.art : null;
            // Retry missing artwork a bounded number of times; scale each cover only once for the current track.
            if (art == null && md != null && artLookups < MAX_ART_LOOKUPS) {
                artLookups++;
                Bitmap b = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                art = smallArt(b, artPx);
            }
            return new NowPlaying(title, sub, track, player.state == PlaybackState.STATE_PLAYING, art, mc);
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
            final NowPlaying atTap = latest;
            if (!n.sameBanner(atTap)) return;
            worker.execute(() -> {
                try {
                    final NowPlaying current = latest;
                    if (!atTap.sameBanner(current)
                        || !atTap.controller.getSessionToken().equals(current.controller.getSessionToken())) return;
                    if (playing) current.controller.getTransportControls().pause();
                    else current.controller.getTransportControls().play();
                } catch (RuntimeException e) {
                    // The player went away; the next poll shows nothing or the new state.
                }
            });
        });
        box.addView(mark, new FrameLayout.LayoutParams(side, side, android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL));
        return box;
    }

    // Check the opt-in silently. Never launch a settings screen or request access.
    private static boolean hasAccess(Context app, ComponentName listener) {
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            android.app.NotificationManager notifications = app.getSystemService(android.app.NotificationManager.class);
            return notifications != null && notifications.isNotificationListenerAccessGranted(listener);
        }
        String listeners = Settings.Secure.getString(app.getContentResolver(), "enabled_notification_listeners");
        if (listeners == null) return false;
        for (String entry : listeners.split(":")) {
            if (listener.equals(ComponentName.unflattenFromString(entry))) return true;
        }
        return false;
    }
}
