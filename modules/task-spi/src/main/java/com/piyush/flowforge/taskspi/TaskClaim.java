package com.piyush.flowforge.taskspi;

/**
 * A successful claim: the attempt to execute and the lease length. The worker heartbeats well within
 * {@code leaseMillis}; a duration rather than an expiry time keeps worker clock skew out of it.
 */
public record TaskClaim(TaskContext task, long leaseMillis) {
}
