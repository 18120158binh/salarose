package com.cdp.platform.jobs.importmetricpass;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.cdp.platform.jobs.importmetricpass.ImportSnapshot.Commit;
import com.cdp.platform.jobs.importmetricpass.ImportSnapshot.EventRow;
import com.cdp.platform.jobs.importmetricpass.ImportSnapshot.ProfileRow;
import com.cdp.platform.shared.db.StoreTestDatabase;

import static com.cdp.platform.jobs.importmetricpass.EventMetricQueryTest.AS_OF;
import static com.cdp.platform.jobs.importmetricpass.EventMetricQueryTest.ORDERS;
import static com.cdp.platform.jobs.importmetricpass.EventMetricQueryTest.definition;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link PostgresImportSnapshot} against a real Postgres (IMP-KI-01): the
 * grouped metric query of every function computes the values a hand count
 * gives, and the snapshot holds one view of the store until it closes
 * (IMP-FR-03).
 */
class PostgresImportSnapshotTest {

    static final String CRM = "33333333-3333-3333-3333-333333333333";
    static final String RUN_1 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1";
    static final String RUN_2 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa2";
    static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private Connection seed;
    private Connection reader;

    @BeforeEach
    void setUp() throws SQLException {
        seed = StoreTestDatabase.importStore();
        StoreTestDatabase
            .truncate(seed, "import_records", "import_profiles", "import_identifiers", "import_run_commits");
        reader = StoreTestDatabase.importStore();
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (reader != null) reader.close();
        if (seed != null) seed.close();
    }

    @Test
    void commitsListsEveryCommitMarker() throws SQLException {
        exec("INSERT INTO import_run_commits (run_id, record_type_id, counts, committed_at) VALUES ('" + RUN_1 + "', '"
            + ORDERS + "', '{}', '2026-11-01T10:00:00Z'), ('" + RUN_2 + "', '" + ORDERS
            + "', '{}', '2026-11-02T10:00:00Z')");

        try (ImportSnapshot snapshot = open()) {
            assertEquals(Set
                .of(new Commit(RUN_1, Instant.parse("2026-11-01T10:00:00Z")),
                    new Commit(RUN_2, Instant.parse("2026-11-02T10:00:00Z"))),
                Set.copyOf(snapshot.commits()));
        }
    }

    @Test
    void eventsComputesEveryFunctionOverItsWindowAndFilters() throws SQLException {
        seedOrders();
        List<MetricDefinition> definitions = List
            .of(definition("orders_all", "COUNT", null, "[]", null),
                definition("orders_30d", "COUNT", null,
                    "[{\"column\":\"status\",\"op\":\"=\",\"value\":\"completed\"}]",
                    30),
                definition("big_30d", "COUNT", null, "[{\"column\":\"total\",\"op\":\">=\",\"value\":20}]", 30),
                definition("since_nov_3", "COUNT", null,
                    "[{\"column\":\"ordered_at\",\"op\":\">\",\"value\":\"2026-11-02\"}]", null),
                definition("spend_30d", "SUM", "total",
                    "[{\"column\":\"status\",\"op\":\"=\",\"value\":\"completed\"}]",
                    30),
                definition("avg_total", "AVG", "total", "[]", null),
                definition("min_total", "MIN", "total", "[]", null),
                definition("max_total", "MAX", "total", "[]", null),
                definition("median_30d", "MEDIAN", "total", "[]", 30),
                definition("statuses", "DISTINCT_COUNT", "status", "[]", null),
                definition("last_status", "LATEST", "status", "[]", null),
                definition("first_order", "FIRST_TIME", null, "[]", null),
                definition("last_order", "LAST_TIME", null, "[]", null));
        Map<String, Map<String, JsonNode>> rows = new HashMap<>();
        List<MetricDefinition> unusable = new ArrayList<>();

        try (ImportSnapshot snapshot = open()) {
            snapshot
                .events(EventMetricQueryTest.orders(), definitions, AS_OF, unusable,
                    row -> rows.put(row.customerKey(), row.values()));
        }

        assertEquals(Set.of("c1", "c2", "c3"), rows.keySet());
        assertEquals(List.of(), unusable);
        Map<String, JsonNode> c1 = rows.get("c1");
        assertEquals(4, c1.get("orders_all").asDouble());
        assertEquals(2, c1.get("orders_30d").asDouble());
        assertEquals(2, c1.get("big_30d").asDouble());
        assertEquals(2, c1.get("since_nov_3").asDouble());
        assertEquals(40, c1.get("spend_30d").asDouble());
        assertEquals(16.25, c1.get("avg_total").asDouble());
        assertEquals(5, c1.get("min_total").asDouble());
        assertEquals(30, c1.get("max_total").asDouble());
        assertEquals(20, c1.get("median_30d").asDouble());
        assertEquals(2, c1.get("statuses").asDouble());
        assertEquals("cancelled", c1.get("last_status").asText());
        assertEquals("2026-06-01T07:00:00+07:00", c1.get("first_order").asText());
        assertEquals("2026-11-06T07:00:00+07:00", c1.get("last_order").asText());
    }

    @Test
    void eventsGivesZeroOrNoValueForACustomerWithNothingInTheWindow() throws SQLException {
        seedOrders();
        List<MetricDefinition> definitions = List
            .of(definition("orders_30d", "COUNT", null, "[]", 30), definition("spend_30d", "SUM", "total", "[]", 30),
                definition("avg_30d", "AVG", "total", "[]", 30), definition("median_30d", "MEDIAN", "total", "[]", 30),
                definition("last_status_30d", "LATEST", "status", "[]", 30),
                definition("last_order_30d", "LAST_TIME", null, "[]", 30),
                definition("avg_total", "AVG", "total", "[]", null));
        Map<String, Map<String, JsonNode>> rows = new HashMap<>();

        try (ImportSnapshot snapshot = open()) {
            snapshot
                .events(EventMetricQueryTest.orders(), definitions, AS_OF, new ArrayList<>(),
                    row -> rows.put(row.customerKey(), row.values()));
        }

        Map<String, JsonNode> c2 = rows.get("c2");
        assertEquals(0, c2.get("orders_30d").asDouble());
        assertEquals(0, c2.get("spend_30d").asDouble());
        assertEquals(5, c2.get("avg_total").asDouble());
        assertEquals(Set.of("orders_30d", "spend_30d", "avg_total"), c2.keySet());
        assertEquals(Set.of("orders_30d", "spend_30d"), rows.get("c3").keySet());
    }

    @Test
    void eventsSkipsADefinitionThatNamesAColumnTheVersionLacks() throws SQLException {
        seedOrders();
        MetricDefinition missing = definition("discount_sum", "SUM", "discount", "[]", 30);
        List<MetricDefinition> unusable = new ArrayList<>();
        List<EventRow> rows = new ArrayList<>();

        try (ImportSnapshot snapshot = open()) {
            snapshot
                .events(EventMetricQueryTest.orders(), List.of(missing, definition("n", "COUNT", null, "[]", null)),
                    AS_OF, unusable, rows::add);
        }

        assertEquals(List.of(missing), unusable);
        assertEquals(3, rows.size());
        assertTrue(rows.stream().allMatch(row -> row.values().keySet().equals(Set.of("n"))));
    }

    @Test
    void profilesReturnsTheDatasetsRowsWithTheirDistinctIdentifiers() throws SQLException {
        exec("INSERT INTO import_profiles (record_type_id, customer_key, data, writer, run_id) VALUES ('" + CRM
            + "', 'c1', '{\"name\":\"An\"}', 'w', '" + RUN_1 + "'), ('" + CRM + "', 'c2', '{}', 'w', '" + RUN_1
            + "'), ('" + ORDERS + "', 'c9', '{}', 'w', '" + RUN_1 + "')");
        identifier(CRM, "c1", "email", "an@x.test", "w1");
        identifier(CRM, "c1", "email", "an@x.test", "w2");
        identifier(CRM, "c1", "email", "an2@x.test", "w1");
        identifier(CRM, "c1", "phone", "+84901", "w1");
        identifier(ORDERS, "c1", "email", "other@x.test", "w1");
        List<ProfileRow> rows = new ArrayList<>();

        try (ImportSnapshot snapshot = open()) {
            snapshot.profiles(CRM, rows::add);
        }

        assertEquals(2, rows.size());
        ProfileRow c1 = rows.stream().filter(row -> row.customerKey().equals("c1")).findFirst().orElseThrow();
        assertEquals("An", c1.data().get("name").asText());
        assertEquals(Set.of("an@x.test", "an2@x.test"), Set.copyOf(c1.emails()));
        assertEquals(2, c1.emails().size());
        assertEquals(List.of("+84901"), c1.phones());
        ProfileRow c2 = rows.stream().filter(row -> row.customerKey().equals("c2")).findFirst().orElseThrow();
        assertEquals(List.of(), c2.emails());
        assertEquals(List.of(), c2.phones());
    }

    @Test
    void sharedIdentifiersNeedTwoCustomerKeys() throws SQLException {
        identifier(CRM, "c1", "email", "both@x.test", "w");
        identifier(CRM, "c2", "email", "both@x.test", "w");
        identifier(CRM, "c1", "phone", "+84901", "w");
        identifier(ORDERS, "c1", "phone", "+84901", "w");
        identifier(CRM, "c1", "email", "solo@x.test", "w");
        identifier(CRM, "c3", "phone", "+84333", "w");
        identifier(CRM, "c4", "phone", "+84333", "w");

        try (ImportSnapshot snapshot = open()) {
            assertEquals(Set.of("email:both@x.test", "phone:+84333"), snapshot.sharedIdentifiers());
        }
    }

    @Test
    void theSnapshotHoldsOneViewUntilItClosesAndTheNextSnapshotSeesTheNewCommit() throws SQLException {
        exec("INSERT INTO import_run_commits (run_id, record_type_id, counts) VALUES ('" + RUN_1 + "', '" + ORDERS
            + "', '{}')");

        try (ImportSnapshot snapshot = open()) {
            assertEquals(1, snapshot.commits().size());
            exec("INSERT INTO import_run_commits (run_id, record_type_id, counts) VALUES ('" + RUN_2 + "', '" + ORDERS
                + "', '{}')");
            assertEquals(1, snapshot.commits().size());
            assertFalse(snapshot.sharedIdentifiers().contains("x"));
        }
        reader.setAutoCommit(true);

        try (ImportSnapshot next = open()) {
            assertEquals(2, next.commits().size());
        }
    }

    private ImportSnapshot open() throws SQLException {
        return PostgresImportSnapshot.open(reader, ZONE);
    }

    private void identifier(String recordType, String customer, String type, String value, String writer)
        throws SQLException {
        exec("INSERT INTO import_identifiers (record_type_id, customer_key, type, value, writer, run_id) VALUES ('"
            + recordType + "', '" + customer + "', '" + type + "', '" + value + "', '" + writer + "', '" + RUN_1
            + "')");
    }

    /**
     * c1 has four records by AS_OF and one after it, c2 one old record, c3 only
     * a record after AS_OF.
     */
    private void seedOrders() throws SQLException {
        record("c1", "r1", "2026-11-01T00:00:00Z", 10, "completed");
        record("c1", "r2", "2026-11-05T00:00:00Z", 30, "completed");
        record("c1", "r3", "2026-11-06T00:00:00Z", 20, "cancelled");
        record("c1", "r4", "2026-12-01T00:00:00Z", 1000, "completed");
        record("c1", "r5", "2026-06-01T00:00:00Z", 5, "completed");
        record("c2", "r6", "2026-06-01T00:00:00Z", 5, "completed");
        record("c3", "r7", "2026-12-01T00:00:00Z", 7, "completed");
        exec("INSERT INTO import_records (record_type_id, record_id, customer_key, event_time, data, writer, run_id) "
            + "VALUES ('" + CRM + "', 'x1', 'c1', '2026-11-01T00:00:00Z', '{\"total\":99}', 'w', '" + RUN_1 + "')");
    }

    private void record(String customer, String id, String time, int total, String status) throws SQLException {
        exec("INSERT INTO import_records (record_type_id, record_id, customer_key, event_time, data, writer, run_id) "
            + "VALUES ('" + ORDERS + "', '" + id + "', '" + customer + "', '" + time + "', '{\"order_id\":\"" + id
            + "\",\"customer_id\":\"" + customer + "\",\"ordered_at\":\"" + time + "\",\"total\":" + total
            + ",\"status\":\"" + status + "\"}', 'w', '" + RUN_1 + "')");
    }

    private void exec(String sql) throws SQLException {
        try (Statement statement = seed.createStatement()) {
            statement.execute(sql);
        }
    }
}
