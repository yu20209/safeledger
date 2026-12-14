package com.safeledger.bankmcpserver.action;

import com.safeledger.bankmcpserver.common.Json;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Pending action storage. Every state change is a single conditional UPDATE on the current status,
 * so two concurrent confirms (or a confirm racing the expiry job) cannot both win.
 */
@Repository
public class PendingActionRepository {

  private static final RowMapper<PendingAction> MAPPER = PendingActionRepository::map;

  private final JdbcTemplate jdbc;

  public PendingActionRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(PendingAction a) {
    jdbc.update(
        "insert into pending_action (id, customer_id, session_id, tool_name, arguments, summary,"
            + " status, idempotency_key, amount, created_at, expires_at)"
            + " values (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?)",
        a.id(),
        a.customerId(),
        a.sessionId(),
        a.toolName(),
        Json.write(a.arguments()),
        a.summary(),
        a.status().name(),
        a.idempotencyKey(),
        a.amount(),
        Timestamp.from(a.createdAt()),
        Timestamp.from(a.expiresAt()));
  }

  /** Waits for the customer's lock; held until the surrounding transaction ends. */
  public void lockCustomer(UUID customerId) {
    jdbc.queryForObject(
        "select 1 from pg_advisory_xact_lock(hashtext(?))", Integer.class, customerId.toString());
  }

  public Optional<PendingAction> findOwned(UUID id, UUID customerId) {
    return jdbc
        .query(
            "select * from pending_action where id = ? and customer_id = ?", MAPPER, id, customerId)
        .stream()
        .findFirst();
  }

  public List<PendingAction> findBySession(UUID customerId, String sessionId) {
    return jdbc.query(
        "select * from pending_action where customer_id = ? and session_id = ?"
            + " order by created_at desc",
        MAPPER,
        customerId,
        sessionId);
  }

  /**
   * PENDING to CONFIRMED, only if still pending, unexpired and owned. True if this call won. Stores
   * the customer's payee note in the same update and drops any note that was there before.
   */
  public boolean markConfirmed(UUID id, UUID customerId, Instant now, String payeeNote) {
    return jdbc.update(
            "update pending_action set status = 'CONFIRMED', confirmed_at = ?, updated_at = ?,"
                + " arguments = (arguments - 'note')"
                + " || jsonb_strip_nulls(jsonb_build_object('note', ?::text))"
                + " where id = ? and customer_id = ? and status = 'PENDING' and expires_at > ?",
            Timestamp.from(now),
            Timestamp.from(now),
            payeeNote,
            id,
            customerId,
            Timestamp.from(now))
        == 1;
  }

  public boolean markCancelled(UUID id, UUID customerId) {
    return jdbc.update(
            "update pending_action set status = 'CANCELLED'"
                + " where id = ? and customer_id = ? and status = 'PENDING'",
            id,
            customerId)
        == 1;
  }

  public void markFinished(UUID id, PendingAction.Status status, String resultJson, Instant now) {
    jdbc.update(
        "update pending_action set status = ?, result = ?::jsonb, executed_at = ?, updated_at = ?"
            + " where id = ? and status in ('CONFIRMED', 'UNKNOWN')",
        status.name(),
        resultJson,
        Timestamp.from(now),
        Timestamp.from(now),
        id);
  }

  /** Open requests of this tool in the session, other than {@code keep}, become SUPERSEDED. */
  public List<PendingAction> supersedeOpen(
      UUID customerId, String sessionId, String toolName, UUID keep, Instant now) {
    return jdbc.query(
        "update pending_action set status = 'SUPERSEDED'"
            + " where customer_id = ? and session_id = ? and tool_name = ? and id <> ?"
            + " and status = 'PENDING' and expires_at > ? returning *",
        MAPPER,
        customerId,
        sessionId,
        toolName,
        keep,
        Timestamp.from(now));
  }

  /** Marks every overdue pending action EXPIRED and returns their IDs. */
  public List<UUID> expireOverdue(Instant now) {
    return jdbc.queryForList(
        "update pending_action set status = 'EXPIRED'"
            + " where status = 'PENDING' and expires_at <= ? returning id",
        UUID.class,
        Timestamp.from(now));
  }

  public List<PendingAction> findOpen(UUID customerId, String toolName, Instant now) {
    return jdbc.query(
        "select * from pending_action where customer_id = ? and tool_name = ?"
            + " and status = 'PENDING' and expires_at > ?",
        MAPPER,
        customerId,
        toolName,
        Timestamp.from(now));
  }

  /**
   * UNKNOWN + stale CONFIRMED rows that are both: (a) past their next_retry_at backoff window, and
   * (b) not currently claimed by another recovery instance. REVIEW_REQUIRED is intentionally
   * excluded — those need a human. Bounded by limit; one sweep cannot scan the whole table.
   *
   * <p>The claim lease itself lives in claimRecoveryLease() — this SELECT only rows whose lease is
   * either null or expired so the next UPDATE cannot races with another instance.
   */
  public List<PendingAction> findUnknown(int limit, Instant now) {
    return jdbc.query(
        "select * from pending_action"
            + " where (status = 'UNKNOWN'"
            + "          or (status = 'CONFIRMED' and confirmed_at < ? and executed_at is null))"
            + "   and (next_retry_at is null or next_retry_at <= ?)"
            + "   and (recovery_claim is null or recovery_claim_expires_at < ?)"
            + " order by coalesce(next_retry_at, updated_at, created_at) asc"
            + " limit ?",
        MAPPER,
        Timestamp.from(now.minusSeconds(300L)), // CONFIRMED grace period
        Timestamp.from(now),
        Timestamp.from(now),
        limit);
  }

  /**
   * Atomic lease claim — conditional UPDATE only succeeds when recovery_claim IS NULL or
   * recovery_claim_expires_at < now, giving us a "rent" on the row. The lease lasts {@code
   * leaseSeconds} after which another instance (or the same instance on a crash-restart) can
   * re-claim it. Returns true if this call won the lease.
   */
  public boolean claimRecoveryLease(UUID id, UUID claimToken, Instant now, long leaseSeconds) {
    // Only claim rows that are still recoverable AND do not have a live lease held by someone else.
    // The status guard stops us from renting a row that was already driven to a terminal state
    // between the SELECT in findUnknown() and this UPDATE.
    return jdbc.update(
            "update pending_action set recovery_claim = ?, recovery_claim_expires_at = ?"
                + " where id = ?"
                + "   and status in ('UNKNOWN', 'CONFIRMED')"
                + "   and (recovery_claim is null or recovery_claim_expires_at < ?)",
            claimToken,
            Timestamp.from(now.plusSeconds(leaseSeconds)),
            id,
            Timestamp.from(now))
        == 1;
  }

  /** Release the lease after reconcile completes (success or terminal failure). */
  public void releaseRecoveryLease(UUID id, UUID claimToken) {
    jdbc.update(
        "update pending_action set recovery_claim = null, recovery_claim_expires_at = null"
            + " where id = ? and recovery_claim = ?",
        id,
        claimToken);
  }

  /**
   * Flip to a terminal status, guarded by strict lease ownership. A caller may only write when it
   * still holds an UNEXPIRED lease: {@code recovery_claim = claimToken AND
   * recovery_claim_expires_at > now}. The previous {@code OR recovery_claim IS NULL} fallback is
   * removed — it let a worker that had already lost its lease (or any caller with no lease at all)
   * overwrite the row. Returns the number of rows updated; callers MUST treat anything other than 1
   * as "another worker won" and must not report success.
   */
  public int recoverUnknown(
      UUID id, UUID claimToken, PendingAction.Status newStatus, String resultJson, Instant now) {
    return jdbc.update(
        "update pending_action set status = ?, result = ?::jsonb, executed_at = ?,"
            + " recovery_claim = null, recovery_claim_expires_at = null, updated_at = ?"
            + " where id = ?"
            + "   and recovery_claim = ?"
            + "   and recovery_claim_expires_at > ?"
            + "   and status in ('UNKNOWN', 'CONFIRMED')",
        newStatus.name(),
        resultJson,
        Timestamp.from(now),
        Timestamp.from(now),
        id,
        claimToken,
        Timestamp.from(now));
  }

  /**
   * Increment retry AND apply exponential backoff for the next sweep. Returns the new retryCount so
   * callers can decide whether to move to REVIEW_REQUIRED. Schedule: 30s, 60s, 120s, 240s, 480s,
   * 960s, ... capped at 24h and at {@code maxRetries} where callers should escalate. Uses base-2
   * exponential: 30 * 2^n seconds, which converges to a daily cadence after ~13 tries.
   */
  /**
   * Increment retry AND apply exponential backoff for the next sweep, atomically in SQL. The
   * backoff schedule is 30s * 2^n capped at 24h: 30s, 60s, 120s, 240s, 480s, ... Uses a single
   * UPDATE ... RETURNING so two concurrent workers cannot overwrite each other's retry_count (the
   * old read-then-write was a lost-update race). The lease ownership guard matches recoverUnknown:
   * the caller must still hold an unexpired lease.
   *
   * @return the new retry_count, or -1 when the caller no longer owns the lease / the row left the
   *     recoverable states (i.e. another worker won). Callers must not treat -1 as success.
   */
  public int incrementRetry(UUID id, UUID claimToken, Instant now, String lastReason) {
    var rows =
        jdbc.query(
            "update pending_action set"
                + " retry_count = retry_count + 1,"
                + " last_unknown_reason = ?,"
                + " next_retry_at = ?::timestamptz + make_interval(secs =>"
                + "   least(30 * power(2, least(retry_count, 12)), 86400)),"
                + " updated_at = ?,"
                + " recovery_claim = null, recovery_claim_expires_at = null"
                + " where id = ? and recovery_claim = ? and recovery_claim_expires_at > ?"
                + "   and status in ('UNKNOWN', 'CONFIRMED')"
                + " returning retry_count",
            (rs, i) -> rs.getInt(1),
            lastReason,
            Timestamp.from(now),
            Timestamp.from(now),
            id,
            claimToken,
            Timestamp.from(now));
    return rows.isEmpty() ? -1 : rows.get(0);
  }

  /** Open actions, leaving out the session's transfers, which a new transfer will supersede. */
  public int countOpen(UUID customerId, Instant now, String supersededSession) {
    Integer n =
        jdbc.queryForObject(
            "select count(*) from pending_action"
                + " where customer_id = ? and status = 'PENDING' and expires_at > ?"
                + " and not (tool_name = 'request_transfer' and session_id = ?)",
            Integer.class,
            customerId,
            Timestamp.from(now),
            supersededSession == null ? "" : supersededSession);
    return n == null ? 0 : n;
  }

  /**
   * Transfers that are pending, confirmed or executed since {@code since}, summed. Pending ones in
   * {@code supersededSession} are left out: the new transfer being checked will supersede them.
   */
  public BigDecimal transferTotalSince(
      UUID customerId, Instant since, Instant now, String supersededSession) {
    BigDecimal total =
        jdbc.queryForObject(
            "select coalesce(sum(amount), 0) from pending_action where customer_id = ?"
                + " and tool_name = 'request_transfer' and created_at >= ?"
                + " and (status in ('CONFIRMED', 'EXECUTED', 'UNKNOWN', 'REVIEW_REQUIRED')"
                + " or (status = 'PENDING' and expires_at > ? and session_id <> ?))",
            BigDecimal.class,
            customerId,
            Timestamp.from(since),
            Timestamp.from(now),
            supersededSession);
    return total == null ? BigDecimal.ZERO : total;
  }

  @SuppressWarnings("unchecked")
  private static PendingAction map(ResultSet rs, int row) throws SQLException {
    return new PendingAction(
        rs.getObject("id", UUID.class),
        rs.getObject("customer_id", UUID.class),
        rs.getString("session_id"),
        rs.getString("tool_name"),
        Json.read(rs.getString("arguments"), Map.class),
        rs.getString("summary"),
        PendingAction.Status.valueOf(rs.getString("status")),
        rs.getString("idempotency_key"),
        rs.getBigDecimal("amount"),
        instant(rs, "created_at"),
        instant(rs, "expires_at"),
        instant(rs, "executed_at"),
        rs.getString("result"),
        rs.getInt("retry_count"),
        rs.getString("last_unknown_reason"),
        instant(rs, "next_retry_at"),
        rs.getObject("recovery_claim", UUID.class),
        instant(rs, "recovery_claim_expires_at"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp ts = rs.getTimestamp(column);
    return ts == null ? null : ts.toInstant();
  }
}
