package com.automata.sandbox;

import com.automata.model.CompilationResult;
import com.automata.model.FileChange;
import com.automata.service.CompilerSandboxService;
import com.automata.service.sandbox.IsolatedProcessRunner;
import com.automata.service.sandbox.WorkspaceManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CompilerSandboxServiceTest {

    private CompilerSandboxService compilerSandboxService;
    private WorkspaceManager workspaceManager;
    private IsolatedProcessRunner processRunner;
    private Path tempWorkspacesDir;
    private Path mockHostProject;

    @BeforeEach
    void setUp() throws IOException {
        compilerSandboxService = new CompilerSandboxService();
        workspaceManager = new WorkspaceManager();
        processRunner = new IsolatedProcessRunner();

        tempWorkspacesDir = Files.createTempDirectory("automata-sandbox-test");
        ReflectionTestUtils.setField(workspaceManager, "customBaseDir", tempWorkspacesDir.toString());
        ReflectionTestUtils.setField(workspaceManager, "cleanupWorkspaces", true);
        workspaceManager.init();

        ReflectionTestUtils.setField(processRunner, "dockerEnabled", false);
        ReflectionTestUtils.setField(processRunner, "maxMemoryMb", 256);
        ReflectionTestUtils.setField(processRunner, "cpuLimit", 1.0);

        ReflectionTestUtils.setField(compilerSandboxService, "compilerEnabled", true);
        ReflectionTestUtils.setField(compilerSandboxService, "timeoutSeconds", 15);
        ReflectionTestUtils.setField(compilerSandboxService, "runTests", false);
        ReflectionTestUtils.setField(compilerSandboxService, "workspaceManager", workspaceManager);
        ReflectionTestUtils.setField(compilerSandboxService, "isolatedProcessRunner", processRunner);

        // Create a mock host project
        mockHostProject = Files.createTempDirectory("host-project");
        Files.writeString(mockHostProject.resolve("pom.xml"), "<project></project>");
        Path src = mockHostProject.resolve("src/main/java");
        Files.createDirectories(src);
        Files.writeString(src.resolve("Original.java"), "public class Original {}");
    }

    @AfterEach
    void tearDown() throws IOException {
        workspaceManager.deleteRecursively(tempWorkspacesDir);
        workspaceManager.deleteRecursively(mockHostProject);
    }

    @Test
    void testCompilerCheckLeavesHostProjectUntouched() throws IOException {
        String originalContent = Files.readString(mockHostProject.resolve("src/main/java/Original.java"));

        List<FileChange> patches = List.of(
                FileChange.builder()
                        .path("src/main/java/Original.java")
                        .content("public class Original { public void mutated() {} }")
                        .build(),
                FileChange.builder()
                        .path("src/main/java/NewFile.java")
                        .content("public class NewFile {}")
                        .build()
        );

        // Run compiler check
        CompilationResult result = compilerSandboxService.runCompilerCheck(
                "job-ZERO-HOST-MUTATION", patches, mockHostProject.toString());

        assertNotNull(result);

        // CRUCIAL VERIFICATION: Host project files must be 100% untouched!
        assertEquals(originalContent, Files.readString(mockHostProject.resolve("src/main/java/Original.java")),
                "Host file must remain completely untouched");
        assertFalse(Files.exists(mockHostProject.resolve("src/main/java/NewFile.java")),
                "New patch file must NOT exist on host project");

        // Verify ephemeral workspace was cleaned up
        assertFalse(Files.exists(tempWorkspacesDir.resolve("job-ZERO-HOST-MUTATION")),
                "Ephemeral workspace must be deleted after execution");
    }

    @Test
    void testDetectProjectType() {
        assertEquals("maven", compilerSandboxService.detectProjectType(mockHostProject.toString()));
        assertEquals("unknown", compilerSandboxService.detectProjectType(tempWorkspacesDir.toString()));
        assertEquals("unknown", compilerSandboxService.detectProjectType(null));
    }
}
