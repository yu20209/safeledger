package com.safeledger.bankmcpserver.business;

import com.safeledger.bankmcpserver.identity.CallerIdentity;
import com.safeledger.bankmcpserver.identity.IdentityFilter;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

/**
 * Internal REST endpoints for agent-service to manage BusinessState and ToolSnapshot. Called with
 * X-SafeLedger-Identity header; all requests are scoped to the authenticated customer + session.
 */
@RestController
@RequestMapping("/internal/business")
public class InternalBusinessController {

  private static final Logger log = LoggerFactory.getLogger(InternalBusinessController.class);

  private final BusinessRepository repo;

  public InternalBusinessController(BusinessRepository repo) {
    this.repo = repo;
  }

  // ---- ToolSnapshot ----

  /** Agent just called list_payees / list_accounts / list_cards — store the ordered result. */
  @PostMapping("/snapshots")
  public Map<String, Object> storeSnapshot(
      @RequestAttribute(IdentityFilter.ATTRIBUTE) CallerIdentity caller,
      @RequestBody SnapshotRequest req) {
    UUID[] ids = req.entityIds().stream().map(UUID::fromString).toArray(UUID[]::new);
    UUID id =
        repo.insertSnapshot(
            caller.customerId(),
            caller.sessionId(),
            req.toolName(),
            req.result(),
            req.entityKey(),
            ids,
            req.entityNames().toArray(new String[0]),
            Instant.now());
    return Map.of("id", id.toString());
  }

  // ---- BusinessState ----

  @GetMapping
  public Object get(@RequestAttribute(IdentityFilter.ATTRIBUTE) CallerIdentity caller) {
    // Read-with-heal: if the linked action already reached a terminal status, the state is brought
    // up to date here, so a failed status mirror can never make the agent act on a stale state.
    return repo.findReconciled(caller.customerId(), caller.sessionId())
        .<Object>map(s -> s)
        .orElseGet(() -> Map.of("status", "EMPTY"));
  }

  @PutMapping
  public Map<String, Object> upsert(
      @RequestAttribute(IdentityFilter.ATTRIBUTE) CallerIdentity caller,
      @RequestBody BusinessStateRequest req) {
    BusinessState existing = repo.find(caller.customerId(), caller.sessionId()).orElse(null);
    int existingVersion = existing != null ? existing.version() : -1;
    UUID bsId = existing != null ? existing.id() : UUID.randomUUID();
    int version = existing != null ? existing.version() : 0;
    BusinessState s =
        new BusinessState(
            bsId,
            caller.customerId(),
            caller.sessionId(),
            coalesce(req.intent(), existing != null ? existing.intent() : null),
            coalesce(
                toUuid(req.fromAccountId()), existing != null ? existing.fromAccountId() : null),
            coalesce(toUuid(req.payeeId()), existing != null ? existing.payeeId() : null),
            coalesce(
                req.amount() != null ? new BigDecimal(req.amount()) : null,
                existing != null ? existing.amount() : null),
            coalesce(toUuid(req.cardId()), existing != null ? existing.cardId() : null),
            coalesce(
                toUuid(req.transactionId()), existing != null ? existing.transactionId() : null),
            coalesce(req.payeeIndex(), existing != null ? existing.payeeIndex() : null),
            coalesce(
                toUuid(req.payeeSnapshotId()),
                existing != null ? existing.payeeSnapshotId() : null),
            coalesce(req.referentText(), existing != null ? existing.referentText() : null),
            coalesce(req.status(), existing != null ? existing.status() : "DRAFT"),
            version,
            coalesce(
                toUuid(req.pendingActionId()),
                existing != null ? existing.pendingActionId() : null),
            existing != null ? existing.createdAt() : Instant.now(),
            Instant.now());
    log.info(
        "Upsert BusinessState: cust={} sess={} intent={} amount={} version_before={}",
        caller.customerId(),
        caller.sessionId(),
        s.intent(),
        s.amount(),
        existingVersion);
    repo.upsert(s);
    // Verify after write
    BusinessState after = repo.find(caller.customerId(), caller.sessionId()).orElse(null);
    log.info(
        "After upsert: found={} version={} amount={}",
        after != null,
        after != null ? after.version() : -1,
        after != null ? after.amount() : null);
    return Map.<String, Object>of("id", s.id().toString(), "version", s.version() + 1);
  }

  private static <T> T coalesce(T a, T b) {
    return a != null ? a : b;
  }

  @DeleteMapping
  public Map<String, Object> clear(
      @RequestAttribute(IdentityFilter.ATTRIBUTE) CallerIdentity caller) {
    repo.clear(caller.customerId(), caller.sessionId());
    return Map.of("ok", true);
  }

  private static UUID toUuid(String s) {
    return s == null || s.isBlank() ? null : UUID.fromString(s);
  }

  public record SnapshotRequest(
      String toolName,
      String entityKey,
      List<String> entityIds,
      List<String> entityNames,
      Map<String, Object> result) {}

  public record BusinessStateRequest(
      String intent,
      String fromAccountId,
      String payeeId,
      String amount,
      String cardId,
      String transactionId,
      Integer payeeIndex,
      String payeeSnapshotId,
      String referentText,
      String status,
      String pendingActionId) {}
}
