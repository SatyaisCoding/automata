package com.automata.sandbox;

import com.automata.model.FileChange;
import com.automata.service.sandbox.EphemeralWorkspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class EphemeralWorkspaceTest {

    private Path tempBase;
    private EphemeralWorkspace workspace;

    @BeforeEach
    void setUp() throws IOException {
        tempBase = Files.createTempDirectory("automata-test-ws");
        Path jobDir = tempBase.resolve("job-PROD-999");
        Files.createDirectories(jobDir);
        workspace = new EphemeralWorkspace("job-PROD-999", jobDir, false);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (workspace != null && !workspace.isClosed()) {
            workspace.close();
        }
        if (Files.exists(tempBase)) {
            // cleanup tempBase if needed
            try (var stream = Files.walk(tempBase)) {
                stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    void testApplyPatchCreatesFilesStrictlyInsideWorkspace() throws IOException {
        FileChange patch = FileChange.builder()
                .path("src/main/java/com/example/Foo.java")
                .content("package com.example;\npublic class Foo {}")
                .build();

        workspace.applyPatch(patch);

        Path expectedFile = workspace.getWorkspaceDir().resolve("src/main/java/com/example/Foo.java");
        assertTrue(Files.exists(expectedFile), "File should be created in ephemeral workspace");
        assertEquals("package com.example;\npublic class Foo {}", Files.readString(expectedFile));
    }

    @Test
    void testPathTraversalThrowsSecurityException() {
        FileChange maliciousPatch = FileChange.builder()
                .path("../../../etc/passwd")
                .content("root:x:0:0:root:/root:/bin/bash")
                .build();

        assertThrows(SecurityException.class, () -> workspace.applyPatch(maliciousPatch),
                "Should block path traversal attempt outside workspace");
    }

    @Test
    void testAutoCloseableDeletesWorkspaceRecursively() throws IOException {
        Path workspaceDir = workspace.getWorkspaceDir();
        assertTrue(Files.exists(workspaceDir));

        workspace.applyPatch(FileChange.builder()
                .path("sub/folder/Test.java")
                .content("class Test {}")
                .build());

        assertTrue(Files.exists(workspaceDir.resolve("sub/folder/Test.java")));

        // Close workspace
        workspace.close();

        assertTrue(workspace.isClosed());
        assertFalse(Files.exists(workspaceDir), "Ephemeral workspace directory should be deleted on close");
    }
}
