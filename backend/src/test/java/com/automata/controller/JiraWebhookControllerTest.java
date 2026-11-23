package com.automata.controller;

import com.automata.model.JiraTicket;
import com.automata.model.JobStatus;
import com.automata.service.JiraWebhookService;
import com.automata.service.LogStreamService;
import com.automata.service.LocalMemoryService;
import com.automata.service.idempotency.RedisIdempotencyService;
import com.automata.service.queue.IncidentQueueService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class JiraWebhookControllerTest {

    private JiraWebhookController controller;
    private RedisIdempotencyService idempotencyService;
    private IncidentQueueService queueService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        idempotencyService = new RedisIdempotencyService();
        ReflectionTestUtils.setField(idempotencyService, "ttlMinutes", 15L);
        ReflectionTestUtils.setField(idempotencyService, "redisEnabled", false);

        JiraWebhookService mockWebhookService = new JiraWebhookService() {
            @Override
            public Map<String, Object> processWebhook(JiraTicket ticket, String preferredModel, String source) {
                try {
                    Thread.sleep(300); // Simulates in-progress background work
                } catch (InterruptedException ignored) {}
                return Map.of("status", "ai_generated", "pr_url", "https://github.com/test/repo/pull/1");
            }
        };

        queueService = new IncidentQueueService();
        ReflectionTestUtils.setField(queueService, "idempotencyService", idempotencyService);
        ReflectionTestUtils.setField(queueService, "logStreamService", new LogStreamService());
        ReflectionTestUtils.setField(queueService, "jiraWebhookService", mockWebhookService);

        controller = new JiraWebhookController();
        ReflectionTestUtils.setField(controller, "idempotencyService", idempotencyService);
        ReflectionTestUtils.setField(controller, "incidentQueueService", queueService);
    }

    @Test
    @DisplayName("Webhook should return HTTP 202 Accepted in milliseconds on first delivery")
    void testWebhookReturns202Accepted() throws Exception {
        String payloadJson = """
        {
            "issue": {
                "id": "10001",
                "key": "PROD-7777",
                "fields": {
                    "summary": "NullPointer in Payment",
                    "description": "Payment failed",
                    "priority": { "name": "High" }
                }
            }
        }
        """;

        long start = System.currentTimeMillis();
        ResponseEntity<Map<String, Object>> response = controller.handleUiTrigger(
                objectMapper.readTree(payloadJson), "groq", false);
        long elapsed = System.currentTimeMillis() - start;

        // Must return in < 100ms (preventing 10s webhook timeout)
        assertTrue(elapsed < 200, "Webhook endpoint must return immediately, took " + elapsed + "ms");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertEquals("accepted", response.getBody().get("status"));
        assertEquals("PROD-7777", response.getBody().get("ticketKey"));
        assertNotNull(response.getBody().get("jobId"));
    }

    @Test
    @DisplayName("Webhook should return HTTP 409 Conflict when duplicate issue is submitted concurrently")
    void testWebhookRejectsDuplicateWith409Conflict() throws Exception {
        String payloadJson = """
        {
            "issue": {
                "id": "10002",
                "key": "PROD-8888",
                "fields": {
                    "summary": "Duplicate Test",
                    "description": "Duplicate description",
                    "priority": { "name": "Medium" }
                }
            }
        }
        """;

        // First delivery
        ResponseEntity<Map<String, Object>> firstResponse = controller.handleUiTrigger(
                objectMapper.readTree(payloadJson), "groq", false);
        assertEquals(HttpStatus.ACCEPTED, firstResponse.getStatusCode());

        // Second delivery (simulating Jira retry storm before first completes)
        ResponseEntity<Map<String, Object>> secondResponse = controller.handleUiTrigger(
                objectMapper.readTree(payloadJson), "groq", false);
        assertEquals(HttpStatus.CONFLICT, secondResponse.getStatusCode(),
                "Duplicate webhook delivery must be rejected with 409 Conflict");
        assertEquals("already_processing", secondResponse.getBody().get("status"));
        assertEquals("PROD-8888", secondResponse.getBody().get("ticketKey"));
    }
}
