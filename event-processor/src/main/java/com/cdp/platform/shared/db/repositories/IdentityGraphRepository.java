package com.cdp.platform.shared.db.repositories;

import java.time.Duration;

import javax.sql.DataSource;

import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.connector.jdbc.JdbcExecutionOptions;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.util.TimeUtils;

import com.cdp.platform.shared.config.DatabaseConfig;
import com.cdp.platform.shared.config.EnvironmentSettings;
import com.cdp.platform.shared.db.sinks.BatchingJdbcSink;
import com.cdp.platform.shared.db.sinks.JdbcSinkOptions;
import com.cdp.platform.shared.models.db.IdentityGraphRow;
import com.cdp.platform.shared.utils.JdbcUtil;

import com.zaxxer.hikari.HikariDataSource;
import org.jooq.conf.ParamType;

/**
 * The event parse job's pool on the primary, which the identity graph's
 * transactions use, and the sink of {@code identity_graph} rows.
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

    /**
     * Upserts one row per device. The stream is keyed by {@code domain_userid}, so
     * one subtask writes each row. A batch holds one row per device, because
     * Postgres rejects a multi-row upsert that touches one row twice.
     */
    public static void attach(DataStream<IdentityGraphRow> mappings, DatabaseConfig database,
        JdbcExecutionOptions batches) {
        mappings
            .keyBy(IdentityGraphRow::domainUserid, Types.STRING)
            .sinkTo(new BatchingJdbcSink<>(IdentityGraphTable.upsertQuery().getSQL(ParamType.INDEXED),
                IdentityGraphTable::bind, batches, JdbcSinkOptions.connection(database),
                mapping -> "domainUserid=" + mapping.domainUserid(), IdentityGraphRow::domainUserid,
                IdentityGraphRepository::mergeInOrder))
            .name("Postgres Identity Graph Sink")
            .uid("postgres-identity-graph-sink");
    }

    /**
     * The row whose upsert has the same result as upserting {@code earlier} and
     * then {@code later}: the later {@code canon_id}, and the latest non-null
     * {@code user_id}.
     */
    static IdentityGraphRow mergeInOrder(IdentityGraphRow earlier, IdentityGraphRow later) {
        if (later.userId() != null) return later;
        return new IdentityGraphRow(later.domainUserid(), earlier.userId(), later.canonId());
    }
}
