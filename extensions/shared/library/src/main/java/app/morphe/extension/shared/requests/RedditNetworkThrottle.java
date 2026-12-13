/*
 * Copyright 2026 wchill.
 *
 * See the included NOTICE file for GPLv3 section 7 terms.
 */

package app.morphe.extension.shared.requests;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import android.util.Log;

import app.morphe.extension.vendored.RateLimiter;

public final class RedditNetworkThrottle {
    private static final int STARTS_PER_SECOND = 20;
    private static final int MAX_ACTIVE = 20;
    private static final long CANCEL_POLL_MILLIS = 50;
    private static final long STALL_REPORT_MILLIS = 10_000;
    private static final long STALL_REPORT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int STALL_REPORT_FRAMES = 16;
    private static final String TAG = "PatchedditThrottle";
    private static final RedditNetworkThrottle SHARED = new RedditNetworkThrottle();

    // Warm up for one request interval so idle time doesn't accumulate burst credits.
    private final RateLimiter starts = RateLimiter.create(
            STARTS_PER_SECOND, TimeUnit.SECONDS.toMillis(1) / STARTS_PER_SECOND, TimeUnit.MILLISECONDS);
    private final Semaphore slots = new Semaphore(MAX_ACTIVE, true);
    // Diagnostics only: who holds each slot, reported when a request has waited too long for one.
    private final Set<Permit> active = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastStallReport = new AtomicLong(System.nanoTime() - STALL_REPORT_INTERVAL_NANOS);
    private final long stallReportNanos;
    private final StallReporter reporter;

    RedditNetworkThrottle() {
        this(STALL_REPORT_MILLIS, report -> Log.w(TAG, report));
    }

    RedditNetworkThrottle(long stallReportMillis, StallReporter reporter) {
        this.stallReportNanos = TimeUnit.MILLISECONDS.toNanos(stallReportMillis);
        this.reporter = reporter;
    }

    @FunctionalInterface
    interface StallReporter {
        void report(String report);
    }

    @FunctionalInterface
    public interface Cancellation {
        boolean isCanceled();
    }

    public static Permit acquire(URI uri) throws IOException {
        return acquire(uri.getHost(), () -> false);
    }

    public static Permit acquire(String host, Cancellation cancellation) throws IOException {
        return SHARED.enter(host, cancellation);
    }

    Permit enter(String host, Cancellation cancellation) throws IOException {
        if (!RedditRouteResponseShim.isRedditHost(host)) return Permit.NONE;
        try {
            long waitStart = System.nanoTime();
            do {
                checkCanceled(cancellation);
                if (System.nanoTime() - waitStart >= stallReportNanos) reportStall(host, waitStart);
            } while (!slots.tryAcquire(CANCEL_POLL_MILLIS, TimeUnit.MILLISECONDS));

            boolean admitted = false;
            try {
                do {
                    checkCanceled(cancellation);
                } while (!starts.tryAcquire(1, CANCEL_POLL_MILLIS, TimeUnit.MILLISECONDS));
                checkCanceled(cancellation);
                Permit permit = new Permit(this, host);
                active.add(permit);
                admitted = true;
                return permit;
            } finally {
                if (!admitted) slots.release();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            InterruptedIOException failure = new InterruptedIOException("Interrupted waiting for Reddit");
            failure.initCause(exception);
            throw failure;
        }
    }

    private void reportStall(String host, long waitStart) {
        long now = System.nanoTime();
        long last = lastStallReport.get();
        if (now - last < STALL_REPORT_INTERVAL_NANOS || !lastStallReport.compareAndSet(last, now)) return;
        StringBuilder report = new StringBuilder()
                .append("A request to ").append(host).append(" has waited ")
                .append(TimeUnit.NANOSECONDS.toSeconds(now - waitStart)).append(" s for a slot; ")
                .append(MAX_ACTIVE - slots.availablePermits()).append(" of ").append(MAX_ACTIVE)
                .append(" slots are in use, ").append(active.size()).append(" tracked:");
        for (Permit permit : active) {
            Thread holder = permit.holder;
            report.append("\n- ").append(permit.host).append(", held ")
                    .append(TimeUnit.NANOSECONDS.toSeconds(now - permit.acquired)).append(" s by \"")
                    .append(holder.getName()).append("\" (").append(holder.getState()).append(")");
            StackTraceElement[] stack = holder.getStackTrace();
            for (int i = 0; i < Math.min(stack.length, STALL_REPORT_FRAMES); i++) {
                report.append("\n    at ").append(stack[i]);
            }
        }
        try {
            reporter.report(report.toString());
        } catch (RuntimeException ignored) {
            // Diagnostics must never break networking.
        }
    }

    private static void checkCanceled(Cancellation cancellation) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Interrupted waiting for Reddit");
        if (cancellation.isCanceled()) throw new IOException("Canceled");
    }

    public static final class Permit implements AutoCloseable {
        private static final Permit NONE = new Permit(null, null);
        private final RedditNetworkThrottle owner;
        private final String host;
        private final Thread holder = Thread.currentThread();
        private final long acquired = System.nanoTime();
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(RedditNetworkThrottle owner, String host) {
            this.owner = owner;
            this.host = host;
        }

        @Override public void close() {
            if (owner == null || !released.compareAndSet(false, true)) return;
            owner.active.remove(this);
            owner.slots.release();
        }
    }
}
