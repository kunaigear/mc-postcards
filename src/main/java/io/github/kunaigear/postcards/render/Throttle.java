package io.github.kunaigear.postcards.render;

import io.github.kunaigear.postcards.Postcards;

/**
 * Keeps the render thread from competing with the server thread for CPU.
 *
 * <p>The render thread works in short slices and sleeps in between so that it uses at most
 * {@code cpuShare} of a core. A share above 1 lets {@link Parallel} split work across that many threads, rounded up,
 * each throttled to its part of the share. While the server is struggling (a slow or late tick in the last second)
 * it pauses entirely, so a busy server always wins. Sleeping also lowers the allocation rate, so garbage collections happen less often.
 * While nobody is online (and {@code fullSpeedWhenEmpty} is on) it doesn't sleep at all and splits work across every core.
 */
public final class Throttle {
    private static final ThreadLocal<Throttle> CURRENT = new ThreadLocal<>();
    private static final long SLICE_NANOS = 4_000_000;       // work at most 4 ms at a time
    private static final long BUSY_BACKOFF_MS = 50;

    private final double cpuShare;
    private long sliceStart = System.nanoTime();
    private long sleptNanos;

    private Throttle(double cpuShare) {
        this.cpuShare = cpuShare;
    }

    static void begin(double cpuShare) {
        CURRENT.set(new Throttle(cpuShare));
    }

    static void end() {
        CURRENT.remove();
    }

    /** How many threads the current render may use at once: its share in cores, rounded up, or every core at full speed. */
    static int workers() {
        Throttle t = CURRENT.get();
        if (t == null) return 1;
        int cores = Runtime.getRuntime().availableProcessors();
        if (Postcards.fullSpeed()) return cores;
        return Math.clamp((long) Math.ceil(t.cpuShare), 1, cores);
    }

    /**
     * Runs {@code work} on this thread as one of {@code workers} threads sharing the render's CPU share. On the
     * render thread its sleep counts towards {@link #sleptMs}, so that stays close to the time the render spent waiting.
     */
    static void runAs(double cpuShare, int workers, Runnable work) {
        Throttle outer = CURRENT.get();
        Throttle part = new Throttle(cpuShare / workers);
        CURRENT.set(part);
        try {
            work.run();
        } finally {
            if (outer != null) {
                outer.sleptNanos += part.sleptNanos;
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

    /** The current render's share, for {@link #runAs} on other threads. */
    static double cpuShare() {
        Throttle t = CURRENT.get();
        return t == null ? 1 : t.cpuShare;
    }

    /** Total time this thread's current render has spent sleeping, in ms. */
    static long sleptMs() {
        Throttle t = CURRENT.get();
        return t == null ? 0 : t.sleptNanos / 1_000_000;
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
        long sleepMs = cpuShare >= 1 ? 0 : (long) (worked * (1 - cpuShare) / cpuShare / 1_000_000);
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
