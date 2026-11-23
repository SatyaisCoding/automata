package com.automata.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JobStatus {
    private String jobId;
    private String ticketKey;
    private String status; // QUEUED, PROCESSING, COMPLETED, FAILED
    private String source;
    private String createdAt;
    private String updatedAt;
    private String error;
    private String prUrl;
    private Map<String, Object> result;

    public static JobStatus init(String jobId, String ticketKey, String source) {
        String now = Instant.now().toString();
        return JobStatus.builder()
                .jobId(jobId)
                .ticketKey(ticketKey)
                .status("QUEUED")
                .source(source)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }
}
