package com.automata.service;

import com.automata.model.ExtractedErrorInfo;
import com.automata.model.StackFrame;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ErrorExtractor — Parses runtime exceptions, stack traces, and test failures.
 *
 * <p>Phase 3 Upgrade: Performs frame-by-frame stack trace dissection, distinguishing
 * between user application frames and framework internals (Spring, JDK, Node.js).
 */
@Slf4j
@Service
public class ErrorExtractor {

    // Java Stack Trace Frame: "at com.example.service.PaymentService.refund(PaymentService.java:128)"
    private static final Pattern JAVA_FRAME_PATTERN = Pattern.compile(
            "^\\s*at\\s+([a-zA-Z0-9_$]+(?:\\.[a-zA-Z0-9_$]+)*)\\.([a-zA-Z0-9_$<>-]+)\\((?:([a-zA-Z0-9_$.-]+\\.java):(\\d+)|Native Method|Unknown Source)\\)",
            Pattern.MULTILINE
    );

    // Node/TypeScript Stack Frame: "at Object.processPayment (/app/src/payment.ts:45:12)" or "at /app/src/index.js:12:5"
    private static final Pattern NODE_FRAME_PATTERN = Pattern.compile(
            "^\\s*at\\s+(?:([a-zA-Z0-9_$.<>]+)\\s+\\()?(?:([^:()\\s]+):(\\d+):(\\d+))\\)?",
            Pattern.MULTILINE
    );

    // Python Traceback Frame: "File "/app/services/payment.py", line 42, in process_payment"
    private static final Pattern PYTHON_FRAME_PATTERN = Pattern.compile(
            "^\\s*File\\s+\"([^\"]+)\",\\s*line\\s*(\\d+)(?:,\\s*in\\s*([a-zA-Z0-9_]+))?",
            Pattern.MULTILINE
    );

    public ExtractedErrorInfo extractErrorInfo(String description) {
        if (description == null || description.trim().isEmpty()) {
            return new ExtractedErrorInfo();
        }

        ExtractedErrorInfo info = new ExtractedErrorInfo();
        Set<String> extractedSymbols = new LinkedHashSet<>();

        // 1. Extract Stack Traces Block
        Pattern[] stackTracePatterns = {
            Pattern.compile("(?:Error|Exception|TypeError|ReferenceError|SyntaxError)[:\\s]+([^\\n]+)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("at\\s+([^\\s]+)\\s+\\(([^:]+):(\\d+):(\\d+)\\)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:Stack trace|StackTrace):\\s*([\\s\\S]+?)(?:\\n\\n|\\n[A-Z]|$)", Pattern.CASE_INSENSITIVE)
        };

        StringBuilder stackTraceBuilder = new StringBuilder();
        for (Pattern pattern : stackTracePatterns) {
            Matcher matcher = pattern.matcher(description);
            if (matcher.find()) {
                stackTraceBuilder.append(matcher.group(0)).append("\n");
            }
        }
        if (stackTraceBuilder.length() > 0) {
            info.setStackTrace(stackTraceBuilder.toString().trim());
        }

        // 2. Extract Error Messages
        Pattern[] errorMessagePatterns = {
            Pattern.compile("(?:Error|Exception|Failed|Fails?):\\s*([^\\n]+)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:Error message|Error Message):\\s*([^\\n]+)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\"([^\"]*Error[^\"]*)\"|'([^']*Error[^']*)'", Pattern.CASE_INSENSITIVE)
        };

        for (Pattern pattern : errorMessagePatterns) {
            Matcher matcher = pattern.matcher(description);
            if (matcher.find()) {
                String match = matcher.group(1) != null ? matcher.group(1) :
                              (matcher.group(2) != null ? matcher.group(2) : matcher.group(0));
                info.setErrorMessage(match.trim());
                break;
            }
        }

        // 3. Extract Test Failures
        Pattern[] testFailurePatterns = {
            Pattern.compile("(?:Test|Spec)\\s+(?:failed|failure|error)[:\\s]+([^\\n]+)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:FAIL|FAILED|ERROR)\\s+([^\\n]+)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:Expected|Expected:)\\s+([^\\n]+)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:Actual|Actual:)\\s+([^\\n]+)", Pattern.CASE_INSENSITIVE)
        };

        for (Pattern pattern : testFailurePatterns) {
            Matcher matcher = pattern.matcher(description);
            if (matcher.find()) {
                String match = matcher.group(1) != null ? matcher.group(1) : matcher.group(0);
                info.setTestFailure(match.trim());
                break;
            }
        }

        // 4. Extract Direct File Path and Line Number (legacy fallback)
        Pattern fileLinePattern = Pattern.compile("([\\/\\w\\-\\.]+\\.(?:ts|tsx|js|jsx|java|py)):(\\d+)");
        Matcher fileLineMatcher = fileLinePattern.matcher(description);
        if (fileLineMatcher.find()) {
            info.setFilePath(fileLineMatcher.group(1));
            try {
                info.setLineNumber(Integer.parseInt(fileLineMatcher.group(2)));
            } catch (NumberFormatException ignored) {}
        }

        // 5. Extract Error Type
        Pattern errorTypePattern = Pattern.compile(
                "([A-Za-z0-9_]*(?:TypeError|ReferenceError|SyntaxError|NullPointerException|IllegalArgumentException|" +
                "IllegalStateException|IndexOutOfBoundsException|NoSuchElementException|TimeoutException|" +
                "AssertionError|Error|Exception|ValidationError|RuntimeError))",
                Pattern.CASE_INSENSITIVE
        );
        Matcher errorTypeMatcher = errorTypePattern.matcher(description);
        if (errorTypeMatcher.find()) {
            String errType = errorTypeMatcher.group(1);
            info.setErrorType(errType);
            extractedSymbols.add(errType);
        }

        // 6. Deep Stack Frame Parsing (Java, Node/TS, Python)
        List<StackFrame> parsedFrames = parseStackFrames(description);
        info.setStackFrames(parsedFrames);

        // Populate symbols from stack frames
        for (StackFrame frame : parsedFrames) {
            if (frame.isApplicationFrame()) {
                if (frame.getSimpleClassName() != null) extractedSymbols.add(frame.getSimpleClassName());
                if (frame.getMethodName() != null && !frame.getMethodName().startsWith("<")) {
                    extractedSymbols.add(frame.getMethodName());
                }
            }
        }

        // If top application frame exists, application frame takes highest priority
        StackFrame topAppFrame = info.getTopApplicationFrame();
        if (topAppFrame != null && topAppFrame.isApplicationFrame()) {
            if (topAppFrame.getFileName() != null) {
                info.setFilePath(topAppFrame.getFileName());
            }
            if (topAppFrame.getLineNumber() != null) {
                info.setLineNumber(topAppFrame.getLineNumber());
            }
        } else if (topAppFrame != null && info.getFilePath() == null) {
            if (topAppFrame.getFileName() != null) {
                info.setFilePath(topAppFrame.getFileName());
            }
            if (topAppFrame.getLineNumber() != null) {
                info.setLineNumber(topAppFrame.getLineNumber());
            }
        }

        info.setExtractedSymbols(new ArrayList<>(extractedSymbols));
        return info;
    }

    /**
     * Parses all stack frames across Java, TypeScript/Node, and Python dialects.
     */
    public List<StackFrame> parseStackFrames(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptyList();
        }

        List<StackFrame> frames = new ArrayList<>();

        // Check Java Frames
        Matcher javaMatcher = JAVA_FRAME_PATTERN.matcher(text);
        while (javaMatcher.find()) {
            String fullClass = javaMatcher.group(1);
            String method = javaMatcher.group(2);
            String fileName = javaMatcher.group(3);
            String lineStr = javaMatcher.group(4);

            Integer lineNum = null;
            if (lineStr != null) {
                try {
                    lineNum = Integer.parseInt(lineStr);
                } catch (NumberFormatException ignored) {}
            }

            String simpleClass = fullClass;
            int lastDot = fullClass.lastIndexOf('.');
            if (lastDot >= 0 && lastDot < fullClass.length() - 1) {
                simpleClass = fullClass.substring(lastDot + 1);
            }

            boolean isApp = StackFrame.isLikelyApplicationFrame(fullClass, fileName);

            frames.add(StackFrame.builder()
                    .rawLine(javaMatcher.group(0).trim())
                    .className(fullClass)
                    .simpleClassName(simpleClass)
                    .methodName(method)
                    .fileName(fileName)
                    .lineNumber(lineNum)
                    .isApplicationFrame(isApp)
                    .build());
        }

        // If no Java frames found, check Node/TypeScript frames
        if (frames.isEmpty()) {
            Matcher nodeMatcher = NODE_FRAME_PATTERN.matcher(text);
            while (nodeMatcher.find()) {
                String rawMethod = nodeMatcher.group(1);
                String method = rawMethod;
                if (rawMethod != null && rawMethod.contains(".")) {
                    method = rawMethod.substring(rawMethod.lastIndexOf('.') + 1);
                }
                String filePath = nodeMatcher.group(2);
                String lineStr = nodeMatcher.group(3);

                Integer lineNum = null;
                if (lineStr != null) {
                    try {
                        lineNum = Integer.parseInt(lineStr);
                    } catch (NumberFormatException ignored) {}
                }

                String fileName = filePath;
                if (filePath != null && filePath.contains("/")) {
                    fileName = filePath.substring(filePath.lastIndexOf('/') + 1);
                }

                boolean isApp = StackFrame.isLikelyApplicationFrame(null, filePath);

                frames.add(StackFrame.builder()
                        .rawLine(nodeMatcher.group(0).trim())
                        .methodName(method)
                        .fileName(fileName)
                        .lineNumber(lineNum)
                        .isApplicationFrame(isApp)
                        .build());
            }
        }

        // If still empty, check Python frames
        if (frames.isEmpty()) {
            Matcher pyMatcher = PYTHON_FRAME_PATTERN.matcher(text);
            while (pyMatcher.find()) {
                String filePath = pyMatcher.group(1);
                String lineStr = pyMatcher.group(2);
                String method = pyMatcher.group(3);

                Integer lineNum = null;
                if (lineStr != null) {
                    try {
                        lineNum = Integer.parseInt(lineStr);
                    } catch (NumberFormatException ignored) {}
                }

                String fileName = filePath;
                if (filePath != null && filePath.contains("/")) {
                    fileName = filePath.substring(filePath.lastIndexOf('/') + 1);
                }

                boolean isApp = StackFrame.isLikelyApplicationFrame(null, filePath);

                frames.add(StackFrame.builder()
                        .rawLine(pyMatcher.group(0).trim())
                        .methodName(method)
                        .fileName(fileName)
                        .lineNumber(lineNum)
                        .isApplicationFrame(isApp)
                        .build());
            }
        }

        return frames;
    }

    public String formatErrorInfoForPrompt(ExtractedErrorInfo errorInfo) {
        if (errorInfo == null || (errorInfo.getErrorMessage() == null && errorInfo.getStackTrace() == null && errorInfo.getTestFailure() == null)) {
            return "";
        }

        StringBuilder builder = new StringBuilder();
        builder.append("\n---\nError Information:\n\n");

        if (errorInfo.getErrorType() != null) {
            builder.append("Error Type: ").append(errorInfo.getErrorType()).append("\n");
        }
        if (errorInfo.getErrorMessage() != null) {
            builder.append("Error Message: ").append(errorInfo.getErrorMessage()).append("\n");
        }
        if (errorInfo.getFilePath() != null && errorInfo.getLineNumber() != null) {
            builder.append("Location: ").append(errorInfo.getFilePath()).append(":").append(errorInfo.getLineNumber()).append("\n");
        }
        if (errorInfo.getTopApplicationFrame() != null) {
            StackFrame top = errorInfo.getTopApplicationFrame();
            builder.append("Target Execution Frame: ")
                    .append(top.getClassName() != null ? top.getClassName() : top.getFileName())
                    .append(".").append(top.getMethodName() != null ? top.getMethodName() : "main")
                    .append(" (Line ").append(top.getLineNumber()).append(")\n");
        }
        if (errorInfo.getStackTrace() != null) {
            builder.append("\nStack Trace:\n").append(errorInfo.getStackTrace()).append("\n");
        }
        if (errorInfo.getTestFailure() != null) {
            builder.append("\nTest Failure:\n").append(errorInfo.getTestFailure()).append("\n");
        }

        builder.append("---\n");
        return builder.toString();
    }
}
