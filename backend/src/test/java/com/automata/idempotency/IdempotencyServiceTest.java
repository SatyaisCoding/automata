package com.automata.idempotency;

import com.automata.service.idempotency.RedisIdempotencyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

public class IdempotencyServiceTest {

    private RedisIdempotencyService idempotencyService;

    @BeforeEach
    void setUp() {
        idempotencyService = new RedisIdempotencyService();
        // Configure for local in-memory fallback testing (no external Redis required)
        ReflectionTestUtils.setField(idempotencyService, "ttlMinutes", 15L);
        ReflectionTestUtils.setField(idempotencyService, "redisEnabled", false);
    }

    @Test
    @DisplayName("Should successfully acquire lock on first attempt for a ticket")
    void testFirstAcquireSucceeds() {
        boolean acquired = idempotencyService.tryAcquire("PROD-1234", "job-1");
        assertTrue(acquired, "First acquisition for ticket PROD-1234 must return true");
        assertEquals("job-1", idempotencyService.getActiveJobId("PROD-1234"));
    }

    @Test
    @DisplayName("Should reject duplicate concurrent acquisition for same ticket (idempotency guarantee)")
    void testDuplicateAcquireFails() {
        boolean first = idempotencyService.tryAcquire("PROD-9999", "job-100");
        assertTrue(first, "Initial acquisition must succeed");

        boolean duplicate = idempotencyService.tryAcquire("PROD-9999", "job-101");
        assertFalse(duplicate, "Duplicate acquisition for PROD-9999 must return false (conflict)");

        // Original job holding the lock should remain untouched
        assertEquals("job-100", idempotencyService.getActiveJobId("PROD-9999"));
    }

    @Test
    @DisplayName("Should allow new acquisition after previous lock is explicitly released")
    void testReleaseAllowsSubsequentAcquisition() {
        idempotencyService.tryAcquire("PROD-5555", "job-old");
        idempotencyService.release("PROD-5555");

        assertNull(idempotencyService.getActiveJobId("PROD-5555"));

        boolean reacquired = idempotencyService.tryAcquire("PROD-5555", "job-new");
        assertTrue(reacquired, "Subsequent acquisition after release must succeed");
        assertEquals("job-new", idempotencyService.getActiveJobId("PROD-5555"));
    }
}
