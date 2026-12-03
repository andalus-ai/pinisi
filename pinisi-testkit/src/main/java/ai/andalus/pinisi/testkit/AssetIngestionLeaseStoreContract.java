package ai.andalus.pinisi.testkit;

import ai.andalus.pinisi.api.AssetIngestionLease;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Reusable lease ownership, expiry, renewal, fencing and collection-isolation contract. */
public abstract class AssetIngestionLeaseStoreContract {
    protected abstract AssetIngestionLeaseStore createAssetIngestionLeaseStore();

    @Test protected void excludesConcurrentOwnersAndAdvancesFenceAfterExpiry() {
        var store = createAssetIngestionLeaseStore();
        Instant now = Instant.parse("2026-12-03T00:00:00Z");
        var first = store.acquire("collection", "asset", "worker-a", now, Duration.ofSeconds(30)).orElseThrow();
        assertEquals(1, first.fencingToken());
        assertTrue(store.acquire("collection", "asset", "worker-b", now, Duration.ofSeconds(30)).isEmpty());
        var second = store.acquire("collection", "asset", "worker-b", now.plusSeconds(31),
                Duration.ofSeconds(30)).orElseThrow();
        assertEquals(2, second.fencingToken());
        assertFalse(store.release(first, now.plusSeconds(31)), "expired owners cannot release a successor's lease");
        assertEquals(second, store.find("collection", "asset").orElseThrow());
    }

    @Test protected void renewsOnlyExactLeaseAndReleaseRetainsFence() {
        var store = createAssetIngestionLeaseStore();
        Instant now = Instant.parse("2026-12-03T00:00:00Z");
        var lease = store.acquire("collection", "asset", "worker", now, Duration.ofSeconds(30)).orElseThrow();
        var renewed = store.renew(lease, now.plusSeconds(10), Duration.ofSeconds(60)).orElseThrow();
        assertEquals(lease.fencingToken(), renewed.fencingToken());
        assertTrue(renewed.revision() > lease.revision());
        assertTrue(store.renew(lease, now.plusSeconds(11), Duration.ofSeconds(60)).isEmpty());
        assertTrue(store.release(renewed, now.plusSeconds(12)));
        var released = store.find("collection", "asset").orElseThrow();
        assertNull(released.ownerId());
        assertEquals(renewed.fencingToken(), released.fencingToken());
    }

    @Test protected void scopesLeasesByCollectionAndDeletesCollectionState() {
        var store = createAssetIngestionLeaseStore();
        Instant now = Instant.parse("2026-12-03T00:00:00Z");
        store.acquire("one", "asset", "worker", now, Duration.ofSeconds(30)).orElseThrow();
        store.acquire("two", "asset", "worker", now, Duration.ofSeconds(30)).orElseThrow();
        assertEquals(1, store.deleteCollection("one"));
        assertTrue(store.find("one", "asset").isEmpty());
        assertTrue(store.find("two", "asset").isPresent());
    }
}
