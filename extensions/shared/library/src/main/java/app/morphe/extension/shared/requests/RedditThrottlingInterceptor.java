/*
 * Copyright 2026 wchill.
 *
 * See the included NOTICE file for GPLv3 section 7 terms.
 */

package app.morphe.extension.shared.requests;

import java.io.IOException;

import okhttp3.Interceptor;
import okhttp3.Response;

/**
 * Paces Reddit requests. The permit covers sending the request and waiting for the response
 * headers only: tying it to the body would lose the slot forever whenever an app drops a response
 * without closing it, and would let a thread hold one slot while waiting for another.
 */
public final class RedditThrottlingInterceptor implements Interceptor {
    private final RedditNetworkThrottle limiter;

    public RedditThrottlingInterceptor() {
        this(null);
    }

    RedditThrottlingInterceptor(RedditNetworkThrottle limiter) {
        this.limiter = limiter;
    }

    @Override public Response intercept(Chain chain) throws IOException {
        String host = chain.request().url().host();
        if (!RedditRouteResponseShim.isRedditHost(host)) return chain.proceed(chain.request());

        try (RedditNetworkThrottle.Permit ignored = limiter == null
                ? RedditNetworkThrottle.acquire(host, chain.call()::isCanceled)
                : limiter.enter(host, chain.call()::isCanceled)) {
            return chain.proceed(chain.request());
        }
    }
}
