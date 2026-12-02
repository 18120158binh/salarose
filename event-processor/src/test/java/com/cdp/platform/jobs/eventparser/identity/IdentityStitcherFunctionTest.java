package com.cdp.platform.jobs.eventparser.identity;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.runtime.state.StateBackend;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.streaming.api.operators.co.CoBroadcastWithKeyedOperator;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedBroadcastOperatorTestHarness;
import org.apache.flink.streaming.util.KeyedTwoInputStreamOperatorTestHarness;
import org.apache.flink.util.OutputTag;

import com.cdp.platform.shared.db.repositories.IdentityGraphRepository;
import com.cdp.platform.shared.db.repositories.UnreachableDatabase;
import com.cdp.platform.shared.identity.Identifier;
import com.cdp.platform.shared.identity.MergeRecord;
import com.cdp.platform.shared.models.ParsedEvent;
import com.cdp.platform.shared.models.db.IdentityGraphRow;

import static com.cdp.platform.shared.identity.IdentifierType.DOMAIN_USERID;
import static com.cdp.platform.shared.identity.IdentifierType.USER_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The stitcher run through its operator, keyed as the event parse job keys it,
 * with the identity graph in memory. The second input is the merges read back
 * from {@code identity-merges}.
 */
class IdentityStitcherFunctionTest {

    private static final TypeInformation<ParsedEvent> EVENT = TypeInformation.of(ParsedEvent.class);
    private static final Instant MERGED_AT = Instant.parse("2026-12-02T10:05:12.611Z");

    @Test
    void anEventWithoutAnIdentifierSkipsTheStitcher() {
        assertFalse(IdentityStitcherFunction.hasIdentifier(event(null, null)));
    }

    @Test
    void anEventWithOnlyANetworkUseridHasNoIdentifierAndKeepsANullCanonId() {
        ParsedEvent cookieOnly = new ParsedEvent(null, null, "n1", 0L, 0L, null, "view_page", null, null, null, null,
            null, null, null, null, null, "5f0c1a2e-8a51-4c4e-9d1b-1d2f3e4a5b6c");

        assertFalse(IdentityStitcherFunction.hasIdentifier(cookieOnly));
        assertNull(cookieOnly.canonId());
    }

    @Test
    void anEventWithAnIdentifierIsKeyedByItsDeviceElseItsUser() {
        assertTrue(IdentityStitcherFunction.hasIdentifier(event("d1", "u1")));
        assertTrue(IdentityStitcherFunction.hasIdentifier(event("d1", null)));
        assertTrue(IdentityStitcherFunction.hasIdentifier(event(null, "u1")));
        assertEquals("d1", IdentityStitcherFunction.keyOf(event("d1", "u1")));
        assertEquals("d1", IdentityStitcherFunction.keyOf(event("d1", null)));
        assertEquals("u1", IdentityStitcherFunction.keyOf(event(null, "u1")));
    }

    /** IDG-NFR-01. */
    @Test
    void aCachedDeviceResolvesWithNoStoreCall() throws Exception {
        CountingStore store = new CountingStore();
        try (var harness = start(new InMemory(store, false))) {
            send(harness, "d1", "u1");
            int afterFirst = store.calls;
            send(harness, "d1", "u1");
            send(harness, "d1", null);

            assertEquals(afterFirst, store.calls);
            assertEquals(List.of(root("u1"), root("u1"), root("u1")), canonIds(harness));
        }
    }

    /** IDG-FR-03: a merge recorded elsewhere reaches a cached device. */
    @Test
    void aBroadcastMergeMovesACachedDeviceToTheWinnerWithNoStoreCall() throws Exception {
        CountingStore store = new CountingStore();
        try (var harness = start(new InMemory(store, false))) {
            send(harness, "dA", null);
            MergeRecord merge = elsewhere(store, "dA", "u1").merges().getFirst();
            harness.processElement2(merge, 0L);
            int beforeNext = store.calls;
            send(harness, "dA", null);

            assertEquals(beforeNext, store.calls);
            assertEquals(List.of(deviceRoot("dA"), root("u1")), canonIds(harness));
            assertEquals(new IdentityGraphRow("dA", null, root("u1")), lastRow(harness));
        }
    }

    @Test
    void aBroadcastChainIsFollowedToItsLiveRoot() throws Exception {
        CountingStore store = new CountingStore();
        try (var harness = start(new InMemory(store, false))) {
            send(harness, "d1", null);
            harness.processElement2(merge(deviceRoot("d1"), "B"), 0L);
            harness.processElement2(merge("B", "C"), 0L);
            int beforeNext = store.calls;
            send(harness, "d1", null);

            assertEquals(beforeNext, store.calls);
            assertEquals("C", canonIds(harness).getLast());
        }
    }

    @Test
    void theBroadcastForgetsMergesOlderThanSevenDays() throws Exception {
        var harness = new KeyedBroadcastOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent>(
            new CoBroadcastWithKeyedOperator<>(new InMemory(new CountingStore(), false),
                List.of(IdentityStitcherFunction.RETIRED_ROOTS)),
            IdentityStitcherFunction::keyOf, Types.STRING, 128, 1, 0);
        try (harness) {
            harness.setup(EVENT.createSerializer(new SerializerConfigImpl()));
            harness.open();
            harness.setProcessingTime(MERGED_AT.toEpochMilli());
            harness.processBroadcastElement(merge("A", "B"), 0L);
            Instant weekLater = MERGED_AT.plus(Duration.ofDays(7)).plusMillis(1);
            harness.setProcessingTime(weekLater.toEpochMilli());
            harness.processBroadcastElement(merge("C", "D", weekLater), 0L);

            List<String> kept = new ArrayList<>();
            harness
                .getBroadcastState(IdentityStitcherFunction.RETIRED_ROOTS)
                .entries()
                .forEach(entry -> kept.add(entry.getKey()));
            assertEquals(List.of("C"), kept);
        }
    }

    /**
     * IDG-NFR-03: a restart without a checkpoint reads the merge from the graph.
     */
    @Test
    void aRestartWithoutACheckpointGetsTheWinnerFromTheGraph() throws Exception {
        CountingStore store = new CountingStore();
        try (var before = start(new InMemory(store, false))) {
            send(before, "dA", null);
        }
        elsewhere(store, "dA", "u1");

        try (var restarted = start(new InMemory(store, false))) {
            send(restarted, "dA", null);

            assertEquals(List.of(root("u1")), canonIds(restarted));
        }
    }

    /** IDG-FR-10. */
    @Test
    void aDeviceWhoseCacheExpiredResolvesToItsSetsCurrentCanonId() throws Exception {
        CountingStore store = new CountingStore();
        try (var harness = start(new InMemory(store, false))) {
            send(harness, "dA", null);
            elsewhere(store, "dA", "u1");
            harness.setProcessingTime(Duration.ofDays(30).toMillis());
            send(harness, "dA", null);

            assertEquals(List.of(deviceRoot("dA"), root("u1")), canonIds(harness));
        }
    }

    /** Decision 0012. */
    @Test
    void anEventWithOnlyAUserIdKeepsNoStateAndReadsTheGraphEachTime() throws Exception {
        CountingStore store = new CountingStore();
        try (var harness = start(new InMemory(store, false))) {
            send(harness, null, "u1");
            int afterFirst = store.calls;
            send(harness, null, "u1");

            assertTrue(store.calls > afterFirst);
            assertEquals(0, harness.numKeyedStateEntries());
            assertEquals(List.of(root("u1"), root("u1")), canonIds(harness));
            assertTrue(sideOutput(harness, IdentityStitcherFunction.DEVICE_MAPPINGS).isEmpty());
        }
    }

    /** IMG-FR-01, and a replayed cause publishes its merge again. */
    @Test
    void aMergeIsPublishedOnceAndAReplayedCausePublishesItAgain() throws Exception {
        CountingStore store = new CountingStore();
        ParsedEvent login = event("d1", "u1", "e-login");
        MergeRecord published;
        try (var harness = start(new InMemory(store, false))) {
            send(harness, "d1", null);
            harness.processElement1(login, 0L);

            List<MergeRecord> merges = sideOutput(harness, IdentityStitcherFunction.MERGES);
            assertEquals(1, merges.size());
            published = merges.getFirst();
            assertEquals(deviceRoot("d1"), published.retiredCanonId());
            assertEquals(root("u1"), published.winningCanonId());
            assertEquals("e-login", published.causeEventId());
            assertEquals(List.of(new Identifier(USER_ID, "u1"), new Identifier(DOMAIN_USERID, "d1")),
                published.linkingIdentifiers());
        }

        try (var replay = start(new InMemory(store, false))) {
            replay.processElement1(login, 0L);

            assertEquals(List.of(published), sideOutput(replay, IdentityStitcherFunction.MERGES));
        }
    }

    /**
     * A device's second user is refused (IDG-FR-07). The event takes its user's
     * set, the device stays in the first, and the cache does not take the event.
     */
    @Test
    void aRefusedLinkIsNotCached() throws Exception {
        CountingStore store = new CountingStore();
        try (var harness = start(new InMemory(store, false))) {
            send(harness, "d1", "u1");
            send(harness, "d1", "u2");
            send(harness, "d1", null);
            int afterRefusal = store.calls;
            send(harness, "d1", "u2");

            assertTrue(store.calls > afterRefusal);
            assertEquals(List.of(root("u1"), root("u2"), root("u1"), root("u2")), canonIds(harness));
            assertTrue(sideOutput(harness, IdentityStitcherFunction.MERGES).isEmpty());
        }
    }

    @Test
    void aMergeCommittedBeforeAFailureIsStillPublished() throws Exception {
        CountingStore store = new CountingStore();
        try (var harness = start(new InMemory(store, false))) {
            send(harness, "dC", null);
            send(harness, "dA", "u2");
            store.failAfterMerges = 0;
            send(harness, "dC", "u2");

            List<MergeRecord> published = sideOutput(harness, IdentityStitcherFunction.MERGES);
            assertEquals(1, published.size());
            assertEquals(deviceRoot("dC"), published.get(0).retiredCanonId());
            assertEquals(root("u2"), published.get(0).winningCanonId());
        }
    }

    /** IDS-FR-09. */
    @Test
    void aFailedResolutionPublishesTheFallbackAndRecordsNothing() throws Exception {
        CountingStore store = new CountingStore();
        try (var harness = start(new InMemory(store, false))) {
            send(harness, "d1", null);
            int rowsBefore = sideOutput(harness, IdentityStitcherFunction.DEVICE_MAPPINGS).size();
            store.failing = true;
            send(harness, "d1", "u2");
            send(harness, "d2", null);
            store.failing = false;
            send(harness, "d1", null);

            assertEquals(List.of(deviceRoot("d1"), root("u2"), deviceRoot("d2"), deviceRoot("d1")),
                canonIds(harness));
            assertTrue(sideOutput(harness, IdentityStitcherFunction.MERGES).isEmpty());
            assertEquals(rowsBefore, sideOutput(harness, IdentityStitcherFunction.DEVICE_MAPPINGS).size());
            assertTrue(store.graph.identifiers().containsKey(new Identifier(DOMAIN_USERID, "d1")));
            assertFalse(store.graph.identifiers().containsKey(new Identifier(USER_ID, "u2")));
        }
    }

    /**
     * IDS-NFR-06: a slow resolution holds only the events of its own key, which
     * keep their order. Resolutions run on the lookup threads here.
     */
    @Test
    void aSlowResolutionHoldsOnlyTheEventsOfItsOwnDevice() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            CountingStore store = new CountingStore();
            try (var harness = start(new InMemory(store, true))) {
                send(harness, "d2", null);
                awaitOutputs(harness, 1);
                store.gate = new CountDownLatch(1);

                send(harness, "d1", "u1");
                send(harness, "d2", null);
                send(harness, "d1", null);
                assertEquals(List.of(deviceRoot("d2"), deviceRoot("d2")), canonIds(harness));

                store.gate.countDown();
                awaitOutputs(harness, 4);

                assertEquals(List.of(deviceRoot("d2"), deviceRoot("d2"), root("u1"), root("u1")),
                    canonIds(harness));
            }
        });
    }

    /**
     * Records a link on another subtask, as an event of another key would, and
     * returns its resolution.
     */
    private static IdentityGraph.Resolution elsewhere(CountingStore store, String domainUserid, String userId)
        throws SQLException {
        return new IdentityGraph(store.graph, () -> MERGED_AT)
            .resolve(List.of(new Identifier(USER_ID, userId), new Identifier(DOMAIN_USERID, domainUserid)),
                UUID.randomUUID().toString(), MERGED_AT);
    }

    private static MergeRecord merge(String retired, String winner) {
        return merge(retired, winner, MERGED_AT);
    }

    private static MergeRecord merge(String retired, String winner, Instant mergedAt) {
        return new MergeRecord(MergeRecord.mergeIdOf(retired), retired, winner, "e", mergedAt, List.of(), mergedAt);
    }

    static KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent> start(
        IdentityStitcherFunction stitcher) throws Exception {
        return start(stitcher, new HashMapStateBackend(), null);
    }

    static KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent> start(
        IdentityStitcherFunction stitcher, StateBackend backend, OperatorSubtaskState restored) throws Exception {
        var harness = new KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent>(
            new CoBroadcastWithKeyedOperator<>(stitcher, List.of(IdentityStitcherFunction.RETIRED_ROOTS)),
            IdentityStitcherFunction::keyOf, null, Types.STRING);
        harness.setup(EVENT.createSerializer(new SerializerConfigImpl()));
        harness.setStateBackend(backend);
        if (restored != null) harness.initializeState(restored);
        harness.open();
        return harness;
    }

    static ParsedEvent event(String domainUserid, String userId) {
        return event(domainUserid, userId, UUID.randomUUID().toString());
    }

    static ParsedEvent event(String domainUserid, String userId, String eventId) {
        return new ParsedEvent(null, null, null, 0L, 0L, null, "view_page", userId, null, null, null, null,
            domainUserid, null, null, null, eventId);
    }

    static void send(KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent> harness,
        String domainUserid, String userId) throws Exception {
        harness.processElement1(event(domainUserid, userId), 0L);
    }

    /** Advances processing time until the stitcher has published {@code count}. */
    static void awaitOutputs(
        KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent> harness,
        int count) throws Exception {
        while (harness.extractOutputValues().size() < count) {
            Thread.sleep(5);
            harness.setProcessingTime(harness.getProcessingTime() + 5);
        }
    }

    static List<String> canonIds(
        KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent> harness) {
        return harness.extractOutputValues().stream().map(ParsedEvent::canonId).toList();
    }

    private static <T> List<T> sideOutput(
        KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent> harness,
        OutputTag<T> tag) {
        var records = harness.getSideOutput(tag);
        return records == null ? List.of() : records.stream().map(StreamRecord::getValue).toList();
    }

    private static IdentityGraphRow lastRow(
        KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent> harness) {
        return sideOutput(harness, IdentityStitcherFunction.DEVICE_MAPPINGS).getLast();
    }

    static String root(String userId) {
        return USER_ID.derivedRoot(userId);
    }

    static String deviceRoot(String domainUserid) {
        return DOMAIN_USERID.derivedRoot(domainUserid);
    }

    /**
     * The graph in memory, counting its transactions. While {@link #failing} is
     * set every transaction fails; while {@link #gate} is set each waits for it.
     */
    static final class CountingStore implements GraphStore {

        final InMemoryGraphStore graph = new InMemoryGraphStore();
        volatile int calls;
        volatile boolean failing;
        // Set: every transaction after the graph records one more merge fails.
        volatile Integer failAfterMerges;
        volatile CountDownLatch gate;

        @Override
        public <T> T inTransaction(Work<T> work) throws SQLException {
            CountDownLatch waitFor = gate;
            try {
                if (waitFor != null && !waitFor.await(10, TimeUnit.SECONDS)) throw new SQLException("timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SQLException("interrupted");
            }
            synchronized (this) {
                calls++;
            }
            if (failing) throw new SQLException("connection refused");
            Integer armedAt = failAfterMerges;
            if (armedAt != null && graph.merges().size() > armedAt) throw new SQLException("connection lost");
            return graph.inTransaction(work);
        }
    }

    /**
     * The stitcher against a store in memory, resolving on its lookup threads or
     * on the stream's thread.
     */
    static final class InMemory extends IdentityStitcherFunction {

        private static final long serialVersionUID = 1L;

        private final transient GraphStore store;
        private final boolean onLookupThreads;

        InMemory(GraphStore store, boolean onLookupThreads) {
            super(UnreachableDatabase.CONFIG);
            this.store = store;
            this.onLookupThreads = onLookupThreads;
        }

        @Override
        IdentityGraphRepository openIdentityRepository() {
            return UnreachableDatabase.identityGraph();
        }

        @Override
        GraphStore openGraphStore() {
            return store;
        }

        @Override
        Executor openLookupExecutor() {
            return onLookupThreads ? super.openLookupExecutor() : Runnable::run;
        }
    }
}
