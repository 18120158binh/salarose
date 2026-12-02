package com.cdp.platform.shared.db.repositories;

/**
 * The table {@code identity_sets} of the identity graph (decision 0060). One
 * row per root of an identity set, live or retired. A merge locks the rows of
 * both roots in {@code canon_id} order. {@code retired_into} names the winner
 * of the merge that retired the root, and is null while it is live.
 */
public final class IdentitySetsTable {

    public static final String TABLE_NAME = "identity_sets";

    public static final String CANON_ID = "canon_id";
    public static final String RETIRED_INTO = "retired_into";
    public static final String CREATED_AT = "created_at";
    public static final String RETIRED_AT = "retired_at";

    /** Follows one link of a merge chain. Takes no lock. */
    public static final String RETIRED_INTO_SQL = "SELECT %s FROM %s WHERE %s = ?"
        .formatted(RETIRED_INTO, TABLE_NAME, CANON_ID);

    /**
     * Locks the roots' rows in {@code canon_id} order: the sort runs below the row
     * locks, so every transaction takes them in one order and no two wait on each
     * other in a cycle.
     */
    public static final String LOCK_SQL = "SELECT %s, %s FROM %s WHERE %s = ANY(?) ORDER BY %s FOR UPDATE"
        .formatted(CANON_ID, RETIRED_INTO, TABLE_NAME, CANON_ID, CANON_ID);

    public static final String CREATE_SQL = "INSERT INTO %s (%s) VALUES (?) ON CONFLICT DO NOTHING"
        .formatted(TABLE_NAME, CANON_ID);

    public static final String RETIRE_SQL = "UPDATE %s SET %s = ?, %s = ? WHERE %s = ? AND %s IS NULL"
        .formatted(TABLE_NAME, RETIRED_INTO, RETIRED_AT, CANON_ID, RETIRED_INTO);

    private IdentitySetsTable() {
    }
}
