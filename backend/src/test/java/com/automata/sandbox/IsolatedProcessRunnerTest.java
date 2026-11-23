package com.automata.sandbox;

import com.automata.service.sandbox.EphemeralWorkspace;
import com.automata.service.sandbox.IsolatedProcessRunner;
import com.automata.service.sandbox.ProcessExecutionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class IsolatedProcessRunnerTest {

    private IsolatedProcessRunner processRunner;
    private Path tempWs;
    private EphemeralWorkspace workspace;

    @BeforeEach
    void setUp() throws IOException {
        processRunner = new IsolatedProcessRunner();
        ReflectionTestUtils.setField(processRunner, "dockerEnabled", false);
        ReflectionTestUtils.setField(processRunner, "maxMemoryMb", 256);
        ReflectionTestUtils.setField(processRunner, "cpuLimit", 1.0);

        tempWs = Files.createTempDirectory("isolated-runner-ws");
        workspace = new EphemeralWorkspace("test-run", tempWs, false);
    }

    @AfterEach
    void tearDown() {
        if (workspace != null) {
            workspace.close();
        }
    }

    @Test
    void testEnvironmentSanitizerStripsHostSecrets() {
        Map<String, String> hostEnv = Map.of(
                "PATH", "/usr/bin:/bin",
                "JAVA_HOME", "/usr/lib/jvm/default",
                "GITHUB_TOKEN", "ghp_1234567890abcdef",
                "GEMINI_API_KEY", "AIzaSySecretToken",
                "GROQ_API_KEY", "gsk_secretGroqToken",
                "JIRA_API_TOKEN", "jiraSecret987",
                "AWS_SECRET_ACCESS_KEY", "awsSecretKeyXYZ",
                "DATABASE_PASSWORD", "superSecretPass",
                "NORMAL_VAR", "ordinaryValue"
        );

        Map<String, String> sanitized = processRunner.sanitizeEnvironment(hostEnv);

        // Safe variables must remain
        assertEquals("/usr/bin:/bin", sanitized.get("PATH"));
        assertEquals("/usr/lib/jvm/default", sanitized.get("JAVA_HOME"));
        assertEquals("ordinaryValue", sanitized.get("NORMAL_VAR"));

        // Sensitive credentials must be completely stripped
        assertFalse(sanitized.containsKey("GITHUB_TOKEN"), "GITHUB_TOKEN must be stripped");
        assertFalse(sanitized.containsKey("GEMINI_API_KEY"), "GEMINI_API_KEY must be stripped");
        assertFalse(sanitized.containsKey("GROQ_API_KEY"), "GROQ_API_KEY must be stripped");
        assertFalse(sanitized.containsKey("JIRA_API_TOKEN"), "JIRA_API_TOKEN must be stripped");
        assertFalse(sanitized.containsKey("AWS_SECRET_ACCESS_KEY"), "AWS_SECRET_ACCESS_KEY must be stripped");
        assertFalse(sanitized.containsKey("DATABASE_PASSWORD"), "DATABASE_PASSWORD must be stripped");
    }

    @Test
    void testExecuteProcessBuilderRunsInWorkspace() {
        // Run a lightweight command (e.g., java -version)
        List<String> cmd = List.of("java", "-version");
        ProcessExecutionResult result = processRunner.execute(workspace, "maven", cmd, 10);

        assertNotNull(result);
        assertEquals(0, result.getExitCode());
        assertEquals("process_builder", result.getExecutionTier());
        assertTrue(result.getDurationMs() >= 0);
        assertNotNull(result.getRawOutput());
    }
}
