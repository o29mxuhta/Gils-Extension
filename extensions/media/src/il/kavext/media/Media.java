package il.kavext.media;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.provider.Settings;
import android.database.ContentObserver;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// Shows what is playing in navigation, under the row of step dots, over the map. Any app with a media session is
// picked up, not a fixed list: the name shown is the app's own name, or a readable form of its package when Android
// hides the app from Kav. When several sessions exist, a playing one wins over a paused one.
// Reads the phone's media sessions through Kav dev's notification-listener service (MediaListener, in the fork):
// Android only lets an app with notification access list other apps' sessions. Without that access, Spotify
// can opt in to sending local display-only events. Otherwise there is no banner.
// Only the already-granted media-session mode scans. Spotify-only mode processes bounded display events;
// frequent events cannot trigger session scans. Publish only visible changes to the map UI thread.
public class Media implements KavExtension {
    private static final String LISTENER = "uk.noammm.kav.MediaListener";
    private static final String SPOTIFY_METADATA = "com.spotify.music.metadatachanged";
    private static final String SPOTIFY_PLAYBACK = "com.spotify.music.playbackstatechanged";
    private static final String LISTENER_SETTING = "enabled_notification_listeners";
    private static final int POLL_SECONDS = 2;
    private static final int SPOTIFY_COALESCE_MS = 500;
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
        final String status;
        final MediaController controller;

        NowPlaying(String title, String sub, String track, boolean playing, Bitmap art,
                MediaController controller) {
            this(title, sub, track, playing, art, controller, "");
        }

        NowPlaying(String title, String sub, String track, boolean playing, Bitmap art,
                MediaController controller, String status) {
            this.status = status;
            this.title = title;
            this.sub = sub;
            this.track = track;
            this.playing = playing;
            this.art = art;
            this.controller = controller;
        }

        boolean sameBanner(NowPlaying other) {
            return other != null && title.equals(other.title) && sub.equals(other.sub)
                && playing == other.playing && art == other.art && status.equals(other.status)
                && (controller == null) == (other.controller == null);
        }
    }

    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "Kav media");
        t.setDaemon(true);
        return t;
    });
    { worker.setRemoveOnCancelPolicy(true); }
    private volatile NowPlaying latest;
    private volatile boolean accessGranted;
    private ScheduledFuture<?> sessionScan, spotifyExpiry;
    private final AtomicBoolean accessCheckPending = new AtomicBoolean();
    private boolean receiverRegistered;
    private final ContentObserver accessObserver = new ContentObserver(null) {
        @Override public void onChange(boolean selfChange) {
            if (accessCheckPending.compareAndSet(false, true)) worker.execute(() -> {
                accessCheckPending.set(false);
                updateAccess();
            });
        }
    };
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
    private boolean localeHe;
    private final SpotifyBroadcastState spotify = new SpotifyBroadcastState();
    private static final class Signal implements SpotifyMailbox.Timed {
        final String title, artist;
        final long wall, elapsed, sent;
        final boolean playing;

        Signal(String title, String artist, boolean playing, long wall, long elapsed, long sent) {
            this.title = title;
            this.artist = artist;
            this.playing = playing;
            this.wall = wall;
            this.elapsed = elapsed;
            this.sent = sent;
        }
        @Override public long sent() { return sent; }
    }
    private final SpotifyMailbox<Signal> spotifyMailbox = new SpotifyMailbox<>(
        job -> worker.schedule(job, SPOTIFY_COALESCE_MS, TimeUnit.MILLISECONDS), this::acceptSpotify);

    private void acceptSpotify(Signal metadata, Signal state) {
        if (accessGranted) return;
        boolean changed = false;
        if (metadata != null) changed |= spotify.metadata(metadata.title, metadata.artist, false,
            metadata.sent, metadata.wall, metadata.elapsed);
        if (state != null) changed |= spotify.playback(state.playing, false, state.sent, state.wall, state.elapsed);
        if (changed) refreshSpotify();
    }

    private final BroadcastReceiver spotifyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (accessGranted || intent == null || isInitialStickyBroadcast()) return;
            try {
                String action = intent.getAction();
                long wall = System.currentTimeMillis(), sent = intent.getLongExtra("timeSent", -1);
                if (sent <= 0 || sent < wall - SpotifyBroadcastState.MAX_EVENT_AGE_MS
                        || sent - wall > SpotifyBroadcastState.MAX_CLOCK_SKEW_MS) return;
                long elapsed = SystemClock.elapsedRealtime();
                if (SPOTIFY_METADATA.equals(action)) {
                    spotifyMailbox.offer(true, new Signal(bounded(intent.getStringExtra("track")),
                        bounded(intent.getStringExtra("artist")), false, wall, elapsed, sent));
                } else if (SPOTIFY_PLAYBACK.equals(action)) {
                    android.os.Bundle extras = intent.getExtras();
                    Object value = extras == null ? null : extras.get("playing");
                    if (!(value instanceof Boolean)) return;
                    spotifyMailbox.offer(false, new Signal(null, null, (Boolean) value, wall, elapsed, sent));
                }
            } catch (RuntimeException ignored) {
                // Exported broadcast data is untrusted. Never use it for actions, controls, storage or network.
            }
        }
    };

    private static String bounded(String value) {
        if (value == null || value.length() <= SpotifyBroadcastState.MAX_TEXT * 4) return value;
        return value.substring(0, SpotifyBroadcastState.MAX_TEXT * 4);
    }

    private void subscribeSpotify() {
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter(SPOTIFY_METADATA);
        filter.addAction(SPOTIFY_PLAYBACK);
        try {
            // These cross-app events need an exported runtime receiver on newer Android. Kav's extension API has
            // no stop callback. Like the existing scan worker, the receiver lasts until Kav's process closes.
            if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(spotifyReceiver, filter, Context.RECEIVER_EXPORTED);
            else app.registerReceiver(spotifyReceiver, filter);
            receiverRegistered = true;
        } catch (RuntimeException ignored) {
            // Device/runtime may reject registration. The existing permission-on path is unaffected.
        }
    }

    private void unsubscribeSpotify() {
        if (!receiverRegistered) return;
        receiverRegistered = false;
        try { app.unregisterReceiver(spotifyReceiver); }
        catch (RuntimeException ignored) { /* Receiver already unavailable. */ }
    }

    private void refreshSpotify() {
        publish(spotifyBanner());
        if (spotifyExpiry != null) spotifyExpiry.cancel(false);
        spotifyExpiry = null;
        long expiresIn = spotify.untilNextExpiry(SystemClock.elapsedRealtime());
        if (expiresIn > 0) spotifyExpiry = worker.schedule(this::refreshSpotify, expiresIn, TimeUnit.MILLISECONDS);
    }

    private void observeAccess() {
        try {
            app.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(LISTENER_SETTING), false, accessObserver);
        } catch (RuntimeException ignored) {
            // Restarting Kav re-checks the grant even if the device refuses this observer.
        }
        updateAccess();
    }

    private void updateAccess() {
        boolean grant = false;
        try { grant = hasAccess(app, listenerComponent); }
        catch (RuntimeException ignored) { /* Missing or unavailable access. */ }
        accessGranted = grant;
        if (grant) {
            unsubscribeSpotify();
            spotifyMailbox.clear();
            spotify.clear();
            if (spotifyExpiry != null) spotifyExpiry.cancel(false);
            spotifyExpiry = null;
            if (sessionScan == null) {
                publish(null);
                sessionScan = worker.scheduleWithFixedDelay(this::refreshSessions, 0, POLL_SECONDS, TimeUnit.SECONDS);
            }
        } else {
            if (sessionScan != null) {
                sessionScan.cancel(false);
                sessionScan = null;
                publish(null);
            }
            subscribeSpotify();
        }
    }

    private NowPlaying spotifyBanner() {
        SpotifyBroadcastState.Snapshot now = spotify.snapshot(SystemClock.elapsedRealtime());
        if (now == null) return null;
        String status = "Spotify";
        if (now.playback == SpotifyBroadcastState.Playback.PLAYING) status += localeHe ? " · מתנגן" : " · Playing";
        if (now.playback == SpotifyBroadcastState.Playback.PAUSED) status += localeHe ? " · מושהה" : " · Paused";
        return new NowPlaying(now.title, now.artist, "", false, null, null, status);
    }

    @Override public void start(final Kav kav) {
        this.kav = kav;
        this.localeHe = "he".equals(kav.locale());
        kav.settingsScreen((c, ignored) -> setup(c));
        this.app = kav.context();
        this.ui = new Handler(Looper.getMainLooper());
        this.artPx = Math.max(1, Math.round(48 * app.getResources().getDisplayMetrics().density));
        this.banner = (c, about) -> {
            final NowPlaying now = shown;
            return now == null ? null : now.controller == null ? spotifyView(c, now) : kav.ui().card(c, view(c, now));
        };
        kav.part("nav.banner", "replace", banner);
        manager = (MediaSessionManager) app.getSystemService(Context.MEDIA_SESSION_SERVICE);
        listenerComponent = new ComponentName(app.getPackageName(), LISTENER);
        worker.execute(this::observeAccess);
    }

    private void refreshSessions() {
        NowPlaying next = null;
        try {
            if (manager != null) next = describe(pick(manager.getActiveSessions(listenerComponent)), latest);
        } catch (RuntimeException e) {
            // Access may have changed, or Android did not return a usable session list.
            updateAccess();
            if (!accessGranted) return;
        }
        publish(next);
    }

    private void publish(NowPlaying next) {
        final NowPlaying previous = latest;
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
            // A player can report an active state with no metadata at all: show the app's name.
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

    // Match the title's first strong character; use the artist, then Kav's locale for neutral text.
    static boolean bannerRtl(String title, String artist, boolean localeHe) {
        int dir = strongDirection(title);
        if (dir == 0) dir = strongDirection(artist);
        return dir == 0 ? localeHe : dir > 0;
    }

    private static int strongDirection(String text) {
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            switch (Character.getDirectionality(cp)) {
                case Character.DIRECTIONALITY_LEFT_TO_RIGHT: return -1;
                case Character.DIRECTIONALITY_RIGHT_TO_LEFT:
                case Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC: return 1;
                default: break;
            }
        }
        return 0;
    }

    private View view(Context c, NowPlaying n) {
        float d = c.getResources().getDisplayMetrics().density;
        boolean rtl = bannerRtl(n.title, n.sub, localeHe);
        int side = dp(c, 48);
        int gap = dp(c, 10);
        // The art sits at the start edge (a Hebrew banner is the mirror), and the song's text snaps to the same
        // side: right for Hebrew, left for English. No controls: the card is display-only.
        FrameLayout box = new FrameLayout(c);
        box.setLayoutDirection(rtl ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        box.setMinimumHeight(side + 2 * gap);
        // Kav's card wraps its view, and a card in a right-to-left screen puts a narrow view at the right: take the whole
        // width, so the art sits at the box's own edge.
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.setMinimumWidth(c.getResources().getDisplayMetrics().widthPixels - (int) (80 * d));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(rtl ? android.view.Gravity.RIGHT : android.view.Gravity.LEFT);
        TextView title = new TextView(c);
        title.setText(n.title);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setGravity(rtl ? android.view.Gravity.RIGHT : android.view.Gravity.LEFT);
        title.setTextColor(0xFFFFFFFF);
        title.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        TextView sub = new TextView(c);
        sub.setText(n.sub);
        sub.setTextSize(13);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sub.setGravity(rtl ? android.view.Gravity.RIGHT : android.view.Gravity.LEFT);
        sub.setTextColor(0xFFB0B0B8);
        sub.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        col.addView(title, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(sub, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        cp.setMarginStart(side + gap);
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
        } else {
            box.addView(musicNote(c), new FrameLayout.LayoutParams(side, side,
                android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL));
        }

        return box;
    }

    private static TextView line(Context c, String text, int sp, int color, boolean centered) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        t.setGravity(centered ? android.view.Gravity.CENTER : android.view.Gravity.START);
        return t;
    }

    private static void addLine(Context c, LinearLayout col, String text, int sp, int color, int topDp,
            boolean centered, boolean single) {
        TextView t = line(c, text, sp, color, centered);
        if (single) {
            t.setSingleLine(true);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(c, topDp);
        col.addView(t, p);
    }

    private static int dp(Context c, int size) {
        return Math.round(size * c.getResources().getDisplayMetrics().density);
    }

    // Local black-and-white fallback when no cover bitmap is available. It is decorative, not a control.
    private static View musicNote(final Context c) {
        final float d = c.getResources().getDisplayMetrics().density;
        View note = new View(c) {
            private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Path flag = new android.graphics.Path();

            @Override protected void onDraw(android.graphics.Canvas cv) {
                p.setColor(0xFFFFFFFF);
                float s = getHeight() / 48f;
                float headW = 12 * s, headH = 9 * s, headCx = 19 * s, headCy = 35 * s;
                float stemL = headCx + headW / 2 - 2 * s, stemT = 9 * s;
                cv.drawOval(headCx - headW / 2, headCy - headH / 2, headCx + headW / 2, headCy + headH / 2, p);
                cv.drawRect(stemL, stemT, stemL + 2.6f * s, headCy, p);
                flag.rewind();
                flag.moveTo(stemL + 2.6f * s, stemT);
                flag.cubicTo(stemL + 12 * s, stemT + 3 * s, stemL + 12 * s, stemT + 10 * s, stemL + 7 * s, stemT + 17 * s);
                flag.cubicTo(stemL + 10 * s, stemT + 10 * s, stemL + 9 * s, stemT + 5 * s, stemL + 2.6f * s, stemT + 5 * s);
                flag.close();
                cv.drawPath(flag, p);
            }
        };
        android.graphics.drawable.GradientDrawable tile = new android.graphics.drawable.GradientDrawable();
        tile.setColor(0xFF191919);
        tile.setCornerRadius(10 * d);
        tile.setStroke(Math.max(1, Math.round(d)), 0xFF343434);
        note.setBackground(tile);
        note.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return note;
    }

    private View spotifyView(Context c, NowPlaying n) {
        int ink = 0xFFF1F1F1, subtle = 0xFFC5C5CE;
        int side = dp(c, 48), gap = dp(c, 10);
        boolean rtl = bannerRtl(n.title, n.sub, localeHe);
        FrameLayout box = new FrameLayout(c);
        darkCard(c, box);
        box.setPadding(dp(c, 12), dp(c, 9), dp(c, 12), dp(c, 9));
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));
        box.setMinimumWidth(Math.max(1, c.getResources().getDisplayMetrics().widthPixels - dp(c, 80)));
        box.setMinimumHeight(side + dp(c, 18));
        // The text snaps to the side matching the song's language: right for Hebrew, left for English.
        // The note sits at the same edge, as artwork does when the player itself supplies it.
        box.setLayoutDirection(rtl ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        box.addView(musicNote(c), new FrameLayout.LayoutParams(side, side,
            android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL));
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        cp.setMarginStart(side + gap);
        box.addView(col, cp);
        addLine(c, col, n.title, 16, ink, 0, false, true);
        if (!n.sub.isEmpty()) addLine(c, col, n.sub, 13, subtle, 1, false, true);
        addLine(c, col, n.status, 12, subtle, 2, false, true);
        return box;
    }

    private static void darkCard(Context c, View view) {
        android.graphics.drawable.GradientDrawable card = new android.graphics.drawable.GradientDrawable();
        card.setColor(0xFF141416);
        card.setCornerRadius(dp(c, 18));
        card.setStroke(dp(c, 1), 0xFF343439);
        view.setBackground(card);
    }

    private View setup(Context c) {
        boolean he = "he".equals(kav.locale());
        int ink = 0xFFF1F1F1, subtle = 0xFFC5C5CE;
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutDirection(he ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        darkCard(c, col);
        col.setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14));
        TextView heading = line(c, he ? "הצגת ניגון מ־Spotify" : "Spotify playback", 17, ink, false);
        heading.setTypeface(heading.getTypeface(), android.graphics.Typeface.BOLD);
        col.addView(heading);
        addLine(c, col, he ? "כדי שהכרטיס יראה מה מתנגן בלי גישה להתראות, הפעל שידור ב־Spotify:"
            : "To show what is playing without notification access, turn on broadcasting in Spotify:", 14, ink, 9, false, false);
        addLine(c, col, he ? "1. פתח את Spotify" : "1. Open Spotify", 14, ink, 6, false, false);
        addLine(c, col, he ? "2. הקש על תמונת הפרופיל" : "2. Tap your profile picture", 14, ink, 3, false, false);
        addLine(c, col, he ? "3. היכנס ל־Settings and privacy (הגדרות ופרטיות)" : "3. Tap Settings and privacy", 14, ink, 3, false, false);
        addLine(c, col, he ? "4. גלול והפעל את Device Broadcast Status"
            : "4. Scroll down and turn on Device Broadcast Status", 14, ink, 3, false, false);
        LinearLayout callout = new LinearLayout(c);
        callout.setOrientation(LinearLayout.VERTICAL);
        callout.setPadding(dp(c, 12), dp(c, 9), dp(c, 12), dp(c, 9));
        android.graphics.drawable.GradientDrawable highlight = new android.graphics.drawable.GradientDrawable();
        highlight.setColor(0xFF263447);
        highlight.setCornerRadius(dp(c, 10));
        highlight.setStroke(dp(c, 1), 0xFF8FB9EF);
        callout.setBackground(highlight);
        TextView tip = line(c, he ? "הפס לא מופיע?" : "No banner?", 16, 0xFFFFFFFF, false);
        tip.setTypeface(tip.getTypeface(), android.graphics.Typeface.BOLD);
        callout.addView(tip);
        addLine(c, callout, he ? "אם כבר מתנגן שיר, נסה להחליף שיר ב־Spotify ולחזור לניווט, או חכה לשיר הבא."
            : "If a song is already playing, try switching songs in Spotify and returning to navigation, or wait for the next song.", 14, 0xFFFFFFFF, 4, false, false);
        LinearLayout.LayoutParams tipParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT);
        tipParams.topMargin = dp(c, 12);
        col.addView(callout, tipParams);
        View rule = new View(c);
        rule.setBackgroundColor(0xFF363636);
        LinearLayout.LayoutParams divider = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1));
        divider.topMargin = dp(c, 10);
        col.addView(rule, divider);
        addLine(c, col, he ? "המתג משתף את פרטי הניגון עם אפליקציות במכשיר. ייתכן שהמתג לא יופיע בגרסת Spotify המותקנת אצלך."
            : "The switch shares playback details with apps on this device. It may not appear in your version of Spotify.", 14, subtle, 13, false, false);
        addLine(c, col, he ? "בניווט יופיעו השיר, האמן ומצב הניגון. במקום עטיפה יופיע תו מוזיקה."
            : "Navigation shows the song, artist and playback state, with a music note instead of cover art.", 14, subtle, 4, false, false);
        return col;
    }

    // Check the opt-in silently. Never launch a settings screen or request access.
    private static boolean hasAccess(Context app, ComponentName listener) {
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            android.app.NotificationManager notifications = app.getSystemService(android.app.NotificationManager.class);
            return notifications != null && notifications.isNotificationListenerAccessGranted(listener);
        }
        String listeners = Settings.Secure.getString(app.getContentResolver(), LISTENER_SETTING);
        if (listeners == null) return false;
        for (String entry : listeners.split(":")) {
            if (listener.equals(ComponentName.unflattenFromString(entry))) return true;
        }
        return false;
    }
}
