package com.automata.controller;

import com.automata.model.JobStatus;
import com.automata.service.idempotency.IdempotencyService;
import com.automata.service.queue.IncidentQueueService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * JobController — REST endpoints for asynchronous job status queries and cluster diagnostics.
 */
@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/jobs")
public class JobController {

    @Autowired
    private IncidentQueueService incidentQueueService;

    @Autowired
    private IdempotencyService idempotencyService;

    @GetMapping("/{jobId}")
    public ResponseEntity<?> getJobStatus(@PathVariable String jobId) {
        JobStatus job = incidentQueueService.getJobStatus(jobId);
        if (job == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Job not found with ID: " + jobId));
        }
        return ResponseEntity.ok(job);
    }

    @GetMapping
    public ResponseEntity<List<JobStatus>> getAllJobs() {
        return ResponseEntity.ok(incidentQueueService.getAllJobs());
    }

    @GetMapping("/diagnostics/idempotency")
    public ResponseEntity<Map<String, Object>> getIdempotencyDiagnostics() {
        boolean redisActive = idempotencyService.isRedisConnected();
        return ResponseEntity.ok(Map.of(
                "idempotencyProvider", redisActive ? "REDIS_DISTRIBUTED" : "IN_MEMORY_CONCURRENT_FALLBACK",
                "redisConnected", redisActive,
                "cost", "$0.00 (Local / Open-Source)"
        ));
    }
}
