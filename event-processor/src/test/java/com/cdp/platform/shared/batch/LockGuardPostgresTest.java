package com.cdp.platform.shared.batch;

import java.sql.Connection;
import java.sql.SQLException;

import com.cdp.platform.shared.db.StoreTestDatabase;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LockGuardPostgresTest {

    private static final long KEY = 0x7e57_0002L;

    private Connection first;
    private Connection second;

    @BeforeEach
    void connect() throws SQLException {
        first = StoreTestDatabase.main();
        second = StoreTestDatabase.main();
    }

    @AfterEach
    void close() throws SQLException {
        if (first != null) first.close();
        if (second != null) second.close();
    }

    @Test
    void twoHoldersOfTheSameKeyYieldOne() throws SQLException {
        assertNotNull(LockGuard.tryAcquire(first, KEY));
        assertNull(LockGuard.tryAcquire(second, KEY));
    }

    @Test
    void differentKeysDoNotExcludeEachOther() throws SQLException {
        assertNotNull(LockGuard.tryAcquire(first, LockGuard.IMPORT_APPLIER + 1));
        assertNotNull(LockGuard.tryAcquire(second, LockGuard.IMPORT_METRIC_PASS + 1));
    }

    @Test
    void theLockPassesToAnotherSessionWhenTheHolderConnectionCloses() throws SQLException {
        LockGuard guard = LockGuard.tryAcquire(first, KEY);
        assertDoesNotThrow(guard::check);
        first.close();
        assertThrows(LockGuard.LockLost.class, guard::check);
        assertNotNull(LockGuard.tryAcquire(second, KEY));
    }
}
