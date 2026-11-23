package com.automata.service.sandbox;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

/**
 * ProcessExecutionResult — Structured metadata and captured output from
 * an isolated compiler or test process execution.
 */
@Getter
@Builder
@ToString
public class ProcessExecutionResult {
    private final int exitCode;
    private final String rawOutput;
    private final long durationMs;
    private final boolean timedOut;
    private final String executionTier; // "docker" or "process_builder"
}
