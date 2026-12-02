package com.cdp.platform.jobs.importapplier;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import com.cdp.platform.jobs.importapplier.Lookups.Contact;
import com.cdp.platform.jobs.importapplier.Lookups.Shared;
import com.cdp.platform.shared.db.StoreTestDatabase;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PostgresLookupsTest {

    private static final String ORDERS = "00000000-0000-0000-0000-0000000000a1";
    private static final String CUSTOMERS = "00000000-0000-0000-0000-0000000000a2";
    private static final String RUN = "10000000-0000-0000-0000-000000000001";

    private Connection main;
    private Connection importStore;
    private PostgresLookups lookups;

    @BeforeEach
    void seed() throws SQLException {
        main = StoreTestDatabase.main();
        importStore = StoreTestDatabase.importStore();
        StoreTestDatabase.truncate(main, "identity_sets", "identity_identifiers");
        StoreTestDatabase.truncate(importStore, "import_records", "import_identifiers");
        lookups = new PostgresLookups(main, importStore);
    }

    @AfterEach
    void close() throws SQLException {
        if (main != null) main.close();
        if (importStore != null) importStore.close();
    }

    private void exec(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private void record(String type, String id) throws SQLException {
        exec(importStore, "INSERT INTO import_records VALUES ('" + type + "', '" + id + "', 'c', now(), NULL, '{}', "
            + "'sk_1', '" + RUN + "')");
    }

    private void identifier(String key, String type, String value) throws SQLException {
        exec(importStore, "INSERT INTO import_identifiers VALUES ('" + ORDERS + "', '" + key + "', '" + type + "', '"
            + value + "', 'sk_1', '" + RUN + "')");
    }

    @Test
    void matchedUserIdsCountsDistinctKnownUserIds() throws SQLException {
        exec(main, "INSERT INTO identity_sets (canon_id) VALUES ('c1'), ('c2'), ('c3')");
        // u3 is held only as a device id, which is not a user_id.
        exec(main, "INSERT INTO identity_identifiers (identifier_type, identifier_value, canon_id) VALUES "
            + "('user_id', 'u1', 'c1'), ('domain_userid', 'd1', 'c1'), ('user_id', 'u2', 'c2'), "
            + "('domain_userid', 'u3', 'c3')");
        assertEquals(2, lookups.matchedUserIds(List.of("u1", "u2", "u3")));
        assertEquals(0, lookups.matchedUserIds(List.of("u3")));
    }

    @Test
    void storedRecordIdsCountsOnlyTheTypesRecords() throws SQLException {
        record(ORDERS, "r1");
        record(ORDERS, "r2");
        record(CUSTOMERS, "r3");
        assertEquals(2, lookups.storedRecordIds(ORDERS, List.of("r1", "r2", "r3", "r9")));
        assertEquals(1, lookups.storedRecordIds(CUSTOMERS, List.of("r1", "r3")));
    }

    @Test
    void storedRecordsCountsEveryRow() throws SQLException {
        assertEquals(0, lookups.storedRecords());
        record(ORDERS, "r1");
        record(CUSTOMERS, "r1");
        assertEquals(2, lookups.storedRecords());
    }

    @Test
    void sharedContactsCountsOnlyContactsAnotherCustomerKeyHolds() throws SQLException {
        identifier("p1", "email", "a@x.io");
        identifier("p2", "email", "a@x.io");
        identifier("p3", "email", "own@x.io");
        identifier("p4", "phone", "+84123");
        Shared shared = lookups
            .sharedContacts(List
                .of(new Contact("p1", "email", "a@x.io"), new Contact("p3", "email", "own@x.io"),
                    new Contact("p5", "phone", "+84123"), new Contact("p6", "phone", "+84999"),
                    new Contact("p4", "phone", "+84123")));
        assertEquals(new Shared(1, 1), shared);
    }
}
