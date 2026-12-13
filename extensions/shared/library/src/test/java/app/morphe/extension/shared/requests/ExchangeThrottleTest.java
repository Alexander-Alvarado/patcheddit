/*
 * Copyright 2026 wchill.
 *
 * See the included NOTICE file for GPLv3 section 7 terms.
 */

package app.morphe.extension.shared.requests;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class ExchangeThrottleTest {

    @Test(timeout = 30_000)
    public void passesThroughInterceptorsThatRunBeforeAnExchangeExists() throws Exception {
        RedditNetworkThrottle limiter = new RedditNetworkThrottle();
        ExchangeThrottle throttle = new ExchangeThrottle(limiter);

        // A merged interceptor class runs the same wrapper before the connection exists.
        for (int i = 0; i < 40; i++) assertNull(throttle.start(null, "oauth.reddit.com", () -> false));

        List<RedditNetworkThrottle.Permit> all = new ArrayList<>();
        for (int i = 0; i < 20; i++) all.add(limiter.enter("oauth.reddit.com", () -> false));
        all.forEach(RedditNetworkThrottle.Permit::close);
    }

    @Test(timeout = 30_000)
    public void takesOneSlotPerThreadWhenTheWrapperRunsNestedForTheSameCall() throws Exception {
        RedditNetworkThrottle limiter = new RedditNetworkThrottle();
        ExchangeThrottle throttle = new ExchangeThrottle(limiter);
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                calls.add(pool.submit(() -> {
                    Object outer = throttle.start(new Object(), "oauth.reddit.com", () -> false);
                    Object inner = throttle.start(new Object(), "oauth.reddit.com", () -> false);
                    assertNotNull(outer);
                    assertNull(inner);
                    throttle.finish(inner);
                    throttle.finish(outer);
                    return null;
                }));
            }
            // With nested acquisition, 20 outer permits would leave every inner call waiting forever.
            for (Future<?> call : calls) call.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        List<RedditNetworkThrottle.Permit> all = new ArrayList<>();
        for (int i = 0; i < 20; i++) all.add(limiter.enter("oauth.reddit.com", () -> false));
        all.forEach(RedditNetworkThrottle.Permit::close);
    }

    @Test(timeout = 30_000)
    public void releasesEachExchangeThroughItsOwnToken() throws Exception {
        RedditNetworkThrottle limiter = new RedditNetworkThrottle();
        ExchangeThrottle throttle = new ExchangeThrottle(limiter);
        ExecutorService pool = Executors.newFixedThreadPool(40);
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                calls.add(pool.submit(() -> {
                    Object token = throttle.start(new Object(), "oauth.reddit.com", () -> false);
                    throttle.finish(token);
                    return null;
                }));
            }
            for (Future<?> call : calls) call.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // Nothing leaked: all 20 slots are free again.
        List<RedditNetworkThrottle.Permit> all = new ArrayList<>();
        ExecutorService probe = Executors.newSingleThreadExecutor();
        try {
            probe.submit(() -> {
                for (int i = 0; i < 20; i++) all.add(limiter.enter("oauth.reddit.com", () -> false));
                return null;
            }).get(5, TimeUnit.SECONDS);
        } finally {
            probe.shutdownNow();
        }
        all.forEach(RedditNetworkThrottle.Permit::close);
    }
}
