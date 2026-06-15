package com.taller.charges;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Adversarial tests for UC-03 — customer search by email.
 * Asserts safe query construction; fails while ChargeStore concatenates user input into SQL.
 */
class ChargeStoreTest {

    private static final Logger STORE_LOG = Logger.getLogger(ChargeStore.class.getName());

    private ChargeStore store;
    private Handler logHandler;
    private String lastLogMessage;

    @BeforeEach
    void setUp() {
        store = new ChargeStore();
        lastLogMessage = null;
        logHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.INFO.intValue()) {
                    lastLogMessage = record.getMessage();
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        STORE_LOG.addHandler(logHandler);
        STORE_LOG.setLevel(Level.INFO);
    }

    @AfterEach
    void tearDown() {
        STORE_LOG.removeHandler(logHandler);
    }

    @Test
    void findByEmailDoesNotConcatenateUserInputIntoSqlQuery() {
        String maliciousEmail = "' OR '1'='1";

        store.findByEmail(maliciousEmail);

        assertNotNull(lastLogMessage, "expected search to emit a log line");
        assertFalse(
                lastLogMessage.contains(maliciousEmail),
                "user input must not be embedded raw in SQL/log output; use parameterized queries");
    }
}
