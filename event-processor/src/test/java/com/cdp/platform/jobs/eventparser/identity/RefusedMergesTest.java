package com.cdp.platform.jobs.eventparser.identity;

import java.util.HashMap;
import java.util.Map;

import org.apache.flink.metrics.Counter;
import org.apache.flink.metrics.MetricGroup;
import org.apache.flink.metrics.SimpleCounter;
import org.apache.flink.metrics.groups.UnregisteredMetricsGroup;

import com.cdp.platform.jobs.eventparser.identity.IdentityGraph.Refusal;
import com.cdp.platform.jobs.eventparser.identity.IdentityGraph.Refused;

import static com.cdp.platform.shared.identity.IdentifierType.EMAIL;
import static com.cdp.platform.shared.identity.IdentifierType.USER_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RefusedMergesTest {

    @Test
    void eachRefusalIsCountedByReasonAndType() {
        Map<String, Counter> counters = new HashMap<>();
        RefusedMerges refused = new RefusedMerges(new Recording(counters, ""));

        refused.refused(new Refused(Refusal.LIMIT, USER_ID, "a", "b"));
        refused.refused(new Refused(Refusal.LIMIT, USER_ID, "a", "c"));
        refused.refused(new Refused(Refusal.CONFLICT, EMAIL, "a", "b"));

        assertEquals(2, counters.get("reason=limit,type=user_id,identityMergesRefused").getCount());
        assertEquals(1, counters.get("reason=conflict,type=email,identityMergesRefused").getCount());
        assertEquals(2, counters.size());
    }

    /** Records each counter under its group variables. */
    private static final class Recording extends UnregisteredMetricsGroup {

        private final Map<String, Counter> counters;
        private final String scope;

        Recording(Map<String, Counter> counters, String scope) {
            this.counters = counters;
            this.scope = scope;
        }

        @Override
        public MetricGroup addGroup(String key, String value) {
            return new Recording(counters, scope + key + "=" + value + ",");
        }

        @Override
        public Counter counter(String name) {
            return counters.computeIfAbsent(scope + name, ignored -> new SimpleCounter());
        }
    }
}
