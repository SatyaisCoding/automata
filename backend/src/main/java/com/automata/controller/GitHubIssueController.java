package com.automata.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.automata.model.JiraTicket;
import com.automata.service.JiraWebhookService;
import com.automata.service.idempotency.IdempotencyService;
import com.automata.service.queue.IncidentQueueService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/webhook/github")
public class GitHubIssueController {

    @Autowired
    private JiraWebhookService jiraWebhookService;

    @Autowired
    private IncidentQueueService incidentQueueService;

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${automata.webhook.github-secret:}")
    private String githubSecret;

    @Value("${automata.github-owner:}")
    private String githubOwner;

    @Value("${automata.github-repo:}")
    private String githubRepo;

    @PostMapping
    public ResponseEntity<Map<String, Object>> handleGitHubWebhook(
            @RequestBody String rawPayload,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signatureHeader,
            @RequestParam(value = "model", required = false) String modelParam,
            @RequestParam(value = "sync", required = false, defaultValue = "false") boolean sync) {

        try {
            // Verify GitHub webhook signature if a secret is configured
            if (githubSecret != null && !githubSecret.trim().isEmpty()) {
                if (signatureHeader == null || !verifySignature(rawPayload, signatureHeader, githubSecret)) {
                    log.warn("[WARNING] Invalid GitHub webhook signature received.");
                    return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Invalid webhook signature"));
                }
            }

            JsonNode payload = objectMapper.readTree(rawPayload);

            // Validate that the event comes from the configured repository
            JsonNode repository = payload.path("repository");
            if (!repository.isMissingNode()) {
                String fullName = repository.path("full_name").asText("");
                String expectedFullName = githubOwner + "/" + githubRepo;
                if (githubOwner != null && !githubOwner.trim().isEmpty() && githubRepo != null && !githubRepo.trim().isEmpty()) {
                    if (!expectedFullName.equalsIgnoreCase(fullName)) {
                        log.warn("[WARNING] Ignoring webhook from unauthorized repository: '{}'. Expected: '{}'", fullName, expectedFullName);
                        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                                .body(Map.of("error", "Unauthorized repository: " + fullName));
                    }
                }
            }

            // GitHub issue events contain an "action" field
            String action = payload.path("action").asText("");
            if (!"opened".equals(action)) {
                log.info("[INFO] Ignoring GitHub webhook event action: '{}'. Only processing 'opened' action.", action);
                return ResponseEntity.ok(Map.of("status", "ignored", "reason", "Event action is not 'opened'"));
            }

            JsonNode issue = payload.path("issue");
            if (issue.isMissingNode()) {
                return ResponseEntity.badRequest().body(Map.of("error", "Invalid webhook payload structure: missing 'issue'"));
            }

            JiraTicket ticket = JiraTicket.builder()
                    .id(issue.path("id").asText(""))
                    .key("GH-" + issue.path("number").asInt())
                    .summary(issue.path("title").asText(""))
                    .description(issue.path("body").asText(""))
                    .priority("Medium")
                    .build();

            String jobId = "job-" + ticket.getKey() + "-" + System.currentTimeMillis();

            // 1. Enforce Cluster-Wide Idempotency (Atomic SET NX via Redis or In-Memory)
            boolean acquired = idempotencyService.tryAcquire(ticket.getKey(), jobId);
            if (!acquired) {
                String activeJobId = idempotencyService.getActiveJobId(ticket.getKey());
                log.warn("[Idempotency] GitHub webhook duplicate rejected for ticket '{}'. Active jobId: '{}'",
                        ticket.getKey(), activeJobId);
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                        "status", "already_processing",
                        "message", "Issue " + ticket.getKey() + " is already currently being processed.",
                        "ticketKey", ticket.getKey(),
                        "activeJobId", activeJobId != null ? activeJobId : "unknown",
                        "statusUrl", "/api/jobs/" + (activeJobId != null ? activeJobId : "")
                ));
            }

            // 2. Synchronous mode (opt-in for CLI/testing tools)
            if (sync) {
                log.info("[GitHubWebhook] Executing synchronously for ticket '{}' (sync=true requested)", ticket.getKey());
                try {
                    Map<String, Object> result = jiraWebhookService.processWebhook(ticket, modelParam, "GitHub");
                    if ("failed".equals(result.get("status"))) {
                        return ResponseEntity.internalServerError().body(result);
                    }
                    return ResponseEntity.ok(result);
                } finally {
                    idempotencyService.release(ticket.getKey());
                }
            }

            // 3. Asynchronous Mode (Production Standard: HTTP 202 Accepted returned in < 30ms)
            incidentQueueService.submitJob(ticket, modelParam, "GitHub", jobId);
            log.info("[GitHubWebhook] Successfully enqueued ticket '{}' as jobId '{}'. Returning HTTP 202 Accepted.",
                    ticket.getKey(), jobId);

            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                    "status", "accepted",
                    "message", "GitHub issue accepted. Processing asynchronously on virtual thread worker.",
                    "jobId", jobId,
                    "ticketKey", ticket.getKey(),
                    "statusUrl", "/api/jobs/" + jobId,
                    "streamUrl", "/api/stream/logs?jobId=" + jobId
            ));
        } catch (Exception e) {
            log.error("[ERROR] Failed to process GitHub webhook: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "Internal server error: " + e.getMessage()));
        }
    }

    private boolean verifySignature(String payload, String signatureHeader, String secret) {
        if (!signatureHeader.startsWith("sha256=")) {
            return false;
        }
        String expectedSignature = signatureHeader.substring(7);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec secretKeySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(secretKeySpec);
            byte[] rawHmac = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));

            StringBuilder hexString = new StringBuilder();
            for (byte b : rawHmac) {
                hexString.append(String.format("%02x", b));
            }
            String computedSignature = hexString.toString();
            return MessageDigest.isEqual(computedSignature.getBytes(StandardCharsets.UTF_8), expectedSignature.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.error("[ERROR] Error verifying GitHub signature: {}", e.getMessage());
            return false;
        }
    }
}
