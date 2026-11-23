package com.automata.service.idempotency;

/**
 * IdempotencyService — Enforces cluster-wide single-flight execution for incident processing.
 *
 * <p>Guarantees that duplicate Jira/GitHub webhook events for the same ticket key
 * (e.g. caused by network retries or simultaneous triggers) cannot execute concurrently.
 */
public interface IdempotencyService {

    /**
     * Atomically attempts to acquire an idempotency lock for the specified ticket key.
     *
     * @param ticketKey the unique issue key (e.g. "PROD-1234", "GH-10")
     * @param jobId the generated execution job ID
     * @return {@code true} if the lock was successfully acquired (first-flight),
     *         {@code false} if another execution is already active for this key
     */
    boolean tryAcquire(String ticketKey, String jobId);

    /**
     * Retrieves the currently active job ID holding the idempotency lock for the ticket key.
     *
     * @param ticketKey the unique issue key
     * @return the active job ID, or {@code null} if no active lock exists
     */
    String getActiveJobId(String ticketKey);

    /**
     * Explicitly releases the lock for the ticket key (e.g. upon job completion or cancellation).
     *
     * @param ticketKey the unique issue key
     */
    void release(String ticketKey);

    /**
     * Returns whether the backing store is currently operating via distributed Redis or in-memory fallback.
     *
     * @return {@code true} if Redis is actively responding, {@code false} if running in in-memory fallback mode
     */
    boolean isRedisConnected();
}
