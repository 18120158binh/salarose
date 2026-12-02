package com.cdp.platform.jobs.eventparser.identity;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.cdp.platform.shared.identity.Identifier;
import com.cdp.platform.shared.identity.IdentifierType;
import com.cdp.platform.shared.identity.MergeRecord;

/**
 * Resolves one event's identifiers against the identity graph and records the
 * merges they cause (identity-graph.md, Record a merge). Every change to a set
 * runs in a transaction that holds the set's lock row.
 */
final class IdentityGraph {

    /** Why the graph refused to link two sets. */
    enum Refusal {
        /**
         * An email or phone would join two sets that each hold a {@code user_id}
         * (IDN-FR-08).
         */
        CONFLICT,
        /**
         * The joined set would hold more identifiers of a type than its limit
         * (IDG-FR-07).
         */
        LIMIT
    }

    /** A refused link, counted by reason and type, and logged with both roots. */
    record Refused(Refusal reason, IdentifierType type, String canonId, String otherCanonId) {
    }

    /**
     * The event's {@code canon_id}, the merges it recorded, the merges a replay of
     * it found already recorded, and the links refused.
     */
    record Resolution(String canonId, List<MergeRecord> merges, List<MergeRecord> republished,
        List<Refused> refusals) {
    }

    private final GraphStore store;
    private final Supplier<Instant> clock;

    IdentityGraph(GraphStore store, Supplier<Instant> clock) {
        this.store = store;
        this.clock = clock;
    }

    /**
     * @param identifiers
     *            the event's normalized identifiers, without duplicates
     */
    Resolution resolve(List<Identifier> identifiers, String eventId, Instant eventTime) throws SQLException {
        if (identifiers.isEmpty()) return new Resolution(null, List.of(), List.of(), List.of());
        // The event resolves to the set of its user_id, else of its highest-priority
        // identifier.
        List<Identifier> ordered = identifiers
            .stream()
            .sorted(Comparator.comparingInt((Identifier id) -> id.type().priority()).reversed())
            .toList();
        Map<Identifier, String> stored = store.inTransaction(tx -> tx.roots(ordered));

        List<MergeRecord> merges = new ArrayList<>();
        try {
            return resolve(ordered, stored, merges, eventId, eventTime);
        } catch (SQLException failure) {
            throw new Failed(merges, failure);
        }
    }

    /**
     * A resolution that failed after some of its merges committed. Each merge
     * commits on its own and no replay follows a handled failure, so the caller
     * must publish {@link #committed} or they never reach identity-merges.
     */
    static final class Failed extends SQLException {
        private final transient List<MergeRecord> committed;

        Failed(List<MergeRecord> committed, SQLException cause) {
            super(cause.getMessage(), cause.getSQLState(), cause);
            this.committed = List.copyOf(committed);
        }

        List<MergeRecord> committed() {
            return committed;
        }
    }

    private Resolution resolve(List<Identifier> ordered, Map<Identifier, String> stored, List<MergeRecord> merges,
        String eventId, Instant eventTime) throws SQLException {
        Identifier anchor = ordered.get(0);
        String root = stored.containsKey(anchor) ? live(stored.get(anchor)) : startSet(anchor);
        List<Refused> refusals = new ArrayList<>();
        for (Identifier identifier : ordered.subList(1, ordered.size())) {
            String other = stored.get(identifier);
            if (other == null) {
                Attach attached = attach(identifier, root);
                if (attached.refused() != null) refusals.add(attached.refused());
                if (attached.storedRoot() == null) continue;
                other = attached.storedRoot();
            }
            Merge merge = merge(root, live(other), List.of(anchor, identifier), eventId, eventTime);
            if (merge.record() != null) merges.add(merge.record());
            if (merge.refused() != null) refusals.add(merge.refused());
            root = merge.root();
        }
        // Each merge commits on its own, so a replay can find some of its merges
        // recorded and record the rest. Publish the recorded ones again, or a crash
        // between two merges loses the first from identity-merges.
        Set<String> recorded = merges.stream().map(MergeRecord::mergeId).collect(Collectors.toSet());
        List<MergeRecord> republished = ordered.size() > 1
            ? store
                .inTransaction(tx -> tx.mergesCausedBy(eventId))
                .stream()
                .filter(record -> !recorded.contains(record.mergeId()))
                .toList()
            : List.of();
        return new Resolution(root, List.copyOf(merges), republished, List.copyOf(refusals));
    }

    /** The current root of a set, following any chain of merges (IDG-FR-05). */
    String live(String root) throws SQLException {
        return store.inTransaction(tx -> follow(tx, root));
    }

    private static String follow(GraphStore.Transaction tx, String root) throws SQLException {
        String current = root;
        for (String next = tx.retiredInto(current); next != null; next = tx.retiredInto(current)) {
            current = next;
        }
        return current;
    }

    /**
     * A new identifier with no set to join starts its own. Its root is derived, so
     * two devices that start it at once create one row, and both read it back.
     */
    private String startSet(Identifier identifier) throws SQLException {
        return store.inTransaction(tx -> {
            String root = identifier.derivedRoot();
            tx.createSet(root);
            tx.insert(identifier, root);
            return follow(tx, tx.roots(List.of(identifier)).get(identifier));
        });
    }

    /** {@code storedRoot} is set when another event stored the identifier first. */
    private record Attach(String storedRoot, Refused refused) {
    }

    /**
     * Adds a new identifier to a set under the set's lock, so a merge cannot
     * retire the set meanwhile and two events cannot both pass the limit.
     */
    private Attach attach(Identifier identifier, String root) throws SQLException {
        return store.inTransaction(tx -> {
            String target = follow(tx, root);
            if (tx.lock(List.of(target)).get(target) != null) throw new GraphStore.Retry();
            int held = tx.counts(target).getOrDefault(identifier.type(), 0);
            if (held + 1 > identifier.type().limit()) {
                return new Attach(null, new Refused(Refusal.LIMIT, identifier.type(), target, null));
            }
            if (tx.insert(identifier, target)) return new Attach(null, null);
            return new Attach(tx.roots(List.of(identifier)).get(identifier), null);
        });
    }

    /** {@code root} is the set the event now resolves to. */
    private record Merge(String root, MergeRecord record, Refused refused) {
    }

    /**
     * Steps 1 to 7 of Record a merge, in one transaction that holds the lock rows
     * of both sets. A locked root that turned out retired releases every lock and
     * starts again from the live roots.
     */
    private Merge merge(String keep, String other, List<Identifier> linking, String eventId, Instant eventTime)
        throws SQLException {
        return store.inTransaction(tx -> {
            String a = follow(tx, keep);
            String b = follow(tx, other);
            if (a.equals(b)) return new Merge(a, null, null);
            Map<String, String> retired = tx.lock(List.of(a, b));
            if (retired.get(a) != null || retired.get(b) != null) throw new GraphStore.Retry();

            Map<IdentifierType, Integer> countsA = tx.counts(a);
            Map<IdentifierType, Integer> countsB = tx.counts(b);
            IdentifierType link = linking.get(linking.size() - 1).type();
            boolean bothUsers = countsA.getOrDefault(IdentifierType.USER_ID, 0) > 0
                && countsB.getOrDefault(IdentifierType.USER_ID, 0) > 0;
            if (link.guarded() && bothUsers) return new Merge(a, null, new Refused(Refusal.CONFLICT, link, a, b));
            for (IdentifierType type : IdentifierType.values()) {
                if (countsA.getOrDefault(type, 0) + countsB.getOrDefault(type, 0) > type.limit()) {
                    return new Merge(a, null, new Refused(Refusal.LIMIT, type, a, b));
                }
            }

            boolean aWins = beats(a, priority(countsA), b, priority(countsB));
            String winner = aWins ? a : b;
            String loser = aWins ? b : a;
            MergeRecord record = new MergeRecord(MergeRecord.mergeIdOf(loser), loser, winner, eventId, eventTime,
                linking, clock.get());
            tx.retire(loser, winner, record);
            return new Merge(winner, record, null);
        });
    }

    /**
     * The priority of a set's root: the highest priority among the types it holds.
     */
    static int priority(Map<IdentifierType, Integer> counts) {
        int priority = 0;
        for (Map.Entry<IdentifierType, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > 0) priority = Math.max(priority, entry.getKey().priority());
        }
        return priority;
    }

    /**
     * The higher priority wins, and on equal priority the root that sorts first
     * (IDS-FR-02, IDS-FR-03).
     */
    static boolean beats(String root, int priority, String other, int otherPriority) {
        if (priority != otherPriority) return priority > otherPriority;
        return root.compareTo(other) <= 0;
    }
}
