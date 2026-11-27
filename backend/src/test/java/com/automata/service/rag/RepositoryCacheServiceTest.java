package com.automata.service.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("RepositoryCacheService Unit Tests")
class RepositoryCacheServiceTest {

    private RepositoryCacheService cacheService;

    @BeforeEach
    void setUp() {
        cacheService = new RepositoryCacheService();
        ReflectionTestUtils.setField(cacheService, "cacheTtlMinutes", 30);
        ReflectionTestUtils.setField(cacheService, "maxCachedRepos", 3);
    }

    @Test
    @DisplayName("Caches repository tree and returns HIT on subsequent lookup")
    void testCachePutAndGet() {
        List<String> files = List.of(
                "src/main/java/PaymentService.java",
                "src/main/java/OrderService.java",
                "pom.xml"
        );

        cacheService.putTree("test-owner", "test-repo", "main", files, "sha-12345", "etag-abc");

        Optional<RepositoryCacheService.CachedRepoTree> result =
                cacheService.getTree("test-owner", "test-repo", "main");

        assertTrue(result.isPresent());
        assertEquals(3, result.get().getFiles().size());
        assertEquals("sha-12345", result.get().getTreeSha());
        assertEquals("etag-abc", result.get().getEtag());
    }

    @Test
    @DisplayName("Returns cache MISS when TTL has expired")
    void testTtlExpiration() {
        List<String> files = List.of("index.ts", "package.json");
        cacheService.putTree("test-owner", "test-repo", "main", files, "sha-1", "etag-1");

        // Force expiration by simulating fetchedAt in the past
        Optional<RepositoryCacheService.CachedRepoTree> result =
                cacheService.getTree("test-owner", "test-repo", "main");
        assertTrue(result.isPresent());

        result.get().setFetchedAt(Instant.now().minus(Duration.ofMinutes(45)));

        // Now lookup should report expired and remove it
        Optional<RepositoryCacheService.CachedRepoTree> expiredResult =
                cacheService.getTree("test-owner", "test-repo", "main");
        assertTrue(expiredResult.isEmpty());
    }

    @Test
    @DisplayName("Invalidates repository entries explicitly")
    void testInvalidation() {
        cacheService.putTree("my-org", "service-a", "main", List.of("A.java"), "sha-a", "etag-a");
        cacheService.putTree("my-org", "service-b", "main", List.of("B.java"), "sha-b", "etag-b");

        assertEquals(2, cacheService.size());

        cacheService.invalidate("my-org", "service-a");

        assertTrue(cacheService.getTree("my-org", "service-a", "main").isEmpty());
        assertTrue(cacheService.getTree("my-org", "service-b", "main").isPresent());
    }

    @Test
    @DisplayName("Caches and retrieves AST symbols per file")
    void testFileSymbolCaching() {
        cacheService.putTree("org", "repo", "main", List.of("Service.java"), "sha", "etag");

        CodeSymbol symbol = CodeSymbol.builder()
                .filePath("Service.java")
                .packageName("com.example")
                .classes(Set.of("Service"))
                .methods(Set.of("execute"))
                .build();

        cacheService.cacheSymbols("org", "repo", "main", "Service.java", symbol);

        Optional<CodeSymbol> retrieved = cacheService.getCachedSymbols("org", "repo", "main", "Service.java");
        assertTrue(retrieved.isPresent());
        assertEquals("Service", retrieved.get().getClasses().iterator().next());
    }

    @Test
    @DisplayName("Evicts oldest repository when max capacity is exceeded")
    void testCapacityEviction() {
        cacheService.putTree("org", "repo-1", "main", List.of("1.txt"), "s1", "e1");
        cacheService.putTree("org", "repo-2", "main", List.of("2.txt"), "s2", "e2");
        cacheService.putTree("org", "repo-3", "main", List.of("3.txt"), "s3", "e3");
        assertEquals(3, cacheService.size());

        // Adding 4th repo must evict oldest
        cacheService.putTree("org", "repo-4", "main", List.of("4.txt"), "s4", "e4");
        assertEquals(3, cacheService.size());
    }
}
