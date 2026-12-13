/*
 * Copyright 2026 wchill.
 *
 * See the included NOTICE file for GPLv3 section 7 terms.
 */

package app.morphe.extension.shared.requests;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class RedditNetworkThrottleTest {

    @Test
    public void reportsWhereEveryPermitHolderIsWhenAWaiterStalls() throws Exception {
        List<String> reports = new CopyOnWriteArrayList<>();
        RedditNetworkThrottle limiter = new RedditNetworkThrottle(100, reports::add);
        List<RedditNetworkThrottle.Permit> held = new ArrayList<>();
        for (int i = 0; i < 19; i++) held.add(limiter.enter("oauth.reddit.com", () -> false));

        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try (RedditNetworkThrottle.Permit ignored = limiter.enter("www.reddit.com", () -> false)) {
                holding.countDown();
                parkedHoldingAPermit(finish);
            } catch (IOException | InterruptedException ignored) {
            }
        }, "stuck-holder");
        holder.start();
        assertTrue(holding.await(5, TimeUnit.SECONDS));

        AtomicBoolean canceled = new AtomicBoolean();
        Thread waiter = new Thread(() -> assertThrows(IOException.class,
                () -> limiter.enter("oauth.reddit.com", canceled::get)), "waiter");
        waiter.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (reports.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);
        canceled.set(true);
        waiter.join(5000);
        finish.countDown();
        holder.join(5000);
        held.forEach(RedditNetworkThrottle.Permit::close);

        assertEquals(1, reports.size());
        String report = reports.get(0);
        assertTrue(report, report.contains("20 of 20"));
        assertTrue(report, report.contains("www.reddit.com"));
        assertTrue(report, report.contains("stuck-holder"));
        assertTrue(report, report.contains("parkedHoldingAPermit"));
    }

    private static void parkedHoldingAPermit(CountDownLatch finish) throws InterruptedException {
        finish.await();
    }
}
