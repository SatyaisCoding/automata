package com.automata.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Set;

/**
 * StackFrame — Represents a parsed stack trace execution frame.
 *
 * <p>Enables the RAG retrieval engine to target exact files, classes, methods,
 * and line numbers instead of guessing from keyword substrings.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StackFrame {

    private String fileName;
    private String className;
    private String simpleClassName;
    private String methodName;
    private Integer lineNumber;
    private boolean isApplicationFrame;
    private String rawLine;

    private static final Set<String> FRAMEWORK_PREFIXES = Set.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "org.springframework.",
            "org.apache.",
            "org.junit.",
            "org.mockito.",
            "org.hibernate.",
            "io.netty.",
            "com.fasterxml.jackson.",
            "node:internal",
            "internal/process",
            "node_modules"
    );

    /**
     * Determines whether this stack frame belongs to user application code
     * or third-party/JDK framework internals.
     */
    public static boolean isLikelyApplicationFrame(String className, String fileName) {
        if (className != null) {
            String lower = className.toLowerCase();
            for (String prefix : FRAMEWORK_PREFIXES) {
                if (lower.startsWith(prefix.toLowerCase())) {
                    return false;
                }
            }
        }

        if (fileName != null) {
            String lowerFile = fileName.toLowerCase();
            if (lowerFile.contains("node_modules") || lowerFile.startsWith("node:") ||
                    lowerFile.contains("internal/") || lowerFile.contains("vendor/") ||
                    lowerFile.contains("site-packages") || lowerFile.contains("dist-packages") ||
                    lowerFile.contains("/usr/lib/") || lowerFile.contains("/lib/python") ||
                    lowerFile.contains("site-packages/") || lowerFile.contains("/flask/") ||
                    lowerFile.contains("/django/")) {
                return false;
            }
        }

        return true;
    }
}
