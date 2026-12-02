package com.cdp.platform.shared.db.repositories;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class IdentityGraphTableTest {

    private static final Pattern STAMPS_UPDATED_AT = Pattern
        .compile("\"updated_at\" = (cast\\()?current_timestamp\\b");

    @Test
    void upsertReplacesTheDevicesRow() {
        String sql = IdentityGraphTable.upsertQuery().getSQL();

        assertTrue(sql.contains("on conflict (\"domain_userid\") do update set"), sql);
    }

    @Test
    void anonymousEventKeepsTheStoredUserId() {
        String sql = IdentityGraphTable.upsertQuery().getSQL();

        assertTrue(sql.contains("\"user_id\" = coalesce(excluded.\"user_id\", \"identity_graph\".\"user_id\")"), sql);
    }

    @Test
    void upsertStampsUpdatedAtWithTheTimeOfTheWrite() {
        String sql = IdentityGraphTable.upsertQuery().getSQL();

        assertTrue(STAMPS_UPDATED_AT.matcher(sql).find(), sql);
    }

    @Test
    void userIdOfACanonIdIsTheNewestRowsThatHasOne() {
        String sql = IdentityGraphTable.userIdOfCanonSql();

        assertTrue(sql.contains("where (\"canon_id\" = ? and \"user_id\" is not null)"), sql);
        assertTrue(sql.contains("order by \"updated_at\" desc, \"domain_userid\" asc"), sql);
    }
}
