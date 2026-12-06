package io.github.kunaigear.postcards.render;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * Splits a shader pass's rows across the threads a render may use ({@link Throttle#workers}). Each row must only
 * write its own pixels and read what earlier passes wrote, so the picture is the same with any number of threads.
 */
final class Parallel {
    private static final AtomicInteger HELPER_COUNT = new AtomicInteger();
    /** Started as needed and kept, so the benchmark can count their CPU time. */
    private static final ExecutorService HELPERS = Executors.newFixedThreadPool(Math.max(1, Runtime.getRuntime().availableProcessors() - 1), r -> {
        Thread t = new Thread(r, "Postcards-Render-" + HELPER_COUNT.incrementAndGet());
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private Parallel() {}

    /**
     * Calls a worker for every row from 0 to {@code rows - 1}, in no particular order. {@code worker} is called once
     * per thread, so each thread gets its own scratch state.
     */
    static void rows(int rows, Supplier<IntConsumer> worker) {
        int n = Math.min(rows, Throttle.workers());
        if (n <= 1) {
            IntConsumer body = worker.get();
            for (int y = 0; y < rows; y++) {
                Throttle.checkpoint();
                body.accept(y);
            }
            return;
        }
        double share = Throttle.cpuShare();
        AtomicInteger next = new AtomicInteger();
        Runnable work = () -> Throttle.runAs(share, n, () -> {
            IntConsumer body = worker.get();
            for (int y; (y = next.getAndIncrement()) < rows; ) {
                Throttle.checkpoint();
                body.accept(y);
            }
        });
        List<Future<?>> helpers = new ArrayList<>(n - 1);
        try {
            for (int i = 1; i < n; i++) helpers.add(HELPERS.submit(work));
            work.run();
            for (Future<?> f : helpers) f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Render cancelled", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof Error r) throw r;
            throw new IllegalStateException(e.getCause());
        } finally {
            // After a failure, the other threads stop at their next row.
            next.set(rows);
            for (Future<?> f : helpers) f.cancel(true);
        }
    }
}
