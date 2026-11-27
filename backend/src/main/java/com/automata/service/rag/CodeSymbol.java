package com.automata.service.rag;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.HashSet;
import java.util.Set;

/**
 * CodeSymbol — High-level AST symbol metadata extracted from a source code file.
 *
 * <p>Allows the HybridRetriever to match queries against actual class and method
 * declarations rather than imprecise keyword substring matching.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CodeSymbol {

    private String filePath;
    private String packageName;

    @Builder.Default
    private Set<String> classes = new HashSet<>();

    @Builder.Default
    private Set<String> methods = new HashSet<>();

    @Builder.Default
    private Set<String> imports = new HashSet<>();

    private boolean isTestFile;
    private int lineCount;

    /**
     * Checks if this file declares or imports a given symbol.
     */
    public boolean containsSymbol(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return false;
        }

        String lower = symbol.toLowerCase();

        // Exact or case-insensitive class match
        for (String c : classes) {
            if (c.equalsIgnoreCase(symbol) || c.toLowerCase().contains(lower)) {
                return true;
            }
        }

        // Exact or case-insensitive method match
        for (String m : methods) {
            if (m.equalsIgnoreCase(symbol) || m.toLowerCase().contains(lower)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Checks if this file is a unit/integration test corresponding to a given class name.
     */
    public boolean isTestForClass(String className) {
        if (!isTestFile || className == null || className.isBlank()) {
            return false;
        }

        String lowerClass = className.toLowerCase();
        String lowerFile = filePath.toLowerCase();

        // Standard conventions: PaymentServiceTest.java, PaymentServiceSpec.ts, test_payment.py
        return lowerFile.contains(lowerClass + "test") ||
                lowerFile.contains(lowerClass + "tests") ||
                lowerFile.contains(lowerClass + "spec") ||
                lowerFile.contains("test_" + lowerClass) ||
                lowerFile.contains(lowerClass + "_test");
    }
}
