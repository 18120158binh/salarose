package com.cdp.platform.shared.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Connections to the databases that
 * {@code event-processor/scripts/store-test-db.sh} prepares:
 * {@code store_main},
 * migrated from {@code infra/db/migrations} and signed in as {@code cdp}, and
 * {@code store_import}, built from the
 * import store's DDL and signed in as {@code cdp_import}. {@code STORE_TEST_PG}
 * names the server as host:port.
 * Without it a test is skipped, unless {@code STORE_TEST_PG_REQUIRED=true}, as
 * in CI, makes it fail.
 */
public final class StoreTestDatabase {

    private StoreTestDatabase() {
    }

    /** A new connection to {@code store_main} as {@code cdp}. */
    public static Connection main() throws SQLException {
        return connect("store_main", "cdp");
    }

    /** A new connection to {@code store_import} as {@code cdp_import}. */
    public static Connection importStore() throws SQLException {
        return connect("store_import", "cdp_import");
    }

    /**
     * Empties the given tables of {@code connection}'s database, and every table
     * that references them.
     */
    public static void truncate(Connection connection, String... tables) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE " + String.join(", ", tables) + " CASCADE");
        }
    }

    private static Connection connect(String database, String user) throws SQLException {
        String server = System.getenv("STORE_TEST_PG");
        if (server == null || server.isBlank()) {
            if ("true".equals(System.getenv("STORE_TEST_PG_REQUIRED"))) {
                fail("STORE_TEST_PG_REQUIRED is true but STORE_TEST_PG is not set");
            }
            assumeTrue(false, "STORE_TEST_PG is not set; run event-processor/scripts/store-test-db.sh");
        }
        return DriverManager.getConnection("jdbc:postgresql://" + server + "/" + database, user, "");
    }
}
