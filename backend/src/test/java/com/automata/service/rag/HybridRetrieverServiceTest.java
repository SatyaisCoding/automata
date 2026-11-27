package com.automata.service.rag;

import com.automata.model.ExtractedErrorInfo;
import com.automata.model.JiraTicket;
import com.automata.model.StackFrame;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("HybridRetrieverService Unit Tests")
class HybridRetrieverServiceTest {

    private HybridRetrieverService retriever;
    private AstSymbolExtractor astExtractor;

    @BeforeEach
    void setUp() {
        retriever = new HybridRetrieverService();
        astExtractor = new AstSymbolExtractor();
        ReflectionTestUtils.setField(retriever, "astSymbolExtractor", astExtractor);
        ReflectionTestUtils.setField(retriever, "topFilesLimit", 3);
        ReflectionTestUtils.setField(retriever, "maxContextChars", 1000);
    }

    @Test
    @DisplayName("Prioritizes file in topmost application stack trace over superficial keyword matches")
    void testStackTracePriority() {
        List<String> repoFiles = List.of(
                "src/main/java/com/automata/service/PaymentService.java",
                "src/main/java/com/automata/controller/PaymentController.java",
                "docs/PaymentArchitecture.md",
                "src/main/java/com/automata/util/PaymentHelper.java",
                "target/classes/PaymentService.class" // should be ignored
        );

        JiraTicket ticket = JiraTicket.builder()
                .key("PROD-404")
                .summary("Payment failure during checkout")
                .description("Users report payment fails. Please check PaymentController.")
                .build();

        // Stack trace shows the real failure is in PaymentService line 128
        ExtractedErrorInfo errorInfo = ExtractedErrorInfo.builder()
                .errorType("NullPointerException")
                .filePath("PaymentService.java")
                .lineNumber(128)
                .stackFrames(List.of(
                        StackFrame.builder()
                                .fileName("PaymentService.java")
                                .simpleClassName("PaymentService")
                                .methodName("refund")
                                .lineNumber(128)
                                .isApplicationFrame(true)
                                .build()
                ))
                .build();

        List<HybridRetrieverService.ScoredCandidate> ranked = retriever.rankFiles(repoFiles, ticket, errorInfo);

        assertFalse(ranked.isEmpty());
        // Top candidate MUST be PaymentService.java because of the stack frame hit (+100)
        assertEquals("src/main/java/com/automata/service/PaymentService.java", ranked.get(0).getPath());
        assertTrue(ranked.get(0).getScore() >= 100);
        assertEquals(128, ranked.get(0).getTargetLineNumber());
    }

    @Test
    @DisplayName("Promotes correlated test file when primary production file is ranked")
    void testCorrelatedTestPromotion() {
        List<String> repoFiles = List.of(
                "src/main/java/com/automata/service/OrderService.java",
                "src/test/java/com/automata/service/OrderServiceTest.java",
                "src/main/java/com/automata/service/UserService.java",
                "src/main/java/com/automata/service/NotificationService.java"
        );

        JiraTicket ticket = JiraTicket.builder()
                .key("PROD-505")
                .summary("OrderService calculation bug")
                .description("Discount calculation in OrderService returns negative values.")
                .build();

        ExtractedErrorInfo errorInfo = ExtractedErrorInfo.builder()
                .extractedSymbols(List.of("OrderService"))
                .build();

        List<HybridRetrieverService.ScoredCandidate> ranked = retriever.rankFiles(repoFiles, ticket, errorInfo);

        assertTrue(ranked.size() >= 2);
        assertEquals("src/main/java/com/automata/service/OrderService.java", ranked.get(0).getPath());
        // OrderServiceTest.java should be boosted and included in top candidates!
        boolean testFileIncluded = ranked.stream()
                .anyMatch(c -> c.getPath().contains("OrderServiceTest.java"));
        assertTrue(testFileIncluded, "Correlated test file should be promoted into top results");
    }

    @Test
    @DisplayName("Slices context window around stack trace line number preserving class header")
    void testContextSlicingAroundLineNumber() {
        StringBuilder sb = new StringBuilder();
        sb.append("package com.automata.service;\n\n");
        sb.append("import java.util.List;\n\n");
        sb.append("public class LongService {\n");

        for (int i = 5; i <= 200; i++) {
            if (i == 128) {
                sb.append("    public void failingMethod() { throw new NullPointerException(); } // Line 128\n");
            } else {
                sb.append("    public void method").append(i).append("() { /* no-op */ }\n");
            }
        }
        sb.append("}\n");

        String fullSource = sb.toString();

        String sliced = retriever.sliceContent("LongService.java", fullSource, 128);

        assertNotNull(sliced);
        // Header preserved
        assertTrue(sliced.contains("package com.automata.service;"));
        assertTrue(sliced.contains("public class LongService"));
        // Focus window contains line 128
        assertTrue(sliced.contains("failingMethod()"));
        assertTrue(sliced.contains("Focus Window around Stack Trace (Line 128)"));
        // Distant lines should be omitted
        assertFalse(sliced.contains("method30()"));
        assertFalse(sliced.contains("method195()"));
    }
}
