package com.cdp.platform.shared.db.repositories;

import com.cdp.platform.shared.identity.IdentifierType;

/**
 * The table {@code identity_identifiers} of the identity graph (decision 0060).
 * Each identifier, by type and normalized value, and the live root of its set.
 * A merge moves the retired set's rows to the winner.
 */
public final class IdentityIdentifiersTable {

    public static final String TABLE_NAME = "identity_identifiers";

    public static final String IDENTIFIER_TYPE = "identifier_type";
    public static final String IDENTIFIER_VALUE = "identifier_value";
    public static final String CANON_ID = "canon_id";
    public static final String CREATED_AT = "created_at";
    public static final String UPDATED_AT = "updated_at";

    /** The {@code identifier_type} of a {@code user_id}, as a SQL literal. */
    public static final String USER_ID_TYPE = "'" + IdentifierType.USER_ID.typeName() + "'";

    /**
     * The {@code user_id} of the one {@code canon_id} parameter, if its set holds
     * one. A set holds at most one (decision 0050); the order only makes the
     * answer stable if that ever breaks.
     */
    public static final String USER_ID_OF_CANON_SQL = """
        SELECT %s FROM %s WHERE %s = ? AND %s = %s ORDER BY %s DESC, %s LIMIT 1"""
        .formatted(IDENTIFIER_VALUE, TABLE_NAME, CANON_ID, IDENTIFIER_TYPE, USER_ID_TYPE, UPDATED_AT,
            IDENTIFIER_VALUE);

    /**
     * How many of the values in the one array parameter are held as a
     * {@code user_id}.
     */
    public static final String HELD_USER_IDS_SQL = "SELECT count(DISTINCT %s) FROM %s WHERE %s = %s AND %s = ANY(?)"
        .formatted(IDENTIFIER_VALUE, TABLE_NAME, IDENTIFIER_TYPE, USER_ID_TYPE, IDENTIFIER_VALUE);

    /**
     * The stored root of each identifier, given as parallel arrays of types and
     * values.
     */
    public static final String ROOTS_SQL = """
        SELECT %s, %s, %s FROM %s
        WHERE (%s, %s) IN (SELECT * FROM unnest(?::text[], ?::text[]))"""
        .formatted(IDENTIFIER_TYPE, IDENTIFIER_VALUE, CANON_ID, TABLE_NAME, IDENTIFIER_TYPE, IDENTIFIER_VALUE);

    public static final String COUNTS_SQL = "SELECT %s, count(*) AS held FROM %s WHERE %s = ? GROUP BY %s"
        .formatted(IDENTIFIER_TYPE, TABLE_NAME, CANON_ID, IDENTIFIER_TYPE);

    public static final String INSERT_SQL = "INSERT INTO %s (%s, %s, %s) VALUES (?, ?, ?) ON CONFLICT DO NOTHING"
        .formatted(TABLE_NAME, IDENTIFIER_TYPE, IDENTIFIER_VALUE, CANON_ID);

    /**
     * Moves a retired set's identifiers to the winner, so a lookup reads one level.
     */
    public static final String MOVE_SQL = "UPDATE %s SET %s = ?, %s = ? WHERE %s = ?"
        .formatted(TABLE_NAME, CANON_ID, UPDATED_AT, CANON_ID);

    private IdentityIdentifiersTable() {
    }
}
