package il.kavext.media;

/** Worker-owned, display-only model. Input is untrusted and never used for actions or requests. */
final class SpotifyBroadcastState {
    static final int MAX_TEXT = 160;
    static final long MAX_EVENT_AGE_MS = 15_000;
    static final long MAX_CLOCK_SKEW_MS = 2_000;
    static final long TRACK_TTL_MS = 15 * 60_000;
    static final long STATE_TTL_MS = 10 * 60_000;
    static final long PAUSED_TTL_MS = 2 * 60_000;

    enum Playback { UNKNOWN, PLAYING, PAUSED }

    static final class Snapshot {
        final String title, artist;
        final Playback playback;
        Snapshot(String title, String artist, Playback playback) {
            this.title = title;
            this.artist = artist;
            this.playback = playback;
        }
    }

    private String title = "", artist = "";
    private long trackSent = Long.MIN_VALUE, stateSent = Long.MIN_VALUE;
    private long trackAt = -1, stateAt = -1;
    private Playback playback = Playback.UNKNOWN;

    boolean metadata(String title, String artist, boolean initialSticky, long sent, long wall, long elapsed) {
        if (!usable(initialSticky, sent, wall, elapsed) || sent <= trackSent) return false;
        this.title = clean(title);
        this.artist = clean(artist);
        trackSent = sent;
        trackAt = elapsed;
        return true;
    }

    boolean playback(boolean playing, boolean initialSticky, long sent, long wall, long elapsed) {
        if (!usable(initialSticky, sent, wall, elapsed) || sent <= stateSent) return false;
        playback = playing ? Playback.PLAYING : Playback.PAUSED;
        stateSent = sent;
        stateAt = elapsed;
        return true;
    }

    Snapshot snapshot(long elapsed) {
        if (!fresh(trackAt, elapsed, TRACK_TTL_MS) || title.isEmpty()) return null;
        if (playback == Playback.PAUSED && stateSent >= trackSent && !fresh(stateAt, elapsed, PAUSED_TTL_MS)) return null;
        Playback state = fresh(stateAt, elapsed, STATE_TTL_MS) ? playback : Playback.UNKNOWN;
        // A new track without a corresponding state does not inherit a prior track's paused state.
        if (state == Playback.PAUSED && stateSent < trackSent) state = Playback.UNKNOWN;
        return new Snapshot(title, artist, state);
    }

    void clear() {
        title = artist = "";
        trackSent = stateSent = Long.MIN_VALUE;
        trackAt = stateAt = -1;
        playback = Playback.UNKNOWN;
    }

    // Only schedule transitions with visible effects. No recurring timer for the Spotify-only path.
    long untilNextExpiry(long elapsed) {
        if (!fresh(trackAt, elapsed, TRACK_TTL_MS) || title.isEmpty()) return 0;
        long trackLeft = TRACK_TTL_MS - (elapsed - trackAt);
        if (playback == Playback.PAUSED && stateSent >= trackSent) {
            long pauseLeft = PAUSED_TTL_MS - (elapsed - stateAt);
            return pauseLeft <= 0 ? 0 : Math.min(trackLeft, pauseLeft);
        }
        if (playback == Playback.PLAYING && fresh(stateAt, elapsed, STATE_TTL_MS)) {
            return Math.min(trackLeft, STATE_TTL_MS - (elapsed - stateAt));
        }
        return trackLeft;
    }

    private static boolean usable(boolean initialSticky, long sent, long wall, long elapsed) {
        // Ignore cached startup data. The user may need to switch tracks to see the first card.
        return !initialSticky && wall > MAX_EVENT_AGE_MS && elapsed >= 0 && sent > 0
            && sent >= wall - MAX_EVENT_AGE_MS && sent - wall <= MAX_CLOCK_SKEW_MS;
    }

    private static boolean fresh(long received, long now, long ttl) {
        return received >= 0 && now >= received && now - received < ttl;
    }

    private static String clean(String raw) {
        if (raw == null) return "";
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_TEXT));
        // Bound both inspected input and displayed output; ignore layout controls, invalid UTF-16 and newlines.
        final int limit = Math.min(raw.length(), 4 * MAX_TEXT);
        for (int i = 0; i < limit && out.length() < MAX_TEXT;) {
            int cp = raw.codePointAt(i);
            int width = Character.charCount(cp);
            i += width;
            if (i > limit || out.length() + width > MAX_TEXT) break;
            int type = Character.getType(cp);
            if (type == Character.FORMAT || type == Character.SURROGATE) continue;
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') out.append(' ');
            } else if (!Character.isISOControl(cp)) {
                out.appendCodePoint(cp);
            }
        }
        return out.toString().trim();
    }
}
