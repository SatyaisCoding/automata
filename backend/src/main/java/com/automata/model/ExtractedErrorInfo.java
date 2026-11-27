package com.automata.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * ExtractedErrorInfo — Structured breakdown of errors, stack traces, and test failures.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ExtractedErrorInfo {
    private String errorMessage;
    private String stackTrace;
    private String testFailure;
    private String errorType;
    private Integer lineNumber;
    private String filePath;

    // Phase 3 Deep Retrieval Enhancements
    @Builder.Default
    private List<StackFrame> stackFrames = new ArrayList<>();

    @Builder.Default
    private List<String> extractedSymbols = new ArrayList<>();

    private String rootCauseMessage;

    /**
     * Returns the topmost application-level stack frame (skipping JDK/Spring internals).
     */
    public StackFrame getTopApplicationFrame() {
        if (stackFrames == null || stackFrames.isEmpty()) {
            return null;
        }
        return stackFrames.stream()
                .filter(StackFrame::isApplicationFrame)
                .findFirst()
                .orElse(stackFrames.get(0));
    }
}
