package com.automata.controller;

import com.automata.model.JobStatus;
import com.automata.service.idempotency.IdempotencyService;
import com.automata.service.queue.IncidentQueueService;
import com.fasterxml.jackson.databind.JsonNode;
import com.automata.model.JiraTicket;
import com.automata.service.JiraWebhookService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import com.automata.service.LocalMemoryService;

@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/webhook/jira")
public class JiraWebhookController {

    @Autowired
    private JiraWebhookService jiraWebhookService;

    @Autowired
    private IncidentQueueService incidentQueueService;

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private LocalMemoryService localMemoryService;

    @Value("${automata.webhook.jira-secret:}")
    private String jiraSecret;

    @GetMapping("/history")
    public ResponseEntity<String> getHistory() {
        return ResponseEntity.ok()
                .header("Content-Type", "application/json")
                .body(localMemoryService.getIncidentsRaw());
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> handleJiraWebhook(
            @RequestBody JsonNode payload,
            @RequestParam(value = "secret", required = false) String secretParam,
            @RequestParam(value = "model", required = false) String modelParam,
            @RequestParam(value = "sync", required = false, defaultValue = "false") boolean sync) {

        try {
            // Verify Jira webhook secret if configured
            if (jiraSecret != null && !jiraSecret.trim().isEmpty()) {
                if (secretParam == null || !jiraSecret.equals(secretParam)) {
                    log.warn("[WARNING] Invalid Jira webhook secret received.");
                    return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Invalid webhook secret"));
                }
            }

            return processTicketFromPayload(payload, modelParam, "Jira", sync);
        } catch (Exception e) {
            log.error("[ERROR] Failed to process webhook: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "Internal server error: " + e.getMessage()));
        }
    }

    /**
     * Internal UI trigger endpoint — no secret required.
     * Called by the frontend dashboard (localhost:3000) for manual test submissions.
     * Real Jira webhooks must use POST /api/webhook/jira with the secret param.
     */
    @PostMapping("/trigger")
    public ResponseEntity<Map<String, Object>> handleUiTrigger(
            @RequestBody JsonNode payload,
            @RequestParam(value = "model", required = false) String modelParam,
            @RequestParam(value = "sync", required = false, defaultValue = "false") boolean sync) {
        try {
            log.info("[INFO] UI manual trigger received (sync={})", sync);
            return processTicketFromPayload(payload, modelParam, "UI", sync);
        } catch (Exception e) {
            log.error("[ERROR] Failed to process UI trigger: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "Internal server error: " + e.getMessage()));
        }
    }

    private ResponseEntity<Map<String, Object>> processTicketFromPayload(
            JsonNode payload, String modelParam, String source, boolean sync) {

        JsonNode issue = payload.path("issue");
        if (issue.isMissingNode()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid webhook payload structure: missing 'issue'"));
        }

        JsonNode fields = issue.path("fields");
        if (fields.isMissingNode() || fields.path("summary").isMissingNode() || fields.path("description").isMissingNode()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Missing required fields: 'summary' or 'description'"));
        }

        JiraTicket ticket = JiraTicket.builder()
                .id(issue.path("id").asText(""))
                .key(issue.path("key").asText())
                .summary(fields.path("summary").asText())
                .description(fields.path("description").asText())
                .priority(fields.path("priority").path("name").asText("Not specified"))
                .build();

        // Determine preferred model (prioritizing URL param, then body payload)
        String preferredModel = modelParam;
        if (preferredModel == null && payload.has("model")) {
            preferredModel = payload.path("model").asText();
        }

        String jobId = "job-" + ticket.getKey() + "-" + System.currentTimeMillis();

        // 1. Enforce Cluster-Wide Idempotency (Atomic SET NX via Redis or In-Memory)
        boolean acquired = idempotencyService.tryAcquire(ticket.getKey(), jobId);
        if (!acquired) {
            String activeJobId = idempotencyService.getActiveJobId(ticket.getKey());
            log.warn("[Idempotency] Webhook duplicate rejected for ticket '{}'. Active jobId: '{}'",
                    ticket.getKey(), activeJobId);
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "status", "already_processing",
                    "message", "Ticket " + ticket.getKey() + " is already currently being processed.",
                    "ticketKey", ticket.getKey(),
                    "activeJobId", activeJobId != null ? activeJobId : "unknown",
                    "statusUrl", "/api/jobs/" + (activeJobId != null ? activeJobId : "")
            ));
        }

        // 2. Synchronous mode (opt-in for CLI/testing tools)
        if (sync) {
            log.info("[JiraWebhook] Executing synchronously for ticket '{}' (sync=true requested)", ticket.getKey());
            try {
                Map<String, Object> result = jiraWebhookService.processWebhook(ticket, preferredModel, source);
                if ("failed".equals(result.get("status"))) {
                    return ResponseEntity.internalServerError().body(result);
                }
                return ResponseEntity.ok(result);
            } finally {
                idempotencyService.release(ticket.getKey());
            }
        }

        // 3. Asynchronous Mode (Production Standard: HTTP 202 Accepted returned in < 30ms)
        JobStatus job = incidentQueueService.submitJob(ticket, preferredModel, source, jobId);
        log.info("[JiraWebhook] Successfully enqueued ticket '{}' as jobId '{}'. Returning HTTP 202 Accepted.",
                ticket.getKey(), jobId);

        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                "status", "accepted",
                "message", "Incident accepted. Processing asynchronously on virtual thread worker.",
                "jobId", jobId,
                "ticketKey", ticket.getKey(),
                "statusUrl", "/api/jobs/" + jobId,
                "streamUrl", "/api/stream/logs?jobId=" + jobId
        ));
    }
}
