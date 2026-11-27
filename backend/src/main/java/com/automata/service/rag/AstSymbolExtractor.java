package com.automata.service.rag;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AstSymbolExtractor — Lexical and AST symbol extractor for polyglot source code.
 *
 * <p>Extracts package namespaces, class/interface definitions, method signatures,
 * and imports from Java, TypeScript, JavaScript, and Python without incurring heavy
 * binary runtime dependencies.
 */
@Slf4j
@Service
public class AstSymbolExtractor {

    // ─── Java Regex Patterns ───────────────────────────────────────────────
    private static final Pattern JAVA_PACKAGE =
            Pattern.compile("(?m)^\\s*package\\s+([a-zA-Z0-9_.]+);");
    private static final Pattern JAVA_CLASS =
            Pattern.compile("(?m)^\\s*(?:public|protected|private)?\\s*(?:static|abstract|final|sealed|non-sealed)?\\s*(?:class|interface|record|enum)\\s+([A-Za-z0-9_]+)");
    private static final Pattern JAVA_METHOD =
            Pattern.compile("(?m)^\\s*(?:(?:public|protected|private|static|final|synchronized|abstract|default)\\s+)+(?:<[^>]+>\\s+)?(?:[\\w<>\\[\\],\\s]+)\\s+([a-zA-Z0-9_]+)\\s*\\(");
    private static final Pattern JAVA_IMPORT =
            Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?([a-zA-Z0-9_.*]+);");

    // ─── TypeScript / JavaScript Patterns ──────────────────────────────────
    private static final Pattern TS_CLASS =
            Pattern.compile("(?m)^\\s*(?:export\\s+)?(?:default\\s+)?(?:class|interface|type)\\s+([A-Za-z0-9_]+)");
    private static final Pattern TS_FUNCTION =
            Pattern.compile("(?m)^\\s*(?:export\\s+)?(?:async\\s+)?function\\s+([A-Za-z0-9_]+)");
    private static final Pattern TS_ARROW_OR_CONST =
            Pattern.compile("(?m)^\\s*(?:export\\s+)?(?:const|let|var)\\s+([A-Za-z0-9_]+)\\s*=\\s*(?:async\\s*)?\\(");
    private static final Pattern TS_IMPORT =
            Pattern.compile("(?m)^\\s*import\\s+.*?from\\s+['\"]([^'\"]+)['\"]");

    // ─── Python Patterns ───────────────────────────────────────────────────
    private static final Pattern PY_CLASS =
            Pattern.compile("(?m)^\\s*class\\s+([A-Za-z0-9_]+)");
    private static final Pattern PY_DEF =
            Pattern.compile("(?m)^\\s*def\\s+([A-Za-z0-9_]+)\\s*\\(");
    private static final Pattern PY_IMPORT =
            Pattern.compile("(?m)^\\s*(?:import\\s+([a-zA-Z0-9_.]+)|from\\s+([a-zA-Z0-9_.]+)\\s+import)");

    // ─── Query Symbol Extraction Patterns ──────────────────────────────────
    private static final Pattern QUERY_CAMEL_CASE =
            Pattern.compile("\\b([A-Z][a-zA-Z0-9_]{2,})\\b");
    private static final Pattern QUERY_METHOD_CALL =
            Pattern.compile("\\b([a-z][a-zA-Z0-9_]{2,})\\s*\\(");
    private static final Pattern QUERY_EXCEPTION =
            Pattern.compile("\\b([A-Za-z0-9_]+(?:Exception|Error|Failure))\\b");
    private static final Pattern QUERY_QUALIFIED_SYMBOL =
            Pattern.compile("\\b([a-zA-Z0-9_]+\\.[a-zA-Z0-9_.]+)\\b");

    private static final Set<String> KEYWORD_BLACKLIST = Set.of(
            "if", "for", "while", "catch", "switch", "return", "throw", "assert",
            "String", "Integer", "Long", "Boolean", "List", "Map", "Set", "Optional",
            "void", "public", "private", "protected", "class", "interface", "true", "false", "null",
            "Exception", "Error", "Throwable", "Object"
    );

    /**
     * Extracts structural AST symbols from a file's content.
     */
    public CodeSymbol extractSymbols(String filePath, String sourceCode) {
        if (filePath == null) {
            filePath = "";
        }
        if (sourceCode == null) {
            sourceCode = "";
        }

        Set<String> classes = new LinkedHashSet<>();
        Set<String> methods = new LinkedHashSet<>();
        Set<String> imports = new LinkedHashSet<>();
        String packageName = null;

        String lowerPath = filePath.toLowerCase();

        if (lowerPath.endsWith(".java")) {
            packageName = extractFirstGroup(JAVA_PACKAGE, sourceCode);
            classes.addAll(extractAllGroups(JAVA_CLASS, sourceCode));
            methods.addAll(extractAllGroups(JAVA_METHOD, sourceCode));
            imports.addAll(extractAllGroups(JAVA_IMPORT, sourceCode));
        } else if (lowerPath.endsWith(".ts") || lowerPath.endsWith(".tsx") ||
                lowerPath.endsWith(".js") || lowerPath.endsWith(".jsx")) {
            classes.addAll(extractAllGroups(TS_CLASS, sourceCode));
            methods.addAll(extractAllGroups(TS_FUNCTION, sourceCode));
            methods.addAll(extractAllGroups(TS_ARROW_OR_CONST, sourceCode));
            imports.addAll(extractAllGroups(TS_IMPORT, sourceCode));
        } else if (lowerPath.endsWith(".py")) {
            classes.addAll(extractAllGroups(PY_CLASS, sourceCode));
            methods.addAll(extractAllGroups(PY_DEF, sourceCode));
            imports.addAll(extractAllGroups(PY_IMPORT, sourceCode));
        }

        // Clean method names from language keywords
        methods.removeIf(KEYWORD_BLACKLIST::contains);

        boolean isTest = isTestFile(filePath);
        int lineCount = sourceCode.isEmpty() ? 0 : sourceCode.split("\r\n|\r|\n", -1).length;

        return CodeSymbol.builder()
                .filePath(filePath)
                .packageName(packageName)
                .classes(classes)
                .methods(methods)
                .imports(imports)
                .isTestFile(isTest)
                .lineCount(lineCount)
                .build();
    }

    /**
     * Extracts potential code symbols (classes, methods, exceptions) from issue text.
     */
    public List<String> extractQuerySymbols(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptyList();
        }

        Set<String> symbols = new LinkedHashSet<>();

        // 1. Exceptions & Errors (High signal)
        Matcher excMatcher = QUERY_EXCEPTION.matcher(text);
        while (excMatcher.find()) {
            symbols.add(excMatcher.group(1));
        }

        // 2. Method Invocations like "processOrder()"
        Matcher methodMatcher = QUERY_METHOD_CALL.matcher(text);
        while (methodMatcher.find()) {
            String m = methodMatcher.group(1);
            if (!KEYWORD_BLACKLIST.contains(m)) {
                symbols.add(m);
            }
        }

        // 3. CamelCase Classes like "PaymentGateway"
        Matcher camelMatcher = QUERY_CAMEL_CASE.matcher(text);
        while (camelMatcher.find()) {
            String c = camelMatcher.group(1);
            if (!KEYWORD_BLACKLIST.contains(c) && c.length() > 3) {
                symbols.add(c);
            }
        }

        // 4. Qualified Symbols like "com.automata.service.PaymentService"
        Matcher qualifiedMatcher = QUERY_QUALIFIED_SYMBOL.matcher(text);
        while (qualifiedMatcher.find()) {
            String q = qualifiedMatcher.group(1);
            // Ignore file paths or simple decimals
            if (q.contains(".") && !q.matches(".*\\d+.*") && q.length() > 5) {
                symbols.add(q);
                // Also add simple name
                int lastDot = q.lastIndexOf('.');
                if (lastDot > 0 && lastDot < q.length() - 1) {
                    symbols.add(q.substring(lastDot + 1));
                }
            }
        }

        return new ArrayList<>(symbols);
    }

    /**
     * Identifies test files based on standard ecosystem conventions.
     */
    public boolean isTestFile(String filePath) {
        if (filePath == null) return false;
        String lower = filePath.toLowerCase();
        String fileName = filePath.contains("/") ? filePath.substring(filePath.lastIndexOf('/') + 1) : filePath;
        String lowerFile = fileName.toLowerCase();

        return lower.endsWith("test.java") ||
                lower.endsWith("tests.java") ||
                lower.endsWith("testcase.java") ||
                lower.endsWith("it.java") ||
                lower.endsWith(".test.ts") ||
                lower.endsWith(".spec.ts") ||
                lower.endsWith(".test.tsx") ||
                lower.endsWith(".spec.tsx") ||
                lower.endsWith(".test.js") ||
                lower.endsWith(".spec.js") ||
                lower.contains("/test/") ||
                lower.contains("/tests/") ||
                lower.contains("/__tests__/") ||
                lower.startsWith("test/") ||
                lower.startsWith("tests/") ||
                lowerFile.startsWith("test_") ||
                lowerFile.endsWith("_test.py");
    }

    private String extractFirstGroup(Pattern pattern, String content) {
        Matcher matcher = pattern.matcher(content);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        return null;
    }

    private Set<String> extractAllGroups(Pattern pattern, String content) {
        Set<String> results = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(content);
        while (matcher.find()) {
            for (int i = 1; i <= matcher.groupCount(); i++) {
                String val = matcher.group(i);
                if (val != null && !val.isBlank()) {
                    results.add(val.trim());
                }
            }
        }
        return results;
    }
}
