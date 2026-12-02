package com.cdp.platform.shared.models.db;

/**
 * A {@code canon_id} that a merge retired, whose {@code user_metrics} rows the
 * profile writer removes (IMG-FR-07).
 */
public record RetiredCanonId(String canonId, String mergeId) {
}
