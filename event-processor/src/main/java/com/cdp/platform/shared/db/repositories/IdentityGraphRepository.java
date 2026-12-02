package com.cdp.platform.shared.db.repositories;

import java.time.Duration;

import javax.sql.DataSource;

import org.apache.flink.util.TimeUtils;

import com.cdp.platform.shared.config.DatabaseConfig;
import com.cdp.platform.shared.config.EnvironmentSettings;
import com.cdp.platform.shared.utils.JdbcUtil;

import com.zaxxer.hikari.HikariDataSource;

/**
 * The event parse job's pool on the primary, which the identity graph's
 * transactions use.
 */
public final class IdentityGraphRepository extends AbstractDatabaseRepository {

    private static final String LOOKUP_CONCURRENCY_VARIABLE = "IDENTITY_LOOKUP_CONCURRENCY";
    private static final int DEFAULT_LOOKUP_CONCURRENCY = 4;
    // Each subtask holds this many primary connections, so a typo must not open
    // hundreds.
    private static final int MAX_LOOKUP_CONCURRENCY = 32;

    IdentityGraphRepository(HikariDataSource dataSource) {
        super(dataSource);
    }

    /**
     * Opens a pool on the primary, because a lagging replica would hide merges
     * (IDG-NFR-04). A lookup waits at most
     * {@code IDENTITY_LOOKUP_TIMEOUT} for a connection, and again for the read.
     * The pool holds {@code IDENTITY_LOOKUP_CONCURRENCY} connections.
     */
    public static IdentityGraphRepository open(DatabaseConfig database) {
        Duration lookupTimeout = TimeUtils
            .parseDuration(System.getenv().getOrDefault("IDENTITY_LOOKUP_TIMEOUT", "1s"));
        int concurrency = lookupConcurrency(EnvironmentSettings.system());
        return new IdentityGraphRepository(JdbcUtil
            .createDataSource(database.jdbcUrl(), database.user(), database.password(), concurrency,
                lookupTimeout));
    }

    /**
     * {@code IDENTITY_LOOKUP_CONCURRENCY}: a whole number from 1 to
     * {@link #MAX_LOOKUP_CONCURRENCY}, 4 when unset or blank. Any other value
     * stops the job at startup with the variable's name.
     */
    static int lookupConcurrency(EnvironmentSettings settings) {
        int concurrency = settings.positiveInt(LOOKUP_CONCURRENCY_VARIABLE, DEFAULT_LOOKUP_CONCURRENCY);
        if (concurrency > MAX_LOOKUP_CONCURRENCY)
            throw new IllegalArgumentException(LOOKUP_CONCURRENCY_VARIABLE + " must be at most "
                + MAX_LOOKUP_CONCURRENCY + ", but is " + concurrency);
        return concurrency;
    }

    /** How many lookups can run at once, one per pooled connection. */
    public int lookupConcurrency() {
        return dataSource.getMaximumPoolSize();
    }

    /** How long a lookup waits for a connection. */
    public int lookupTimeoutMillis() {
        return (int) dataSource.getConnectionTimeout();
    }

    /** The pool the identity graph's transactions run on. */
    public DataSource dataSource() {
        return dataSource;
    }
}
