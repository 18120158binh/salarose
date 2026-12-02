package com.cdp.platform.jobs.segmentpass;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.cdp.platform.jobs.segmentpass.MetricPassWait.MetricPass;
import com.cdp.platform.jobs.segmentpass.PassStore.Member;
import com.cdp.platform.jobs.segmentpass.PassStore.RunTotals;
import com.cdp.platform.shared.db.StoreTestDatabase;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Runs {@link JdbcPassStore} against the migrated {@code store_main}; skipped
 * without STORE_TEST_PG.
 */
class JdbcPassStoreTest {

    private static final String LIVE = "SEG-0000000000000001";
    private static final String GONE = "SEG-0000000000000002";
    private static final Instant NIGHT = Instant.parse("2026-08-03T01:00:00Z");
    private static final Instant LATER = NIGHT.plusSeconds(3600);

    private Connection db;
    private JdbcPassStore store;
    private UUID metricPass;

    @BeforeEach
    void seed() throws SQLException {
        db = StoreTestDatabase.main();
        StoreTestDatabase
            .truncate(db, "segment_import_members", "segment_membership_passes", "customer_attributes",
                "import_metric_passes", "identity_sets", "identity_identifiers", "segments");
        // Another system owns customer_profiles, so the migrations do not create it.
        update("CREATE TABLE IF NOT EXISTS customer_profiles (fid bigint, cardcode text, customer_id text, phone text,"
            + " email text, name text, first_name text, pronoun text, gender text, age double precision, city text,"
            + " env text, cdp_uuid text, network_user_id text, user_time text)");
        update("TRUNCATE customer_profiles");
        metricPass = UUID.randomUUID();
        update("INSERT INTO import_metric_passes (id, as_of, state, finished_at) VALUES ('%s', '%s', 'done', '%s')"
            .formatted(metricPass, NIGHT, NIGHT));
        update("INSERT INTO segments (id, name, conditions_json) VALUES ('%s', 'live', '{\"groups\": []}')"
            .formatted(LIVE));
        store = new JdbcPassStore(StoreTestDatabase.main());
    }

    @AfterEach
    void close() throws SQLException {
        if (store != null) store.close();
        if (db != null) db.close();
    }

    @Test
    void twoLockHoldersYieldOneAndTheLockFreesWhenTheHolderCloses() throws Exception {
        JdbcPassStore other = new JdbcPassStore(StoreTestDatabase.main());
        try {
            assertTrue(store.tryLock());
            assertFalse(other.tryLock());

            store.close();

            assertTrue(other.tryLock());
        } finally {
            other.close();
        }
    }

    @Test
    void applyTwiceLeavesTheSameRowsAndTheFirstSince() throws Exception {
        List<Member> inserts = List.of(new Member(LIVE, "a"), new Member(LIVE, "b"));

        assertArrayEquals(new long[] {2, 0}, store.apply(inserts, List.of(), NIGHT));
        assertArrayEquals(new long[] {0, 0}, store.apply(inserts, List.of(), LATER));

        assertEquals(List.of(LIVE + "|a|" + NIGHT, LIVE + "|b|" + NIGHT), members());
    }

    @Test
    void applyDeletesTheLeaversAndReplayDeletesNothingMore() throws Exception {
        store.apply(List.of(new Member(LIVE, "a"), new Member(LIVE, "b")), List.of(), NIGHT);
        List<Member> leavers = List.of(new Member(LIVE, "a"));

        assertArrayEquals(new long[] {0, 1}, store.apply(List.of(), leavers, LATER));
        assertArrayEquals(new long[] {0, 0}, store.apply(List.of(), leavers, LATER));

        assertEquals(List.of(LIVE + "|b|" + NIGHT), members());
    }

    @Test
    void aFailedApplyRollsBackWholeAndLeavesTheConnectionUsable() throws Exception {
        List<Member> inserts = List.of(new Member(LIVE, "a"), new Member("not-a-segment", "b"));

        assertThrows(SQLException.class, () -> store.apply(inserts, List.of(), NIGHT));

        assertEquals(List.of(), members());
        assertArrayEquals(new long[] {1, 0}, store.apply(List.of(new Member(LIVE, "a")), List.of(), NIGHT));
    }

    @Test
    void deleteStaleRemovesRowsOfDeletedSegmentsTrackedKeysAndGoneKeysOnly() throws Exception {
        attributes("kept");
        attributes("tracked");
        update("INSERT INTO identity_sets (canon_id) VALUES ('c1')");
        update("INSERT INTO identity_identifiers (identifier_type, identifier_value, canon_id) VALUES "
            + "('user_id', 'tracked', 'c1'), ('domain_userid', 'device-only', 'c1')");
        store
            .apply(List
                .of(new Member(LIVE, "kept"), new Member(GONE, "kept"), new Member(LIVE, "tracked"),
                    new Member(LIVE, "no-attributes")),
                List.of(), NIGHT);

        assertEquals(3, store.deleteStale(Set.of(LIVE), 100));
        assertEquals(0, store.deleteStale(Set.of(LIVE), 100));

        assertEquals(List.of(LIVE + "|kept|" + NIGHT), members());
    }

    @Test
    void deleteStaleDeletesNoMoreThanTheLimit() throws Exception {
        store.apply(List.of(new Member(GONE, "a"), new Member(GONE, "b"), new Member(GONE, "c")), List.of(), NIGHT);

        assertEquals(2, store.deleteStale(Set.of(LIVE), 2));
        assertEquals(1, store.deleteStale(Set.of(LIVE), 2));
    }

    @Test
    void failRunningFailsOnlyRunningRecordsAndReplayChangesNothing() throws Exception {
        store.openRun(NIGHT, false, Optional.of(metricPass));
        store.openRun(LATER, true, Optional.empty());
        store.closeRun(LATER, totals("done", LATER));
        Instant crashedAt = LATER.plusSeconds(60);

        assertEquals(1, store.failRunning(crashedAt));
        assertEquals(0, store.failRunning(crashedAt.plusSeconds(60)));

        assertEquals(List.of(NIGHT + "|failed|" + crashedAt, LATER + "|done|" + LATER), runs());
    }

    @Test
    void openRunRecordsTheRunAsRunningWithItsFallbackAndMetricPass() throws Exception {
        store.openRun(NIGHT, true, Optional.of(metricPass));

        assertEquals(List.of(NIGHT + "|running|null"), runs());
        assertEquals(metricPass.toString(), query("SELECT metric_pass_id::text FROM segment_membership_passes").get(0));
        assertEquals("true", query("SELECT fallback::text FROM segment_membership_passes").get(0));
    }

    @Test
    void closeRunTwiceLeavesTheSameRecord() throws Exception {
        store.openRun(NIGHT, false, Optional.empty());
        RunTotals totals = new RunTotals("done", LATER, 5, 2, List.of(GONE), 1, 2.5);

        store.closeRun(NIGHT, totals);
        store.closeRun(NIGHT, totals);

        assertEquals(List.of(NIGHT + "|done|" + LATER), runs());
        assertEquals(List.of("5|2|" + GONE + "|1|2.5"),
            query(
                "SELECT rows_inserted || '|' || rows_deleted || '|' || array_to_string(skipped_segments, ',') || '|' || pauses || '|'"
                    + " || paused_seconds FROM segment_membership_passes"));
    }

    @Test
    void closeRunOfAnUnknownNightChangesNothing() throws Exception {
        store.openRun(NIGHT, false, Optional.empty());

        store.closeRun(LATER, totals("done", LATER));

        assertEquals(List.of(NIGHT + "|running|null"), runs());
    }

    @Test
    void metricPassesReturnsTheLastDayAndTheLatestDoneRow() throws Exception {
        Instant old = NIGHT.minusSeconds(3 * 86400);
        update("INSERT INTO import_metric_passes (id, as_of, state, finished_at) VALUES ('%s', '%s', 'done', '%s')"
            .formatted(UUID.randomUUID(), old, old));
        update("INSERT INTO import_metric_passes (id, as_of, state) VALUES ('%s', '%s', 'running')"
            .formatted(UUID.randomUUID(), NIGHT.plusSeconds(60)));

        List<MetricPass> passes = store.metricPasses(LATER);

        assertEquals(2, passes.size());
        assertTrue(passes.stream().anyMatch(p -> p.id().equals(metricPass) && p.asOf().equals(NIGHT)));
        assertTrue(passes.stream().anyMatch(p -> p.state().equals("running")));
    }

    @Test
    void importedOnlyKeysSkipsTrackedKeysAndPagesInOrder() throws Exception {
        attributes("a");
        attributes("b");
        attributes("c");
        attributes("device-only");
        attributes("tracked");
        update("INSERT INTO identity_sets (canon_id) VALUES ('c1')");
        update("INSERT INTO identity_identifiers (identifier_type, identifier_value, canon_id) VALUES "
            + "('user_id', 'tracked', 'c1'), ('domain_userid', 'device-only', 'c1')");

        assertEquals(List.of("a", "b"), store.importedOnlyKeys("", 2));
        // A key held only as a device id is not a tracked person's user_id.
        assertEquals(List.of("c", "device-only"), store.importedOnlyKeys("b", 2));
    }

    @Test
    void storedSegmentsGroupsTheSegmentsOfEachKey() throws Exception {
        store.apply(List.of(new Member(LIVE, "a"), new Member(GONE, "a"), new Member(LIVE, "b")), List.of(), NIGHT);

        var stored = store.storedSegments(List.of("a", "b", "c"));

        assertEquals(Set.of(LIVE, GONE), stored.get("a"));
        assertEquals(Set.of(LIVE), stored.get("b"));
        assertFalse(stored.containsKey("c"));
    }

    @Test
    void customersCarryTheirProfileAndAttributesBySource() throws Exception {
        attributes("a");
        update("INSERT INTO customer_profiles (cdp_uuid, city, fid) VALUES ('a', 'Hanoi', 7)");

        var customers = store.customers(List.of("a", "b"));

        assertEquals(Set.of("crm"), customers.get("a").attributesBySource().keySet());
        assertEquals(Set.of(), customers.get("b").attributesBySource().keySet());
        assertEquals("Hanoi", customers.get("a").profile().city());
        assertEquals(7L, customers.get("a").profile().fid());
    }

    @Test
    void segmentsReturnsEveryRowWithItsConditionsText() throws Exception {
        var rows = store.segments();

        assertEquals(1, rows.size());
        assertEquals(LIVE, rows.get(0).id());
        assertTrue(rows.get(0).conditionsJson().contains("groups"));
    }

    private static RunTotals totals(String state, Instant finishedAt) {
        return new RunTotals(state, finishedAt, 0, 0, List.of(), 0, 0);
    }

    private void attributes(String key) throws SQLException {
        update("""
            INSERT INTO customer_attributes (customer_key, source_id, attributes, attributes_hash, pass_id)
            VALUES ('%s', 'crm', '{"tier": "gold"}', '%s', '%s')
            """.formatted(key, "0".repeat(64), metricPass));
    }

    private List<String> members() throws SQLException {
        return query(
            "SELECT segment_id || '|' || customer_key || '|' || " + utc("since") + " FROM segment_import_members"
                + " ORDER BY segment_id, customer_key");
    }

    private List<String> runs() throws SQLException {
        return query(
            "SELECT " + utc("as_of") + " || '|' || state || '|' || coalesce(" + utc("finished_at") + ", 'null')"
                + " FROM segment_membership_passes ORDER BY as_of");
    }

    private static String utc(String column) {
        return "to_char(%s AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"')".formatted(column);
    }

    private void update(String sql) throws SQLException {
        try (Statement statement = db.createStatement()) {
            statement.execute(sql);
        }
    }

    private List<String> query(String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (PreparedStatement statement = db.prepareStatement(sql); ResultSet row = statement.executeQuery()) {
            while (row.next())
                rows.add(row.getString(1));
        }
        return rows;
    }
}
