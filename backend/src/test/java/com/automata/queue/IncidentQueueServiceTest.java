package com.automata.queue;

import com.automata.model.JiraTicket;
import com.automata.model.JobStatus;
import com.automata.service.JiraWebhookService;
import com.automata.service.LogStreamService;
import com.automata.service.idempotency.RedisIdempotencyService;
import com.automata.service.queue.IncidentQueueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public class IncidentQueueServiceTest {

    private IncidentQueueService incidentQueueService;
    private RedisIdempotencyService idempotencyService;
    private CountDownLatch latch;
    private AtomicBoolean webhookInvoked;

    @BeforeEach
    void setUp() {
        latch = new CountDownLatch(1);
        webhookInvoked = new AtomicBoolean(false);

        // Lightweight test double without requiring Byte Buddy dynamic agent attachment on JDK 21
        JiraWebhookService testWebhookService = new JiraWebhookService() {
            @Override
            public Map<String, Object> processWebhook(JiraTicket ticket, String preferredModel, String source) {
                webhookInvoked.set(true);
                latch.countDown();
                return Map.of(
                        "status", "ai_generated",
                        "pr_url", "https://github.com/test/repo/pull/1"
                );
            }
        };

        LogStreamService testLogStreamService = new LogStreamService() {
            @Override
            public void broadcast(String message) {
                // No-op for test isolation
            }
        };

        idempotencyService = new RedisIdempotencyService();
        ReflectionTestUtils.setField(idempotencyService, "ttlMinutes", 15L);
        ReflectionTestUtils.setField(idempotencyService, "redisEnabled", false);

        incidentQueueService = new IncidentQueueService();
        ReflectionTestUtils.setField(incidentQueueService, "jiraWebhookService", testWebhookService);
        ReflectionTestUtils.setField(incidentQueueService, "logStreamService", testLogStreamService);
        ReflectionTestUtils.setField(incidentQueueService, "idempotencyService", idempotencyService);
    }

    @Test
    @DisplayName("Should enqueue job and execute asynchronously on virtual thread")
    void testAsyncJobExecution() throws InterruptedException {
        JiraTicket ticket = JiraTicket.builder()
                .key("PROD-8888")
                .summary("Test NPE Issue")
                .description("Test description")
                .build();

        String jobId = "job-PROD-8888-test";
        idempotencyService.tryAcquire("PROD-8888", jobId);

        JobStatus initialStatus = incidentQueueService.submitJob(ticket, "groq", "Jira", jobId);

        // Immediate verification: returned job must be initialized in < 5ms
        assertNotNull(initialStatus);
        assertTrue(initialStatus.getStatus().equals("QUEUED") || initialStatus.getStatus().equals("PROCESSING") || initialStatus.getStatus().equals("COMPLETED"));
        assertEquals("PROD-8888", initialStatus.getTicketKey());

        // Wait for async execution on virtual thread to complete
        boolean finished = latch.await(3, TimeUnit.SECONDS);
        assertTrue(finished, "Asynchronous worker must invoke jiraWebhookService");
        assertTrue(webhookInvoked.get());

        // Allow worker to update registry
        Thread.sleep(100);

        JobStatus completedStatus = incidentQueueService.getJobStatus(jobId);
        assertNotNull(completedStatus);
        assertEquals("COMPLETED", completedStatus.getStatus());
        assertEquals("https://github.com/test/repo/pull/1", completedStatus.getPrUrl());

        // Lock must be released upon completion
        assertNull(idempotencyService.getActiveJobId("PROD-8888"), "Idempotency lock must be released after completion");
    }
}
