package com.cdp.platform.shared.identity;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One merge of the identity graph (IDG-FR-08), as {@code identity_merges} keeps
 * it and {@code identity-merges} carries it.
 */
public record MergeRecord(String mergeId, String retiredCanonId, String winningCanonId, String causeEventId,
    Instant causeEventTimestamp, List<Identifier> linkingIdentifiers, Instant mergedAt) {

    public MergeRecord {
        linkingIdentifiers = List.copyOf(linkingIdentifiers);
    }

    /**
     * A root is retired once (IDG-FR-12), so every copy of its merge carries the
     * same id (IMG-FR-02).
     */
    public static String mergeIdOf(String retiredCanonId) {
        return UUID.nameUUIDFromBytes(("merge:" + retiredCanonId).getBytes(StandardCharsets.UTF_8)).toString();
    }
}
