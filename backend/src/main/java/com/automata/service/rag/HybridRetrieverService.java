package com.automata.service.rag;

import com.automata.model.ExtractedErrorInfo;
import com.automata.model.JiraTicket;
import com.automata.model.StackFrame;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * HybridRetrieverService — Multi-signal code retrieval and context window slicing engine.
 *
 * <p>Replaces naive keyword substring matching with:
 * <ol>
 *   <li>Stack trace application frame targeting (weight: 100)</li>
 *   <li>AST symbol declaration matching for classes and methods (weight: 40-50)</li>
 *   <li>Correlated unit/integration test file promotion (weight: 35)</li>
 *   <li>Intelligent focus-window slicing around error line numbers (prevents arbitrary truncation)</li>
 * </ol>
 */
@Slf4j
@Service
public class HybridRetrieverService {

    @Value("${automata.rag.top-files-limit:3}")
    private int topFilesLimit;

    @Value("${automata.rag.max-context-chars:8000}")
    private int maxContextChars;

    @Autowired
    private AstSymbolExtractor astSymbolExtractor;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ScoredCandidate {
        private String path;
        private int score;
        private List<String> matchReasons;
        private Integer targetLineNumber;
        private boolean isTestFile;
    }

    private static final Set<String> IGNORED_PATH_SEGMENTS = Set.of(
            "node_modules", "dist", "build", ".next", ".env", ".git", "coverage",
            ".ds_store", "target", ".idea", ".vscode", "package-lock.json", "yarn.lock"
    );

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            ".java", ".ts", ".tsx", ".js", ".jsx", ".py", ".go",
            ".properties", ".xml", ".yml", ".yaml"
    );

    /**
     * Ranks all repository files using multi-signal scoring against ticket context and stack trace.
     */
    public List<ScoredCandidate> rankFiles(List<String> allFiles,
                                           JiraTicket ticket,
                                           ExtractedErrorInfo errorInfo) {
        if (allFiles == null || allFiles.isEmpty()) {
            return Collections.emptyList();
        }

        // 1. Extract query symbols (classes, methods, exceptions)
        String combinedText = (ticket.getSummary() != null ? ticket.getSummary() : "") + " " +
                (ticket.getDescription() != null ? ticket.getDescription() : "");
        List<String> querySymbols = astSymbolExtractor.extractQuerySymbols(combinedText);
        if (errorInfo != null && errorInfo.getExtractedSymbols() != null) {
            querySymbols.addAll(errorInfo.getExtractedSymbols());
        }

        // 2. Extract keywords
        List<String> keywords = extractKeywords(combinedText);

        // 3. Resolve top stack frame and target line
        StackFrame topFrame = (errorInfo != null) ? errorInfo.getTopApplicationFrame() : null;

        List<ScoredCandidate> candidates = new ArrayList<>();

        for (String filePath : allFiles) {
            if (shouldIgnore(filePath)) {
                continue;
            }

            int score = 0;
            List<String> reasons = new ArrayList<>();
            Integer targetLine = null;
            String lowerPath = filePath.toLowerCase();
            String fileName = getFileName(filePath);
            String lowerFileName = fileName.toLowerCase();
            boolean isTest = astSymbolExtractor.isTestFile(filePath);

            // ── Signal 1: Top Stack Trace Frame Hit (Weight: 100) ──────────────────
            if (topFrame != null) {
                if (topFrame.getFileName() != null && lowerFileName.equals(topFrame.getFileName().toLowerCase())) {
                    score += 100;
                    targetLine = topFrame.getLineNumber();
                    reasons.add("Top stack frame file match: " + topFrame.getFileName() + ":" + targetLine);
                } else if (topFrame.getSimpleClassName() != null &&
                        lowerFileName.contains(topFrame.getSimpleClassName().toLowerCase())) {
                    score += 90;
                    targetLine = topFrame.getLineNumber();
                    reasons.add("Top stack frame class match: " + topFrame.getSimpleClassName());
                }
            }

            // ── Signal 2: Secondary Application Frames (Weight: 50) ────────────────
            if (errorInfo != null && errorInfo.getStackFrames() != null) {
                for (StackFrame frame : errorInfo.getStackFrames()) {
                    if (frame.isApplicationFrame() && frame != topFrame) {
                        if (frame.getFileName() != null && lowerFileName.equals(frame.getFileName().toLowerCase())) {
                            score += 50;
                            if (targetLine == null) targetLine = frame.getLineNumber();
                            reasons.add("Application stack frame match: " + frame.getFileName());
                            break;
                        } else if (frame.getSimpleClassName() != null &&
                                lowerFileName.contains(frame.getSimpleClassName().toLowerCase())) {
                            score += 45;
                            if (targetLine == null) targetLine = frame.getLineNumber();
                            reasons.add("Application stack frame class match: " + frame.getSimpleClassName());
                            break;
                        }
                    }
                }
            }

            // ── Signal 3: Symbol Matches (Weight: 30-40) ───────────────────────────
            for (String sym : querySymbols) {
                String lowerSym = sym.toLowerCase();
                if (lowerFileName.equals(lowerSym + ".java") ||
                        lowerFileName.equals(lowerSym + ".ts") ||
                        lowerFileName.equals(lowerSym + ".js") ||
                        lowerFileName.equals(lowerSym + ".py")) {
                    score += 40;
                    reasons.add("Exact symbol filename match: " + sym);
                } else if (lowerFileName.contains(lowerSym)) {
                    score += 25;
                    reasons.add("Filename contains symbol: " + sym);
                } else if (lowerPath.contains(lowerSym)) {
                    score += 15;
                    reasons.add("Path contains symbol: " + sym);
                }
            }

            // ── Signal 4: General Keyword Matches (Weight: 5-10) ───────────────────
            for (String kw : keywords) {
                if (lowerFileName.contains(kw)) {
                    score += 10;
                } else if (lowerPath.contains(kw)) {
                    score += 5;
                }
            }

            if (score > 0) {
                candidates.add(ScoredCandidate.builder()
                        .path(filePath)
                        .score(score)
                        .matchReasons(reasons)
                        .targetLineNumber(targetLine)
                        .isTestFile(isTest)
                        .build());
            }
        }

        // Sort descending by score
        candidates.sort((a, b) -> Integer.compare(b.getScore(), a.getScore()));

        // ── Signal 5: Correlated Test File Promotion ──────────────────────────────
        // If candidate 0 is e.g. PaymentService.java, promote PaymentServiceTest.java
        if (!candidates.isEmpty()) {
            ScoredCandidate topCandidate = candidates.get(0);
            if (!topCandidate.isTestFile()) {
                String baseClassName = extractBaseName(getFileName(topCandidate.getPath()));
                for (ScoredCandidate c : candidates) {
                    if (c.isTestFile() && c.getPath().toLowerCase().contains(baseClassName.toLowerCase())) {
                        // Promote test file directly behind primary production target
                        int testScore = Math.max(c.getScore() + 15, topCandidate.getScore() - 5);
                        c.setScore(testScore);
                        c.getMatchReasons().add("Correlated test file for top candidate: " + baseClassName);
                    }
                }
                // Re-sort after test boost
                candidates.sort((a, b) -> Integer.compare(b.getScore(), a.getScore()));
            }
        }

        int limit = Math.max(1, topFilesLimit);
        List<ScoredCandidate> topResults = candidates.stream().limit(limit).collect(Collectors.toList());

        log.info("[HybridRetriever] Evaluated {} files; selected top {}: {}",
                allFiles.size(), topResults.size(),
                topResults.stream().map(c -> c.getPath() + " (" + c.getScore() + " pts)").collect(Collectors.toList()));

        return topResults;
    }

    /**
     * Slices file content around the target line number to preserve critical context
     * while respecting LLM token budget.
     */
    public String sliceContent(String filePath, String fullContent, Integer targetLine) {
        if (fullContent == null || fullContent.isBlank()) {
            return fullContent;
        }

        if (fullContent.length() <= maxContextChars && targetLine == null) {
            return fullContent;
        }

        String[] lines = fullContent.split("\r\n|\r|\n");
        if (lines.length <= 150) {
            return fullContent; // small file, keep complete
        }

        if (targetLine != null && targetLine > 0 && targetLine <= lines.length) {
            // Intelligent window slicing around targetLine
            int windowRadius = 45;
            int startLine = Math.max(1, targetLine - windowRadius);
            int endLine = Math.min(lines.length, targetLine + windowRadius);

            StringBuilder slice = new StringBuilder();

            // Retain top 15 lines (package, imports, class header)
            int headerLimit = Math.min(15, startLine - 1);
            if (headerLimit > 0) {
                for (int i = 0; i < headerLimit; i++) {
                    slice.append(lines[i]).append("\n");
                }
                slice.append("// ... [Lines ").append(headerLimit + 1).append(" to ")
                        .append(startLine - 1).append(" omitted for brevity]\n\n");
            }

            // Append focus window
            slice.append("// ── Focus Window around Stack Trace (Line ").append(targetLine).append(") ──\n");
            for (int i = startLine - 1; i < endLine; i++) {
                slice.append(lines[i]).append("\n");
            }

            if (endLine < lines.length) {
                slice.append("\n// ... [Lines ").append(endLine + 1).append(" to ")
                        .append(lines.length).append(" omitted for brevity]\n");
            }

            return slice.toString();
        }

        // Fallback: character truncate with boundary preservation
        if (fullContent.length() > maxContextChars) {
            return fullContent.substring(0, maxContextChars) + "\n// ... [Content truncated at " + maxContextChars + " chars]";
        }

        return fullContent;
    }

    private boolean shouldIgnore(String path) {
        String lower = path.toLowerCase();
        for (String ignored : IGNORED_PATH_SEGMENTS) {
            if (lower.contains(ignored)) return true;
        }
        return ALLOWED_EXTENSIONS.stream().noneMatch(lower::endsWith);
    }

    private String getFileName(String path) {
        int idx = path.lastIndexOf('/');
        return (idx >= 0 && idx < path.length() - 1) ? path.substring(idx + 1) : path;
    }

    private String extractBaseName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return (dot > 0) ? fileName.substring(0, dot) : fileName;
    }

    private List<String> extractKeywords(String text) {
        String[] words = text.toLowerCase().split("[^a-zA-Z0-9]+");
        Set<String> set = new LinkedHashSet<>();
        for (String w : words) {
            if (w.length() > 3) {
                set.add(w);
            }
        }
        return set.stream().limit(15).collect(Collectors.toList());
    }
}
