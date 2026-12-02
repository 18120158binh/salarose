package com.cdp.platform.jobs.eventparser.identity;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;

import static com.cdp.platform.shared.identity.IdentifierType.DOMAIN_USERID;
import static com.cdp.platform.shared.identity.IdentifierType.EMAIL;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * The scenarios against a Postgres that holds the migrations, such as the
 * throwaway database of {@code infra/db/test-migrations.sh}. Skipped unless
 * {@code IDENTITY_GRAPH_TEST_JDBC_URL} names one. Each test empties the graph's
 * tables.
 */
@EnabledIfEnvironmentVariable(named = PostgresGraphStoreTest.URL_VARIABLE, matches = ".+")
class PostgresGraphStoreTest extends IdentityGraphScenarios {

    static final String URL_VARIABLE = "IDENTITY_GRAPH_TEST_JDBC_URL";

    private PGSimpleDataSource dataSource;

    @Override
    GraphStore store() throws SQLException {
        dataSource = new PGSimpleDataSource();
        dataSource.setUrl(System.getenv(URL_VARIABLE));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE identity_merges, identity_identifiers, identity_sets");
        }
        return new PostgresGraphStore(dataSource, 0);
    }

    @RepeatedTest(20)
    void twoSubtasksLinkingOneSetAtOnceEndInOneSetWithTwoMergeRecords() throws Exception {
        send(id(DOMAIN_USERID, "dS"), id(EMAIL, "s1@x.com"), id(EMAIL, "s2@x.com"));
        send(id(DOMAIN_USERID, "dP"));
        send(id(DOMAIN_USERID, "dQ"));
        CyclicBarrier start = new CyclicBarrier(2);

        CompletableFuture<String> p = CompletableFuture.supplyAsync(() -> linkAfter(start, "dP", "s1@x.com"));
        CompletableFuture<String> q = CompletableFuture.supplyAsync(() -> linkAfter(start, "dQ", "s2@x.com"));
        p.join();
        q.join();

        Set<String> roots = new HashSet<>();
        for (String device : List.of("dS", "dP", "dQ"))
            roots.add(send(id(DOMAIN_USERID, device)).canonId());
        assertEquals(1, roots.size(), roots.toString());
        assertEquals(2, count("SELECT count(*) FROM identity_merges"));
        assertEquals(0, count("""
            SELECT count(*) FROM identity_identifiers i JOIN identity_sets s USING (canon_id)
            WHERE s.retired_into IS NOT NULL"""));
    }

    private String linkAfter(CyclicBarrier start, String device, String email) {
        try {
            start.await();
            return graph
                .resolve(List.of(id(DOMAIN_USERID, device), id(EMAIL, email)), UUID.randomUUID().toString(),
                    EVENT_TIME)
                .canonId();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int count(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
