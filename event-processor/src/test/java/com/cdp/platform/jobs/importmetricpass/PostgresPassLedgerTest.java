package com.cdp.platform.jobs.importmetricpass;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.cdp.platform.jobs.importmetricpass.PassLedger.Attempt;
import com.cdp.platform.jobs.importmetricpass.PassLedger.Dataset;
import com.cdp.platform.jobs.importmetricpass.PassLedger.Outcome;
import com.cdp.platform.jobs.importmetricpass.PassLedger.RowKey;
import com.cdp.platform.jobs.importmetricpass.PassLedger.Staged;
import com.cdp.platform.jobs.importmetricpass.PassLedger.Stored;
import com.cdp.platform.jobs.importmetricpass.PassLedger.Written;
import com.cdp.platform.shared.batch.LockGuard;
import com.cdp.platform.shared.batch.WalGovernor;
import com.cdp.platform.shared.db.StoreTestDatabase;
import com.cdp.platform.shared.utils.JacksonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link PostgresPassLedger} against a real Postgres (IMP-KI-01): each
 * transition refuses a wrong state, and a repeated write converges.
 */
class PostgresPassLedgerTest {

    static final String ORDERS = EventMetricQueryTest.ORDERS;
    static final String HASH_A = "a".repeat(64);
    static final String HASH_B = "b".repeat(64);
    static final Instant DAY_1 = Instant.parse("2026-11-01T20:00:00Z");
    static final Instant DAY_2 = Instant.parse("2026-11-02T20:00:00Z");
    static final Instant DAY_3 = Instant.parse("2026-11-03T20:00:00Z");

    private Connection connection;
    private PostgresPassLedger ledger;

    @BeforeEach
    void setUp() throws SQLException {
        connection = StoreTestDatabase.main();
        StoreTestDatabase
            .truncate(connection, "customer_attributes", "import_runs", "import_metric_passes",
                "import_metric_definitions", "import_record_type_versions", "import_record_types", "person_tombstones");
        ledger = new PostgresPassLedger(connection);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (connection != null) connection.close();
    }

    @Test
    void insertTakesAnAsOfOnceAndRefusesWhenAPassHoldsIt() throws SQLException {
        Optional<UUID> first = ledger.insert(DAY_1);

        assertTrue(first.isPresent());
        assertEquals("running", state(first.get()));
        assertEquals(Optional.empty(), ledger.insert(DAY_1));
        assertEquals(1, count("import_metric_passes"));

        UUID done = pass(DAY_2, "done", false);
        assertEquals(Optional.empty(), ledger.insert(DAY_2));
        assertEquals("done", state(done));
    }

    @Test
    void failRunningFailsOnlyRunningPassesAndAReplayChangesNothing() throws SQLException {
        UUID running = pass(DAY_1, "running", false);
        UUID done = pass(DAY_2, "done", false);

        assertEquals(1, ledger.failRunning());
        assertEquals(0, ledger.failRunning());

        assertEquals("failed", state(running));
        assertEquals("crashed", text("SELECT reason FROM import_metric_passes WHERE id = '" + running + "'"));
        assertNotNull(text("SELECT finished_at::text FROM import_metric_passes WHERE id = '" + running + "'"));
        assertEquals("done", state(done));
    }

    @Test
    void retryRequestsListsFailedStampedPassesLatestFirst() throws SQLException {
        UUID older = pass(DAY_1, "failed", true);
        UUID newer = pass(DAY_3, "failed", true);
        pass(DAY_2, "failed", false);

        assertEquals(List.of(new Attempt(newer, DAY_3), new Attempt(older, DAY_1)), ledger.retryRequests());
    }

    @Test
    void laterDoneSeesOnlyADonePassWithALaterAsOf() throws SQLException {
        pass(DAY_2, "done", false);
        pass(DAY_3, "failed", false);

        assertTrue(ledger.laterDone(DAY_1));
        assertFalse(ledger.laterDone(DAY_2));
        assertFalse(ledger.laterDone(DAY_3));
    }

    @Test
    void refuseRetryClearsTheStampOfAFailedPassOnly() throws SQLException {
        UUID failed = pass(DAY_1, "failed", true);
        UUID running = pass(DAY_2, "running", true);

        ledger.refuseRetry(failed);
        ledger.refuseRetry(failed);
        ledger.refuseRetry(running);

        assertNull(text("SELECT retry_requested_at::text FROM import_metric_passes WHERE id = '" + failed + "'"));
        assertEquals("failed", state(failed));
        assertNotNull(text("SELECT retry_requested_at::text FROM import_metric_passes WHERE id = '" + running + "'"));
    }

    @Test
    void startRetryMovesAStampedFailedPassToRunningOnce() throws SQLException {
        UUID failed = pass(DAY_1, "failed", true);
        exec("UPDATE import_metric_passes SET reason = 'boom', finished_at = now() WHERE id = '" + failed + "'");

        assertTrue(ledger.startRetry(failed));
        assertFalse(ledger.startRetry(failed));

        assertEquals("running", state(failed));
        assertNull(text("SELECT retry_requested_at::text FROM import_metric_passes WHERE id = '" + failed + "'"));
        assertNull(text("SELECT reason FROM import_metric_passes WHERE id = '" + failed + "'"));
        assertNull(text("SELECT finished_at::text FROM import_metric_passes WHERE id = '" + failed + "'"));
    }

    @Test
    void startRetryRefusesAPassThatIsNotInTheRetryRequestedState() throws SQLException {
        UUID unstamped = pass(DAY_1, "failed", false);
        UUID running = pass(DAY_2, "running", true);
        UUID done = pass(DAY_3, "done", true);

        assertFalse(ledger.startRetry(unstamped));
        assertFalse(ledger.startRetry(running));
        assertFalse(ledger.startRetry(done));
        assertFalse(ledger.startRetry(UUID.randomUUID()));

        assertEquals("failed", state(unstamped));
        assertEquals("done", state(done));
    }

    @Test
    void startRetryRefusesWhenALaterPassIsDone() throws SQLException {
        UUID failed = pass(DAY_1, "failed", true);
        pass(DAY_2, "done", false);

        assertFalse(ledger.startRetry(failed));

        assertEquals("failed", state(failed));
        assertNotNull(text("SELECT retry_requested_at::text FROM import_metric_passes WHERE id = '" + failed + "'"));
    }

    @Test
    void upsertWritesRowsAndARepeatLeavesThemUntouched() throws SQLException {
        UUID passId = pass(DAY_1, "running", false);
        List<Staged> rows = List
            .of(staged("c1", "orders", "{\"n\":1}", HASH_A), staged("c2", "orders", "{\"n\":2}", HASH_A));

        Written first = ledger.upsert(passId, rows);
        String updatedAt = text("SELECT min(updated_at)::text FROM customer_attributes");
        Written second = ledger.upsert(passId, rows);

        assertEquals(2, first.rows());
        assertTrue(first.walBytes() > 0);
        assertEquals(2, second.rows());
        assertEquals(2, count("customer_attributes"));
        assertEquals(updatedAt, text("SELECT min(updated_at)::text FROM customer_attributes"));
        assertEquals("{\"n\": 1}", text("SELECT attributes::text FROM customer_attributes WHERE customer_key = 'c1'"));
    }

    @Test
    void upsertRewritesARowOnlyWhenItsHashChanged() throws SQLException {
        UUID first = pass(DAY_1, "done", false);
        UUID second = pass(DAY_2, "running", false);
        ledger
            .upsert(first, List.of(staged("c1", "orders", "{\"n\":1}", HASH_A), staged("c2", "orders", "{}", HASH_A)));

        ledger
            .upsert(second, List.of(staged("c1", "orders", "{\"n\":9}", HASH_B), staged("c2", "orders", "{}", HASH_A)));

        assertEquals(second.toString(),
            text("SELECT pass_id::text FROM customer_attributes WHERE customer_key = 'c1'"));
        assertEquals("{\"n\": 9}", text("SELECT attributes::text FROM customer_attributes WHERE customer_key = 'c1'"));
        assertEquals(first.toString(), text("SELECT pass_id::text FROM customer_attributes WHERE customer_key = 'c2'"));
    }

    @Test
    void deleteRemovesTheNamedRowsAndARepeatRemovesNothingMore() throws SQLException {
        UUID passId = pass(DAY_1, "running", false);
        ledger
            .upsert(passId,
                List
                    .of(staged("c1", "orders", "{}", HASH_A), staged("c1", "profile", "{}", HASH_A),
                        staged("c2", "orders", "{}", HASH_A)));
        List<RowKey> gone = List.of(new RowKey("c1", "orders"));

        assertEquals(1, ledger.delete(gone).rows());
        ledger.delete(gone);

        assertEquals(Set.of("c1:profile", "c2:orders"), keys());
    }

    @Test
    void deleteCustomersRemovesEverySourceOfTheCustomersAndCountsThem() throws SQLException {
        UUID passId = pass(DAY_1, "running", false);
        ledger
            .upsert(passId,
                List
                    .of(staged("c1", "orders", "{}", HASH_A), staged("c1", "profile", "{}", HASH_A),
                        staged("c2", "orders", "{}", HASH_A), staged("c3", "orders", "{}", HASH_A)));

        Written first = ledger.deleteCustomers(List.of("c1", "c2"));
        Written replay = ledger.deleteCustomers(List.of("c1", "c2"));

        assertEquals(3, first.rows());
        assertTrue(first.walBytes() > 0);
        assertEquals(0, replay.rows());
        assertEquals(Set.of("c3:orders"), keys());
    }

    @Test
    void finishMovesThePassToDoneAndStampsOnlyRunsWithoutAFirstPass() throws SQLException {
        UUID earlier = pass(DAY_1, "done", false);
        UUID passId = pass(DAY_2, "running", false);
        String fresh = run("applied", null);
        String stamped = run("applied", earlier);
        String excluded = run("applied", null);
        Outcome outcome = outcome(7, 900);

        ledger.finish(passId, outcome, List.of(fresh, stamped));

        assertEquals("done", state(passId));
        assertEquals("7", text("SELECT changed_rows::text FROM import_metric_passes WHERE id = '" + passId + "'"));
        assertEquals("900", text("SELECT wal_bytes::text FROM import_metric_passes WHERE id = '" + passId + "'"));
        assertEquals("{\"changed\": 7}",
            text("SELECT counts::text FROM import_metric_passes WHERE id = '" + passId + "'"));
        assertEquals(passId.toString(), text("SELECT first_pass_id::text FROM import_runs WHERE id = '" + fresh + "'"));
        assertEquals(earlier.toString(),
            text("SELECT first_pass_id::text FROM import_runs WHERE id = '" + stamped + "'"));
        assertNull(text("SELECT first_pass_id::text FROM import_runs WHERE id = '" + excluded + "'"));
    }

    @Test
    void finishOnAPassThatIsNotRunningThrowsAndChangesNothing() throws SQLException {
        UUID passId = pass(DAY_1, "running", false);
        String run = run("applied", null);
        ledger.finish(passId, outcome(1, 1), List.of());

        assertThrows(IllegalStateException.class, () -> ledger.finish(passId, outcome(2, 2), List.of(run)));

        assertEquals("1", text("SELECT changed_rows::text FROM import_metric_passes WHERE id = '" + passId + "'"));
        assertNull(text("SELECT first_pass_id::text FROM import_runs WHERE id = '" + run + "'"));
        assertTrue(connection.getAutoCommit());
    }

    @Test
    void finishRecordsThePausesAndTheLastRunFinishedAt() throws SQLException {
        UUID passId = pass(DAY_1, "running", false);
        Instant finished = Instant.parse("2026-11-01T19:00:00Z");
        WalGovernor.Pause pause = new WalGovernor.Pause(DAY_1, DAY_2, "wal");

        ledger
            .finish(passId,
                new Outcome(0, 0, JacksonMapper.instance().createObjectNode(), List.of(pause), Optional.of(finished)),
                List.of());

        assertEquals("[{\"end\": \"" + DAY_2 + "\", \"start\": \"" + DAY_1 + "\", \"reason\": \"wal\"}]",
            text("SELECT pauses::text FROM import_metric_passes WHERE id = '" + passId + "'"));
        assertEquals(1, count("import_metric_passes WHERE last_run_finished_at = '" + finished + "'"));
    }

    @Test
    void failRecordsTheReasonAndOnlyFromRunning() throws SQLException {
        UUID running = pass(DAY_1, "running", false);
        UUID done = pass(DAY_2, "done", false);

        ledger.fail(running, "boom", outcome(3, 30));
        ledger.fail(done, "late", outcome(3, 30));

        assertEquals("failed", state(running));
        assertEquals("boom", text("SELECT reason FROM import_metric_passes WHERE id = '" + running + "'"));
        assertEquals("3", text("SELECT changed_rows::text FROM import_metric_passes WHERE id = '" + running + "'"));
        assertEquals("done", state(done));
        assertNull(text("SELECT reason FROM import_metric_passes WHERE id = '" + done + "'"));
    }

    @Test
    void datasetsReturnsTheCurrentVersionAndNamesAnUnreadableOne() throws SQLException {
        String broken = "22222222-2222-2222-2222-222222222222";
        recordType(ORDERS, "orders", 2,
            "[{\"name\":\"id\",\"type\":\"string\"},{\"name\":\"at\",\"type\":\"datetime\"}]",
            "{\"customer_key\":\"id\",\"record_id\":\"id\",\"event_time\":\"at\"}");
        recordType(broken, "broken", 1, "[{\"name\":\"id\",\"type\":\"bogus\"}]", "{}");
        exec("INSERT INTO import_record_type_versions (record_type_id, version, columns, roles, delivery_mode, "
            + "time_zone, delimiter) VALUES ('" + ORDERS + "', 1, '[]', '{}', 'snapshot', 'UTC', ',')");

        Set<String> unreadable = new HashSet<>();
        List<Dataset> datasets = ledger.datasets(unreadable);

        assertEquals(1, datasets.size());
        assertEquals("orders", datasets.getFirst().name());
        assertEquals(2, datasets.getFirst().version().version());
        assertEquals(Set.of("broken"), unreadable);
    }

    @Test
    void definitionsSkipsARowThatDoesNotParse() throws SQLException {
        recordType(ORDERS, "orders", 1, "[{\"name\":\"total\",\"type\":\"number\"}]", "{}");
        exec("INSERT INTO import_metric_definitions (record_type_id, name, display_name, function, \"column\", "
            + "window_days, archived_at) VALUES ('" + ORDERS + "', 'spend', 'Spend', 'SUM', 'total', 30, NULL), ('"
            + ORDERS + "', 'old', 'Old', 'COUNT', NULL, NULL, now())");
        exec(
            "INSERT INTO import_metric_definitions (record_type_id, name, display_name, function, \"column\", filters) "
                + "VALUES ('" + ORDERS + "', 'bad', 'Bad', 'COUNT', NULL, '[{\"op\":\"=\"}]')");

        List<MetricDefinition> definitions = ledger.definitions();

        assertEquals(Set.of("spend", "old"), names(definitions));
        MetricDefinition spend = definitions.stream().filter(d -> d.name().equals("spend")).findFirst().orElseThrow();
        assertEquals(30, spend.windowDays().getAsInt());
        assertFalse(spend.archived());
        assertTrue(definitions.stream().filter(d -> d.name().equals("old")).findFirst().orElseThrow().archived());
    }

    @Test
    void storedRowsReturnsEveryHashAndArchivedKeysOnlyForTheNamedSources() throws SQLException {
        UUID passId = pass(DAY_1, "running", false);
        ledger
            .upsert(passId,
                List
                    .of(staged("c1", "orders", "{\"spend\":5,\"kept\":1}", HASH_A),
                        staged("c1", "profile", "{\"x\":1}", HASH_B)));

        Map<RowKey, Stored> stored = ledger.storedRows(Map.of("orders", Set.of("spend", "absent")));

        assertEquals(HASH_A, stored.get(new RowKey("c1", "orders")).hash());
        assertEquals("{\"spend\":5}", stored.get(new RowKey("c1", "orders")).archived().toString());
        assertEquals(HASH_B, stored.get(new RowKey("c1", "profile")).hash());
        assertNull(stored.get(new RowKey("c1", "profile")).archived());
        assertTrue(connection.getAutoCommit());
    }

    @Test
    void tombstoneHashesReturnsEveryHash() throws SQLException {
        exec("INSERT INTO person_tombstones (customer_key_hash, requested_by, state) VALUES ('" + HASH_A
            + "', 'u', 'requested'), ('" + HASH_B + "', 'u', 'done')");

        assertEquals(Set.of(HASH_A, HASH_B), ledger.tombstoneHashes());
    }

    @Test
    void twoConnectionsContendForThePassLockAndOneHoldsIt() throws SQLException {
        try (Connection holder = StoreTestDatabase.main(); Connection rival = StoreTestDatabase.main()) {
            assertNotNull(LockGuard.tryAcquire(holder, LockGuard.IMPORT_METRIC_PASS));
            assertNull(LockGuard.tryAcquire(rival, LockGuard.IMPORT_METRIC_PASS));
        }
        try (Connection next = StoreTestDatabase.main()) {
            assertNotNull(LockGuard.tryAcquire(next, LockGuard.IMPORT_METRIC_PASS));
        }
    }

    private static Staged staged(String customer, String source, String attributes, String hash) {
        return new Staged(new RowKey(customer, source), attributes, hash);
    }

    private static Outcome outcome(long changed, long wal) {
        var counts = JacksonMapper.instance().createObjectNode().put("changed", changed);
        return new Outcome(changed, wal, counts, List.of(), Optional.empty());
    }

    private static Set<String> names(List<MetricDefinition> definitions) {
        Set<String> names = new HashSet<>();
        definitions.forEach(definition -> names.add(definition.name()));
        return names;
    }

    private UUID pass(Instant asOf, String state, boolean retryRequested) throws SQLException {
        try (PreparedStatement statement = connection
            .prepareStatement("INSERT INTO import_metric_passes (as_of, state, retry_requested_at) VALUES (?, ?, "
                + (retryRequested ? "now()" : "NULL") + ") RETURNING id")) {
            statement.setTimestamp(1, Timestamp.from(asOf));
            statement.setString(2, state);
            try (ResultSet row = statement.executeQuery()) {
                row.next();
                return row.getObject(1, UUID.class);
            }
        }
    }

    private void recordType(String id, String name, int version, String columns, String roles) throws SQLException {
        exec("INSERT INTO import_record_types (id, name, display_name, kind, current_version) VALUES ('" + id + "', '"
            + name + "', '" + name + "', 'event', " + version + ")");
        exec("INSERT INTO import_record_type_versions (record_type_id, version, columns, roles, delivery_mode, "
            + "time_zone, delimiter) VALUES ('" + id + "', " + version + ", '" + columns.replace("'", "''") + "', '"
            + roles + "', 'incremental', 'UTC', ',')");
    }

    private String run(String state, UUID firstPass) throws SQLException {
        if (count("import_record_types") == 0) {
            recordType(ORDERS, "orders", 1, "[]", "{}");
        }
        UUID id = UUID.randomUUID();
        exec("INSERT INTO import_runs (id, record_type_id, version, source, writer, format, byte_size, file_key, "
            + "sha256, state, first_pass_id) VALUES ('" + id + "', '" + ORDERS + "', 1, 'api', 'w', 'csv', 1, 'k', '"
            + "0".repeat(64) + "', '" + state + "', " + (firstPass == null ? "NULL" : "'" + firstPass + "'") + ")");
        return id.toString();
    }

    private Set<String> keys() throws SQLException {
        Set<String> keys = new HashSet<>();
        try (Statement statement = connection.createStatement();
            ResultSet rows = statement
                .executeQuery("SELECT customer_key || ':' || source_id FROM customer_attributes")) {
            while (rows.next())
                keys.add(rows.getString(1));
        }
        return keys;
    }

    private String state(UUID id) throws SQLException {
        return text("SELECT state FROM import_metric_passes WHERE id = '" + id + "'");
    }

    private int count(String from) throws SQLException {
        return Integer.parseInt(text("SELECT count(*) FROM " + from));
    }

    private String text(String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }

    private void exec(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
