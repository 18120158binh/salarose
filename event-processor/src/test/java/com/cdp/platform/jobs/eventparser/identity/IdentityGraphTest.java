package com.cdp.platform.jobs.eventparser.identity;

import java.sql.SQLException;

import static com.cdp.platform.shared.identity.IdentifierType.DOMAIN_USERID;
import static com.cdp.platform.shared.identity.IdentifierType.USER_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
