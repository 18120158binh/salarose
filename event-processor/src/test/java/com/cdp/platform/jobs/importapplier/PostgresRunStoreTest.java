package com.cdp.platform.jobs.importapplier;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.cdp.platform.shared.batch.LockGuard;
import com.cdp.platform.shared.db.StoreTestDatabase;
import com.cdp.platform.shared.models.imports.DatasetVersion;
import com.cdp.platform.shared.utils.JacksonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PostgresRunStoreTest {

    private static final String ORDERS = "00000000-0000-0000-0000-0000000000a1";
    private static final String CUSTOMERS = "00000000-0000-0000-0000-0000000000a2";
    private static final String SHA = "0".repeat(64);

    private Connection main;
    private PostgresRunStore store;

    @BeforeEach
    void seed() throws SQLException {
        main = StoreTestDatabase.main();
        StoreTestDatabase
            .truncate(main, "import_runs", "import_record_type_versions", "import_record_types", "person_tombstones");
        exec("INSERT INTO import_record_types (id, name, display_name, kind, current_version) VALUES "
            + "('" + ORDERS + "', 'orders', 'Orders', 'event', 2), "
            + "('" + CUSTOMERS + "', 'customers', 'Customers', 'profile', 1)");
        String columns = "'[{\"name\":\"id\",\"type\":\"string\"},{\"name\":\"at\",\"type\":\"datetime\"},"
            + "{\"name\":\"who\",\"type\":\"string\"}]'";
        String roles = "'{\"record_id\":\"id\",\"event_time\":\"at\",\"customer_key\":\"who\"}'";
        exec("INSERT INTO import_record_type_versions VALUES ('" + ORDERS + "', 1, " + columns + ", " + roles
            + ", 'incremental', 'UTC', ','), ('" + ORDERS + "', 2, " + columns + ", " + roles
            + ", 'incremental', 'Asia/Ho_Chi_Minh', ';')");
        exec("INSERT INTO import_record_type_versions VALUES ('" + CUSTOMERS
            + "', 1, '[{\"name\":\"k\",\"type\":\"string\"}]', '{\"customer_key\":\"k\"}', 'snapshot', 'UTC', ',')");
        store = new PostgresRunStore(main, LockGuard.none());
    }

    @AfterEach
    void close() throws SQLException {
        if (main != null) main.close();
    }

    private void exec(String sql) throws SQLException {
        try (var statement = main.createStatement()) {
            statement.execute(sql);
        }
    }

    private void run(String id, String type, String source, String state, String extra) throws SQLException {
        String file = source.equals("rederive") ? "" : ", format, byte_size, file_key, stored_sha256";
        String fileValues = source.equals("rederive") ? "" : ", 'csv', 10, 'imports/" + id + ".csv', '" + SHA + "'";
        exec("INSERT INTO import_runs (id, record_type_id, version, source, writer, state" + file
            + (extra.isEmpty() ? "" : ", " + extra.split("=")[0]) + ") VALUES ('" + id + "', '" + type
            + "', 1, '" + source + "', 'sk_1', '" + state + "'" + fileValues
            + (extra.isEmpty() ? "" : ", " + extra.split("=", 2)[1]) + ")");
    }

    private static String id(int n) {
        return "10000000-0000-0000-0000-00000000000" + n;
    }

    private String column(String id, String column) throws SQLException {
        try (PreparedStatement statement = main
            .prepareStatement("SELECT " + column + "::text FROM import_runs WHERE id = ?::uuid")) {
            statement.setString(1, id);
            try (ResultSet row = statement.executeQuery()) {
                row.next();
                return row.getString(1);
            }
        }
    }

    private static ObjectNode counts(int valid) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("valid", valid);
        return node;
    }

    private OpenRun open(String id, String state) {
        return new OpenRun(id, ORDERS, state, "drop", "sk_1", "csv", 10L, "k", SHA, null);
    }

    @Test
    void strandedListsValidatingAndApplyingRunsWithTheirApproval() throws SQLException {
        run(id(1), ORDERS, "drop", "validating", "approved_at=now()");
        run(id(2), ORDERS, "drop", "applying", "");
        run(id(3), ORDERS, "drop", "queued", "");
        List<RunStore.Stranded> stranded = store
            .stranded()
            .stream()
            .sorted((a, b) -> a.id().compareTo(b.id()))
            .toList();
        assertEquals(
            List.of(new RunStore.Stranded(id(1), "validating", true), new RunStore.Stranded(id(2), "applying", false)),
            stranded);
    }

    @Test
    void resetReturnsAStrandedRunToWhereItWaitedAndReplayChangesNothing() throws SQLException {
        run(id(1), ORDERS, "drop", "validating", "approved_at=now()");
        run(id(2), ORDERS, "drop", "applying", "");
        assertTrue(store.reset(new RunStore.Stranded(id(1), "validating", true)));
        assertTrue(store.reset(new RunStore.Stranded(id(2), "applying", false)));
        assertEquals("approved", column(id(1), "state"));
        assertEquals("queued", column(id(2), "state"));
        assertNull(column(id(2), "finished_at"));
        assertFalse(store.reset(new RunStore.Stranded(id(1), "validating", true)));
        assertEquals("approved", column(id(1), "state"));
    }

    @Test
    void markAppliedNeedsApplyingStoresCountsAndConvergesOnReplay() throws SQLException {
        run(id(1), ORDERS, "drop", "applying", "");
        run(id(2), ORDERS, "drop", "validating", "");
        assertFalse(store.markApplied(id(2), counts(5)));
        assertEquals("validating", column(id(2), "state"));
        assertEquals("{}", column(id(2), "counts"));
        assertTrue(store.markApplied(id(1), counts(5)));
        assertFalse(store.markApplied(id(1), counts(9)));
        assertEquals("applied", column(id(1), "state"));
        assertEquals(5, JacksonMapper.readTree(column(id(1), "counts")).get("valid").asInt());
        assertTrue(column(id(1), "finished_at") != null);
    }

    @Test
    void expireUploadsExpiresOnlyUploadsOlderThanFifteenMinutes() throws SQLException {
        run(id(1), ORDERS, "drop", "uploading", "created_at=now() - interval '16 minutes'");
        run(id(2), ORDERS, "drop", "uploading", "created_at=now() - interval '5 minutes'");
        run(id(3), ORDERS, "drop", "queued", "created_at=now() - interval '2 hours'");
        assertEquals(1, store.expireUploads());
        assertEquals("expired", column(id(1), "state"));
        assertTrue(column(id(1), "finished_at") != null);
        assertEquals("uploading", column(id(2), "state"));
        assertEquals("queued", column(id(3), "state"));
        assertEquals(0, store.expireUploads());
    }

    @Test
    void openRunsReadsTheFourStatesTheQueueTakes() throws SQLException {
        run(id(1), ORDERS, "drop", "queued", "confirmed_at='2026-11-14T01:40:00Z'");
        run(id(2), ORDERS, "drop", "approved", "");
        run(id(3), ORDERS, "drop", "quarantined", "");
        run(id(4), ORDERS, "drop", "failed", "");
        run(id(5), ORDERS, "drop", "applied", "");
        run(id(6), ORDERS, "drop", "validating", "");
        run("10000000-0000-0000-0000-000000000007", ORDERS, "rederive", "queued", "");
        List<OpenRun> runs = store.openRuns();
        assertEquals(Set.of(id(1), id(2), id(3), id(4), "10000000-0000-0000-0000-000000000007"),
            Set.copyOf(runs.stream().map(OpenRun::id).toList()));
        OpenRun first = runs.stream().filter(r -> r.id().equals(id(1))).findFirst().orElseThrow();
        assertEquals(new OpenRun(id(1), ORDERS, "queued", "drop", "sk_1", "csv", 10L, "imports/" + id(1) + ".csv",
            SHA, Instant.parse("2026-11-14T01:40:00Z")), first);
        OpenRun rederive = runs.stream().filter(r -> r.source().equals("rederive")).findFirst().orElseThrow();
        assertNull(rederive.byteSize());
        assertNull(rederive.fileKey());
        assertNull(rederive.confirmedAt());
    }

    @Test
    void currentVersionReadsTheVersionTheTypePointsAt() throws SQLException {
        DatasetVersion version = store.currentVersion(ORDERS);
        assertEquals(2, version.version());
        assertEquals(DatasetVersion.Kind.EVENT, version.kind());
        assertEquals(';', version.delimiter());
        assertEquals("Asia/Ho_Chi_Minh", version.timeZone().getId());
        assertEquals(DatasetVersion.DeliveryMode.SNAPSHOT, store.currentVersion(CUSTOMERS).deliveryMode());
    }

    @Test
    void currentVersionRefusesAMissingType() {
        assertThrows(IllegalArgumentException.class,
            () -> store.currentVersion("00000000-0000-0000-0000-0000000000ff"));
    }

    @Test
    void startValidatingMovesAWaitingRunOnceAndRecordsVersionAndStart() throws SQLException {
        run(id(1), ORDERS, "drop", "queued", "reason='old'");
        Optional<Instant> started = store.startValidating(open(id(1), "queued"), 2);
        assertTrue(started.isPresent());
        assertEquals("validating", column(id(1), "state"));
        assertEquals("2", column(id(1), "version"));
        assertNull(column(id(1), "reason"));
        assertEquals(Optional.empty(), store.startValidating(open(id(1), "queued"), 2));
        assertEquals("validating", column(id(1), "state"));
    }

    @Test
    void startValidatingRefusesARunThatLeftTheState() throws SQLException {
        run(id(1), ORDERS, "drop", "discarded", "");
        assertEquals(Optional.empty(), store.startValidating(open(id(1), "queued"), 2));
        assertEquals("discarded", column(id(1), "state"));
        assertEquals("1", column(id(1), "version"));
    }

    @Test
    void quarantineKeepsReasonAndCountsOnlyFromValidating() throws SQLException {
        run(id(1), ORDERS, "drop", "validating", "");
        run(id(2), ORDERS, "drop", "applying", "");
        assertFalse(store.quarantine(id(2), "too many", counts(1)));
        assertEquals("applying", column(id(2), "state"));
        assertTrue(store.quarantine(id(1), "too many", counts(1)));
        assertFalse(store.quarantine(id(1), "again", counts(2)));
        assertEquals("quarantined", column(id(1), "state"));
        assertEquals("too many", column(id(1), "reason"));
        assertEquals(1, JacksonMapper.readTree(column(id(1), "counts")).get("valid").asInt());
    }

    @Test
    void startApplyingNeedsValidating() throws SQLException {
        run(id(1), ORDERS, "drop", "validating", "");
        run(id(2), ORDERS, "drop", "queued", "");
        assertFalse(store.startApplying(id(2)));
        assertEquals("queued", column(id(2), "state"));
        assertTrue(store.startApplying(id(1)));
        assertFalse(store.startApplying(id(1)));
        assertEquals("applying", column(id(1), "state"));
    }

    @Test
    void failNeedsApplyingAndKeepsTheReason() throws SQLException {
        run(id(1), ORDERS, "drop", "applying", "");
        run(id(2), ORDERS, "drop", "validating", "");
        assertFalse(store.fail(id(2), "SQLException"));
        assertEquals("validating", column(id(2), "state"));
        assertTrue(store.fail(id(1), "SQLException"));
        assertFalse(store.fail(id(1), "Other"));
        assertEquals("failed", column(id(1), "state"));
        assertEquals("SQLException", column(id(1), "reason"));
    }

    @Test
    void abandonPutsAValidatingRunBackAndRefusesOthers() throws SQLException {
        run(id(1), ORDERS, "drop", "validating", "");
        run(id(2), ORDERS, "drop", "applying", "");
        assertTrue(store.abandon(id(1), "approved"));
        assertFalse(store.abandon(id(1), "approved"));
        assertFalse(store.abandon(id(2), "queued"));
        assertEquals("approved", column(id(1), "state"));
        assertEquals("applying", column(id(2), "state"));
    }

    @Test
    void appliedRunsListsAppliedSourceKeyRunsOfTheTypeInConfirmedOrder() throws SQLException {
        run(id(1), ORDERS, "drop", "applied", "confirmed_at='2026-11-14T02:00:00Z'");
        run(id(2), ORDERS, "api", "applied", "confirmed_at='2026-11-14T01:00:00Z'");
        run(id(3), ORDERS, "studio", "applied", "confirmed_at='2026-11-14T00:00:00Z'");
        run(id(4), ORDERS, "rederive", "applied", "");
        run(id(5), ORDERS, "drop", "queued", "");
        run(id(6), CUSTOMERS, "drop", "applied", "");
        exec("UPDATE import_runs SET record_type_id = '" + CUSTOMERS + "' WHERE id = '" + id(6) + "'");
        List<RunStore.AppliedRun> runs = store.appliedRuns(ORDERS);
        assertEquals(List.of(id(3), id(2), id(1)), runs.stream().map(RunStore.AppliedRun::id).toList());
        assertEquals(10L, runs.get(0).byteSize());
        assertEquals(SHA, runs.get(0).storedSha256());
    }

    private void snapshotRun(String id, int valid, String finishedAt, String type, String source, int version)
        throws SQLException {
        run(id, type, source, "applied", "counts='{\"valid\": " + valid + "}'::jsonb");
        exec("UPDATE import_runs SET finished_at = '" + finishedAt + "', version = " + version + " WHERE id = '" + id
            + "'");
    }

    @Test
    void lastSnapshotValidTakesTheLatestAppliedSnapshotRun() throws SQLException {
        assertNull(store.lastSnapshotValid(CUSTOMERS));
        snapshotRun(id(1), 10, "2026-11-14T01:00:00Z", CUSTOMERS, "drop", 1);
        snapshotRun(id(2), 20, "2026-11-15T01:00:00Z", CUSTOMERS, "api", 1);
        snapshotRun(id(3), 30, "2026-11-16T01:00:00Z", CUSTOMERS, "studio", 1);
        run(id(4), CUSTOMERS, "drop", "failed", "counts='{\"valid\": 40}'::jsonb");
        assertEquals(20L, store.lastSnapshotValid(CUSTOMERS));
        assertNull(store.lastSnapshotValid(ORDERS));
    }

    @Test
    void lastSnapshotValidIgnoresRunsOfAnIncrementalVersion() throws SQLException {
        snapshotRun(id(1), 10, "2026-11-14T01:00:00Z", ORDERS, "drop", 1);
        assertNull(store.lastSnapshotValid(ORDERS));
    }

    @Test
    void tombstonesReturnsRequestedAndDoneHashes() throws SQLException {
        assertEquals(Set.of(), store.tombstones());
        exec("INSERT INTO person_tombstones (customer_key_hash, requested_by, state) VALUES ('" + "a".repeat(64)
            + "', 'u', 'requested'), ('" + "b".repeat(64) + "', 'u', 'done')");
        assertEquals(Set.of("a".repeat(64), "b".repeat(64)), store.tombstones());
    }

    @Test
    void aLostLockStopsEveryStateChangeBeforeItWrites() throws SQLException {
        run(id(1), ORDERS, "drop", "validating", "");
        Connection lockConnection = StoreTestDatabase.main();
        LockGuard guard = LockGuard.tryAcquire(lockConnection, 0x7e57_0001L);
        PostgresRunStore guarded = new PostgresRunStore(main, guard);
        assertTrue(guarded.startApplying(id(1)));
        lockConnection.close();
        run(id(2), ORDERS, "drop", "validating", "");
        assertThrows(LockGuard.LockLost.class, () -> guarded.startApplying(id(2)));
        assertEquals("validating", column(id(2), "state"));
    }
}
