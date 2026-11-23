package com.automata.service;

import com.automata.model.CompilationResult;
import com.automata.model.FileChange;
import com.automata.service.sandbox.EphemeralWorkspace;
import com.automata.service.sandbox.IsolatedProcessRunner;
import com.automata.service.sandbox.ProcessExecutionResult;
import com.automata.service.sandbox.WorkspaceManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * CompilerSandboxService — Enterprise-grade Compiler-in-the-Loop engine.
 *
 * <p>Never mutates host application files. Each compilation or test validation run:
 * <ol>
 *   <li>Provisions an isolated {@link EphemeralWorkspace} via {@link WorkspaceManager}.</li>
 *   <li>Applies AI-generated patches exclusively within the ephemeral directory.</li>
 *   <li>Executes compiler toolchains through {@link IsolatedProcessRunner} (Tier 1 Docker or Tier 2 Sanitized ProcessBuilder).</li>
 *   <li>Captures errors and execution telemetry.</li>
 *   <li>Automatically tears down the ephemeral workspace via {@code AutoCloseable}, leaving the host 100% clean.</li>
 * </ol>
 */
@Slf4j
@Service
public class CompilerSandboxService {

    @Value("${automata.compiler.enabled:true}")
    private boolean compilerEnabled;

    @Value("${automata.compiler.timeout-seconds:60}")
    private int timeoutSeconds;

    @Value("${automata.compiler.run-tests:false}")
    private boolean runTests;

    @Value("${automata.compiler.project-root:}")
    private String configuredProjectRoot;

    @Autowired
    private WorkspaceManager workspaceManager;

    @Autowired
    private IsolatedProcessRunner isolatedProcessRunner;

    // Regex patterns for extracting Java/Maven compiler errors
    private static final Pattern JAVA_ERROR_PATTERN =
            Pattern.compile("(?m)^.*\\.java:\\d+:.*error:.*$");
    // Pattern for Node / TypeScript errors
    private static final Pattern TS_ERROR_PATTERN =
            Pattern.compile("(?m)^.*\\.tsx?\\(\\d+,\\d+\\):.*error.*$");
    // Generic "error:" pattern as fallback
    private static final Pattern GENERIC_ERROR_PATTERN =
            Pattern.compile("(?m)^.*error:.*$", Pattern.CASE_INSENSITIVE);

    /**
     * Detect the build tool used in the given project root.
     *
     * @return "maven" if pom.xml found, "node" if package.json found, "unknown" otherwise
     */
    public String detectProjectType(String projectRoot) {
        if (projectRoot == null) return "unknown";
        Path root = Paths.get(projectRoot);
        if (Files.exists(root.resolve("pom.xml"))) return "maven";
        if (Files.exists(root.resolve("package.json"))) return "node";
        return "unknown";
    }

    /**
     * Backward-compatible entry point: generates a random execution job ID.
     */
    public CompilationResult runCompilerCheck(List<FileChange> fileChanges, String projectRoot) {
        String randomJobId = "sandbox-" + UUID.randomUUID().toString().substring(0, 8);
        return runCompilerCheck(randomJobId, fileChanges, projectRoot);
    }

    /**
     * Main entry point: creates an ephemeral workspace, compiles patches in isolation,
     * and guarantees automatic cleanup without host file mutations.
     *
     * @param jobId unique job or ticket key (e.g., "PROD-1234")
     * @param fileChanges the AI-generated patches to validate
     * @param projectRoot the root of the project (where pom.xml / package.json lives)
     * @return CompilationResult with pass/fail, errors, raw output, and telemetry
     */
    public CompilationResult runCompilerCheck(String jobId, List<FileChange> fileChanges, String projectRoot) {
        if (!compilerEnabled) {
            log.info("[CompilerSandbox] Compiler validation disabled via config. Skipping.");
            return CompilationResult.builder()
                    .passed(true)
                    .exitCode(0)
                    .rawOutput("[CompilerSandbox] Compiler check disabled.")
                    .compilerErrors(Collections.emptyList())
                    .projectType("disabled")
                    .durationMs(0)
                    .build();
        }

        String resolvedRoot = resolveProjectRoot(projectRoot);
        String projectType = detectProjectType(resolvedRoot);

        log.info("[CompilerSandbox:{}] Project type: {} at {}", jobId, projectType, resolvedRoot);

        if ("unknown".equals(projectType)) {
            log.warn("[CompilerSandbox:{}] Cannot determine project type, skipping compiler check.", jobId);
            return CompilationResult.builder()
                    .passed(true)
                    .exitCode(0)
                    .rawOutput("[CompilerSandbox] Project type unknown — skipping compiler check.")
                    .compilerErrors(Collections.emptyList())
                    .projectType("unknown")
                    .durationMs(0)
                    .build();
        }

        // Ephemeral Sandbox Execution: Host files are NEVER touched!
        try (EphemeralWorkspace workspace = workspaceManager.createWorkspace(jobId, resolvedRoot)) {
            log.info("[CompilerSandbox:{}] Ephemeral workspace initialized at {}", jobId, workspace.getWorkspaceDir());

            // Apply patches strictly into ephemeral directory
            workspace.applyPatches(fileChanges);

            List<String> command = buildCommand(projectType);
            log.info("[CompilerSandbox:{}] Running build: {} in {}", jobId, String.join(" ", command), workspace.getWorkspaceDir());

            ProcessExecutionResult exec = isolatedProcessRunner.execute(
                    workspace, projectType, command, timeoutSeconds);

            boolean passed = (exec.getExitCode() == 0);
            List<String> errors = passed ? Collections.emptyList() : parseCompilerErrors(exec.getRawOutput(), projectType);

            log.info("[CompilerSandbox:{}] Compiler {} in {}ms (exit={}, tier={}). Errors: {}",
                    jobId, passed ? "PASSED" : "FAILED", exec.getDurationMs(), exec.getExitCode(),
                    exec.getExecutionTier(), errors.size());

            return CompilationResult.builder()
                    .passed(passed)
                    .exitCode(exec.getExitCode())
                    .rawOutput(exec.getRawOutput())
                    .compilerErrors(errors)
                    .projectType(projectType)
                    .durationMs(exec.getDurationMs())
                    .build();

        } catch (Exception e) {
            log.error("[CompilerSandbox:{}] Sandbox execution error: {}", jobId, e.getMessage(), e);
            return CompilationResult.builder()
                    .passed(false)
                    .exitCode(-1)
                    .rawOutput("Sandbox execution failure: " + e.getMessage())
                    .compilerErrors(List.of("Sandbox execution error: " + e.getMessage()))
                    .projectType(projectType)
                    .durationMs(0)
                    .build();
        }
    }

    /**
     * Build the command array for the detected project type.
     */
    private List<String> buildCommand(String projectType) {
        if ("maven".equals(projectType)) {
            String goal = runTests ? "test" : "compile";
            String mvn = findExecutable("mvn", "./mvnw");
            return List.of(mvn, goal, "-q", "--no-transfer-progress", "-DskipTests=" + !runTests);
        } else {
            String npm = findExecutable("npm", "npm");
            return List.of(npm, runTests ? "test" : "run", runTests ? "--" : "build",
                    runTests ? "--watchAll=false" : "");
        }
    }

    /**
     * Finds the first available executable from candidates.
     */
    private String findExecutable(String... candidates) {
        for (String candidate : candidates) {
            try {
                ProcessBuilder pb = new ProcessBuilder("which", candidate);
                Process p = pb.start();
                if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String path = r.readLine();
                        if (path != null && !path.isBlank()) return path.trim();
                    }
                }
            } catch (Exception ignored) { /* fall through to next candidate */ }
        }
        return candidates[candidates.length - 1];
    }

    /**
     * Parses compiler error lines from raw output using language-specific regex patterns.
     */
    private List<String> parseCompilerErrors(String rawOutput, String projectType) {
        if (rawOutput == null || rawOutput.isBlank()) return Collections.emptyList();

        Pattern primary = "maven".equals(projectType) ? JAVA_ERROR_PATTERN : TS_ERROR_PATTERN;
        List<String> errors = matchAll(primary, rawOutput);

        if (errors.isEmpty()) {
            errors = matchAll(GENERIC_ERROR_PATTERN, rawOutput);
        }

        // Deduplicate and cap at 20 lines to keep prompts manageable
        return errors.stream().distinct().limit(20).collect(Collectors.toList());
    }

    private List<String> matchAll(Pattern pattern, String text) {
        List<String> matches = new ArrayList<>();
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            String line = m.group().trim();
            if (!line.isBlank()) matches.add(line);
        }
        return matches;
    }

    /**
     * Resolves the effective project root, preferring configured value.
     */
    private String resolveProjectRoot(String passedRoot) {
        if (configuredProjectRoot != null && !configuredProjectRoot.isBlank()) {
            return configuredProjectRoot;
        }
        if (passedRoot != null && !passedRoot.isBlank()) {
            return passedRoot;
        }
        return System.getProperty("user.dir");
    }
}
