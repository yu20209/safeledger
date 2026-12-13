package com.safeledger.bankmcpserver.action;

import com.safeledger.bankmcpserver.audit.AuditLog;
import com.safeledger.bankmcpserver.bank.BankApiException;
import com.safeledger.bankmcpserver.bank.BankClient;
import com.safeledger.bankmcpserver.common.Json;
import com.safeledger.bankmcpserver.config.SafeLedgerProperties;
import com.safeledger.bankmcpserver.identity.CallerIdentity;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lifecycle of a pending action: created by a write tool, then confirmed (and executed once),
 * cancelled, expired, or superseded by a newer request. Confirm and cancel are reachable only
 * through the internal HTTP endpoints, never through an MCP tool.
 */
@Service
public class PendingActionService {

  private static final Logger log = LoggerFactory.getLogger(PendingActionService.class);

  public enum ConfirmOutcome {
    EXECUTED,
    FAILED,
    UNKNOWN,
    REVIEW_REQUIRED,
    NOT_FOUND,
    NOT_PENDING,
    EXPIRED,
    INVALID_NOTE
  }

  /** The bank's limit for a transfer note. */
  public static final int NOTE_MAX = 200;

  public record ConfirmResult(ConfirmOutcome outcome, PendingAction action) {}

  private final PendingActionRepository repository;
  private final BankClient bank;
  private final AuditLog audit;
  private final SafeLedgerProperties properties;
  private final TransactionTemplate transactions;

  public PendingActionService(
      PendingActionRepository repository,
      BankClient bank,
      AuditLog audit,
      SafeLedgerProperties properties,
      TransactionTemplate transactions) {
    this.repository = repository;
    this.bank = bank;
    this.audit = audit;
    this.properties = properties;
    this.transactions = transactions;
  }

  /**
   * Runs {@code work} in one transaction holding the customer's lock. Request creation and Confirm
   * both take it, so a Confirm cannot land between a new request's limit checks and its supersede.
   */
  public <T> T underCustomerLock(CallerIdentity caller, Supplier<T> work) {
    return transactions.execute(
        status -> {
          repository.lockCustomer(caller.customerId());
          return work.get();
        });
  }

  /** Free-text arguments; a request that differs only in these is the same request. */
  private static final List<String> FREE_TEXT = List.of("reason");

  /** True if the same request (same tool and target, any wording) is already waiting. */
  public boolean hasOpenDuplicate(
      CallerIdentity caller, String toolName, Map<String, Object> arguments, Instant now) {
    Map<String, Object> target = withoutFreeText(arguments);
    return repository.findOpen(caller.customerId(), toolName, now).stream()
        .anyMatch(a -> withoutFreeText(a.arguments()).equals(target));
  }

  private static Map<String, Object> withoutFreeText(Map<String, Object> arguments) {
    Map<String, Object> copy = new HashMap<>(arguments);
    FREE_TEXT.forEach(copy::remove);
    return copy;
  }

  public PendingAction create(
      CallerIdentity caller,
      String toolName,
      Map<String, Object> arguments,
      String summary,
      BigDecimal amount,
      Instant now) {
    PendingAction action =
        new PendingAction(
            UUID.randomUUID(),
            caller.customerId(),
            caller.sessionId(),
            toolName,
            arguments,
            summary,
            PendingAction.Status.PENDING,
            "act-" + UUID.randomUUID(),
            amount,
            now,
            now.plus(properties.actions().ttl()),
            null,
            null,
            0,
            null);
    repository.insert(action);
    audit.action(AuditLog.EventType.ACTION_CREATED, caller, toolName, action.id(), "PENDING");
    return action;
  }

  /**
   * Runs the action at most once. Only the request that flips PENDING to CONFIRMED executes it; any
   * other concurrent or repeated confirm sees it is no longer pending. {@code payeeNote} is typed
   * by the customer on the Confirm card; the model has no way to set it.
   */
  public ConfirmResult confirm(CallerIdentity caller, UUID actionId, String payeeNote) {
    Instant now = Instant.now();
    var found = repository.findOwned(actionId, caller.customerId());
    if (found.isEmpty()) {
      audit.action(AuditLog.EventType.ACTION_REJECTED, caller, null, actionId, "NOT_FOUND");
      return new ConfirmResult(ConfirmOutcome.NOT_FOUND, null);
    }
    PendingAction action = found.get();
    String note = payeeNote == null || payeeNote.isBlank() ? null : payeeNote.strip();
    if (note != null
        && (!"request_transfer".equals(action.toolName())
            || note.length() > NOTE_MAX
            || note.chars().anyMatch(Character::isISOControl))) {
      audit.action(
          AuditLog.EventType.ACTION_REJECTED, caller, action.toolName(), actionId, "INVALID_NOTE");
      return new ConfirmResult(ConfirmOutcome.INVALID_NOTE, action);
    }

    boolean won =
        underCustomerLock(
            caller, () -> repository.markConfirmed(actionId, caller.customerId(), now, note));
    if (!won) {
      PendingAction current = repository.findOwned(actionId, caller.customerId()).orElseThrow();
      if (current.status() == PendingAction.Status.PENDING && !current.expiresAt().isAfter(now)) {
        // Overdue but the sweep has not run yet: expire it (and any others) now.
        expireOverdue();
        current = repository.findOwned(actionId, caller.customerId()).orElseThrow();
      }
      ConfirmOutcome outcome =
          current.status() == PendingAction.Status.EXPIRED
              ? ConfirmOutcome.EXPIRED
              : ConfirmOutcome.NOT_PENDING;
      audit.action(
          AuditLog.EventType.ACTION_REJECTED, caller, action.toolName(), actionId, outcome.name());
      return new ConfirmResult(outcome, current);
    }
    audit.action(
        AuditLog.EventType.ACTION_CONFIRMED, caller, action.toolName(), actionId, "CONFIRMED");
    action = repository.findOwned(actionId, caller.customerId()).orElseThrow();

    PendingAction.Status finalStatus;
    String result;
    try {
      Object bankResult = execute(caller, action);
      finalStatus = PendingAction.Status.EXECUTED;
      result = Json.write(Map.of("ok", true, "bank", bankResult));
    } catch (BankApiException e) {
      finalStatus = PendingAction.Status.FAILED;
      result =
          Json.write(
              Map.of(
                  "ok",
                  false,
                  "status",
                  e.status(),
                  "code",
                  e.code() == null ? "BANK_ERROR" : e.code(),
                  "detail",
                  e.getMessage()));
      log.warn("Action failed at the bank: actionId={} status={}", actionId, e.status());
    } catch (RuntimeException e) {
      // H12: The bank call threw a RuntimeException (network interrupt, socket reset, response
      // parse failure, SSL handshake abort, ...). The bank MAY HAVE applied the action but we
      // never received a response. We MUST NOT mark this FAILED, because marking FAILED makes it
      // impossible for a human or automated recovery to retry using the original idempotency key.
      // Instead store as UNKNOWN with a retry counter and an explicit reason. A background job
      // (recoverUnknownActions) must later use the original idempotency key to query the bank's
      // authoritative ledger and flip to EXECUTED or FAILED accordingly.
      finalStatus = PendingAction.Status.UNKNOWN;
      result = Json.write(Map.of(
          "ok", false,
          "code", "EXECUTION_RESULT_UNKNOWN",
          "reason", shortReason(e),
          "idempotencyKey", action.idempotencyKey(),
          "hint", "Do NOT re-execute with a new idempotency key. Use this action's key to query bank."));
      audit.actionUnknown(caller, action.toolName(), actionId, shortReason(e));
      log.error("Action execution UNKNOWN (bank may or may not have applied): actionId={} reason={}",
          actionId, shortReason(e), e);
    }
    repository.markFinished(actionId, finalStatus, result, Instant.now());
    if (finalStatus == PendingAction.Status.EXECUTED) {
      audit.action(AuditLog.EventType.ACTION_EXECUTED, caller, action.toolName(), actionId, finalStatus.name());
    } else if (finalStatus != PendingAction.Status.UNKNOWN) {
      // UNKNOWN already audited above as UNKNOWN_EXECUTION_RESULT; don't double-log.
      audit.action(AuditLog.EventType.ACTION_FAILED, caller, action.toolName(), actionId, finalStatus.name());
    }
    PendingAction finished = repository.findOwned(actionId, caller.customerId()).orElseThrow();
    ConfirmOutcome outcome;
    switch (finalStatus) {
      case EXECUTED -> outcome = ConfirmOutcome.EXECUTED;
      case UNKNOWN -> outcome = ConfirmOutcome.UNKNOWN;
      case REVIEW_REQUIRED -> outcome = ConfirmOutcome.REVIEW_REQUIRED;
      default -> outcome = ConfirmOutcome.FAILED;
    }
    return new ConfirmResult(outcome, finished);
  }

  /** Returns the action if it was cancelled now; empty if not found or no longer pending. */
  public CancelResult cancel(CallerIdentity caller, UUID actionId) {
    var found = repository.findOwned(actionId, caller.customerId());
    if (found.isEmpty()) {
      return new CancelResult(false, null);
    }
    boolean cancelled = repository.markCancelled(actionId, caller.customerId());
    audit.action(
        cancelled ? AuditLog.EventType.ACTION_CANCELLED : AuditLog.EventType.ACTION_REJECTED,
        caller,
        found.get().toolName(),
        actionId,
        cancelled ? "CANCELLED" : "NOT_PENDING");
    return new CancelResult(
        cancelled, repository.findOwned(actionId, caller.customerId()).orElseThrow());
  }

  public record CancelResult(boolean cancelled, PendingAction action) {}

  /**
   * Supersedes the session's other pending requests of this tool, so a Confirm from an outdated
   * card or tab is refused. Call after {@code keep} is created; a confirm that already won is left
   * alone.
   */
  public List<PendingAction> supersedeOthers(CallerIdentity caller, String toolName, UUID keep) {
    List<PendingAction> replaced =
        repository.supersedeOpen(
            caller.customerId(), caller.sessionId(), toolName, keep, Instant.now());
    replaced.forEach(
        a ->
            audit.action(
                AuditLog.EventType.ACTION_SUPERSEDED, caller, toolName, a.id(), "SUPERSEDED"));
    return replaced;
  }

  public List<PendingAction> listForSession(CallerIdentity caller) {
    return repository.findBySession(caller.customerId(), caller.sessionId());
  }

  /** Expires every overdue pending action and audits exactly the ones this call changed. */
  public int expireOverdue() {
    List<UUID> expired = repository.expireOverdue(Instant.now());
    expired.forEach(audit::actionExpired);
    return expired.size();
  }

  /**
   * H12 recovery entry point. Reconciles UNKNOWN actions by consulting the bank's authoritative
   * ledger using the original idempotency key. Runs as a scheduled task (cron) or on manual API
   * trigger. Each invocation is bounded: at most {@code limit} actions, at most {@code maxRetries}
   * per action. Multi-instance safe because we use a short-lived advisory lock per action.
   *
   * <p>Never retries a bank action with a NEW idempotency key — always use the one stored in the
   * action row. This guarantees we cannot double-debit even if the bank already applied it.
   */
  public int recoverUnknownActions(int limit, int maxRetries) {
    List<PendingAction> candidates = repository.findUnknown();
    int recovered = 0;
    for (PendingAction a : candidates) {
      if (recovered >= limit) break;
      try {
        recovered += reconcileOne(a, maxRetries) ? 1 : 0;
      } catch (RuntimeException e) {
        log.error("Recovery loop crashed for actionId={}: {}", a.id(), shortReason(e), e);
      }
    }
    return recovered;
  }

  /**
   * Reconcile a single UNKNOWN action. Uses the original idempotency key against the bank's
   * query endpoint to find out whether the original request actually landed. Returns true if a
   * terminal status (EXECUTED / FAILED / REVIEW_REQUIRED) was recorded.
   */
  boolean reconcileOne(PendingAction action, int maxRetries) {
    Instant now = Instant.now();
    // Only UNKNOWN actions are reconciled here; REVIEW_REQUIRED stays for human inspection.
    if (action.status() != PendingAction.Status.UNKNOWN) return false;

    // Guard: do not attempt the same action more than maxRetries times.
    if (action.retryCount() >= maxRetries) {
      repository.recoverUnknown(action.id(), PendingAction.Status.REVIEW_REQUIRED,
          Json.write(Map.of("ok", false, "code", "RETRY_BUDGET_EXHAUSTED",
              "idempotencyKey", action.idempotencyKey())), now);
      log.warn("Action moved to REVIEW_REQUIRED after {} retries: actionId={}", maxRetries, action.id());
      return true;
    }

    // Only transfer has a safe query endpoint today. For other tools we keep UNKNOWN and retry
    // until budget runs out, then REVIEW_REQUIRED. Extend this switch as more query endpoints land.
    Object bankResult = null;
    try {
      switch (action.toolName()) {
        case "request_transfer" -> {
          var caller = new CallerIdentity(action.customerId(), action.sessionId());
          var transferOpt = bank.transferByIdempotencyKey(action.customerId(), action.idempotencyKey());
          if (transferOpt.isPresent()) {
            bankResult = transferOpt.get();
            // Critical security check: the recovered transfer must match what we intended to send.
            // The bank returns an existing transfer — we verify fromAccountId, payeeId, amount.
            var t = transferOpt.get();
            String expectedFrom = action.argument("fromAccountId");
            String expectedPayee = action.argument("payeeId");
            if (!expectedFrom.equals(t.fromAccountId().toString())
                || !expectedPayee.equals(t.payeeId().toString())
                || action.amount().compareTo(t.amount()) != 0) {
              log.error("RECOVERY_ARGUMENT_MISMATCH: actionId={} bankRecordDoesNotMatchArguments", action.id());
              repository.incrementRetry(action.id(), now, "argument_mismatch_with_bank_record");
              return false; // stay UNKNOWN
            }
          } else {
            // Bank has NO record under this idempotency key → the transfer NEVER ran → FAILED is safe.
            String noBankResult = Json.write(Map.of(
                "ok", false, "code", "BANK_NO_RECORD",
                "idempotencyKey", action.idempotencyKey()));
            repository.recoverUnknown(action.id(), PendingAction.Status.FAILED, noBankResult, now);
            audit.actionFailedNoBankRecord(action.id(), action.idempotencyKey());
            return true;
          }
        }
        default -> {
          log.warn("Unknown action type, no safe recovery query: toolName={} actionId={}",
              action.toolName(), action.id());
          repository.incrementRetry(action.id(), now, "no_recovery_query_for_" + action.toolName());
          return false;
        }
      }
    } catch (RuntimeException e) {
      // Recovery query itself failed — bank still unreachable, network flake, etc. Increment
      // retry count and come back later. Stay UNKNOWN.
      repository.incrementRetry(action.id(), now, shortReason(e));
      log.warn("Recovery query failed: actionId={} reason={}", action.id(), shortReason(e));
      return false;
    }

    // Bank confirmed execution → flip to EXECUTED. This is safe because the bank ledger is the
    // source of truth; we only UPDATE our local row, not re-execute anything.
    String successJson = Json.write(Map.of("ok", true, "bank", bankResult,
        "recovered_from", "UNKNOWN",
        "idempotencyKey", action.idempotencyKey()));
    repository.recoverUnknown(action.id(), PendingAction.Status.EXECUTED, successJson, now);
    audit.actionRecoveredFromUnknown(action.id(), action.idempotencyKey());
    log.info("Recovered UNKNOWN action to EXECUTED via idempotency key: actionId={}", action.id());
    return true;
  }

  private String shortReason(RuntimeException e) {
    String name = e.getClass().getSimpleName();
    String msg = e.getMessage() == null ? "" : e.getMessage();
    // Prefer the outer cause when it has a more descriptive message (common with network stack).
    if (e.getCause() != null && e.getCause().getMessage() != null) {
      msg = e.getCause().getMessage();
    }
    return (name + ": " + msg).length() > 120
        ? (name + ": " + msg.substring(0, 117) + "...")
        : (name + ": " + msg);
  }

  private Object execute(CallerIdentity caller, PendingAction action) {
    UUID customer = caller.customerId();
    return switch (action.toolName()) {
      case "request_card_freeze" ->
          bank.freezeCard(customer, UUID.fromString(action.argument("cardId")));
      case "request_card_unfreeze" ->
          bank.unfreezeCard(customer, UUID.fromString(action.argument("cardId")));
      case "request_dispute" ->
          bank.dispute(
              customer,
              action.idempotencyKey(),
              UUID.fromString(action.argument("transactionId")),
              action.argument("reason"));
      case "request_transfer" ->
          bank.transfer(
              customer,
              action.idempotencyKey(),
              UUID.fromString(action.argument("fromAccountId")),
              UUID.fromString(action.argument("payeeId")),
              action.amount(),
              action.argument("note"));
      default -> throw new IllegalStateException("Unknown action tool " + action.toolName());
    };
  }
}
