package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.AssetIngestionLease;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/** Owns one per-asset lease and renews it before externally visible mutations. */
final class AssetIngestionLeaseGuard implements AutoCloseable {
    private static final Duration DEFAULT_DURATION = Duration.ofMinutes(5);
    private final AssetIngestionLeaseStore store;
    private final Clock clock;
    private AssetIngestionLease lease;

    private AssetIngestionLeaseGuard(AssetIngestionLeaseStore store, AssetIngestionLease lease, Clock clock) {
        this.store = store;
        this.lease = lease;
        this.clock = clock;
    }

    static AssetIngestionLeaseGuard acquire(AssetIngestionLeaseStore store, String collectionId,
                                            String assetId, Clock clock) {
        Objects.requireNonNull(clock, "clock");
        if (store == null) return new AssetIngestionLeaseGuard(null, null, clock);
        var acquired = store.acquire(collectionId, assetId, UUID.randomUUID().toString(),
                clock.instant(), DEFAULT_DURATION);
        return acquired.map(value -> new AssetIngestionLeaseGuard(store, value, clock)).orElse(null);
    }

    long fencingToken() { return lease == null ? -1 : lease.fencingToken(); }

    void renew() {
        if (store == null) return;
        lease = store.renew(lease, clock.instant(), DEFAULT_DURATION)
                .orElseThrow(() -> new IllegalStateException("Asset ingestion lease was lost; refusing further index writes"));
    }

    @Override public void close() {
        if (store != null && lease != null) store.release(lease, clock.instant());
    }
}
