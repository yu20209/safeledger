package com.safeledger.bankmcpserver.action;

import com.safeledger.bankmcpserver.audit.AuditLog;
import com.safeledger.bankmcpserver.bank.BankApiException;
import com.safeledger.bankmcpserver.bank.BankClient;
import com.safeledger.bankmcpserver.business.BusinessRepository;
import com.safeledger.bankmcpserver.business.BusinessState;
import com.safeledger.bankmcpserver.common.Json;
import com.safeledger.bankmcpserver.config.SafeLedgerProperties;
import com.safeledger.bankmcpserver.identity.CallerIdentity;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

  /** How long a single recovery instance "rents" a row before another can re-claim it. */
  private static final long CLAIM_LEASE_SECONDS = 60L;

  public enum ConfirmOutcome {
    EXECUTED,
    FAILED,
    UNKNOWN,
    REVIEW_REQUIRED,
    NOT_FOUND,
    NOT_PENDING,
    EXPIRED,
    INVALID_NOTE,
    CANCELLED,
    SUPERSEDED
  }

  /** The bank's limit for a transfer note. */
  public static final int NOTE_MAX = 200;

  public record ConfirmResult(ConfirmOutcome outcome, PendingAction action) {}

  private final PendingActionRepository repository;
  private final BankClient bank;
  private final AuditLog audit;
  private final SafeLedgerProperties properties;
  private final TransactionTemplate transactions;
  private final BusinessRepository businessRepo;

  public PendingActionService(
      PendingActionRepository repository,
      BankClient bank,
      AuditLog audit,
      SafeLedgerProperties properties,
      TransactionTemplate transactions,
      BusinessRepository businessRepo) {
    this.repository = repository;
    this.bank = bank;
    this.audit = audit;
    this.properties = properties;
    this.transactions = transactions;
    this.businessRepo = businessRepo;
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
            null,
            null,
            null,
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

    // Task 3.8: BusinessState version check inside the same per-customer Advisory Lock that
    // protects markConfirmed. If the user modified parameters (new amount, different payee)
    // after creating this action, BusinessState.pendingActionId will point at the NEW action,
    // not this one — so confirming the old action here must be rejected. The lock ensures we
    // cannot race with a concurrent parameter modification that would flip pendingActionId
    // between our BusinessState read and the markConfirmed write below.
    record ConfirmGate(boolean canProceed, ConfirmOutcome rejectOutcome, PendingAction current) {}
    ConfirmGate gate =
        underCustomerLock(
            caller,
            () -> {
              // 0. The action's own row decides first. Confirm on an action that was already
              // executed, cancelled or superseded is NOT_PENDING — the caller must keep seeing
              // ACTION_NOT_PENDING / ACTION_SUPERSEDED, not a BusinessState rejection. The
              // BusinessState gate below only decides for actions that are still PENDING.
              PendingAction existing =
                  repository.findOwned(actionId, caller.customerId()).orElse(null);
              if (existing != null && existing.status() != PendingAction.Status.PENDING) {
                return new ConfirmGate(false, ConfirmOutcome.NOT_PENDING, existing);
              }
              // 1. Ownership + version gate. Preferred path: the action carries an explicit
              // business_state_id / business_state_version link, so we verify against THAT state
              // rather than trusting the session's "latest" one (which a newer request may have
              // already redirected). Legacy/internal actions have no link and fall through to the
              // session-scoped check.
              Optional<BusinessRepository.ActionStateLink> link =
                  businessRepo.findActionStateLink(actionId);
              if (link.isPresent()) {
                BusinessRepository.ActionStateLink l = link.get();
                Optional<BusinessState> ownedState = businessRepo.findById(l.stateId());
                if (ownedState.isEmpty()) {
                  log.warn(
                      "Confirm rejected: linked BusinessState {} is missing for action={}",
                      l.stateId(),
                      actionId);
                  return new ConfirmGate(false, ConfirmOutcome.SUPERSEDED, null);
                }
                BusinessState bs = ownedState.get();
                if (l.version() != null && bs.version() != l.version()) {
                  log.warn(
                      "Confirm rejected: version mismatch action={} boundVersion={} currentVersion={}",
                      actionId,
                      l.version(),
                      bs.version());
                  return new ConfirmGate(false, ConfirmOutcome.SUPERSEDED, null);
                }
                if (bs.pendingActionId() == null || !bs.pendingActionId().equals(actionId)) {
                  log.warn(
                      "Confirm rejected: action={} is not the state's pending action ({})",
                      actionId,
                      bs.pendingActionId());
                  return new ConfirmGate(false, ConfirmOutcome.SUPERSEDED, null);
                }
                if ("CANCELLED".equalsIgnoreCase(bs.status())
                    || "SUPERSEDED".equalsIgnoreCase(bs.status())) {
                  return new ConfirmGate(false, ConfirmOutcome.CANCELLED, null);
                }
              } else {
                Optional<BusinessState> bsOpt =
                    businessRepo.find(caller.customerId(), caller.sessionId());
                if (bsOpt.isPresent()) {
                  BusinessState bs = bsOpt.get();
                  String status = bs.status();
                  if ("CANCELLED".equalsIgnoreCase(status)
                      || "SUPERSEDED".equalsIgnoreCase(status)) {
                    log.warn(
                        "Confirm rejected: BusinessState is {} for session={}",
                        status,
                        caller.sessionId());
                    return new ConfirmGate(false, ConfirmOutcome.CANCELLED, null);
                  }
                  UUID bsPending = bs.pendingActionId();
                  if (bsPending != null && !bsPending.equals(actionId)) {
                    log.warn(
                        "Confirm rejected: actionId={} superseded by BusinessState pendingActionId={}",
                        actionId,
                        bsPending);
                    return new ConfirmGate(false, ConfirmOutcome.SUPERSEDED, null);
                  }
                }
              }
              // 2. Only now, do we try markConfirmed. We already hold the Advisory Lock on the
              // customer row, so a concurrent parameter modification cannot win until we release.
              boolean won = repository.markConfirmed(actionId, caller.customerId(), now, note);
              if (!won) {
                PendingAction current =
                    repository.findOwned(actionId, caller.customerId()).orElseThrow();
                if (current.status() == PendingAction.Status.PENDING
                    && !current.expiresAt().isAfter(now)) {
                  expireOverdue();
                  current = repository.findOwned(actionId, caller.customerId()).orElseThrow();
                }
                ConfirmOutcome outcome =
                    current.status() == PendingAction.Status.EXPIRED
                        ? ConfirmOutcome.EXPIRED
                        : ConfirmOutcome.NOT_PENDING;
                return new ConfirmGate(false, outcome, current);
              }
              return new ConfirmGate(true, null, null);
            });

    if (!gate.canProceed()) {
      audit.action(
          AuditLog.EventType.ACTION_REJECTED,
          caller,
          action.toolName(),
          actionId,
          gate.rejectOutcome().name());
      return new ConfirmResult(gate.rejectOutcome(), gate.current());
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
      result =
          Json.write(
              Map.of(
                  "ok",
                  false,
                  "code",
                  "EXECUTION_RESULT_UNKNOWN",
                  "reason",
                  shortReason(e),
                  "idempotencyKey",
                  action.idempotencyKey(),
                  "hint",
                  "Do NOT re-execute with a new idempotency key. Use this action's key to query bank."));
      audit.actionUnknown(caller, action.toolName(), actionId, shortReason(e));
      log.error(
          "Action execution UNKNOWN (bank may or may not have applied): actionId={} reason={}",
          actionId,
          shortReason(e),
          e);
    }
    repository.markFinished(actionId, finalStatus, result, Instant.now());
    syncState(actionId, finalStatus);
    if (finalStatus == PendingAction.Status.EXECUTED) {
      audit.action(
          AuditLog.EventType.ACTION_EXECUTED,
          caller,
          action.toolName(),
          actionId,
          finalStatus.name());
    } else if (finalStatus != PendingAction.Status.UNKNOWN) {
      // UNKNOWN already audited above as UNKNOWN_EXECUTION_RESULT; don't double-log.
      audit.action(
          AuditLog.EventType.ACTION_FAILED,
          caller,
          action.toolName(),
          actionId,
          finalStatus.name());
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
    if (cancelled) {
      syncState(actionId, PendingAction.Status.CANCELLED);
    }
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
    expired.forEach(
        id -> {
          audit.actionExpired(id);
          syncState(id, PendingAction.Status.EXPIRED);
        });
    return expired.size();
  }

  /**
   * Mirrors a terminal action status onto its BusinessState. Never throws: a failure here must not
   * fail the money operation, and {@code BusinessRepository.findReconciled} heals the state from
   * the action row on the next read — the action row is the source of truth.
   */
  private void syncState(UUID actionId, PendingAction.Status status) {
    try {
      int rows = businessRepo.syncStatusByActionId(actionId, status.name());
      if (rows == 0) {
        log.warn("BusinessState is not linked to action={} (status={})", actionId, status);
      }
    } catch (RuntimeException e) {
      log.error(
          "BusinessState sync failed for action={} status={}: {} — the next state read reconciles"
              + " from the action row",
          actionId,
          status,
          e.getMessage());
    }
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
  /**
   * Sweep of UNKNOWN + stale CONFIRMED actions. Each action gets a fresh lease before we talk to
   * the bank — this is how we safely run two MCP instances behind the same DB without double
   * recovery. Uses the stored idempotency key (never a new one) so the bank ledger stays the source
   * of truth. Bounded: at most {@code limit} candidates selected from the DB (which already filters
   * rows past next_retry_at with no active lease).
   */
  public int recoverUnknownActions(int limit, int maxRetries) {
    Instant now = Instant.now();
    List<PendingAction> candidates = repository.findUnknown(limit, now);
    int attempted = candidates.size();
    int wonLeases = 0;
    int recovered = 0;
    int keptPending = 0;
    int escalated = 0;
    for (PendingAction a : candidates) {
      UUID claimToken = UUID.randomUUID();
      try {
        // Atomic claim — another instance may beat us to the lease for this row. If so, skip it.
        if (!repository.claimRecoveryLease(a.id(), claimToken, now, CLAIM_LEASE_SECONDS)) {
          continue;
        }
        wonLeases++;
        boolean terminal = reconcileOne(a, maxRetries, now, claimToken);
        if (terminal) {
          recovered++;
          // REVIEW_REQUIRED counts as terminal-escalated, not "recovered" in the happy path.
          if (a.retryCount() >= maxRetries) escalated++;
        } else {
          keptPending++;
          // Non-terminal path (still UNKNOWN or stale CONFIRMED) — we set next_retry_at /
          // released the lease inside reconcileOne via incrementRetry. Nothing to clean up here.
        }
      } catch (RuntimeException e) {
        log.error("Recovery loop crashed for actionId={}: {}", a.id(), shortReason(e), e);
        // Best-effort lease release — incrementRetry above already clears most leases, but if we
        // blew up before that point, drop the token so another instance can pick it up after 60s.
        repository.releaseRecoveryLease(a.id(), claimToken);
      }
    }
    if (attempted > 0) {
      log.info(
          "Recovery sweep: candidates={} leasesWon={} terminal={} keptPending={} escalated={}"
              + " maxRetries={}",
          attempted,
          wonLeases,
          recovered,
          keptPending,
          escalated,
          maxRetries);
    }
    return recovered;
  }

  /**
   * Reconcile a single UNKNOWN or stale CONFIRMED action. Uses the original idempotency key against
   * the bank's query endpoint. UNKNOWN and CONFIRMED share the same retry budget; when both exceed
   * {@code maxRetries} they flip to REVIEW_REQUIRED (escalation) instead of silently retrying.
   *
   * <p>Bank "no record" outcome is no longer mapped straight to FAILED — the request may still be
   * in flight or the query endpoint is lagging. We keep the row in its current status, bump
   * retryCount with exponential backoff, and let the next sweep try again after the computed wait.
   * Only when we have authority (bank says EXECUTED with matching args, or bank says CONFIRMED + no
   * record on a CONFIRMED-state row that never hit execute()) do we move to a terminal status.
   *
   * <p>Returns true iff a terminal status (EXECUTED / FAILED / REVIEW_REQUIRED) was recorded.
   */
  boolean reconcileOne(PendingAction action, int maxRetries, Instant now, UUID claimToken) {
    // REVIEW_REQUIRED stays for human inspection — never auto-reconcile.
    if (action.status() == PendingAction.Status.REVIEW_REQUIRED) {
      repository.releaseRecoveryLease(action.id(), claimToken);
      return false;
    }

    // Task 1.2: BOTH UNKNOWN and CONFIRMED now share the same retry ceiling. Previously only
    // UNKNOWN had a retry guard, so stale CONFIRMED could spin forever.
    if (action.retryCount() >= maxRetries) {
      int rows =
          repository.recoverUnknown(
              action.id(),
              claimToken,
              PendingAction.Status.REVIEW_REQUIRED,
              Json.write(
                  Map.of(
                      "ok",
                      false,
                      "code",
                      "RETRY_BUDGET_EXHAUSTED",
                      "actionStatus",
                      action.status().name(),
                      "retryCount",
                      action.retryCount(),
                      "maxRetries",
                      maxRetries,
                      "idempotencyKey",
                      action.idempotencyKey())),
              now);
      if (rows != 1) {
        // Lease lost (or row already terminal) — another worker owns it now. Not our success.
        log.warn(
            "Escalation skipped: lease no longer owned for actionId={} (updatedRows={})",
            action.id(),
            rows);
        return false;
      }
      audit.actionUnknown(
          new CallerIdentity(action.customerId(), action.sessionId()),
          action.toolName(),
          action.id(),
          "retry_budget_exhausted→REVIEW_REQUIRED");
      syncState(action.id(), PendingAction.Status.REVIEW_REQUIRED);
      log.warn(
          "Action moved to REVIEW_REQUIRED after {} retries (status={}): actionId={}",
          maxRetries,
          action.status(),
          action.id());
      return true;
    }

    Object bankResult = null;
    try {
      switch (action.toolName()) {
        case "request_transfer" -> {
          var transferOpt =
              bank.transferByIdempotencyKey(action.customerId(), action.idempotencyKey());
          if (transferOpt.isPresent()) {
            bankResult = transferOpt.get();
            var t = transferOpt.get();
            String expectedFrom = action.argument("fromAccountId");
            String expectedPayee = action.argument("payeeId");
            String expectedAmount = action.amount().toPlainString();
            String actualFrom = t.fromAccountId() == null ? null : t.fromAccountId().toString();
            String actualPayee = t.payeeId() == null ? null : t.payeeId().toString();
            String actualAmount = t.amount() == null ? null : t.amount().toPlainString();
            boolean argsMismatch =
                !java.util.Objects.equals(expectedFrom, actualFrom)
                    || !java.util.Objects.equals(expectedPayee, actualPayee)
                    || !java.util.Objects.equals(expectedAmount, actualAmount);
            if (argsMismatch) {
              log.error(
                  "RECOVERY_ARGUMENT_MISMATCH: actionId={} expected({}/{}/{}) vs bank({}/{}/{})",
                  action.id(),
                  expectedFrom,
                  expectedPayee,
                  expectedAmount,
                  actualFrom,
                  actualPayee,
                  actualAmount);
              repository.incrementRetry(
                  action.id(), claimToken, now, "argument_mismatch_with_bank_record");
              return false; // keep in current status, retry later
            }
            // Arguments match → authoritative EXECUTED.
            String successJson =
                Json.write(
                    Map.of(
                        "ok",
                        true,
                        "bank",
                        bankResult,
                        "recovered_from",
                        action.status().name(),
                        "idempotencyKey",
                        action.idempotencyKey()));
            int updated =
                repository.recoverUnknown(
                    action.id(), claimToken, PendingAction.Status.EXECUTED, successJson, now);
            if (updated != 1) {
              // Lost the lease mid-flight — do NOT claim this as recovered, and do NOT audit a
              // success that we did not write.
              log.warn(
                  "Recovered-EXECUTED write skipped: lease lost for actionId={} (updatedRows={})",
                  action.id(),
                  updated);
              return false;
            }
            audit.actionRecoveredFromUnknown(action.id(), action.idempotencyKey());
            syncState(action.id(), PendingAction.Status.EXECUTED);
            log.info(
                "Recovered action to EXECUTED: actionId={} from={} updatedRows={}",
                action.id(),
                action.status().name(),
                updated);
            return true;
          } else {
            // Bank has NO record under this idempotency key. The transfer may still be in flight
            // on the bank side, or the idempotency query lagging. Task 1.3: we MUST NOT FAILED a
            // UNKNOWN row on a single 404 query — keep it in its current status, back off, and
            // re-check later.
            if (action.status() == PendingAction.Status.CONFIRMED) {
              // CONFIRMED with no bank record is different — this path means we went markConfirmed
              // but either never called execute(), or execute() threw before writing EXECUTED.
              // In both cases the bank never saw our request at all, so we can safely retry via
              // the stored idempotency key (it has never been consumed).
              return executeAndFinish(action, now, claimToken);
            }
            // UNKNOWN + no bank record → keep UNKNOWN + exponential backoff. Non-terminal.
            int nextRetryCount =
                repository.incrementRetry(action.id(), claimToken, now, "bank_no_record_yet");
            log.info(
                "Bank has no record for UNKNOWN action (retryCount={}) — keep UNKNOWN, back off",
                nextRetryCount);
            return false;
          }
        }
        default -> {
          // Non-transfer tools (freeze, dispute) — no safe idempotency query endpoint exists.
          // We cannot retry blindly (might double-freeze). Instead: bump retry and escalate to
          // REVIEW_REQUIRED when budget is exhausted, so a human reconciles.
          int nextRetryCount =
              repository.incrementRetry(
                  action.id(), claimToken, now, "no_recovery_query_for_" + action.toolName());
          log.warn(
              "Non-transfer action has no safe recovery endpoint: toolName={} actionId={}"
                  + " retryCount={}",
              action.toolName(),
              action.id(),
              nextRetryCount);
          return false;
        }
      }
    } catch (RuntimeException e) {
      // Recovery query itself failed — bank unreachable, network flake, DB transient.
      // Same policy as bank-no-record: bump retry + back off, stay in current status.
      String reason = shortReason(e);
      int nextRetryCount = repository.incrementRetry(action.id(), claimToken, now, reason);
      log.warn(
          "Recovery query crashed: actionId={} retriesNow={} reason={}",
          action.id(),
          nextRetryCount,
          reason);
      return false;
    }
  }

  /**
   * Stale CONFIRMED + no bank record → actually execute using the original idempotency key. Safe
   * because the bank has never seen this key before (confirmed by the no-record check above). If we
   * hit another RuntimeException we fall back to UNKNOWN — never silently retry.
   */
  private boolean executeAndFinish(PendingAction action, Instant now, UUID claimToken) {
    try {
      Object bankResult =
          execute(new CallerIdentity(action.customerId(), action.sessionId()), action);
      String successJson =
          Json.write(
              Map.of(
                  "ok",
                  true,
                  "bank",
                  bankResult,
                  "recovered_from",
                  "CONFIRMED_STALE_NO_BANK_RECORD"));
      int wrote =
          repository.recoverUnknown(
              action.id(), claimToken, PendingAction.Status.EXECUTED, successJson, now);
      if (wrote != 1) {
        log.warn(
            "Re-exec succeeded at the bank but state write was skipped (lease lost): actionId={}"
                + " — recovery will re-verify via idempotency key",
            action.id());
        return false;
      }
      audit.action(
          AuditLog.EventType.ACTION_EXECUTED,
          new CallerIdentity(action.customerId(), action.sessionId()),
          action.toolName(),
          action.id(),
          PendingAction.Status.EXECUTED.name());
      syncState(action.id(), PendingAction.Status.EXECUTED);
      log.info("Stale CONFIRMED re-executed successfully: actionId={}", action.id());
      return true;
    } catch (BankApiException e) {
      String failJson =
          Json.write(
              Map.of(
                  "ok",
                  false,
                  "status",
                  e.status(),
                  "code",
                  e.code() == null ? "BANK_ERROR" : e.code(),
                  "detail",
                  e.getMessage(),
                  "recovered_from",
                  "CONFIRMED_STALE_NO_BANK_RECORD"));
      repository.recoverUnknown(
          action.id(), claimToken, PendingAction.Status.FAILED, failJson, now);
      syncState(action.id(), PendingAction.Status.FAILED);
      log.warn(
          "Stale CONFIRMED re-execution FAILED (bank rejected): actionId={} code={}",
          action.id(),
          e.code());
      return true;
    } catch (RuntimeException e) {
      // Re-execution crashed → UNKNOWN again, with exponential backoff.
      String reason = shortReason(e);
      repository.incrementRetry(action.id(), claimToken, now, "re_execute_failed:" + reason);
      log.warn(
          "Stale CONFIRMED re-execution crashed (back to UNKNOWN): actionId={} reason={}",
          action.id(),
          reason);
      return false;
    }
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
