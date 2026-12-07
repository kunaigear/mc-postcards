package io.github.kunaigear.postcards.render;

import io.github.kunaigear.postcards.Postcards;

import java.util.concurrent.atomic.LongAdder;

/**
 * Keeps the render thread from competing with the server thread for CPU.
 *
 * <p>The render thread works in short slices and sleeps in between so that it uses at most its share of a core.
 * A share above 1 lets {@link Parallel} split work across that many threads, rounded up, each throttled to its part
 * of the share. While the server is struggling (a slow or late tick in the last second) it pauses entirely, so a busy
 * server always wins. Sleeping also lowers the allocation rate, so garbage collections happen less often.
 *
 * <p>The share starts at {@code renderCpuShare}. With {@code adaptiveCpuShare} on, {@link #adapt} grows it while
 * the server keeps up and halves it whenever the server starts struggling. While nobody is online (and
 * {@code fullSpeedWhenEmpty} is on) it doesn't sleep at all and splits work across every core.
 */
public final class Throttle {
    private static final ThreadLocal<Throttle> CURRENT = new ThreadLocal<>();
    private static final long SLICE_NANOS = 4_000_000;       // work at most 4 ms at a time
    private static final long BUSY_BACKOFF_MS = 50;
    private static final long GROW_INTERVAL_NANOS = 1_000_000_000;
    private static final double GROW_STEP = 0.25;
    /**
     * The share only grows when the render threads worked at least this much of it. Shading has short serial gaps
     * between its passes, so it never uses all of it. Building and drawing use one thread, so during them the
     * share stops at about 1.3 instead of growing into one that only the shaders' threads would use, untested.
     */
    private static final double USED_TO_GROW = 0.75;

    /** The share {@link #adapt} has grown to, in cores; 0 while it's off. A render uses this or its own, whichever is larger. */
    private static volatile double grownShare;
    /** Time render threads worked (didn't sleep) since {@link #adapt} last looked. */
    private static final LongAdder WORKED = new LongAdder();
    private static long windowStart = System.nanoTime();
    private static boolean wasBusy;

    private final double cpuShare;
    /** How many threads split this render's share. */
    private final int parts;
    private long sliceStart = System.nanoTime();
    private long sleptNanos;
    private double peakShare;

    private Throttle(double cpuShare, int parts) {
        this.cpuShare = cpuShare;
        this.parts = parts;
    }

    static void begin(double cpuShare) {
        CURRENT.set(new Throttle(cpuShare, 1));
    }

    static void end() {
        CURRENT.remove();
    }

    /**
     * Called by the server thread at the end of every tick. While {@code enabled}, the share grows by a quarter core
     * after each second in which the server kept up and the render worked most of its share, up to every core but
     * one. Whenever the server starts struggling, it halves. It never drops below {@code floor}.
     */
    public static void adapt(boolean enabled, double floor) {
        long now = System.nanoTime();
        boolean busy = Postcards.serverBusy();
        boolean started = busy && !wasBusy;
        wasBusy = busy;
        if (!enabled) {
            grownShare = 0;
            return;
        }
        double ceiling = Math.max(floor, Runtime.getRuntime().availableProcessors() - 1);
        double share = Math.clamp(grownShare, floor, ceiling);
        if (busy) {
            if (started) share = Math.max(floor, share / 2);
            WORKED.reset();
            windowStart = now;
        } else if (now - windowStart >= GROW_INTERVAL_NANOS) {
            if (WORKED.sumThenReset() >= (now - windowStart) * share * USED_TO_GROW) share = Math.min(ceiling, share + GROW_STEP);
            windowStart = now;
        }
        grownShare = share;
    }

    /** The current render's share right now, in cores. */
    private double share() {
        return Math.max(cpuShare, grownShare);
    }

    /** How many threads the current render may use at once: its share in cores, rounded up, or every core at full speed. */
    static int workers() {
        Throttle t = CURRENT.get();
        if (t == null) return 1;
        int cores = Runtime.getRuntime().availableProcessors();
        if (Postcards.fullSpeed()) return cores;
        return Math.clamp((long) Math.ceil(t.share()), 1, cores);
    }

    /**
     * Runs {@code work} on this thread as one of {@code workers} threads sharing the render's CPU share. On the
     * render thread its sleep counts towards {@link #sleptMs}, so that stays close to the time the render spent waiting.
     */
    static void runAs(double cpuShare, int workers, Runnable work) {
        Throttle outer = CURRENT.get();
        Throttle part = new Throttle(cpuShare, workers);
        CURRENT.set(part);
        try {
            work.run();
        } finally {
            if (outer != null) {
                outer.sleptNanos += part.sleptNanos;
                outer.peakShare = Math.max(outer.peakShare, part.peakShare);
                CURRENT.set(outer);
            } else {
                CURRENT.remove();
            }
        }
    }

    /** After a parallel pass, which was throttled on its own: its time doesn't count towards this thread's slice. */
    static void restartSlice() {
        Throttle t = CURRENT.get();
        if (t != null) t.sliceStart = System.nanoTime();
    }

    /** The current render's own share, for {@link #runAs} on other threads. */
    static double cpuShare() {
        Throttle t = CURRENT.get();
        return t == null ? 1 : t.cpuShare;
    }

    /** Total time this thread's current render has spent sleeping, in ms. */
    static long sleptMs() {
        Throttle t = CURRENT.get();
        return t == null ? 0 : t.sleptNanos / 1_000_000;
    }

    /** The largest share this thread's current render was throttled to, in cores; 0 if it ran at full speed throughout. */
    static double peakShare() {
        Throttle t = CURRENT.get();
        return t == null ? 0 : t.peakShare;
    }

    /** Called often from the render thread (between chunk sections and between draw commands). No-op elsewhere. */
    public static void checkpoint() {
        Throttle t = CURRENT.get();
        if (t != null) t.check();
    }

    private void check() {
        if (Postcards.fullSpeed()) {
            // Without a sleep, nothing else here notices RenderQueue.shutdown()'s interrupt.
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Render cancelled");
            // Otherwise the first slice after a player joins would sleep off all the work done while empty.
            sliceStart = System.nanoTime();
            return;
        }
        long worked = System.nanoTime() - sliceStart;
        boolean busy = Postcards.serverBusy();
        if (worked < SLICE_NANOS && !busy) return;
        WORKED.add(worked);
        double total = share();
        peakShare = Math.max(peakShare, total);
        double mine = total / parts;
        long sleepMs = mine >= 1 ? 0 : (long) (worked * (1 - mine) / mine / 1_000_000);
        if (busy) sleepMs = Math.max(sleepMs, BUSY_BACKOFF_MS);
        if (sleepMs > 0) {
            long before = System.nanoTime();
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Render cancelled", e);
            }
            sleptNanos += System.nanoTime() - before;
        }
        sliceStart = System.nanoTime();
    }
}
