package com.automata.sandbox;

import com.automata.service.sandbox.EphemeralWorkspace;
import com.automata.service.sandbox.WorkspaceManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceManagerTest {

    private WorkspaceManager workspaceManager;
    private Path tempWorkspacesDir;
    private Path tempBaseProject;

    @BeforeEach
    void setUp() throws IOException {
        workspaceManager = new WorkspaceManager();
        tempWorkspacesDir = Files.createTempDirectory("automata-wm-test");
        ReflectionTestUtils.setField(workspaceManager, "customBaseDir", tempWorkspacesDir.toString());
        ReflectionTestUtils.setField(workspaceManager, "cleanupWorkspaces", true);
        workspaceManager.init();

        // Create a mock base project
        tempBaseProject = Files.createTempDirectory("mock-project");
        Files.writeString(tempBaseProject.resolve("pom.xml"), "<project></project>");
        
        Path srcDir = tempBaseProject.resolve("src/main/java");
        Files.createDirectories(srcDir);
        Files.writeString(srcDir.resolve("App.java"), "public class App {}");

        // Create excluded directories
        Path targetDir = tempBaseProject.resolve("target/classes");
        Files.createDirectories(targetDir);
        Files.writeString(targetDir.resolve("App.class"), "bytecode");

        Path gitDir = tempBaseProject.resolve(".git/objects");
        Files.createDirectories(gitDir);
        Files.writeString(gitDir.resolve("commit"), "git-blob");
    }

    @AfterEach
    void tearDown() throws IOException {
        workspaceManager.deleteRecursively(tempWorkspacesDir);
        workspaceManager.deleteRecursively(tempBaseProject);
    }

    @Test
    void testCreateWorkspaceMirrorsSourceWhileExcludingBuildArtifacts() throws IOException {
        try (EphemeralWorkspace ws = workspaceManager.createWorkspace("PROD/123:attack", tempBaseProject.toString())) {
            assertNotNull(ws);
            Path wsDir = ws.getWorkspaceDir();
            assertTrue(Files.exists(wsDir), "Workspace directory should exist");

            // Verify pom.xml and src/ were copied
            assertTrue(Files.exists(wsDir.resolve("pom.xml")));
            assertTrue(Files.exists(wsDir.resolve("src/main/java/App.java")));

            // Verify target/ and .git/ were excluded
            assertFalse(Files.exists(wsDir.resolve("target")), "target directory must be excluded");
            assertFalse(Files.exists(wsDir.resolve(".git")), ".git directory must be excluded");
        }
    }

    @Test
    void testSanitizesJobId() throws IOException {
        try (EphemeralWorkspace ws = workspaceManager.createWorkspace("../../escaping-job", null)) {
            assertTrue(ws.getWorkspaceDir().startsWith(tempWorkspacesDir),
                    "Sanitized workspace path must stay inside base directory");
        }
    }
}
