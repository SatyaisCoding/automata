package com.automata.service.sandbox;

import com.automata.model.FileChange;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * EphemeralWorkspace — Represents an isolated, throwaway scratch directory
 * dedicated to a single incident or compilation verification job.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Path traversal defense: files cannot be written outside the sandbox boundary.</li>
 *   <li>Lifecycle cleanup: implementing {@link AutoCloseable} guarantees recursive deletion on close.</li>
 *   <li>Concurrency isolation: separate workspace instances operate on independent filesystem paths.</li>
 * </ul>
 */
@Slf4j
public class EphemeralWorkspace implements AutoCloseable {

    private final String jobId;
    private final Path workspaceDir;
    private final boolean preserveForDebugging;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public EphemeralWorkspace(String jobId, Path workspaceDir, boolean preserveForDebugging) {
        this.jobId = jobId;
        this.workspaceDir = workspaceDir.toAbsolutePath().normalize();
        this.preserveForDebugging = preserveForDebugging;
    }

    public String getJobId() {
        return jobId;
    }

    public Path getWorkspaceDir() {
        return workspaceDir;
    }

    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Resolves a relative file path safely within the workspace directory,
     * guarding against directory traversal attacks (e.g., "../../../etc/passwd").
     *
     * @param relativePath relative file path
     * @return normalized Path within workspace
     * @throws SecurityException if the path attempts to escape the workspace boundary
     */
    public Path resolveSafely(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("Path cannot be null or empty");
        }

        // Strip leading slashes to prevent root-relative escape
        String sanitized = relativePath.startsWith("/") ? relativePath.substring(1) : relativePath;
        Path target = workspaceDir.resolve(sanitized).normalize();

        if (!target.startsWith(workspaceDir)) {
            log.error("[EphemeralWorkspace] Path traversal attack blocked for job {}: {}", jobId, relativePath);
            throw new SecurityException("Path traversal attempt blocked: " + relativePath);
        }

        return target;
    }

    /**
     * Applies a single AI-generated file patch into the ephemeral scratch directory.
     */
    public void applyPatch(FileChange patch) throws IOException {
        if (closed.get()) {
            throw new IllegalStateException("Cannot apply patch to closed workspace: " + jobId);
        }
        if (patch == null || patch.getPath() == null || patch.getContent() == null) {
            return;
        }

        Path target = resolveSafely(patch.getPath());
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }

        Files.writeString(target, patch.getContent(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        log.debug("[EphemeralWorkspace:{}] Applied patch: {}", jobId, patch.getPath());
    }

    /**
     * Applies multiple AI-generated file patches into the ephemeral scratch directory.
     */
    public void applyPatches(List<FileChange> patches) throws IOException {
        if (patches == null || patches.isEmpty()) {
            return;
        }
        for (FileChange patch : patches) {
            applyPatch(patch);
        }
    }

    /**
     * Closes the workspace and completely cleans up all scratch files and directories.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return; // already closed
        }

        if (preserveForDebugging) {
            log.warn("[EphemeralWorkspace:{}] Preserving workspace directory for inspection: {}", jobId, workspaceDir);
            return;
        }

        if (Files.exists(workspaceDir)) {
            try {
                deleteRecursively(workspaceDir);
                log.info("[EphemeralWorkspace:{}] Cleaned up scratch workspace: {}", jobId, workspaceDir);
            } catch (IOException e) {
                log.warn("[EphemeralWorkspace:{}] Failed to cleanly delete workspace {}: {}", jobId, workspaceDir, e.getMessage());
            }
        }
    }

    private void deleteRecursively(Path root) throws IOException {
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
