package com.cdp.platform.jobs.eventparser.identity;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.runtime.state.StateBackend;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.util.KeyedTwoInputStreamOperatorTestHarness;

import com.cdp.platform.jobs.eventparser.identity.IdentityStitcherFunctionTest.CountingStore;
import com.cdp.platform.jobs.eventparser.identity.IdentityStitcherFunctionTest.InMemory;
import com.cdp.platform.shared.identity.MergeRecord;
import com.cdp.platform.shared.models.ParsedEvent;

import static com.cdp.platform.jobs.eventparser.identity.IdentityStitcherFunctionTest.canonIds;
import static com.cdp.platform.jobs.eventparser.identity.IdentityStitcherFunctionTest.deviceRoot;
import static com.cdp.platform.jobs.eventparser.identity.IdentityStitcherFunctionTest.root;
import static com.cdp.platform.jobs.eventparser.identity.IdentityStitcherFunctionTest.send;
import static com.cdp.platform.jobs.eventparser.identity.IdentityStitcherFunctionTest.start;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import org.junit.jupiter.api.Test;

/**
 * The stitcher's keyed state across expiry and a restart, run through the
 * operator on both state backends the job can run on.
 */
class IdentityStitcherStateTest {

    @Test
    void theCacheExpiresSevenDaysAfterTheDevicesLastEventOnRocksDb() throws Exception {
        assertCacheExpiresAfterTheLastEvent(new EmbeddedRocksDBStateBackend());
    }

    @Test
    void theCacheExpiresSevenDaysAfterTheDevicesLastEventOnHeap() throws Exception {
        assertCacheExpiresAfterTheLastEvent(new HashMapStateBackend());
    }

    @Test
    void stateIsRemovedWhenItExpires() throws Exception {
        try (var stitcher = start(new InMemory(new CountingStore(), false))) {
            send(stitcher, "d1", null);
            send(stitcher, "d2", null);
            stitcher.setProcessingTime(Duration.ofDays(1).toMillis());
            send(stitcher, "d2", null);
            int bothDevices = stitcher.numKeyedStateEntries();

            stitcher.setProcessingTime(Duration.ofDays(7).plusHours(1).toMillis());

            assertEquals(bothDevices / 2, stitcher.numKeyedStateEntries());
        }
    }

    @Test
    void eventsWaitingForAResolutionArePublishedAfterARestartOnRocksDb() throws Exception {
        assertWaitingEventsSurviveARestart(new EmbeddedRocksDBStateBackend());
    }

    @Test
    void eventsWaitingForAResolutionArePublishedAfterARestartOnHeap() throws Exception {
        assertWaitingEventsSurviveARestart(new HashMapStateBackend());
    }

    /**
     * Every resolution fails after the first, so a device resolves to its cached
     * root only while its state lives.
     */
    private static void assertCacheExpiresAfterTheLastEvent(StateBackend backend) throws Exception {
        long day = Duration.ofDays(1).toMillis();
        CountingStore store = new CountingStore();
        OperatorSubtaskState checkpoint;
        try (var before = start(new InMemory(store, false), backend, null)) {
            send(before, "d1", "u1");
            checkpoint = before.snapshot(1L, 0L);
        }
        store.failing = true;

        try (var stitcher = start(new InMemory(store, false), backend, checkpoint)) {
            stitcher.setProcessingTime(6 * day);
            send(stitcher, "d1", null);
            stitcher.setProcessingTime(12 * day);
            send(stitcher, "d1", null);
            stitcher.setProcessingTime(19 * day + 1);
            send(stitcher, "d1", null);

            assertEquals(List.of(root("u1"), root("u1"), deviceRoot("d1")), canonIds(stitcher));
        }
    }

    /**
     * A checkpoint taken while a device waits for its resolution holds the
     * waiting events. After a restore, the stitcher resolves again and publishes
     * them in order.
     */
    private static void assertWaitingEventsSurviveARestart(StateBackend backend) {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            OperatorSubtaskState checkpoint;
            CountingStore stuck = new CountingStore();
            stuck.gate = new CountDownLatch(1);
            try (var before = start(new InMemory(stuck, true), backend, null)) {
                send(before, "d1", "u1");
                send(before, "d1", null);
                checkpoint = before.snapshot(1L, 0L);
                assertEquals(List.of(), canonIds(before));
            }

            try (var restored = start(new InMemory(new CountingStore(), true), backend, checkpoint)) {
                awaitOutputs(restored, 2);

                assertEquals(List.of(root("u1"), root("u1")), canonIds(restored));
            }
        });
    }

    private static void awaitOutputs(
        KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent> harness, int count)
        throws Exception {
        IdentityStitcherFunctionTest.awaitOutputs(harness, count);
    }
}
