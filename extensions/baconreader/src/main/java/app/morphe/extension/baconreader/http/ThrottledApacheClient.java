/*
 * Copyright 2026 wchill.
 *
 * See the included NOTICE file for GPLv3 section 7 terms.
 */

package app.morphe.extension.baconreader.http;

import java.io.IOException;
import java.net.URI;

import app.morphe.extension.shared.requests.RedditNetworkThrottle;
import app.morphe.extension.shared.requests.RedditRouteResponseShim;
import org.apache.http.HttpClientConnection;
import org.apache.http.HttpException;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponse;
import org.apache.http.conn.ClientConnectionManager;
import org.apache.http.impl.client.DefaultHttpClient;
import org.apache.http.params.HttpParams;
import org.apache.http.protocol.ExecutionContext;
import org.apache.http.protocol.HttpContext;
import org.apache.http.protocol.HttpRequestExecutor;

@SuppressWarnings("deprecation")
public final class ThrottledApacheClient extends DefaultHttpClient {
    public ThrottledApacheClient(ClientConnectionManager manager, HttpParams params) {
        super(manager, params);
    }

    @Override protected HttpRequestExecutor createRequestExecutor() {
        return new HttpRequestExecutor() {
            @Override public HttpResponse execute(HttpRequest request, HttpClientConnection connection,
                                                  HttpContext context) throws IOException, HttpException {
                Object target = context.getAttribute(ExecutionContext.HTTP_TARGET_HOST);
                String host = target instanceof HttpHost ? ((HttpHost) target).getHostName()
                        : URI.create(request.getRequestLine().getUri()).getHost();
                if (!RedditRouteResponseShim.isRedditHost(host)) return super.execute(request, connection, context);

                // Release once the response head arrives: tying the permit to the entity would lose it
                // forever whenever a caller drops a response without consuming it.
                try (RedditNetworkThrottle.Permit ignored =
                             RedditNetworkThrottle.acquire(host, () -> !connection.isOpen())) {
                    return super.execute(request, connection, context);
                }
            }
        };
    }
}
