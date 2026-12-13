package com.safeledger.bankmcpserver.action;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record PendingAction(
    UUID id,
    UUID customerId,
    String sessionId,
    String toolName,
    Map<String, Object> arguments,
    String summary,
    Status status,
    String idempotencyKey,
    BigDecimal amount,
    Instant createdAt,
    Instant expiresAt,
    Instant executedAt,
    String result,
    int retryCount,
    String lastUnknownReason,
    Instant nextRetryAt,
    UUID recoveryClaim,
    Instant recoveryClaimExpiresAt) {

  public enum Status {
    PENDING,
    CONFIRMED,
    EXECUTED,
    FAILED,
    EXPIRED,
    CANCELLED,
    SUPERSEDED,
    /**
     * Bank call threw RuntimeException (network interrupt, socket reset, parse failure). The bank
     * may have applied the action; we do not know. Recovery must use the stored idempotency key to
     * query the bank's authoritative ledger before deciding EXECUTED / FAILED.
     */
    UNKNOWN,
    /** Automated recovery exhausted its retry budget. A human must reconcile manually. */
    REVIEW_REQUIRED
  }

  public String argument(String name) {
    Object value = arguments.get(name);
    return value == null ? null : value.toString();
  }
}
