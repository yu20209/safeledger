package com.safeledger.bankmcpserver.action;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically reconciles UNKNOWN actions against the bank's authoritative ledger using the
 * stored idempotency key. Safe to run on every MCP instance — each invocation reads its own
 * snapshot, and the UPDATE inside reconcileOne() is guarded by a conditional WHERE status='UNKNOWN',
 * so two instances racing on the same action cannot both win (only one flips the row).
 */
@Component
public class ActionRecoveryJob {

  private static final Logger log = LoggerFactory.getLogger(ActionRecoveryJob.class);

  private final PendingActionService service;

  /** Max UNKNOWNs each invocation processes. Small to keep one sweep bounded. */
  private static final int LIMIT_PER_SWEEP = 10;

  /** How many times we are willing to retry reconciliation before escalating to REVIEW_REQUIRED. */
  private static final int MAX_AUTO_RETRIES = 5;

  public ActionRecoveryJob(PendingActionService service) {
    this.service = service;
  }

  /**
   * Runs every 30s by default (configured via safeledger.actions.recovery-interval). Runs more
   * often than the expiry sweep because UNKNOWN state is time-sensitive — the bank may have
   * applied the transfer and we need to confirm quickly so the customer isn't left hanging.
   */
  @Scheduled(fixedDelayString = "${safeledger.actions.recovery-interval:30000}")
  public void sweep() {
    int recovered = service.recoverUnknownActions(LIMIT_PER_SWEEP, MAX_AUTO_RETRIES);
    if (recovered > 0) {
      log.info("Recovery sweep completed: recovered={} limit={}", recovered, LIMIT_PER_SWEEP);
    }
  }
}
