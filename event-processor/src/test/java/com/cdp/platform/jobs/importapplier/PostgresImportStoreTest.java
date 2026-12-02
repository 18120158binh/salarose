package com.cdp.platform.jobs.importapplier;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.cdp.platform.jobs.importapplier.ImportStore.Row;
import com.cdp.platform.shared.db.StoreTestDatabase;
import com.cdp.platform.shared.models.imports.DatasetVersion.Kind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PostgresImportStoreTest {

    private static final String ORDERS = "00000000-0000-0000-0000-0000000000a1";
    private static final String CUSTOMERS = "00000000-0000-0000-0000-0000000000a2";
    private static final String RUN = "10000000-0000-0000-0000-000000000001";
    private static final String RUN2 = "10000000-0000-0000-0000-000000000002";
    private static final Instant TIME = Instant.parse("2026-11-14T01:00:00Z");

    private Connection connection;
    private Connection reader;
    private PostgresImportStore store;

    @BeforeEach
    void seed() throws SQLException {
        connection = StoreTestDatabase.importStore();
        reader = StoreTestDatabase.importStore();
        StoreTestDatabase
            .truncate(connection, "import_records", "import_profiles", "import_identifiers", "import_run_commits");
        store = new PostgresImportStore(connection);
    }

    @AfterEach
    void close() throws SQLException {
        if (connection != null) {
            if (!connection.getAutoCommit()) connection.rollback();
            connection.close();
        }
        if (reader != null) reader.close();
    }

    private static ObjectNode data(String name, int n) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put(name, n);
        return node;
    }

    private static Row event(String key, int n) {
        return new Row(key, "c-" + key, TIME, null, data("total", n), List.of(), List.of());
    }

    private static Row profile(String key, int n, List<String> emails, List<String> phones) {
        return new Row(key, key, null, null, data("age", n), emails, phones);
    }

    private long count(String table) throws SQLException {
        try (var statement = reader.createStatement();
            ResultSet row = statement.executeQuery("SELECT count(*) FROM " + table)) {
            row.next();
            return row.getLong(1);
        }
    }

    private long identifiers(String key, String type, String value) throws SQLException {
        try (var statement = reader.createStatement();
            ResultSet row = statement
                .executeQuery("SELECT count(*) FROM import_identifiers WHERE customer_key = '" + key + "' AND type = '"
                    + type + "' AND value = '" + value + "'")) {
            row.next();
            return row.getLong(1);
        }
    }

    @Test
    void writingEventsTwiceLeavesTheSameRows() throws SQLException {
        List<Row> rows = List.of(event("r1", 1), event("r2", 2));
        store.write(Kind.EVENT, ORDERS, rows, "sk_1", RUN);
        store.write(Kind.EVENT, ORDERS, rows, "sk_1", RUN);
        assertEquals(2, count("import_records"));
        Map<String, ImportStore.Stored> stored = store.stored(Kind.EVENT, ORDERS, List.of("r1", "r2", "none"));
        assertEquals(Set.of("r1", "r2"), stored.keySet());
        assertEquals(data("total", 1), stored.get("r1").data());
        assertEquals("sk_1", stored.get("r1").writer());
    }

    @Test
    void anEventWriteReplacesTheRowsDataWriterAndRun() throws SQLException {
        store.write(Kind.EVENT, ORDERS, List.of(event("r1", 1)), "sk_1", RUN);
        Row changed = new Row("r1", "c-r1", TIME, TIME.plusSeconds(60), data("total", 9), List.of(), List.of());
        store.write(Kind.EVENT, ORDERS, List.of(changed), "studio", RUN2);
        assertEquals(1, count("import_records"));
        ImportStore.Stored stored = store.stored(Kind.EVENT, ORDERS, List.of("r1")).get("r1");
        assertEquals(data("total", 9), stored.data());
        assertEquals("studio", stored.writer());
        try (var statement = reader.createStatement();
            ResultSet row = statement.executeQuery("SELECT run_id::text, updated_at FROM import_records")) {
            row.next();
            assertEquals(RUN2, row.getString(1));
            assertEquals(TIME.plusSeconds(60), row.getTimestamp(2).toInstant());
        }
    }

    @Test
    void rowsOfAnotherTypeAreNotReadOrRemoved() throws SQLException {
        store.write(Kind.EVENT, ORDERS, List.of(event("r1", 1)), "sk_1", RUN);
        store.write(Kind.EVENT, CUSTOMERS, List.of(event("r1", 2)), "sk_1", RUN);
        assertEquals(data("total", 2), store.stored(Kind.EVENT, CUSTOMERS, List.of("r1")).get("r1").data());
        store.remove(Kind.EVENT, ORDERS, List.of("r1"));
        assertEquals(Map.of(), store.stored(Kind.EVENT, ORDERS, List.of("r1")));
        assertEquals(1, count("import_records"));
    }

    @Test
    void writingProfilesTwiceLeavesOneRowAndOneSetOfIdentifiers() throws SQLException {
        List<Row> rows = List.of(profile("p1", 30, List.of("a@x.io", "b@x.io"), List.of("+84123")));
        store.write(Kind.PROFILE, CUSTOMERS, rows, "sk_1", RUN);
        store.write(Kind.PROFILE, CUSTOMERS, rows, "sk_1", RUN);
        assertEquals(1, count("import_profiles"));
        assertEquals(3, count("import_identifiers"));
    }

    @Test
    void aProfileWriteReplacesTheCustomersIdentifiers() throws SQLException {
        store
            .write(Kind.PROFILE, CUSTOMERS, List.of(profile("p1", 30, List.of("a@x.io"), List.of("+84123"))),
                "sk_1", RUN);
        store.write(Kind.PROFILE, CUSTOMERS, List.of(profile("p1", 31, List.of("c@x.io"), List.of())), "sk_1", RUN2);
        assertEquals(1, count("import_identifiers"));
        assertEquals(1, identifiers("p1", "email", "c@x.io"));
        assertEquals(data("age", 31), store.stored(Kind.PROFILE, CUSTOMERS, List.of("p1")).get("p1").data());
    }

    @Test
    void removingAProfileRemovesItsIdentifiersToo() throws SQLException {
        store
            .write(Kind.PROFILE, CUSTOMERS,
                List.of(profile("p1", 1, List.of("a@x.io"), List.of()), profile("p2", 2, List.of("b@x.io"), List.of())),
                "sk_1", RUN);
        store.remove(Kind.PROFILE, CUSTOMERS, List.of("p1"));
        store.remove(Kind.PROFILE, CUSTOMERS, List.of("p1"));
        assertEquals(1, count("import_profiles"));
        assertEquals(1, count("import_identifiers"));
        assertEquals(1, identifiers("p2", "email", "b@x.io"));
    }

    @Test
    void removeUnkeptDeletesEventRowsNotKeptAndSparesTheWriter() throws SQLException {
        store.write(Kind.EVENT, ORDERS, List.of(event("r1", 1), event("r2", 2), event("r3", 3)), "sk_1", RUN);
        store.write(Kind.EVENT, ORDERS, List.of(event("r4", 4)), "studio", RUN);
        store.begin();
        store.keep(List.of("r1"));
        store.keep(List.of("r1"));
        assertEquals(2, store.removeUnkept(Kind.EVENT, ORDERS, "studio"));
        store.commit(RUN, ORDERS, data("valid", 1));
        assertEquals(Set.of("r1", "r4"), store.stored(Kind.EVENT, ORDERS, List.of("r1", "r2", "r3", "r4")).keySet());
    }

    @Test
    void removeUnkeptForgetsTheMarksSoTheNextCallKeepsNothing() throws SQLException {
        store.write(Kind.EVENT, ORDERS, List.of(event("r1", 1), event("r2", 2)), "sk_1", RUN);
        store.begin();
        store.keep(List.of("r1", "r2"));
        assertEquals(0, store.removeUnkept(Kind.EVENT, ORDERS, "studio"));
        assertEquals(2, store.removeUnkept(Kind.EVENT, ORDERS, "studio"));
        store.rollback();
        assertEquals(2, count("import_records"));
    }

    @Test
    void removeUnkeptOfProfilesRemovesTheirIdentifiersAndOnlyThatType() throws SQLException {
        store
            .write(Kind.PROFILE, CUSTOMERS,
                List.of(profile("p1", 1, List.of("a@x.io"), List.of()), profile("p2", 2, List.of("b@x.io"), List.of())),
                "sk_1", RUN);
        store.write(Kind.PROFILE, ORDERS, List.of(profile("p1", 3, List.of("z@x.io"), List.of())), "sk_1", RUN);
        store.begin();
        store.keep(List.of("p1"));
        assertEquals(1, store.removeUnkept(Kind.PROFILE, CUSTOMERS, "studio"));
        store.commit(RUN, CUSTOMERS, data("valid", 1));
        assertEquals(2, count("import_profiles"));
        assertEquals(2, count("import_identifiers"));
        assertEquals(0, identifiers("p2", "email", "b@x.io"));
        assertEquals(1, identifiers("p1", "email", "z@x.io"));
    }

    @Test
    void clearEmptiesEveryTableOfTheTypeOnly() throws SQLException {
        store.write(Kind.EVENT, ORDERS, List.of(event("r1", 1)), "sk_1", RUN);
        store.write(Kind.PROFILE, ORDERS, List.of(profile("p1", 1, List.of("a@x.io"), List.of())), "sk_1", RUN);
        store.write(Kind.EVENT, CUSTOMERS, List.of(event("r1", 1)), "sk_1", RUN);
        store.clear(ORDERS);
        store.clear(ORDERS);
        assertEquals(1, count("import_records"));
        assertEquals(0, count("import_profiles"));
        assertEquals(0, count("import_identifiers"));
    }

    @Test
    void commitPublishesTheTransactionAndItsMarkerTogether() throws SQLException {
        store.begin();
        store.write(Kind.EVENT, ORDERS, List.of(event("r1", 1)), "sk_1", RUN);
        assertEquals(1, store.records());
        assertEquals(0, count("import_records"));
        assertEquals(Optional.empty(), store.commitMarker(RUN));
        store.commit(RUN, ORDERS, data("valid", 1));
        assertEquals(1, count("import_records"));
        assertEquals(Optional.of(data("valid", 1)), store.commitMarker(RUN));
        assertTrue(connection.getAutoCommit());
    }

    @Test
    void rollbackDropsTheWritesAndLeavesNoMarker() throws SQLException {
        store.write(Kind.EVENT, ORDERS, List.of(event("r0", 0)), "sk_1", RUN);
        store.begin();
        store.write(Kind.EVENT, ORDERS, List.of(event("r1", 1)), "sk_1", RUN2);
        store.rollback();
        store.rollback();
        assertEquals(1, count("import_records"));
        assertEquals(Optional.empty(), store.commitMarker(RUN2));
        assertTrue(connection.getAutoCommit());
    }

    @Test
    void aSecondCommitOfTheSameRunIsRefusedAndRollsBackCleanly() throws SQLException {
        store.begin();
        store.commit(RUN, ORDERS, data("valid", 1));
        store.begin();
        store.write(Kind.EVENT, ORDERS, List.of(event("r1", 1)), "sk_1", RUN);
        assertThrows(SQLException.class, () -> store.commit(RUN, ORDERS, data("valid", 2)));
        store.rollback();
        assertEquals(0, count("import_records"));
        assertEquals(Optional.of(data("valid", 1)), store.commitMarker(RUN));
    }
}
