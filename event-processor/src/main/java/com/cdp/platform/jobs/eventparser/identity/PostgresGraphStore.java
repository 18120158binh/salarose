package com.cdp.platform.jobs.eventparser.identity;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import javax.sql.DataSource;

import com.cdp.platform.shared.db.repositories.IdentityIdentifiersTable;
import com.cdp.platform.shared.db.repositories.IdentityMergesTable;
import com.cdp.platform.shared.db.repositories.IdentitySetsTable;
import com.cdp.platform.shared.identity.Identifier;
import com.cdp.platform.shared.identity.IdentifierType;
import com.cdp.platform.shared.identity.MergeRecord;

/**
 * The identity graph in the primary Postgres (decision 0060). Reads the
 * primary,
 * never a replica, because a replica can lag the merges (IDG-NFR-04).
 */
final class PostgresGraphStore implements GraphStore {

    /**
     * Deadlock detected, and serialization failure: the transaction can run again.
     */
    private static final Set<String> RETRYABLE = Set.of("40P01", "40001");
    private static final int MAX_ATTEMPTS = 10;

    private final DataSource dataSource;
    private final int readTimeoutMillis;

    /**
     * @param readTimeoutMillis
     *            how long one statement may wait for Postgres before it fails,
     *            or 0 for no limit
     */
    PostgresGraphStore(DataSource dataSource, int readTimeoutMillis) {
        this.dataSource = dataSource;
        this.readTimeoutMillis = readTimeoutMillis;
    }

    @Override
    public <T> T inTransaction(Work<T> work) throws SQLException {
        for (int attempt = 1;; attempt++) {
            try (Connection connection = dataSource.getConnection()) {
                // The pool resets the timeout when the connection returns to it.
                if (readTimeoutMillis > 0) connection.setNetworkTimeout(Runnable::run, readTimeoutMillis);
                connection.setAutoCommit(false);
                try {
                    T result = work.run(new JdbcTransaction(connection));
                    connection.commit();
                    return result;
                } catch (Retry retry) {
                    connection.rollback();
                    if (attempt == MAX_ATTEMPTS) throw new SQLException("identity graph: roots kept moving");
                } catch (SQLException e) {
                    connection.rollback();
                    if (!RETRYABLE.contains(e.getSQLState()) || attempt == MAX_ATTEMPTS) throw e;
                } catch (RuntimeException e) {
                    connection.rollback();
                    throw e;
                }
            }
        }
    }

    private record JdbcTransaction(Connection connection) implements Transaction {

        @Override
        public Map<Identifier, String> roots(Collection<Identifier> identifiers) throws SQLException {
            List<String> types = new ArrayList<>();
            List<String> values = new ArrayList<>();
            for (Identifier identifier : identifiers) {
                types.add(identifier.type().typeName());
                values.add(identifier.value());
            }
            Map<Identifier, String> roots = new HashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(IdentityIdentifiersTable.ROOTS_SQL)) {
                statement.setArray(1, texts(types));
                statement.setArray(2, texts(values));
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        IdentifierType type = IdentifierType
                            .fromName(rows.getString(IdentityIdentifiersTable.IDENTIFIER_TYPE))
                            .orElseThrow();
                        roots
                            .put(new Identifier(type, rows.getString(IdentityIdentifiersTable.IDENTIFIER_VALUE)),
                                rows.getString(IdentityIdentifiersTable.CANON_ID));
                    }
                }
            }
            return roots;
        }

        @Override
        public String retiredInto(String root) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(IdentitySetsTable.RETIRED_INTO_SQL)) {
                statement.setString(1, root);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? rows.getString(1) : null;
                }
            }
        }

        @Override
        public Map<String, String> lock(Collection<String> roots) throws SQLException {
            Map<String, String> retired = new HashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(IdentitySetsTable.LOCK_SQL)) {
                statement.setArray(1, texts(roots));
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        retired
                            .put(rows.getString(IdentitySetsTable.CANON_ID),
                                rows.getString(IdentitySetsTable.RETIRED_INTO));
                    }
                }
            }
            return retired;
        }

        @Override
        public Map<IdentifierType, Integer> counts(String root) throws SQLException {
            Map<IdentifierType, Integer> counts = new EnumMap<>(IdentifierType.class);
            try (PreparedStatement statement = connection.prepareStatement(IdentityIdentifiersTable.COUNTS_SQL)) {
                statement.setString(1, root);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        Optional<IdentifierType> type = IdentifierType
                            .fromName(rows.getString(IdentityIdentifiersTable.IDENTIFIER_TYPE));
                        if (type.isPresent()) counts.put(type.get(), rows.getInt("held"));
                    }
                }
            }
            return counts;
        }

        @Override
        public boolean createSet(String root) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(IdentitySetsTable.CREATE_SQL)) {
                statement.setString(1, root);
                return statement.executeUpdate() == 1;
            }
        }

        @Override
        public boolean insert(Identifier identifier, String root) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(IdentityIdentifiersTable.INSERT_SQL)) {
                statement.setString(1, identifier.type().typeName());
                statement.setString(2, identifier.value());
                statement.setString(3, root);
                return statement.executeUpdate() == 1;
            }
        }

        @Override
        public void retire(String loser, String winner, MergeRecord record) throws SQLException {
            Timestamp at = Timestamp.from(record.mergedAt());
            try (PreparedStatement statement = connection.prepareStatement(IdentitySetsTable.RETIRE_SQL)) {
                statement.setString(1, winner);
                statement.setTimestamp(2, at);
                statement.setString(3, loser);
                if (statement.executeUpdate() != 1) throw new SQLException("identity graph: " + loser + " not live");
            }
            try (PreparedStatement statement = connection.prepareStatement(IdentityIdentifiersTable.MOVE_SQL)) {
                statement.setString(1, winner);
                statement.setTimestamp(2, at);
                statement.setString(3, loser);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(IdentityMergesTable.INSERT_SQL)) {
                statement.setString(1, record.retiredCanonId());
                statement.setString(2, record.mergeId());
                statement.setString(3, record.winningCanonId());
                statement.setString(4, record.causeEventId());
                statement.setTimestamp(5, Timestamp.from(record.causeEventTimestamp()));
                statement.setString(6, IdentityMergesTable.linkingJson(record.linkingIdentifiers()));
                statement.setTimestamp(7, at);
                statement.executeUpdate();
            }
        }

        @Override
        public List<MergeRecord> mergesCausedBy(String eventId) throws SQLException {
            List<MergeRecord> records = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(IdentityMergesTable.CAUSED_BY_SQL)) {
                statement.setString(1, eventId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        records.add(IdentityMergesTable.map(rows));
                    }
                }
            }
            return records;
        }

        private Array texts(Collection<String> values) throws SQLException {
            return connection.createArrayOf("text", values.toArray());
        }
    }
}
