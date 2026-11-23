package com.automata.service.sandbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * IsolatedProcessRunner — Executes build and test toolchains in an isolated sandbox.
 *
 * <p>Two-tier isolation model:
 * <ul>
 *   <li><b>Tier 1 (Docker Container):</b> Zero-network, memory-capped, rootless Docker container
 *       with workspace mounted at {@code /workspace}.</li>
 *   <li><b>Tier 2 (ProcessBuilder Sandboxing):</b> Local execution strictly rooted in
 *       {@link EphemeralWorkspace}, with all host credentials, API keys, and sensitive tokens
 *       stripped from the environment.</li>
 * </ul>
 */
@Slf4j
@Service
public class IsolatedProcessRunner {

    @Value("${automata.sandbox.docker-enabled:false}")
    private boolean dockerEnabled;

    @Value("${automata.sandbox.docker-image-maven:maven:3.9-eclipse-temurin-21-alpine}")
    private String dockerMavenImage;

    @Value("${automata.sandbox.docker-image-node:node:20-alpine}")
    private String dockerNodeImage;

    @Value("${automata.sandbox.max-memory-mb:512}")
    private int maxMemoryMb;

    @Value("${automata.sandbox.cpu-limit:1.0}")
    private double cpuLimit;

    private static final Pattern SENSITIVE_ENV_PATTERN = Pattern.compile(
            "(?i).*(KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL|AUTH|PRIVATE|API_KEY).*"
    );

    private static final int MAX_OUTPUT_CHARS = 4000;

    // Cache docker probe status (valid for 30s)
    private volatile Boolean dockerAvailableCache = null;
    private volatile long lastDockerCheckMs = 0;
    private static final long DOCKER_CHECK_TTL_MS = 30_000;

    /**
     * Executes the compiler/build command within the isolated workspace.
     */
    public ProcessExecutionResult execute(EphemeralWorkspace workspace,
                                          String projectType,
                                          List<String> command,
                                          int timeoutSeconds) {
        if (dockerEnabled && isDockerAvailable()) {
            try {
                log.info("[IsolatedRunner] Attempting Tier 1 execution (Docker container) for job {}", workspace.getJobId());
                return executeDocker(workspace, projectType, command, timeoutSeconds);
            } catch (Exception e) {
                log.warn("[IsolatedRunner] Docker execution failed (falling back to Tier 2 ProcessBuilder): {}", e.getMessage());
            }
        }

        log.info("[IsolatedRunner] Executing via Tier 2 (Sanitized ProcessBuilder) for job {}", workspace.getJobId());
        return executeProcessBuilder(workspace, command, timeoutSeconds);
    }

    /**
     * Tier 1: Executes command inside a network-isolated, resource-constrained Docker container.
     */
    private ProcessExecutionResult executeDocker(EphemeralWorkspace workspace,
                                                 String projectType,
                                                 List<String> command,
                                                 int timeoutSeconds) throws Exception {
        String image = "maven".equalsIgnoreCase(projectType) ? dockerMavenImage : dockerNodeImage;

        List<String> dockerCmd = new ArrayList<>();
        dockerCmd.add("docker");
        dockerCmd.add("run");
        dockerCmd.add("--rm");
        dockerCmd.add("--network");
        dockerCmd.add("none"); // complete network isolation: zero data exfiltration
        dockerCmd.add("--memory");
        dockerCmd.add(maxMemoryMb + "m");
        dockerCmd.add("--cpus");
        dockerCmd.add(String.valueOf(cpuLimit));
        dockerCmd.add("-v");
        dockerCmd.add(workspace.getWorkspaceDir().toString() + ":/workspace");
        dockerCmd.add("-w");
        dockerCmd.add("/workspace");
        dockerCmd.add(image);
        dockerCmd.addAll(command);

        return runProcess(dockerCmd, workspace.getWorkspaceDir().toFile(), Collections.emptyMap(), timeoutSeconds, "docker");
    }

    /**
     * Tier 2: Executes native ProcessBuilder inside the ephemeral scratch workspace,
     * stripping all sensitive tokens and injecting resource bounds.
     */
    public ProcessExecutionResult executeProcessBuilder(EphemeralWorkspace workspace,
                                                        List<String> command,
                                                        int timeoutSeconds) {
        Map<String, String> safeEnv = sanitizeEnvironment(System.getenv());
        safeEnv.put("MAVEN_OPTS", "-Xmx" + maxMemoryMb + "m");
        safeEnv.put("CI", "true");

        return runProcess(command, workspace.getWorkspaceDir().toFile(), safeEnv, timeoutSeconds, "process_builder");
    }

    /**
     * Sanitizes the environment map by removing all secrets, credentials, and API keys.
     */
    public Map<String, String> sanitizeEnvironment(Map<String, String> sourceEnv) {
        Map<String, String> sanitized = new HashMap<>();
        if (sourceEnv == null) return sanitized;

        for (Map.Entry<String, String> entry : sourceEnv.entrySet()) {
            String key = entry.getKey();
            if (key != null && !SENSITIVE_ENV_PATTERN.matcher(key).matches()) {
                sanitized.put(key, entry.getValue());
            }
        }
        return sanitized;
    }

    private ProcessExecutionResult runProcess(List<String> command,
                                              File workingDir,
                                              Map<String, String> customEnv,
                                              int timeoutSeconds,
                                              String tier) {
        long startMs = System.currentTimeMillis();
        StringBuilder outputBuilder = new StringBuilder();
        int exitCode = -1;
        boolean timedOut = false;

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(workingDir);
            pb.redirectErrorStream(true);

            if (customEnv != null && !customEnv.isEmpty()) {
                // Clear existing process environment and replace with sanitized values
                pb.environment().clear();
                pb.environment().putAll(customEnv);
            }

            Process process = pb.start();

            CompletableFuture<String> outputFuture = CompletableFuture.supplyAsync(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    return reader.lines().collect(Collectors.joining("\n"));
                } catch (IOException e) {
                    return "[Error reading process stream: " + e.getMessage() + "]";
                }
            });

            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                timedOut = true;
                exitCode = -2;
                outputBuilder.append("[TIMEOUT] Process did not complete within ")
                        .append(timeoutSeconds).append(" seconds.");
            } else {
                exitCode = process.exitValue();
                String raw = outputFuture.get(5, TimeUnit.SECONDS);
                outputBuilder.append(raw);
            }
        } catch (Exception e) {
            log.error("[IsolatedRunner:{}] Process execution error: {}", tier, e.getMessage());
            outputBuilder.append("[ERROR] ").append(e.getMessage());
            exitCode = -1;
        }

        long durationMs = System.currentTimeMillis() - startMs;
        String rawOutput = truncate(outputBuilder.toString(), MAX_OUTPUT_CHARS);

        return ProcessExecutionResult.builder()
                .exitCode(exitCode)
                .rawOutput(rawOutput)
                .durationMs(durationMs)
                .timedOut(timedOut)
                .executionTier(tier)
                .build();
    }

    /**
     * Checks if the Docker CLI is installed and the daemon is reachable.
     */
    public boolean isDockerAvailable() {
        long now = System.currentTimeMillis();
        if (dockerAvailableCache != null && (now - lastDockerCheckMs) < DOCKER_CHECK_TTL_MS) {
            return dockerAvailableCache;
        }

        boolean available = false;
        try {
            ProcessBuilder pb = new ProcessBuilder("docker", "info", "--format", "{{.ServerVersion}}");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            boolean finished = p.waitFor(1500, TimeUnit.MILLISECONDS);
            if (finished && p.exitValue() == 0) {
                available = true;
            } else {
                p.destroyForcibly();
            }
        } catch (Exception ignored) {
            available = false;
        }

        this.dockerAvailableCache = available;
        this.lastDockerCheckMs = now;
        return available;
    }

    private String truncate(String text, int maxChars) {
        if (text == null) return "";
        if (text.length() <= maxChars) return text;
        return text.substring(0, maxChars) + "\n... [output truncated]";
    }
}
