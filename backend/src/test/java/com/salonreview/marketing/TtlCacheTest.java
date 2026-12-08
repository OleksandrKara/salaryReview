package com.salonreview.marketing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class TtlCacheTest {

    @Test
    @DisplayName("the value is computed once inside the time to live, again after it, and per key")
    void computesOncePerWindow() {
        AtomicLong now = new AtomicLong(1_000);
        AtomicInteger calls = new AtomicInteger();
        TtlCache<String, Integer> cache = new TtlCache<>(60_000, now::get);

        assertThat(cache.get("a", calls::incrementAndGet)).isEqualTo(1);
        assertThat(cache.get("a", calls::incrementAndGet)).isEqualTo(1);
        assertThat(cache.get("b", calls::incrementAndGet)).isEqualTo(2);
        now.addAndGet(59_999);
        assertThat(cache.get("a", calls::incrementAndGet)).isEqualTo(1);
        now.addAndGet(2);
        assertThat(cache.get("a", calls::incrementAndGet)).isEqualTo(3);

        cache.clear();
        assertThat(cache.get("a", calls::incrementAndGet)).isEqualTo(4);
    }
}
