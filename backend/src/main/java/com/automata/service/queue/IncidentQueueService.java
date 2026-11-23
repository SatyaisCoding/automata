package com.automata.service.queue;

import com.automata.model.JiraTicket;
import com.automata.model.JobStatus;
import com.automata.service.JiraWebhookService;
import com.automata.service.LogStreamService;
import com.automata.service.idempotency.IdempotencyService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * IncidentQueueService — Decoupled asynchronous worker engine.
 *
 * <p>Offloads the long-running multi-agent bug remediation workflow from the
 * incoming HTTP request thread using Java 21 Virtual Threads.
 *
 * <p>Provides immediate (<30ms) responses to webhooks and tracks real-time
 * lifecycle states (QUEUED -> PROCESSING -> COMPLETED / FAILED).
 */
@Slf4j
@Service
public class IncidentQueueService {

    @Autowired
    private JiraWebhookService jiraWebhookService;

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private LogStreamService logStreamService;

    // In-memory status registry (jobId -> JobStatus)
    private final Map<String, JobStatus> jobRegistry = new ConcurrentHashMap<>();

    // Java 21 Virtual Thread Executor: zero-cost, lightweight, unblocked threads
    private final ExecutorService executorService = Executors.newVirtualThreadPerTaskExecutor();

    public JobStatus submitJob(JiraTicket ticket, String preferredModel, String source, String jobId) {
        JobStatus jobStatus = JobStatus.init(jobId, ticket.getKey(), source);
        jobRegistry.put(jobId, jobStatus);

        log.info("[Queue] Enqueued job '{}' for ticket '{}' (source: {})", jobId, ticket.getKey(), source);
        logStreamService.broadcast("[JOB:" + jobId + "] [INFO] Ticket " + ticket.getKey() + " enqueued for async processing");

        // Execute asynchronously on a virtual thread
        executorService.submit(() -> executeJob(ticket, preferredModel, source, jobId));

        return jobStatus;
    }

    private void executeJob(JiraTicket ticket, String preferredModel, String source, String jobId) {
        JobStatus job = jobRegistry.get(jobId);
        if (job == null) return;

        job.setStatus("PROCESSING");
        job.setUpdatedAt(Instant.now().toString());
        jobRegistry.put(jobId, job);

        log.info("[Worker] [START] Processing job '{}' on virtual thread '{}'",
                jobId, Thread.currentThread());

        try {
            Map<String, Object> result = jiraWebhookService.processWebhook(ticket, preferredModel, source);

            job.setUpdatedAt(Instant.now().toString());
            job.setResult(result);

            if ("failed".equals(result.get("status"))) {
                job.setStatus("FAILED");
                job.setError((String) result.get("error"));
                log.warn("[Worker] [FAILED] Job '{}' failed: {}", jobId, result.get("error"));
            } else {
                job.setStatus("COMPLETED");
                job.setPrUrl((String) result.get("pr_url"));
                log.info("[Worker] [COMPLETED] Job '{}' successfully completed. PR: {}", jobId, result.get("pr_url"));
            }

        } catch (Exception e) {
            log.error("[Worker] [ERROR] Unhandled exception in job '{}': {}", jobId, e.getMessage(), e);
            job.setStatus("FAILED");
            job.setError(e.getMessage());
            job.setUpdatedAt(Instant.now().toString());
        } finally {
            jobRegistry.put(jobId, job);
            // Release the lock so subsequent operations can proceed
            idempotencyService.release(ticket.getKey());
            log.info("[Worker] [FINISH] Job '{}' execution cycle ended. Idempotency lock released.", jobId);
        }
    }

    public JobStatus getJobStatus(String jobId) {
        return jobRegistry.get(jobId);
    }

    public List<JobStatus> getAllJobs() {
        List<JobStatus> list = new ArrayList<>(jobRegistry.values());
        list.sort((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()));
        return list;
    }

    @PreDestroy
    public void shutdown() {
        log.info("[Queue] Shutting down virtual thread executor service...");
        executorService.shutdown();
    }
}
