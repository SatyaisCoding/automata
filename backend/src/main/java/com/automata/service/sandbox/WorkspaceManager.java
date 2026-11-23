package com.automata.service.sandbox;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import java.util.UUID;

/**
 * WorkspaceManager — Manages creation, baseline file replication,
 * and safe lifecycle teardown of isolated {@link EphemeralWorkspace} instances.
 *
 * <p>Prevents host filesystem pollution and concurrent job cross-talk by ensuring
 * all AI edits and compiler executions happen in isolated temporary directories.
 */
@Slf4j
@Service
public class WorkspaceManager {

    @Value("${automata.sandbox.workspace-base-dir:}")
    private String customBaseDir;

    @Value("${automata.sandbox.cleanup-workspaces:true}")
    private boolean cleanupWorkspaces;

    private static final long MAX_COPY_FILE_SIZE_BYTES = 10 * 1024 * 1024; // 10MB cap

    private static final Set<String> EXCLUDED_DIRECTORIES = Set.of(
            "target",
            ".git",
            "node_modules",
            ".next",
            "dist",
            ".idea",
            ".vscode",
            ".gemini",
            "brain",
            "logs",
            ".system_generated",
            "automata-workspaces"
    );

    private Path baseDirectory;

    @PostConstruct
    public void init() {
        if (customBaseDir != null && !customBaseDir.isBlank()) {
            this.baseDirectory = Paths.get(customBaseDir).toAbsolutePath().normalize();
        } else {
            this.baseDirectory = Paths.get(System.getProperty("java.io.tmpdir"), "automata-workspaces")
                    .toAbsolutePath().normalize();
        }

        try {
            Files.createDirectories(this.baseDirectory);
            log.info("[WorkspaceManager] Initialized ephemeral workspace base directory: {}", this.baseDirectory);
        } catch (IOException e) {
            log.error("[WorkspaceManager] Failed to create workspace base directory {}: {}", this.baseDirectory, e.getMessage());
        }
    }

    public Path getBaseDirectory() {
        return baseDirectory;
    }

    /**
     * Creates an ephemeral workspace directory for the specified job.
     * If a baseProjectRoot is supplied, mirrors the source tree into the workspace
     * (skipping build artifacts and heavy directories).
     *
     * @param jobId unique execution or ticket identifier
     * @param baseProjectRoot path to the baseline repository/project, or null for clean workspace
     * @return an AutoCloseable EphemeralWorkspace
     * @throws IOException if workspace preparation fails
     */
    public EphemeralWorkspace createWorkspace(String jobId, String baseProjectRoot) throws IOException {
        String safeJobId = (jobId == null || jobId.isBlank())
                ? "job-" + UUID.randomUUID()
                : jobId.replaceAll("[^a-zA-Z0-9._-]", "_");

        Path workspacePath = baseDirectory.resolve(safeJobId).normalize();

        // Safety verification: cannot escape base directory
        if (!workspacePath.startsWith(baseDirectory)) {
            throw new SecurityException("Invalid job ID caused path traversal: " + jobId);
        }

        // Clean any existing residue from a previous run with the same job ID
        if (Files.exists(workspacePath)) {
            deleteRecursively(workspacePath);
        }

        Files.createDirectories(workspacePath);
        log.info("[WorkspaceManager:{}] Created ephemeral workspace at: {}", safeJobId, workspacePath);

        // Copy baseline project files if provided
        if (baseProjectRoot != null && !baseProjectRoot.isBlank()) {
            Path sourceRoot = Paths.get(baseProjectRoot).toAbsolutePath().normalize();
            if (Files.exists(sourceRoot) && Files.isDirectory(sourceRoot)) {
                mirrorBaseline(sourceRoot, workspacePath);
                log.info("[WorkspaceManager:{}] Mirrored baseline project from {} to {}", safeJobId, sourceRoot, workspacePath);
            }
        }

        return new EphemeralWorkspace(safeJobId, workspacePath, !cleanupWorkspaces);
    }

    /**
     * Recursively mirrors source project files into the ephemeral workspace,
     * carefully skipping build outputs, Git history, and large binary artifacts.
     */
    private void mirrorBaseline(Path sourceRoot, Path targetRoot) throws IOException {
        Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String dirName = dir.getFileName() != null ? dir.getFileName().toString() : "";
                if (EXCLUDED_DIRECTORIES.contains(dirName)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile()) {
                    if (attrs.size() > MAX_COPY_FILE_SIZE_BYTES) {
                        return FileVisitResult.CONTINUE; // skip heavy binary files
                    }

                    Path relative = sourceRoot.relativize(file);
                    Path destination = targetRoot.resolve(relative);
                    if (destination.getParent() != null) {
                        Files.createDirectories(destination.getParent());
                    }
                    Files.copy(file, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Recursively deletes a path and all its child files and folders.
     */
    public void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) throw exc;
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
