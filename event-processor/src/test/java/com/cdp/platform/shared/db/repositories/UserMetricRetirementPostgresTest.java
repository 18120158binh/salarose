package com.cdp.platform.shared.db.repositories;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;

import com.cdp.platform.shared.identity.MergeRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.jooq.Query;
import org.jooq.conf.ParamType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * The profile writer's statements against a Postgres that holds the migrations,
 * such as the throwaway database of {@code infra/db/test-migrations.sh}
 * (IMG-FR-07). Skipped unless {@code USER_METRICS_TEST_JDBC_URL} names one.
 */
@EnabledIfEnvironmentVariable(named = UserMetricRetirementPostgresTest.URL_VARIABLE, matches = ".+")
class UserMetricRetirementPostgresTest {

    static final String URL_VARIABLE = "USER_METRICS_TEST_JDBC_URL";
    private static final String METRIC = "m_view_count";

    private PGSimpleDataSource dataSource;

    @BeforeEach
    void emptyTables() throws SQLException {
        dataSource = new PGSimpleDataSource();
        dataSource.setUrl(System.getenv(URL_VARIABLE));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE user_metrics, identity_merges, identity_identifiers, identity_sets CASCADE");
            statement.execute("""
                INSERT INTO user_metric_definitions (id, name, display_name) VALUES ('%s', '%s', '%s')
                ON CONFLICT DO NOTHING""".formatted(METRIC, METRIC, METRIC));
        }
    }

    @Test
    void retireRemovesTheRetiredRowsAndAReplayedMutationWritesNone() throws SQLException {
        upsert("C1", 7);
        upsert("C2", 4);
        merge("C1", "C2");

        retire("C1");
        upsert("C1", 8);

        assertEquals(0, rows("C1"));
        assertEquals(1, rows("C2"));
    }

    @Test
    void aMutationInFlightThatLandsAfterTheMergeIsRecordedWritesNoRow() throws SQLException {
        merge("C1", "C2");

        upsert("C1", 3);

        assertEquals(0, rows("C1"));
    }

    @Test
    void retireOfAnIdNoMergeRetiredRemovesNothing() throws SQLException {
        upsert("C1", 7);

        retire("C1");

        assertEquals(1, rows("C1"));
    }

    @Test
    void retireTwiceEndsAsRetireOnce() throws SQLException {
        upsert("C1", 7);
        merge("C1", "C2");

        retire("C1");
        retire("C1");

        assertEquals(0, rows("C1"));
    }

    @Test
    void theWinnerKeepsWritingItsSeries() throws SQLException {
        merge("C1", "C2");

        upsert("C2", 5);
        upsert("C2", 9);

        assertEquals(1, rows("C2"));
        assertEquals(9, version("C2"));
    }

    private void upsert(String canonId, long behaviorVersion) throws SQLException {
        execute(UserMetricRepository.upsertQuery(), canonId, METRIC, 0L, "[]", behaviorVersion, canonId);
    }

    private void retire(String canonId) throws SQLException {
        execute(UserMetricRepository.deleteRetiredQuery(), canonId, canonId);
    }

    private void merge(String retired, String winner) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO identity_sets (canon_id) VALUES ('" + winner + "')");
            statement
                .execute("INSERT INTO identity_sets (canon_id, retired_into, retired_at) VALUES ('" + retired
                    + "', '" + winner + "', now())");
        }
        try (Connection connection = dataSource.getConnection();
            PreparedStatement statement = connection.prepareStatement(IdentityMergesTable.INSERT_SQL)) {
            Timestamp now = Timestamp.from(Instant.parse("2026-10-21T10:05:12.611Z"));
            statement.setString(1, retired);
            statement.setString(2, MergeRecord.mergeIdOf(retired));
            statement.setString(3, winner);
            statement.setString(4, "6b0c8f3e-1d2a-4c55-9a77-1f0e2d3c4b5a");
            statement.setTimestamp(5, now);
            statement.setString(6, "[]");
            statement.setTimestamp(7, now);
            statement.executeUpdate();
        }
    }

    private void execute(Query query, Object... values) throws SQLException {
        try (Connection connection = dataSource.getConnection();
            PreparedStatement statement = connection.prepareStatement(query.getSQL(ParamType.INDEXED))) {
            for (int i = 0; i < values.length; i++)
                statement.setObject(i + 1, values[i]);
            statement.executeUpdate();
        }
    }

    private long rows(String canonId) throws SQLException {
        return single("SELECT count(*) FROM user_metrics WHERE canon_id = ?", canonId);
    }

    private long version(String canonId) throws SQLException {
        return single("SELECT last_behavior_version FROM user_metrics WHERE canon_id = ?", canonId);
    }

    private long single(String sql, String canonId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
            PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, canonId);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }
}
