package com.automata.service;

import com.automata.model.ExtractedErrorInfo;
import com.automata.model.JiraTicket;
import com.automata.service.rag.HybridRetrieverService;
import com.automata.service.rag.RepositoryCacheService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CodeContextService — Intelligent repository context retriever.
 *
 * <p>Phase 3 Upgrade:
 * <ul>
 *   <li>Integrated with {@link RepositoryCacheService} for in-memory git tree caching.</li>
 *   <li>Integrated with {@link HybridRetrieverService} for AST symbol & stack trace frame ranking.</li>
 *   <li>Intelligent focus-window context slicing around target line numbers.</li>
 *   <li>Resilient local filesystem fallback for offline/test environments.</li>
 * </ul>
 */
@Slf4j
@Service
public class CodeContextService {

    @Value("${automata.github-token:}")
    private String githubToken;

    @Value("${automata.github-owner:}")
    private String githubOwner;

    @Value("${automata.github-repo:}")
    private String githubRepo;

    @Value("${automata.github-default-branch:main}")
    private String defaultBranch;

    @Value("${automata.compiler.project-root:}")
    private String localProjectRoot;

    @Autowired
    private RepositoryCacheService repositoryCacheService;

    @Autowired
    private HybridRetrieverService hybridRetrieverService;

    @Autowired
    private ErrorExtractor errorExtractor;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Data
    @AllArgsConstructor
    public static class CodeContext {
        private String filename;
        private String content;
    }

    /**
     * Retrieves code context for a Jira ticket using symbol-aware hybrid RAG.
     */
    public List<CodeContext> getCodeContext(JiraTicket ticket) {
        ExtractedErrorInfo errorInfo = errorExtractor.extractErrorInfo(ticket.getDescription());
        return getCodeContext(ticket, errorInfo);
    }

    /**
     * Overloaded method accepting pre-extracted error info to avoid re-parsing.
     */
    public List<CodeContext> getCodeContext(JiraTicket ticket, ExtractedErrorInfo errorInfo) {
        try {
            log.info("[CodeContext] Gathering intelligent repository context for ticket: {}", ticket.getKey());

            // 1. Fetch repository file list (via Cache or GitHub API or Local Disk)
            List<String> allFiles = fetchRepositoryTree();
            log.info("[CodeContext] Repository tree contains {} files", allFiles.size());

            // 2. Multi-Signal Ranking via HybridRetrieverService
            List<HybridRetrieverService.ScoredCandidate> topCandidates =
                    hybridRetrieverService.rankFiles(allFiles, ticket, errorInfo);

            if (topCandidates.isEmpty()) {
                log.warn("[CodeContext] No matching files identified for ticket: {}", ticket.getKey());
                return Collections.emptyList();
            }

            // 3. Fetch content and apply smart context slicing in parallel
            List<CompletableFuture<CodeContext>> futures = topCandidates.stream()
                    .map(candidate -> CompletableFuture.supplyAsync(() -> {
                        try {
                            String rawContent = fetchFileContent(candidate.getPath());
                            String slicedContent = hybridRetrieverService.sliceContent(
                                    candidate.getPath(),
                                    rawContent,
                                    candidate.getTargetLineNumber()
                            );
                            return new CodeContext(candidate.getPath(), slicedContent);
                        } catch (Exception e) {
                            log.error("[CodeContext] Failed to fetch content for {}: {}", candidate.getPath(), e.getMessage());
                            return null;
                        }
                    }))
                    .collect(Collectors.toList());

            List<CodeContext> contexts = futures.stream()
                    .map(CompletableFuture::join)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());

            log.info("[CodeContext] Successfully assembled {} context file(s) for prompt", contexts.size());
            return contexts;

        } catch (Exception e) {
            log.error("[CodeContext] Error gathering code context: {}", e.getMessage(), e);
            return Collections.emptyList();
        }
    }

    /**
     * Fetches repository tree, consulting in-memory cache before initiating remote network calls.
     */
    public List<String> fetchRepositoryTree() throws Exception {
        // 1. Check in-memory repository cache
        Optional<RepositoryCacheService.CachedRepoTree> cached =
                repositoryCacheService.getTree(githubOwner, githubRepo, defaultBranch);
        if (cached.isPresent()) {
            log.debug("[CodeContext] Utilizing cached repository tree ({} files)", cached.get().getFiles().size());
            return cached.get().getFiles();
        }

        // 2. If GitHub credentials missing, attempt local disk fallback
        if (githubToken.isBlank() || githubOwner.isBlank() || githubRepo.isBlank()) {
            log.warn("[CodeContext] GitHub credentials not fully configured; attempting local file scan fallback");
            return scanLocalProjectFiles();
        }

        // 3. Remote GitHub REST API Fetch
        try {
            String branch = resolveDefaultBranch();
            String treeUrl = "https://api.github.com/repos/" + githubOwner + "/" + githubRepo +
                    "/git/trees/" + branch + "?recursive=1";

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(treeUrl))
                    .header("Authorization", "token " + githubToken)
                    .header("Accept", "application/vnd.github.v3+json")
                    .GET();

            HttpResponse<String> response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                JsonNode treeNode = objectMapper.readTree(response.body());
                String treeSha = treeNode.path("sha").asText("");
                String etag = response.headers().firstValue("ETag").orElse(null);

                List<String> files = new ArrayList<>();
                for (JsonNode node : treeNode.path("tree")) {
                    if ("blob".equals(node.path("type").asText())) {
                        files.add(node.path("path").asText());
                    }
                }

                // Cache in memory
                repositoryCacheService.putTree(githubOwner, githubRepo, branch, files, treeSha, etag);
                return files;

            } else if (response.statusCode() == 403 || response.statusCode() == 429) {
                log.warn("[CodeContext] GitHub rate limit hit (HTTP {}). Checking stale cache or local fallback.", response.statusCode());
                return scanLocalProjectFiles();
            } else {
                throw new RuntimeException("Failed to fetch repository tree: HTTP " + response.statusCode() + " - " + response.body());
            }
        } catch (Exception e) {
            log.error("[CodeContext] Remote tree fetch failed: {}. Falling back to local files.", e.getMessage());
            return scanLocalProjectFiles();
        }
    }

    /**
     * Resolves default branch from GitHub or falls back to configured default.
     */
    private String resolveDefaultBranch() {
        if (defaultBranch != null && !defaultBranch.isBlank()) {
            return defaultBranch;
        }
        try {
            String repoUrl = "https://api.github.com/repos/" + githubOwner + "/" + githubRepo;
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(repoUrl))
                    .header("Authorization", "token " + githubToken)
                    .header("Accept", "application/vnd.github.v3+json")
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode node = objectMapper.readTree(response.body());
                return node.path("default_branch").asText("main");
            }
        } catch (Exception ignored) {}
        return "main";
    }

    /**
     * Fetches file content from GitHub or local disk.
     */
    public String fetchFileContent(String path) throws Exception {
        if (githubToken.isBlank() || githubOwner.isBlank() || githubRepo.isBlank()) {
            return readLocalFileContent(path);
        }

        try {
            String encodedPath = path.replace("/", "%2F");
            String url = "https://api.github.com/repos/" + githubOwner + "/" + githubRepo + "/contents/" + encodedPath;
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "token " + githubToken)
                    .header("Accept", "application/vnd.github.v3+json")
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode node = objectMapper.readTree(response.body());
                String encoding = node.path("encoding").asText();
                String content = node.path("content").asText();

                if ("base64".equals(encoding) && content != null) {
                    String cleaned = content.replaceAll("\\s", "");
                    byte[] decoded = Base64.getDecoder().decode(cleaned);
                    return new String(decoded, StandardCharsets.UTF_8);
                }
            } else if (response.statusCode() == 403 || response.statusCode() == 404) {
                return readLocalFileContent(path);
            }
            throw new RuntimeException("Failed to fetch file " + path + ": HTTP " + response.statusCode());
        } catch (Exception e) {
            log.warn("[CodeContext] Failed remote fetch for {}, attempting local file read: {}", path, e.getMessage());
            return readLocalFileContent(path);
        }
    }

    private List<String> scanLocalProjectFiles() {
        Path root = resolveProjectRoot();
        if (root == null || !Files.exists(root)) {
            return Collections.emptyList();
        }

        try (Stream<Path> stream = Files.walk(root, 10)) {
            return stream.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> !p.startsWith("target/") && !p.startsWith(".git/") && !p.startsWith("node_modules/"))
                    .collect(Collectors.toList());
        } catch (IOException e) {
            log.error("[CodeContext] Local project scan failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private String readLocalFileContent(String relativePath) throws IOException {
        Path root = resolveProjectRoot();
        if (root == null) {
            throw new IOException("Cannot read local file " + relativePath + ": project root unavailable");
        }
        Path target = root.resolve(relativePath).normalize();
        if (!Files.exists(target)) {
            throw new IOException("Local file not found: " + target);
        }
        return Files.readString(target, StandardCharsets.UTF_8);
    }

    private Path resolveProjectRoot() {
        if (localProjectRoot != null && !localProjectRoot.isBlank()) {
            Path p = Paths.get(localProjectRoot).toAbsolutePath().normalize();
            if (Files.exists(p)) return p;
        }

        // Try user.dir and parent
        Path userDir = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        if (Files.exists(userDir.resolve("pom.xml")) || Files.exists(userDir.resolve("package.json"))) {
            return userDir;
        }
        if (userDir.getParent() != null && Files.exists(userDir.getParent().resolve("pom.xml"))) {
            return userDir.getParent();
        }
        return userDir;
    }
}
