package com.cdp.platform.shared.db.repositories;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import com.cdp.platform.shared.identity.Identifier;
import com.cdp.platform.shared.identity.IdentifierType;
import com.cdp.platform.shared.identity.MergeRecord;
import com.cdp.platform.shared.utils.JacksonMapper;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.jooq.Field;
import org.jooq.Table;
import org.jooq.impl.DSL;

/**
 * The table {@code identity_merges} of the identity graph (decision 0060). One
 * record per merge, keyed by the retired root, which is retired once.
 */
public final class IdentityMergesTable {

    public static final String TABLE_NAME = "identity_merges";

    public static final String RETIRED_CANON_ID = "retired_canon_id";
    public static final String MERGE_ID = "merge_id";
    public static final String WINNING_CANON_ID = "winning_canon_id";
    public static final String CAUSE_EVENT_ID = "cause_event_id";
    public static final String CAUSE_EVENT_TIMESTAMP = "cause_event_timestamp";
    public static final String LINKING_IDENTIFIERS = "linking_identifiers";
    public static final String MERGED_AT = "merged_at";

    static final Table<?> TABLE = DSL.table(DSL.name(TABLE_NAME));
    static final Field<String> RETIRED = DSL.field(DSL.name(TABLE_NAME, RETIRED_CANON_ID), String.class);

    public static final String INSERT_SQL = """
        INSERT INTO %s (%s, %s, %s, %s, %s, %s, %s)
        VALUES (?, ?::uuid, ?, ?::uuid, ?, ?::jsonb, ?) ON CONFLICT DO NOTHING"""
        .formatted(TABLE_NAME, RETIRED_CANON_ID, MERGE_ID, WINNING_CANON_ID, CAUSE_EVENT_ID, CAUSE_EVENT_TIMESTAMP,
            LINKING_IDENTIFIERS, MERGED_AT);

    public static final String CAUSED_BY_SQL = """
        SELECT %s, %s::text AS %s, %s, %s::text AS %s, %s, %s::text AS %s, %s FROM %s
        WHERE %s = ?::uuid ORDER BY %s"""
        .formatted(RETIRED_CANON_ID, MERGE_ID, MERGE_ID, WINNING_CANON_ID, CAUSE_EVENT_ID, CAUSE_EVENT_ID,
            CAUSE_EVENT_TIMESTAMP, LINKING_IDENTIFIERS, LINKING_IDENTIFIERS, MERGED_AT, TABLE_NAME, CAUSE_EVENT_ID,
            MERGED_AT);

    /**
     * {@code [{"type": "user_id", "value": "u1"}, ...]}, the form the merge record
     * carries.
     */
    public static String linkingJson(List<Identifier> identifiers) {
        ArrayNode array = JacksonMapper.instance().createArrayNode();
        for (Identifier identifier : identifiers) {
            array.addObject().put("type", identifier.type().typeName()).put("value", identifier.value());
        }
        return array.toString();
    }

    public static MergeRecord map(ResultSet row) throws SQLException {
        List<Identifier> linking = new ArrayList<>();
        try {
            for (JsonNode node : JacksonMapper.instance().readTree(row.getString(LINKING_IDENTIFIERS))) {
                IdentifierType type = IdentifierType.fromName(node.path("type").asText()).orElseThrow();
                linking.add(new Identifier(type, node.path("value").asText()));
            }
        } catch (JsonProcessingException e) {
            throw new SQLException("linking_identifiers is not JSON", e);
        }
        return new MergeRecord(row.getString(MERGE_ID), row.getString(RETIRED_CANON_ID),
            row.getString(WINNING_CANON_ID), row.getString(CAUSE_EVENT_ID),
            row.getTimestamp(CAUSE_EVENT_TIMESTAMP).toInstant(), linking, row.getTimestamp(MERGED_AT).toInstant());
    }

    private IdentityMergesTable() {
    }
}
