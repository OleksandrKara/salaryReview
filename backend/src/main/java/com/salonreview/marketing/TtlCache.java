package com.salonreview.marketing;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A small in-memory cache whose entries expire after a fixed time, for numbers that take many queries to work out and
 * change slowly (the Google PPC report). Each replica keeps its own; a stale value is at most {@code ttlMillis} old.
 */
public final class TtlCache<K, V> {

    private record Entry<V>(V value, long expiresAt) {
    }

    private final Map<K, Entry<V>> entries = new ConcurrentHashMap<>();
    private final long ttlMillis;
    private final java.util.function.LongSupplier clock;

    public TtlCache(long ttlMillis) {
        this(ttlMillis, System::currentTimeMillis);
    }

    TtlCache(long ttlMillis, java.util.function.LongSupplier clock) {
        this.ttlMillis = ttlMillis;
        this.clock = clock;
    }

    /** The cached value, or the supplier's result, which is then kept for the time to live. */
    public V get(K key, Supplier<V> load) {
        long now = clock.getAsLong();
        Entry<V> hit = entries.get(key);
        if (hit != null && hit.expiresAt() > now) return hit.value();
        V value = load.get();
        if (entries.size() > 200) entries.values().removeIf(e -> e.expiresAt() <= now);
        entries.put(key, new Entry<>(value, now + ttlMillis));
        return value;
    }

    public void clear() {
        entries.clear();
    }
}
