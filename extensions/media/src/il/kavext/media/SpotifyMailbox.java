package il.kavext.media;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Two bounded slots, with at most one scheduled drain outstanding. */
final class SpotifyMailbox<T extends SpotifyMailbox.Timed> {
    interface Timed { long sent(); }
    interface Scheduler { void schedule(Runnable job); }
    interface Consumer<T> { void accept(T metadata, T playback); }

    private final AtomicReference<T> metadata = new AtomicReference<>(), playback = new AtomicReference<>();
    private final AtomicBoolean pending = new AtomicBoolean();
    private final Scheduler scheduler;
    private final Consumer<T> consumer;

    SpotifyMailbox(Scheduler scheduler, Consumer<T> consumer) {
        this.scheduler = scheduler;
        this.consumer = consumer;
    }

    void offer(boolean isMetadata, T next) {
        AtomicReference<T> slot = isMetadata ? metadata : playback;
        slot.accumulateAndGet(next, (old, fresh) -> old == null || old.sent() < fresh.sent() ? fresh : old);
        if (pending.compareAndSet(false, true)) scheduler.schedule(this::drain);
    }

    void clear() {
        metadata.set(null);
        playback.set(null);
    }

    private void drain() {
        pending.set(false);
        consumer.accept(metadata.getAndSet(null), playback.getAndSet(null));
    }
}
