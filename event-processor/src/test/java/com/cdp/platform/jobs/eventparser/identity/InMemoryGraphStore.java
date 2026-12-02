package com.cdp.platform.jobs.eventparser.identity;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import com.cdp.platform.shared.identity.Identifier;
import com.cdp.platform.shared.identity.IdentifierType;
import com.cdp.platform.shared.identity.MergeRecord;

/**
 * The graph in memory, for tests. Transactions run one at a time and roll back
 * by restoring a copy. {@link #beforeLock} runs once before the next lock, to
 * let a test retire a root between a read and a lock.
 */
final class InMemoryGraphStore implements GraphStore {

    private final ReentrantLock serial = new ReentrantLock();
    private Map<Identifier, String> identifiers = new HashMap<>();
    private Map<String, String> sets = new HashMap<>();
    private Map<String, MergeRecord> merges = new HashMap<>();
    private Map<Identifier, String> savedIdentifiers = new HashMap<>();
    private Map<String, String> savedSets = new HashMap<>();
    Runnable beforeLock;
    int retries;

    @Override
    public <T> T inTransaction(Work<T> work) throws SQLException {
        while (true) {
            serial.lock();
            savedIdentifiers = new HashMap<>(identifiers);
            savedSets = new HashMap<>(sets);
            Map<String, MergeRecord> savedMerges = new HashMap<>(merges);
            try {
                return work.run(new Tx());
            } catch (Retry retry) {
                identifiers = savedIdentifiers;
                sets = savedSets;
                merges = savedMerges;
                retries++;
            } finally {
                serial.unlock();
            }
        }
    }

    /**
     * Retires {@code loser} into {@code winner} as another, committed transaction
     * would: a rollback of the running transaction keeps it.
     */
    void retireNow(String loser, String winner) {
        retire(sets, identifiers, loser, winner);
        retire(savedSets, savedIdentifiers, loser, winner);
    }

    private static void retire(Map<String, String> sets, Map<Identifier, String> identifiers, String loser,
        String winner) {
        sets.put(loser, winner);
        identifiers.replaceAll((identifier, root) -> root.equals(loser) ? winner : root);
    }

    List<MergeRecord> merges() {
        return List.copyOf(merges.values());
    }

    Map<Identifier, String> identifiers() {
        return Map.copyOf(identifiers);
    }

    private final class Tx implements Transaction {

        @Override
        public Map<Identifier, String> roots(Collection<Identifier> wanted) {
            Map<Identifier, String> roots = new HashMap<>();
            for (Identifier identifier : wanted) {
                if (identifiers.containsKey(identifier)) roots.put(identifier, identifiers.get(identifier));
            }
            return roots;
        }

        @Override
        public String retiredInto(String root) {
            return sets.get(root);
        }

        @Override
        public Map<String, String> lock(Collection<String> roots) {
            if (beforeLock != null) {
                Runnable hook = beforeLock;
                beforeLock = null;
                hook.run();
            }
            Map<String, String> retired = new HashMap<>();
            for (String root : roots)
                retired.put(root, sets.get(root));
            return retired;
        }

        @Override
        public Map<IdentifierType, Integer> counts(String root) {
            Map<IdentifierType, Integer> counts = new EnumMap<>(IdentifierType.class);
            identifiers.forEach((identifier, owner) -> {
                if (owner.equals(root)) counts.merge(identifier.type(), 1, Integer::sum);
            });
            return counts;
        }

        @Override
        public boolean createSet(String root) {
            if (sets.containsKey(root)) return false;
            sets.put(root, null);
            return true;
        }

        @Override
        public boolean insert(Identifier identifier, String root) {
            return identifiers.putIfAbsent(identifier, root) == null;
        }

        @Override
        public void retire(String loser, String winner, MergeRecord record) {
            InMemoryGraphStore.retire(sets, identifiers, loser, winner);
            merges.putIfAbsent(record.retiredCanonId(), record);
        }

        @Override
        public List<MergeRecord> mergesCausedBy(String eventId) {
            List<MergeRecord> caused = new ArrayList<>();
            for (MergeRecord record : merges.values()) {
                if (record.causeEventId().equals(eventId)) caused.add(record);
            }
            return caused;
        }
    }
}
