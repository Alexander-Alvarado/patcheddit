/*
 * Copyright 2026 wchill.
 *
 * See the included NOTICE file for GPLv3 section 7 terms.
 */

package app.morphe.extension.shared.requests;

import java.io.IOException;

/**
 * Throttles network exchanges seen by a patched OkHttp interceptor method.
 *
 * <p>R8 can merge several OkHttp interceptors into one class, so the patched method also runs for
 * interceptors that come before the exchange exists, and runs nested inside itself for one call.
 * Only the first exchange on a thread takes a slot, and each slot is released through the token
 * returned to the caller rather than a shared lookup table.
 */
public final class ExchangeThrottle {
    public static final ExchangeThrottle SHARED = new ExchangeThrottle(null);

    private final RedditNetworkThrottle limiter;
    private final ThreadLocal<RedditNetworkThrottle.Permit> held = new ThreadLocal<>();

    ExchangeThrottle(RedditNetworkThrottle limiter) {
        this.limiter = limiter;
    }

    /** Returns a token for {@link #finish}, or null when this call takes no slot. */
    public Object start(Object exchange, String host, RedditNetworkThrottle.Cancellation cancellation)
            throws IOException {
        if (exchange == null || held.get() != null) return null;
        RedditNetworkThrottle.Permit permit = limiter == null
                ? RedditNetworkThrottle.acquire(host, cancellation)
                : limiter.enter(host, cancellation);
        held.set(permit);
        return permit;
    }

    public void finish(Object token) {
        if (!(token instanceof RedditNetworkThrottle.Permit)) return;
        if (held.get() == token) held.remove();
        ((RedditNetworkThrottle.Permit) token).close();
    }
}
