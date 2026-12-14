/*
 * Copyright 2026 wchill.
 *
 * See the included NOTICE file for GPLv3 section 7 terms.
 */

package app.morphe.extension.shared.fixes.feed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import app.morphe.extension.shared.fixes.slink.SafeRedirects;
import app.morphe.extension.shared.requests.RedditNetworkThrottle;

import static org.junit.Assert.*;

public class RandomSubredditTest {
    private static final URI RANDOM = URI.create("https://oauth.reddit.com/r/random/new.json?limit=1&raw_json=1");
    private static final String TOKEN = "Bearer fixture";
    private final RandomSubreddit.Resolver resolver = new RandomSubreddit.Resolver(new Random(5));

    @Test
    public void searchPrefersSmallerSafeCommunitiesAndSkipsThePreviousPick() throws Exception {
        String results = listing(community("Large", 90_000, false, "public"),
                community("Small", 500, false, "public"),
                community("Private", 50, false, "private"),
                community("Huge", 100_001, false, "public"),
                community("TooTiny", 49, false, "public"),
                community("Mature", 500, true, "public"));
        RandomSubreddit.Transport transport = (uri, token, agent, timeout) -> {
            assertEquals("oauth.reddit.com", uri.getHost());
            assertEquals("/subreddits/search.json", uri.getPath());
            assertTrue(uri.getQuery().contains("include_over_18=false"));
            assertEquals(TOKEN, token);
            assertEquals("fixture-agent", agent);
            return results;
        };
        assertEquals("/r/Small/new.json", resolver.rewrite(RANDOM, TOKEN, "fixture-agent", false, false, transport).getPath());
        URI second = resolver.rewrite(RANDOM, TOKEN, "fixture-agent", false, false, transport);
        assertEquals("/r/Large/new.json", second.getPath());
        assertEquals(RANDOM.getRawQuery(), second.getRawQuery());
    }

    @Test
    public void searchRecoversFromEmptyResultsWithoutRepeatingAnUnproductiveQuery() throws Exception {
        List<String> queries = new ArrayList<>();
        URI selected = resolver.rewrite(RANDOM, TOKEN, null, false, false, (uri, token, agent, timeout) -> {
            assertEquals("oauth.reddit.com", uri.getHost());
            String query = uri.getRawQuery().replaceFirst("^.*&q=", "");
            // Model Reddit's empty results for short prefixes and some valid topic searches.
            if (query.length() < 3 || queries.contains(query)) return listing();
            queries.add(query);
            return queries.size() < 3 ? listing()
                    : listing(community("FixtureTopic", 750, false, "public"));
        });
        assertEquals(3, queries.size());
        assertEquals("/r/FixtureTopic/new.json", selected.getPath());
    }

    @Test
    public void redditRandDoesNotReceiveCredentialsAndRedditVerifiesTheCommunity() throws Exception {
        List<String> paths = new ArrayList<>();
        URI original = URI.create("https://oauth.reddit.com/r/random/comments.json?limit=1");
        URI resolved = resolver.rewrite(original, TOKEN, "fixture-agent", true, false, (uri, token, agent, timeout) -> {
            paths.add(uri.getHost() + uri.getPath());
            if (uri.getHost().equals("api.redditrand.com")) {
                assertNull(token);
                assertNull(agent);
                assertEquals("nsfw=0", uri.getQuery());
                return paths.size() == 1 ? "{\"url\":\"https://unrelated.example/r/Example/\"}"
                        : "{\"url\":\"/r/Example/\"}";
            }
            assertEquals(TOKEN, token);
            return new JSONObject(Map.of("data", community("Example", 2_000, false, "public"))).toString();
        });
        assertEquals("https://oauth.reddit.com/r/Example/comments.json?limit=1", resolved.toString());
        assertEquals(List.of("api.redditrand.com/reddit-runner/rand", "api.redditrand.com/reddit-runner/rand",
                "oauth.reddit.com/r/Example/about.json"), paths);
    }

    @Test
    public void matureRandomRequiresExplicitRouteAndRespectsTheLock() throws Exception {
        URI nsfw = URI.create("https://oauth.reddit.com/r/randNSFW/.json");
        assertThrows(IOException.class, () -> resolver.rewrite(nsfw, TOKEN, null, false, true,
                (uri, token, agent, timeout) -> {
                    throw new AssertionError("Mature Content Lock must not trigger mature discovery");
                }));
        URI selected = resolver.rewrite(nsfw, TOKEN, null, false, false, servingOwnPosts((uri, token, agent, timeout) -> {
            assertTrue(uri.getQuery().contains("include_over_18=true"));
            return listing(community("Safe", 100, false, "public"), community("Mature", 500, true, "public"));
        }));
        assertEquals("/r/Mature/.json", selected.getPath());
    }

    @Test
    public void matureRandomAsksRedditRandForMatureCommunitiesWithNsfwOne() throws Exception {
        // RedditRand ignores nsfw=true and returns ordinary communities; only nsfw=1 returns mature ones.
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/.json");
        List<String> paths = new ArrayList<>();
        URI selected = resolver.rewrite(nsfw, TOKEN, null, true, false, servingOwnPosts((uri, token, agent, timeout) -> {
            paths.add(uri.getHost() + uri.getPath());
            if (uri.getHost().equals("api.redditrand.com")) {
                assertEquals("nsfw=1", uri.getQuery());
                return "{\"url\":\"/r/Mature/\"}";
            }
            assertEquals("/r/Mature/about.json", uri.getPath());
            return new JSONObject(Map.of("data", community("Mature", 500, true, "public"))).toString();
        }));
        assertEquals("/r/Mature/.json", selected.getPath());
        assertEquals(List.of("api.redditrand.com/reddit-runner/rand", "oauth.reddit.com/r/Mature/about.json"), paths);
    }

    @Test
    public void matureRandomKeepsAskingRedditRandWhenSeveralPicksAreNotMarkedMature() throws Exception {
        // Some RedditRand picks fail Reddit's checks; four rejected picks in a row used to fail the lookup.
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/.json");
        int[] calls = {0};
        URI selected = resolver.rewrite(nsfw, TOKEN, null, true, false, servingOwnPosts((uri, token, agent, timeout) -> {
            if (uri.getHost().equals("api.redditrand.com")) {
                calls[0]++;
                return "{\"url\":\"/r/" + (calls[0] <= 6 ? "Unmarked" + calls[0] : "Mature") + "/\"}";
            }
            String name = uri.getPath().split("/")[2];
            return new JSONObject(Map.of("data", community(name, 500, name.equals("Mature"), "public"))).toString();
        }));
        assertEquals("/r/Mature/.json", selected.getPath());
    }

    @Test
    public void matureRandomPicksFromSeveralPagesOfTheMatureSearchInsteadOfTheSameFew() throws Exception {
        // Relevance-sorted search returns the same first page every time, so one page gave the same few picks.
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/.json");
        Map<String, String> pages = Map.of(
                "", page("t5_page1", community("PageOneA", 500, true, "public"),
                        community("PageOneB", 600, true, "public")),
                "t5_page1", page("t5_page2", community("PageTwoA", 700, true, "public"),
                        community("PageTwoB", 800, true, "public")),
                "t5_page2", page(null, community("PageThreeA", 900, true, "public"),
                        community("PageThreeB", 1_000, true, "public")));
        java.util.Set<String> picks = new java.util.HashSet<>();
        for (int tap = 0; tap < 6; tap++) {
            URI selected = resolver.rewrite(nsfw, TOKEN, null, false, false, servingOwnPosts((uri, token, agent, timeout) -> {
                String query = uri.getRawQuery();
                if (!query.endsWith("&q=nsfw")) return listing();
                // Each entry carries the full sidebar; 100-entry pages exceed the response size cap on device.
                assertTrue(query.contains("limit=50&"));
                String after = SafeRedirects.query(uri, "after");
                return pages.get(after == null ? "" : after);
            }));
            picks.add(selected.getPath());
        }
        assertEquals(6, picks.size());
    }

    @Test
    public void matureRandomAcceptsLargeCommunitiesBecauseMostMatureSearchResultsAreLarge() throws Exception {
        // With a 100k cap only three mature communities ever passed, so Random NSFW repeated them.
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/.json");
        URI selected = resolver.rewrite(nsfw, TOKEN, null, false, false, servingOwnPosts((uri, token, agent, timeout) ->
                listing(community("LargeMature", 2_000_000, true, "public"),
                        community("TooTinyMature", 49, true, "public"))));
        assertEquals("/r/LargeMature/.json", selected.getPath());
    }

    @Test
    public void neverPicksUserProfilePages() throws Exception {
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/.json");
        for (URI route : List.of(nsfw, RANDOM)) {
            boolean adult = route == nsfw;
            for (int tap = 0; tap < 3; tap++) {
                String community = (adult ? "MatureCommunity" : "Community") + tap;
                URI selected = resolver.rewrite(route, TOKEN, null, false, false, servingOwnPosts((uri, token, agent, timeout) ->
                        listing(community("u_fixtureprofile", 500, adult, "public"),
                                community(community, 600, adult, "public"))));
                assertFalse(selected.getPath(), selected.getPath().toLowerCase().contains("/r/u_"));
            }
        }
    }

    @Test
    public void matureRandomPointsInfinityPastPlaceholderPostsToTheCommunitysOwnPost() throws Exception {
        // Reddit withholds some explicit posts from third-party apps and serves a placeholder post from
        // r/u_redditmaturecontent instead. Infinity opens the subreddit of the newest post it receives, so the
        // rewrite starts the listing after the placeholders. Most mature communities lead with one.
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/new.json?sort=new&t=all&limit=1&raw_json=1");
        Map<String, String> listings = Map.of(
                "/r/Gated/new.json", posts(post("t3_hidden1", "u_redditmaturecontent"),
                        post("t3_hidden2", "u_redditmaturecontent"), post("t3_own", "Gated")),
                "/r/Open/new.json", posts(post("t3_open", "Open")),
                "/r/Hidden/new.json", posts(post("t3_hidden3", "u_redditmaturecontent")));
        java.util.Set<String> opened = new java.util.HashSet<>();
        for (int tap = 0; tap < 6; tap++) {
            URI selected = resolver.rewrite(nsfw, TOKEN, null, false, false, (uri, token, agent, timeout) -> {
                assertEquals(TOKEN, token);
                if (uri.getPath().equals("/subreddits/search.json")) {
                    return listing(community("Gated", 500, true, "public"), community("Open", 600, true, "public"),
                            community("Hidden", 700, true, "public"));
                }
                assertEquals("sort=new&t=all&limit=10&raw_json=1", uri.getQuery());
                return listings.get(uri.getPath());
            });
            opened.add(selected.getPath() + "?" + selected.getQuery());
        }
        assertEquals(java.util.Set.of(
                "/r/Gated/new.json?sort=new&t=all&limit=1&raw_json=1&after=t3_hidden2",
                "/r/Open/new.json?sort=new&t=all&limit=1&raw_json=1"), opened);
    }

    @Test
    public void matureRandomOnlyChecksPostsWhenTheAppOpensTheNewestPostsCommunity() throws Exception {
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/.json");
        URI selected = resolver.rewrite(nsfw, TOKEN, null, false, false, (uri, token, agent, timeout) -> {
            assertEquals("/subreddits/search.json", uri.getPath());
            return listing(community("Mature", 500, true, "public"));
        });
        assertEquals("/r/Mature/.json", selected.getPath());
    }

    @Test
    public void matureRandomAcceptsRestrictedCommunitiesBecauseAnyoneCanViewThem() throws Exception {
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/.json");
        URI selected = resolver.rewrite(nsfw, TOKEN, null, true, false, (uri, token, agent, timeout) ->
                uri.getHost().equals("api.redditrand.com") ? "{\"url\":\"/r/Restricted/\"}"
                        : new JSONObject(Map.of("data", community("Restricted", 80_000, true, "restricted"))).toString());
        assertEquals("/r/Restricted/.json", selected.getPath());
    }

    @Test
    public void matureRandomFallsBackToTopicSeedsWhenTheDirectSearchHasNothingNew() throws Exception {
        URI nsfw = URI.create("https://oauth.reddit.com/r/randnsfw/.json");
        List<String> queries = new ArrayList<>();
        URI selected = resolver.rewrite(nsfw, TOKEN, null, false, false, servingOwnPosts((uri, token, agent, timeout) -> {
            String query = uri.getRawQuery().replaceFirst("^.*&q=", "");
            queries.add(query);
            return "nsfw".equals(query) ? listing(community("Safe", 100, false, "public"))
                    : listing(community("TopicMature", 500, true, "public"));
        }));
        assertEquals("/r/TopicMature/.json", selected.getPath());
        assertEquals(2, queries.size());
        assertEquals("nsfw", queries.get(0));
        assertNotEquals("nsfw", queries.get(1));
    }

    @Test
    public void leavesUnrelatedRequestsAloneButDoesNotForwardUnresolvedPagination() throws Exception {
        assertFalse(RandomSubreddit.matches("POST", RANDOM));
        for (String url : List.of("https://example.org/r/random", "http://www.reddit.com/r/random",
                "https://oauth.reddit.com/r/randomsub", "https://oauth.reddit.com/r/random/comments/abc",
                "https://api.reddit.com:444/r/random")) {
            URI path = URI.create(url);
            assertEquals(path, resolver.rewrite(path, TOKEN, null, false, false, (uri, token, agent, timeout) -> {
                throw new AssertionError("Unrelated request attempted a lookup");
            }));
        }
        URI paged = URI.create("https://oauth.reddit.com/r/random?after=t3_fixture");
        assertThrows(IOException.class, () -> resolver.rewrite(paged, TOKEN, null, false, false,
                (uri, token, agent, timeout) -> {
                    throw new AssertionError("An unresolved cursor must not trigger a new lookup");
                }));
    }

    @Test
    public void boundsEmptySearchesAndDoesNotRetryRateLimits() {
        List<URI> requests = new ArrayList<>();
        IOException empty = assertThrows(IOException.class, () -> resolver.rewrite(RANDOM, TOKEN, null, false, false,
                (uri, token, agent, timeout) -> {
                    requests.add(uri);
                    return listing();
                }));
        assertEquals("No eligible random subreddit was found", RandomSubreddit.failureReport(empty).getMessage());
        assertEquals(4, requests.size());
        requests.clear();
        IOException limited = assertThrows(IOException.class, () -> resolver.rewrite(RANDOM, TOKEN, null, false, false,
                (uri, token, agent, timeout) -> {
                    requests.add(uri);
                    throw new RandomSubreddit.HttpFailure(429);
                }));
        assertTrue(RandomSubreddit.failureReport(limited).getMessage().contains("HTTP 429"));
        assertEquals(1, requests.size());
    }

    @Test
    public void doesNotPersistRawTransportOrJsonExceptionMessages() throws Exception {
        IOException transport = assertThrows(IOException.class, () -> resolver.rewrite(RANDOM, TOKEN, null,
                false, false, (uri, token, agent, timeout) -> {
                    throw new java.net.SocketTimeoutException("fixture-secret-url");
                }));
        IOException report = RandomSubreddit.failureReport(transport);
        assertEquals("Lookup failed: SocketTimeoutException", report.getMessage());
        assertNull(report.getCause());

        report = RandomSubreddit.failureReport(new JSONException("fixture-private-response"));
        assertEquals("Lookup returned invalid JSON.", report.getMessage());
        assertNull(report.getCause());
    }

    @Test(timeout = 30_000)
    public void nativeLookupFallsBackToCookieFreeTransportWhenTheAppInstalledJavaCookies() throws Exception {
        // Infinity installs a global CookieHandler, which SafeRedirects refuses to send requests through.
        CookieHandler original = CookieHandler.getDefault();
        CookieManager cookies = new CookieManager();
        CookieHandler.setDefault(cookies);
        URI about = URI.create("https://oauth.reddit.com/r/Example/about.json?raw_json=1");
        try {
            String body = RandomSubreddit.fetchNative(about, TOKEN, "fixture-agent", 2000,
                    (uri, token, agent, timeout) -> {
                        assertEquals(about, uri);
                        assertEquals(TOKEN, token);
                        assertEquals("fixture-agent", agent);
                        assertEquals(2000, timeout);
                        // The fallback throttles itself; a slot still held here would make it wait for a second one.
                        List<RedditNetworkThrottle.Permit> all = new ArrayList<>();
                        for (int i = 0; i < 20; i++) all.add(RedditNetworkThrottle.acquire(uri));
                        all.forEach(RedditNetworkThrottle.Permit::close);
                        return "{\"fixture\":true}";
                    });
            assertEquals("{\"fixture\":true}", body);
            assertEquals(cookies, CookieHandler.getDefault());
        } finally {
            CookieHandler.setDefault(original);
        }
    }

    private static JSONObject community(String name, int subscribers, boolean adult, String type) {
        return new JSONObject(Map.of("display_name", name, "subscribers", subscribers,
                "over18", adult, "subreddit_type", type));
    }

    private static String listing(JSONObject... entries) {
        JSONArray children = new JSONArray();
        for (JSONObject entry : entries) children.put(new JSONObject(Map.of("kind", "t5", "data", entry)));
        return new JSONObject(Map.of("data", new JSONObject(Map.of("children", children)))).toString();
    }

    /** Answers the newest-post check with a post from the community itself, as most communities do. */
    private static RandomSubreddit.Transport servingOwnPosts(RandomSubreddit.Transport search) {
        return (uri, token, agent, timeout) -> uri.getPath().matches("/r/[^/]+/new\\.json")
                ? posts(uri.getPath().split("/")[2]) : search.get(uri, token, agent, timeout);
    }

    private static String posts(String subreddit) {
        return posts(post("t3_fixture", subreddit));
    }

    private static String posts(JSONObject... entries) {
        JSONArray children = new JSONArray();
        for (JSONObject entry : entries) children.put(entry);
        return new JSONObject(Map.of("data", new JSONObject(Map.of("children", children)))).toString();
    }

    private static JSONObject post(String fullname, String subreddit) {
        return new JSONObject(Map.of("kind", "t3", "data",
                new JSONObject(Map.of("name", fullname, "subreddit", subreddit))));
    }

    private static String page(String after, JSONObject... entries) throws JSONException {
        JSONObject listing = new JSONObject(listing(entries));
        listing.getJSONObject("data").put("after", after == null ? JSONObject.NULL : after);
        return listing.toString();
    }
}
