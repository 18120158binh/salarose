package com.cdp.platform.jobs.eventparser.identity;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.cdp.platform.jobs.eventparser.identity.IdentityGraph.Refusal;
import com.cdp.platform.jobs.eventparser.identity.IdentityGraph.Resolution;
import com.cdp.platform.shared.identity.Identifier;
import com.cdp.platform.shared.identity.IdentifierType;
import com.cdp.platform.shared.identity.MergeRecord;

import static com.cdp.platform.shared.identity.IdentifierType.DOMAIN_USERID;
import static com.cdp.platform.shared.identity.IdentifierType.EMAIL;
import static com.cdp.platform.shared.identity.IdentifierType.USER_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The identity graph contract's acceptance criteria, run against each store.
 */
abstract class IdentityGraphScenarios {

    static final Instant EVENT_TIME = Instant.parse("2026-12-02T10:05:12.400Z");
    static final Instant NOW = Instant.parse("2026-12-02T10:05:12.611Z");

    IdentityGraph graph;

    abstract GraphStore store() throws SQLException;

    @BeforeEach
    void openGraph() throws SQLException {
        graph = new IdentityGraph(store(), () -> NOW);
    }

    static Identifier id(IdentifierType type, String value) {
        return new Identifier(type, value);
    }

    static String root(IdentifierType type, String value) {
        return type.derivedRoot(value);
    }

    Resolution send(Identifier... identifiers) throws SQLException {
        return send(UUID.randomUUID().toString(), identifiers);
    }

    Resolution send(String eventId, Identifier... identifiers) throws SQLException {
        return graph.resolve(List.of(identifiers), eventId, EVENT_TIME);
    }

    @Test
    void aUserAndADeviceWithOneValueStayApartWithoutALinkingEvent() throws SQLException {
        String user = send(id(DOMAIN_USERID, "d1"), id(USER_ID, "abc")).canonId();
        String device = send(id(DOMAIN_USERID, "abc")).canonId();

        assertEquals(root(USER_ID, "abc"), user);
        assertEquals(root(DOMAIN_USERID, "abc"), device);
    }

    @Test
    void anAnonymousDeviceRetiresIntoTheUserWhoLogsInOnIt() throws SQLException {
        send(id(DOMAIN_USERID, "dA"), id(USER_ID, "u2"));
        send(id(DOMAIN_USERID, "dC"));

        Resolution login = send(id(DOMAIN_USERID, "dC"), id(USER_ID, "u2"));

        assertEquals(root(USER_ID, "u2"), login.canonId());
        assertEquals(1, login.merges().size());
        assertEquals(root(DOMAIN_USERID, "dC"), login.merges().get(0).retiredCanonId());
        assertEquals(root(USER_ID, "u2"), send(id(DOMAIN_USERID, "dA")).canonId());
        assertEquals(root(USER_ID, "u2"), send(id(DOMAIN_USERID, "dC")).canonId());
    }

    @Test
    void aSecondAccountOnASharedDeviceIsRefusedAndKeepsItsOwnSet() throws SQLException {
        send(id(DOMAIN_USERID, "dS"), id(USER_ID, "u1"));
        send(id(DOMAIN_USERID, "dA"), id(USER_ID, "u2"));

        Resolution shared = send(id(DOMAIN_USERID, "dS"), id(USER_ID, "u2"));

        assertEquals(root(USER_ID, "u2"), shared.canonId());
        assertTrue(shared.merges().isEmpty());
        assertEquals(1, shared.refusals().size());
        assertEquals(Refusal.LIMIT, shared.refusals().get(0).reason());
        assertEquals(USER_ID, shared.refusals().get(0).type());
        assertEquals(root(USER_ID, "u1"), send(id(DOMAIN_USERID, "dS")).canonId());
    }

    @Test
    void aSixthEmailIsRefused() throws SQLException {
        send(id(USER_ID, "u1"), id(EMAIL, "a1@x.com"), id(EMAIL, "a2@x.com"), id(EMAIL, "a3@x.com"),
            id(EMAIL, "a4@x.com"), id(EMAIL, "a5@x.com"));
        send(id(DOMAIN_USERID, "d6"), id(EMAIL, "a6@x.com"));

        Resolution sixth = send(id(USER_ID, "u1"), id(EMAIL, "a6@x.com"));

        assertTrue(sixth.merges().isEmpty());
        assertEquals(List.of(Refusal.LIMIT), sixth.refusals().stream().map(r -> r.reason()).toList());
        assertEquals(EMAIL, sixth.refusals().get(0).type());
    }

    @Test
    void aNewSixthEmailIsNotAttached() throws SQLException {
        send(id(USER_ID, "u1"), id(EMAIL, "a1@x.com"), id(EMAIL, "a2@x.com"), id(EMAIL, "a3@x.com"),
            id(EMAIL, "a4@x.com"), id(EMAIL, "a5@x.com"));

        Resolution sixth = send(id(USER_ID, "u1"), id(EMAIL, "a6@x.com"));

        assertEquals(Refusal.LIMIT, sixth.refusals().get(0).reason());
        assertEquals(root(EMAIL, "a6@x.com"), send(id(EMAIL, "a6@x.com")).canonId());
    }

    @Test
    void anEmailNeverJoinsTwoUsers() throws SQLException {
        send(id(USER_ID, "u1"));
        send(id(USER_ID, "u2"), id(EMAIL, "a@x.com"));

        Resolution linked = send(id(USER_ID, "u1"), id(EMAIL, "a@x.com"));

        assertEquals(root(USER_ID, "u1"), linked.canonId());
        assertEquals(Refusal.CONFLICT, linked.refusals().get(0).reason());
        assertEquals(EMAIL, linked.refusals().get(0).type());
        assertEquals(root(USER_ID, "u2"), send(id(EMAIL, "a@x.com")).canonId());
    }

    @Test
    void anAnonymousDeviceJoinsTheUserWhoseEmailItCarries() throws SQLException {
        send(id(USER_ID, "u1"), id(EMAIL, "a@x.com"));
        send(id(DOMAIN_USERID, "d1"));

        Resolution linked = send(id(DOMAIN_USERID, "d1"), id(EMAIL, "a@x.com"));

        assertEquals(root(USER_ID, "u1"), linked.canonId());
        assertEquals(root(DOMAIN_USERID, "d1"), linked.merges().get(0).retiredCanonId());
    }

    @Test
    void aMergeRecordHoldsBothRootsTheCauseAndTheTime() throws SQLException {
        send(id(USER_ID, "u2"));
        send(id(DOMAIN_USERID, "dC"));
        String eventId = UUID.randomUUID().toString();

        MergeRecord record = send(eventId, id(DOMAIN_USERID, "dC"), id(USER_ID, "u2")).merges().get(0);

        assertEquals(root(DOMAIN_USERID, "dC"), record.retiredCanonId());
        assertEquals(root(USER_ID, "u2"), record.winningCanonId());
        assertEquals(eventId, record.causeEventId());
        assertEquals(EVENT_TIME, record.causeEventTimestamp());
        assertEquals(List.of(id(USER_ID, "u2"), id(DOMAIN_USERID, "dC")), record.linkingIdentifiers());
        assertEquals(NOW, record.mergedAt());
        assertEquals(MergeRecord.mergeIdOf(record.retiredCanonId()), record.mergeId());
    }

    @Test
    void aReplayedCauseRecordsNothingNewAndRepublishesItsMerges() throws SQLException {
        send(id(USER_ID, "u2"));
        send(id(DOMAIN_USERID, "dC"));
        String eventId = UUID.randomUUID().toString();
        MergeRecord first = send(eventId, id(DOMAIN_USERID, "dC"), id(USER_ID, "u2")).merges().get(0);

        Resolution replay = send(eventId, id(DOMAIN_USERID, "dC"), id(USER_ID, "u2"));

        assertTrue(replay.merges().isEmpty());
        assertEquals(List.of(first), replay.republished());
        assertEquals(root(USER_ID, "u2"), replay.canonId());
    }

    @Test
    void aReplayThatFailedBetweenTwoMergesRepublishesTheFirstAndRecordsTheSecond() throws SQLException {
        send(id(USER_ID, "u3"));
        send(id(DOMAIN_USERID, "dA"));
        send(id(DOMAIN_USERID, "dB"));
        String eventId = UUID.randomUUID().toString();
        MergeRecord first = send(eventId, id(USER_ID, "u3"), id(DOMAIN_USERID, "dA")).merges().get(0);

        Resolution replay = send(eventId, id(USER_ID, "u3"), id(DOMAIN_USERID, "dA"), id(DOMAIN_USERID, "dB"));

        assertEquals(List.of(first), replay.republished());
        assertEquals(1, replay.merges().size());
        assertEquals(root(DOMAIN_USERID, "dB"), replay.merges().get(0).retiredCanonId());
        assertEquals(root(USER_ID, "u3"), replay.canonId());
    }

    @Test
    void aRetiredRootFollowsItsChainToTheLiveRoot() throws SQLException {
        send(id(DOMAIN_USERID, "dA"));
        send(id(DOMAIN_USERID, "dB"));
        String a = root(DOMAIN_USERID, "dA");
        String b = root(DOMAIN_USERID, "dB");
        send(id(DOMAIN_USERID, "dA"), id(EMAIL, "e@x.com"));
        send(id(DOMAIN_USERID, "dB"), id(EMAIL, "e@x.com"));
        String ab = send(id(DOMAIN_USERID, "dA")).canonId();
        send(id(USER_ID, "u9"), id(DOMAIN_USERID, "dA"));

        assertEquals(root(USER_ID, "u9"), graph.live(a));
        assertEquals(root(USER_ID, "u9"), graph.live(b));
        assertEquals(root(USER_ID, "u9"), graph.live(ab));
    }

    @Test
    void aNewDeviceOfAMergedUserTakesTheWinner() throws SQLException {
        send(id(DOMAIN_USERID, "dC"), id(EMAIL, "a@x.com"));
        send(id(USER_ID, "u2"), id(EMAIL, "a@x.com"));

        assertEquals(root(USER_ID, "u2"), send(id(DOMAIN_USERID, "dN"), id(EMAIL, "a@x.com")).canonId());
        assertEquals(root(USER_ID, "u2"), send(id(DOMAIN_USERID, "dC")).canonId());
    }

    @Test
    void anEventWithNoIdentifierHasNoCanonId() throws SQLException {
        assertEquals(null, send().canonId());
    }
}
