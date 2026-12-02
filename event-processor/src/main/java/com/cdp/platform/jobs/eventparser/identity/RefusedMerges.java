package com.cdp.platform.jobs.eventparser.identity;

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

import org.apache.flink.metrics.Counter;
import org.apache.flink.metrics.MetricGroup;

import com.cdp.platform.jobs.eventparser.identity.IdentityGraph.Refused;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Counts the links the graph refuses, in the counter
 * {@code identityMergesRefused} with {@code reason} and {@code type} variables.
 * Each reason and type logs its first refusal with both roots, then at most one
 * line a minute per subtask. The counters stay exact.
 */
final class RefusedMerges {

    private static final Logger LOG = LoggerFactory.getLogger(RefusedMerges.class);
    private static final long LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    private record Kind(IdentityGraph.Refusal reason, String type) {
    }

    private final Map<Kind, Counter> counters = new HashMap<>();
    private final Map<Kind, Long> loggedAt = new HashMap<>();
    private final Map<Kind, Long> loggedCount = new HashMap<>();
    private final MetricGroup metrics;
    private final LongSupplier nanoTime;

    RefusedMerges(MetricGroup metrics) {
        this(metrics, System::nanoTime);
    }

    RefusedMerges(MetricGroup metrics, LongSupplier nanoTime) {
        this.metrics = metrics;
        this.nanoTime = nanoTime;
    }

    void refused(Refused refused) {
        Kind kind = new Kind(refused.reason(), refused.type().typeName());
        Counter counter = counters
            .computeIfAbsent(kind, k -> metrics
                .addGroup("reason", k.reason().name().toLowerCase(Locale.ROOT))
                .addGroup("type", k.type())
                .counter("identityMergesRefused"));
        counter.inc();
        long now = nanoTime.getAsLong();
        Long last = loggedAt.get(kind);
        if (last != null && now - last < LOG_INTERVAL_NANOS) return;

        LOG
            .warn("Refused to link {} and {}: {} on {} ({} refused for this reason and type since the last such line)",
                refused.canonId(), refused.otherCanonId(), kind.reason().name().toLowerCase(Locale.ROOT), kind.type(),
                counter.getCount() - loggedCount.getOrDefault(kind, 0L));
        loggedAt.put(kind, now);
        loggedCount.put(kind, counter.getCount());
    }
}
