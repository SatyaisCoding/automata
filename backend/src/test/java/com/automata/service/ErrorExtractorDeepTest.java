package com.automata.service;

import com.automata.model.ExtractedErrorInfo;
import com.automata.model.StackFrame;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ErrorExtractor Deep Stack Trace Parsing Tests")
class ErrorExtractorDeepTest {

    private ErrorExtractor extractor;

    @BeforeEach
    void setUp() {
        extractor = new ErrorExtractor();
    }

    @Test
    @DisplayName("Parses Java stack trace into individual frames and filters framework internals")
    void testParseJavaStackTrace() {
        String description = """
                NullPointerException: Cannot invoke method on null object
                
                Stack trace:
                java.lang.NullPointerException: Cannot invoke "String.length()" because "name" is null
                \tat org.springframework.web.servlet.DispatcherServlet.doDispatch(DispatcherServlet.java:1089)
                \tat com.automata.service.PaymentService.refund(PaymentService.java:128)
                \tat com.automata.controller.PaymentController.process(PaymentController.java:45)
                \tat org.apache.catalina.core.StandardEngineValve.invoke(StandardEngineValve.java:74)
                """;

        ExtractedErrorInfo info = extractor.extractErrorInfo(description);

        assertNotNull(info);
        assertEquals("NullPointerException", info.getErrorType());
        assertEquals("PaymentService.java", info.getFilePath());
        assertEquals(128, info.getLineNumber());

        List<StackFrame> frames = info.getStackFrames();
        assertEquals(4, frames.size());

        // Frame 0: Spring DispatcherServlet (Framework)
        assertFalse(frames.get(0).isApplicationFrame());
        assertEquals("DispatcherServlet.java", frames.get(0).getFileName());

        // Frame 1: PaymentService (Application frame - TOP)
        assertTrue(frames.get(1).isApplicationFrame());
        assertEquals("PaymentService.java", frames.get(1).getFileName());
        assertEquals("PaymentService", frames.get(1).getSimpleClassName());
        assertEquals("refund", frames.get(1).getMethodName());
        assertEquals(128, frames.get(1).getLineNumber());

        // Top application frame matches Frame 1
        StackFrame topAppFrame = info.getTopApplicationFrame();
        assertNotNull(topAppFrame);
        assertEquals("PaymentService.java", topAppFrame.getFileName());
        assertEquals(128, topAppFrame.getLineNumber());

        // Verify extracted symbols
        assertTrue(info.getExtractedSymbols().contains("PaymentService"));
        assertTrue(info.getExtractedSymbols().contains("refund"));
        assertTrue(info.getExtractedSymbols().contains("NullPointerException"));
    }

    @Test
    @DisplayName("Parses Node.js / TypeScript stack frames correctly")
    void testParseNodeStackTrace() {
        String description = """
                TypeError: Cannot read property 'id' of undefined
                    at Object.processPayment (/workspace/src/services/PaymentService.ts:65:14)
                    at Module._compile (node:internal/modules/cjs/loader:1256:14)
                """;

        ExtractedErrorInfo info = extractor.extractErrorInfo(description);

        assertNotNull(info);
        assertEquals("TypeError", info.getErrorType());
        assertEquals("PaymentService.ts", info.getFilePath());
        assertEquals(65, info.getLineNumber());

        StackFrame top = info.getTopApplicationFrame();
        assertNotNull(top);
        assertEquals("PaymentService.ts", top.getFileName());
        assertEquals("processPayment", top.getMethodName());
        assertEquals(65, top.getLineNumber());
        assertTrue(top.isApplicationFrame());
    }

    @Test
    @DisplayName("Parses Python traceback frames correctly")
    void testParsePythonTraceback() {
        String description = """
                Traceback (most recent call last):
                  File "/usr/lib/python3.10/site-packages/flask/app.py", line 1820, in full_dispatch_request
                    rv = self.dispatch_request()
                  File "/app/services/billing.py", line 42, in process_refund
                    raise ValueError("Negative balance")
                ValueError: Negative balance
                """;

        ExtractedErrorInfo info = extractor.extractErrorInfo(description);

        assertNotNull(info);
        assertEquals("billing.py", info.getFilePath());
        assertEquals(42, info.getLineNumber());

        StackFrame top = info.getTopApplicationFrame();
        assertNotNull(top);
        assertEquals("billing.py", top.getFileName());
        assertEquals("process_refund", top.getMethodName());
        assertEquals(42, top.getLineNumber());
    }
}
