package io.github.prasunmondal.gridbase.cachingTests;

import io.github.prasunmondal.gridbase.APIRequestsQueue;
import io.github.prasunmondal.gridbase.NetworkLogger;
import io.github.prasunmondal.gridbase.SheetProperties;
import io.github.prasunmondal.gridbase.SheetRequest;
import io.github.prasunmondal.gridbase.cache.CacheExpiry;
import io.github.prasunmondal.gridbase.cache.CacheStrategy;
import io.github.prasunmondal.gridbase.mapping.Repository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.github.prasunmondal.gridbase.query.Filters.eq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Asking ahead of time whether a read would be served from the cache. */
class CacheIsCachedTest extends CachingTestBase {

    private static SheetRequest<List<Product>> findAll(SheetProperties p) {
        return products(p).requests().findAll();
    }

    @Test
    @DisplayName("a cached findAll is cached; the same request with forceRefresh is not")
    void cachedAndForceRefresh() {
        SheetProperties p = cached();
        assertFalse(findAll(p).isCached());
        findAll(p).execute();

        assertTrue(findAll(p).isCached());
        assertFalse(findAll(p).needsNetworkCall());
        assertTrue(p.client().isCached(findAll(p).operations()));
        assertFalse(p.client().needsNetworkCall(findAll(p).operations()));
        assertFalse(findAll(p).forceRefresh().isCached());
        assertTrue(findAll(p).forceRefresh().needsNetworkCall());
        assertFalse(products(p).requests().findById("P1").isCached());   // different read, not cached
    }

    @Test
    @DisplayName("not cached once the CacheExpiry boundary passes")
    void expires() {
        SheetProperties p = cached(b -> b.cacheExpiry(CacheExpiry.ttlMinutes(10)));
        findAll(p).execute();
        clock.advance(Duration.ofMinutes(9));
        assertTrue(findAll(p).isCached());
        clock.advance(Duration.ofMinutes(1));
        assertFalse(findAll(p).isCached());
    }

    @Test
    @DisplayName("not cached after a write to the same worksheet")
    void invalidatedByWrite() {
        SheetProperties p = cached();
        findAll(p).execute();
        p.worksheet().update().set("name", "Renamed").where(eq("sku", "P1")).execute();
        assertFalse(findAll(p).isCached());
    }

    @Test
    @DisplayName("writes and uncached clients are never cached and need the network; completed requests never do")
    void edgeCases() {
        SheetProperties p = cached();
        SheetRequest<?> write = p.worksheet().insert(Map.of("sku", "P9")).request();
        assertFalse(write.isCached());
        assertTrue(write.needsNetworkCall());
        assertTrue(SheetRequest.completed("x").isCached());
        assertFalse(SheetRequest.completed("x").needsNetworkCall());

        SheetProperties uncached = track(base().build());
        findAll(uncached).execute();
        assertFalse(findAll(uncached).isCached());
        assertTrue(findAll(uncached).needsNetworkCall());
    }

    @Test
    @DisplayName("NETWORK_FIRST: a live entry is cached, but the read still needs the network")
    void networkFirst() {
        SheetProperties p = cached(b -> b.cacheStrategy(CacheStrategy.NETWORK_FIRST)
                .cacheExpiry(CacheExpiry.ttlMinutes(10)));
        assertFalse(findAll(p).isCached());
        assertTrue(findAll(p).needsNetworkCall());

        findAll(p).execute();
        assertTrue(findAll(p).isCached());
        assertTrue(findAll(p).needsNetworkCall());
        findAll(p).execute();
        assertCalls(2);                                   // it really did go to the network

        clock.advance(Duration.ofMinutes(10));
        assertFalse(findAll(p).isCached());

        APIRequestsQueue queue = new APIRequestsQueue();
        findAll(p).execute();
        findAll(p).queue(queue);
        assertTrue(queue.isAllCached());
        assertTrue(queue.needsNetworkCall());
    }

    @Test
    @DisplayName("isAllCached / needsNetworkCall on a queue: empty, all cached, one uncached")
    void queue() {
        SheetProperties p = cached();
        assertTrue(new APIRequestsQueue().isAllCached());
        assertFalse(new APIRequestsQueue().needsNetworkCall());

        findAll(p).execute();
        APIRequestsQueue queue = new APIRequestsQueue();
        findAll(p).queue(queue);
        SheetRequest.completed(1).queue(queue);
        assertTrue(queue.isAllCached());
        assertFalse(queue.needsNetworkCall());

        products(p).requests().findById("P1").queue(queue);
        assertFalse(queue.isAllCached());
        assertTrue(queue.needsNetworkCall());
    }

    @Test
    @DisplayName("isCached and needsNetworkCall log nothing and make no network call")
    void sideEffectFree() {
        List<String> lines = new ArrayList<>();
        SheetProperties p = cached(b -> b.logNetworkCalls(NetworkLogger.defaults().ansiColor(false).to(lines::add)));
        Repository<Product> repo = products(p);
        repo.findAll();
        int logged = lines.size();
        assertCalls(1);

        assertTrue(findAll(p).isCached());
        assertFalse(repo.requests().findById("P1").isCached());
        assertFalse(repo.requests().findAll().forceRefresh().isCached());
        assertTrue(repo.requests().findById("P1").needsNetworkCall());
        assertFalse(repo.requests().findAll().needsNetworkCall());

        assertEquals(logged, lines.size(), "log lines");
        assertCalls(1);
    }
}
