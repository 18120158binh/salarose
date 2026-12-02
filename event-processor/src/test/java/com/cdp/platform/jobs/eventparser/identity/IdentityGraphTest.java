package com.cdp.platform.jobs.eventparser.identity;

import java.sql.SQLException;
import java.util.List;

import static com.cdp.platform.shared.identity.IdentifierType.DOMAIN_USERID;
import static com.cdp.platform.shared.identity.IdentifierType.EMAIL;
import static com.cdp.platform.shared.identity.IdentifierType.USER_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class IdentityGraphTest extends IdentityGraphScenarios {

    private InMemoryGraphStore store;

    @Override
    GraphStore store() {
        store = new InMemoryGraphStore();
        return store;
    }

    @Test
    void aFailureAfterTheFirstOfTwoMergesCarriesTheCommittedMerge() throws SQLException {
        send(id(USER_ID, "u3"));
        send(id(DOMAIN_USERID, "dA"));
        send(id(EMAIL, "b@x.com"));
        GraphStore failing = new GraphStore() {
            @Override
            public <T> T inTransaction(Work<T> work) throws SQLException {
                if (!store.merges().isEmpty()) throw new SQLException("connection lost");
                return store.inTransaction(work);
            }
        };
        IdentityGraph flaky = new IdentityGraph(failing, () -> NOW);

        IdentityGraph.Failed failed = assertThrows(IdentityGraph.Failed.class, () -> flaky
            .resolve(List.of(id(USER_ID, "u3"), id(DOMAIN_USERID, "dA"), id(EMAIL, "b@x.com")), "e-1", EVENT_TIME));

        assertEquals(1, failed.committed().size());
        assertEquals(root(DOMAIN_USERID, "dA"), failed.committed().get(0).retiredCanonId());
        assertEquals(1, store.merges().size());
    }

    @Test
    void aRootRetiredBetweenTheReadAndTheLockReleasesItsLocksAndStartsAgainFromTheWinner() throws SQLException {
        send(id(USER_ID, "u7"));
        send(id(DOMAIN_USERID, "dX"));
        send(id(DOMAIN_USERID, "dY"));
        String dX = root(DOMAIN_USERID, "dX");
        String dY = root(DOMAIN_USERID, "dY");
        store.beforeLock = () -> store.retireNow(dX, dY);

        String canonId = send(id(USER_ID, "u7"), id(DOMAIN_USERID, "dX")).canonId();

        assertEquals(1, store.retries);
        assertEquals(root(USER_ID, "u7"), canonId);
        assertEquals(root(USER_ID, "u7"), graph.live(dX));
        assertEquals(root(USER_ID, "u7"), graph.live(dY));
        assertTrue(store.identifiers().values().stream().allMatch(root(USER_ID, "u7")::equals));
    }
}
