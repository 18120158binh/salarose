package com.cdp.platform.jobs.eventparser.identity;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import com.cdp.platform.shared.identity.Identifier;
import com.cdp.platform.shared.identity.IdentifierType;
import com.cdp.platform.shared.identity.MergeRecord;

/**
 * Where the identity graph lives (decision 0060). Each call of
 * {@link #inTransaction} is one transaction. Work that throws {@link Retry} is
 * rolled back and run again from the start, as is work that loses a deadlock.
 */
interface GraphStore {

    <T> T inTransaction(Work<T> work) throws SQLException;

    @FunctionalInterface
    interface Work<T> {
        T run(Transaction tx) throws SQLException;
    }

    /**
     * Thrown by work that found a locked root retired. The transaction releases its
     * locks before the work runs again, so it never waits for the winner's lock
     * while holding the retired one.
     */
    final class Retry extends RuntimeException {
        Retry() {
            super(null, null, false, false);
        }
    }

    interface Transaction {

        /**
         * The root each stored identifier points at. Identifiers the graph lacks are
         * left out.
         */
        Map<Identifier, String> roots(Collection<Identifier> identifiers) throws SQLException;

        /**
         * The winner a root was retired into, or null while it is live. Takes no lock.
         */
        String retiredInto(String root) throws SQLException;

        /**
         * Locks the roots' rows in {@code canon_id} order and returns each one's
         * {@code retired_into}, null while live.
         */
        Map<String, String> lock(Collection<String> roots) throws SQLException;

        /** How many identifiers of each type the root's set holds. */
        Map<IdentifierType, Integer> counts(String root) throws SQLException;

        /** Adds a live root. False when it exists. */
        boolean createSet(String root) throws SQLException;

        /**
         * Adds the identifier under the root. False when the graph already holds it.
         */
        boolean insert(Identifier identifier, String root) throws SQLException;

        /**
         * Retires {@code loser} into {@code winner} and moves its identifiers to the
         * winner.
         */
        void retire(String loser, String winner, MergeRecord record) throws SQLException;

        /** The merges the event caused, to publish again after a replay. */
        List<MergeRecord> mergesCausedBy(String eventId) throws SQLException;
    }
}
