package com.automata.service.idempotency;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RedisIdempotencyService — Dual-mode distributed idempotency engine.
 *
 * <p>Primary Mode: Uses Redis atomic {@code SET key value NX EX ttl} to enforce
 * cluster-wide single-flight execution across horizontal worker replicas.
 *
 * <p>Resilient Fallback Mode: If Redis is unavailable or unconfigured, gracefully
 * degrades to an in-memory concurrent TTL cache, guaranteeing zero local crash
 * and zero external paid infrastructure requirements.
 */
@Slf4j
@Service
public class RedisIdempotencyService implements IdempotencyService {

    private static final String KEY_PREFIX = "automata:idempotency:ticket:";

    @Value("${automata.idempotency.ttl-minutes:15}")
    private long ttlMinutes;

    @Value("${automata.idempotency.redis-enabled:true}")
    private boolean redisEnabled;

    @Autowired(required = false)
    private StringRedisTemplate redisTemplate;

    // In-memory fallback maps
    private final Map<String, String> memoryLocks = new ConcurrentHashMap<>();
    private final Map<String, Long> memoryExpirations = new ConcurrentHashMap<>();

    private volatile boolean redisOperational = true;

    @Override
    public boolean tryAcquire(String ticketKey, String jobId) {
        if (ticketKey == null || ticketKey.trim().isEmpty()) {
            return true;
        }

        String normalizedKey = ticketKey.trim().toUpperCase();
        String redisKey = KEY_PREFIX + normalizedKey;

        // 1. Try Redis Distributed Lock (SET NX EX)
        if (redisEnabled && redisTemplate != null && redisOperational) {
            try {
                Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                        redisKey,
                        jobId,
                        Duration.ofMinutes(ttlMinutes)
                );

                if (Boolean.TRUE.equals(acquired)) {
                    log.info("[Idempotency] [REDIS] Acquired distributed lock for ticket '{}' with jobId '{}' (TTL: {}m)",
                            normalizedKey, jobId, ttlMinutes);
                    return true;
                } else {
                    String existingJobId = redisTemplate.opsForValue().get(redisKey);
                    log.warn("[Idempotency] [REDIS] Conflict: Ticket '{}' is already locked by active jobId '{}'",
                            normalizedKey, existingJobId);
                    return false;
                }
            } catch (Exception redisEx) {
                log.warn("[Idempotency] Redis unreachable ({}). Degrading to in-memory idempotency fallback.",
                        redisEx.getMessage());
                redisOperational = false;
            }
        }

        // 2. In-Memory Fallback Lock (Thread-safe TTL)
        return tryAcquireInMemory(normalizedKey, jobId);
    }

    @Override
    public String getActiveJobId(String ticketKey) {
        if (ticketKey == null) return null;
        String normalizedKey = ticketKey.trim().toUpperCase();

        if (redisEnabled && redisTemplate != null && redisOperational) {
            try {
                String activeJob = redisTemplate.opsForValue().get(KEY_PREFIX + normalizedKey);
                if (activeJob != null) {
                    return activeJob;
                }
            } catch (Exception e) {
                redisOperational = false;
            }
        }

        cleanExpiredMemoryLocks();
        return memoryLocks.get(normalizedKey);
    }

    @Override
    public void release(String ticketKey) {
        if (ticketKey == null) return;
        String normalizedKey = ticketKey.trim().toUpperCase();

        if (redisEnabled && redisTemplate != null && redisOperational) {
            try {
                redisTemplate.delete(KEY_PREFIX + normalizedKey);
                log.info("[Idempotency] [REDIS] Released distributed lock for ticket '{}'", normalizedKey);
            } catch (Exception e) {
                redisOperational = false;
            }
        }

        memoryLocks.remove(normalizedKey);
        memoryExpirations.remove(normalizedKey);
    }

    @Override
    public boolean isRedisConnected() {
        if (!redisEnabled || redisTemplate == null) {
            return false;
        }
        try {
            String ping = redisTemplate.getConnectionFactory().getConnection().ping();
            redisOperational = "PONG".equalsIgnoreCase(ping);
            return redisOperational;
        } catch (Exception e) {
            redisOperational = false;
            return false;
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Internal in-memory fallback helper with TTL cleanup
    // ─────────────────────────────────────────────────────────────────────────

    private synchronized boolean tryAcquireInMemory(String normalizedKey, String jobId) {
        long now = System.currentTimeMillis();
        cleanExpiredMemoryLocks();

        Long expirationTime = memoryExpirations.get(normalizedKey);
        if (expirationTime != null && now < expirationTime) {
            String existingJobId = memoryLocks.get(normalizedKey);
            log.warn("[Idempotency] [IN-MEMORY] Conflict: Ticket '{}' is currently running under jobId '{}'",
                    normalizedKey, existingJobId);
            return false;
        }

        memoryLocks.put(normalizedKey, jobId);
        memoryExpirations.put(normalizedKey, now + (ttlMinutes * 60 * 1000));
        log.info("[Idempotency] [IN-MEMORY] Acquired local lock for ticket '{}' with jobId '{}' (TTL: {}m)",
                normalizedKey, jobId, ttlMinutes);
        return true;
    }

    private void cleanExpiredMemoryLocks() {
        long now = System.currentTimeMillis();
        memoryExpirations.entrySet().removeIf(entry -> {
            if (now >= entry.getValue()) {
                memoryLocks.remove(entry.getKey());
                return true;
            }
            return false;
        });
    }
}
