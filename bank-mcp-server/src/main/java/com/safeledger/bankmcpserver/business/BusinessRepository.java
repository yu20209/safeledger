package com.safeledger.bankmcpserver.business;

import com.safeledger.bankmcpserver.common.Json;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class BusinessRepository {

  private final JdbcTemplate jdbc;

  private static final RowMapper<ToolSnapshot> SNAPSHOT_MAPPER =
      (rs, row) -> {
        java.sql.Array idsArr = rs.getArray("entity_ids");
        java.sql.Array namesArr = rs.getArray("entity_names");
        // PG JDBC returns uuid[] already as UUID[]; text[] as String[].
        Object idsRaw = idsArr == null ? new UUID[0] : idsArr.getArray();
        String[] namesRaw = namesArr == null ? new String[0] : (String[]) namesArr.getArray();
        UUID[] ids;
        if (idsRaw instanceof UUID[]) {
          ids = (UUID[]) idsRaw;
        } else if (idsRaw instanceof Object[] arr) {
          ids = new UUID[arr.length];
          for (int i = 0; i < arr.length; i++) ids[i] = (UUID) arr[i];
        } else {
          ids = new UUID[0];
        }
        return new ToolSnapshot(
            rs.getObject("id", UUID.class),
            rs.getObject("customer_id", UUID.class),
            rs.getString("session_id"),
            rs.getString("tool_name"),
            Json.read(rs.getString("result_json"), Map.class),
            rs.getString("entity_key"),
            ids,
            namesRaw,
            rs.getTimestamp("created_at").toInstant());
      };

  private static final RowMapper<BusinessState> STATE_MAPPER =
      (rs, row) ->
          new BusinessState(
              rs.getObject("id", UUID.class),
              rs.getObject("customer_id", UUID.class),
              rs.getString("session_id"),
              rs.getString("intent"),
              rs.getObject("from_account_id", UUID.class),
              rs.getObject("payee_id", UUID.class),
              rs.getBigDecimal("amount"),
              rs.getObject("card_id", UUID.class),
              rs.getObject("transaction_id", UUID.class),
              (Integer) rs.getObject("payee_index"),
              rs.getObject("payee_snapshot_id", UUID.class),
              rs.getString("referent_text"),
              rs.getString("status"),
              rs.getInt("version"),
              rs.getObject("pending_action_id", UUID.class),
              rs.getTimestamp("created_at").toInstant(),
              rs.getTimestamp("updated_at").toInstant());

  public BusinessRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  // -------- ToolSnapshot --------

  public UUID insertSnapshot(
      UUID customerId,
      String sessionId,
      String toolName,
      Map<String, Object> result,
      String entityKey,
      UUID[] entityIds,
      String[] entityNames,
      Instant now) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into tool_snapshot (id, customer_id, session_id, tool_name, result_json, entity_key, entity_ids, entity_names, created_at)"
            + " values (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)",
        id,
        customerId,
        sessionId,
        toolName,
        Json.write(result),
        entityKey,
        entityIds,
        entityNames,
        Timestamp.from(now));
    return id;
  }

  public Optional<ToolSnapshot> latestSnapshot(
      UUID customerId, String sessionId, String entityKey) {
    return jdbc
        .query(
            "select * from tool_snapshot where customer_id = ? and session_id = ? and entity_key = ?"
                + " order by created_at desc, id desc limit 1",
            SNAPSHOT_MAPPER,
            customerId,
            sessionId,
            entityKey)
        .stream()
        .findFirst();
  }

  /**
   * The newest snapshot that already existed when the customer last spoke — i.e. the list they
   * could actually have been looking at when they said "the third payee". A list the model fetched
   * after their message cannot be the one they were referring to.
   */
  public Optional<ToolSnapshot> snapshotSeenAt(
      UUID customerId, String sessionId, String entityKey, Instant seenAt) {
    return jdbc
        .query(
            "select * from tool_snapshot where customer_id = ? and session_id = ? and entity_key = ?"
                + " and created_at <= ?"
                + " order by created_at desc, id desc limit 1",
            SNAPSHOT_MAPPER,
            customerId,
            sessionId,
            entityKey,
            Timestamp.from(seenAt))
        .stream()
        .findFirst();
  }

  public Optional<ToolSnapshot> findSnapshot(UUID id) {
    return jdbc.query("select * from tool_snapshot where id = ?", SNAPSHOT_MAPPER, id).stream()
        .findFirst();
  }

  // -------- BusinessState --------

  public Optional<BusinessState> find(UUID customerId, String sessionId) {
    return jdbc
        .query(
            "select * from business_state where customer_id = ? and session_id = ?",
            STATE_MAPPER,
            customerId,
            sessionId)
        .stream()
        .findFirst();
  }

  public void upsert(BusinessState s) {
    boolean exists = find(s.customerId(), s.sessionId()).isPresent();
    if (exists) {
      jdbc.update(
          "update business_state set intent=?, from_account_id=?, payee_id=?, amount=?, card_id=?,"
              + " transaction_id=?, payee_index=?, payee_snapshot_id=?, referent_text=?, status=?,"
              + " version=?, pending_action_id=?, updated_at=? where customer_id=? and session_id=?",
          s.intent(),
          s.fromAccountId(),
          s.payeeId(),
          s.amount(),
          s.cardId(),
          s.transactionId(),
          s.payeeIndex(),
          s.payeeSnapshotId(),
          s.referentText(),
          s.status(),
          s.version() + 1,
          s.pendingActionId(),
          Timestamp.from(s.updatedAt()),
          s.customerId(),
          s.sessionId());
    } else {
      jdbc.update(
          "insert into business_state (id, customer_id, session_id, intent, from_account_id, payee_id, amount,"
              + " card_id, transaction_id, payee_index, payee_snapshot_id, referent_text, status, version,"
              + " pending_action_id, created_at, updated_at)"
              + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
          s.id(),
          s.customerId(),
          s.sessionId(),
          s.intent(),
          s.fromAccountId(),
          s.payeeId(),
          s.amount(),
          s.cardId(),
          s.transactionId(),
          s.payeeIndex(),
          s.payeeSnapshotId(),
          s.referentText(),
          s.status(),
          s.version(),
          s.pendingActionId(),
          Timestamp.from(s.createdAt()),
          Timestamp.from(s.updatedAt()));
    }
  }

  /** The business parameters a write tool has just bound, before they are linked to an action. */
  public record Draft(
      String intent,
      UUID fromAccountId,
      UUID payeeId,
      java.math.BigDecimal amount,
      UUID cardId,
      UUID transactionId,
      Integer payeeIndex,
      UUID payeeSnapshotId,
      String referentText) {}

  /**
   * Atomically persist the bound parameters and link them to the {@code actionId} that was just
   * created, in the SAME transaction that inserted the action. Version is bumped under an
   * optimistic-lock guard ({@code where version = expected}); a conflict throws so the whole
   * transaction (including the action insert) rolls back. This is what closes the "BusinessState
   * and PendingAction never actually reference each other" gap: after this returns, the state
   * points at the exact action that Confirm will later execute.
   *
   * @return the new version
   * @throws IllegalStateException if another writer changed the row (version conflict)
   */
  public int linkPendingAction(
      UUID customerId, String sessionId, Draft d, UUID actionId, Instant now) {
    Optional<BusinessState> existing = find(customerId, sessionId);
    if (existing.isPresent()) {
      BusinessState s = existing.get();
      int rows =
          jdbc.update(
              "update business_state set intent=?, from_account_id=?, payee_id=?, amount=?,"
                  + " card_id=?, transaction_id=?, payee_index=?, payee_snapshot_id=?,"
                  + " referent_text=?, status=?, version = version + 1, pending_action_id=?,"
                  + " updated_at=? where id=? and version=?",
              d.intent(),
              d.fromAccountId(),
              d.payeeId(),
              d.amount(),
              d.cardId(),
              d.transactionId(),
              d.payeeIndex(),
              d.payeeSnapshotId(),
              d.referentText(),
              "WAITING_CONFIRM",
              actionId,
              Timestamp.from(now),
              s.id(),
              s.version());
      if (rows != 1) {
        throw new IllegalStateException(
            "BusinessState version conflict (expected "
                + s.version()
                + ") for session "
                + sessionId);
      }
      return s.version() + 1;
    }
    jdbc.update(
        "insert into business_state (id, customer_id, session_id, intent, from_account_id,"
            + " payee_id, amount, card_id, transaction_id, payee_index, payee_snapshot_id,"
            + " referent_text, status, version, pending_action_id, created_at, updated_at)"
            + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        UUID.randomUUID(),
        customerId,
        sessionId,
        d.intent(),
        d.fromAccountId(),
        d.payeeId(),
        d.amount(),
        d.cardId(),
        d.transactionId(),
        d.payeeIndex(),
        d.payeeSnapshotId(),
        d.referentText(),
        "WAITING_CONFIRM",
        1,
        actionId,
        Timestamp.from(now),
        Timestamp.from(now));
    return 1;
  }

  /**
   * Mirror a terminal PendingAction status onto the BusinessState that owns it. The {@code
   * pending_action_id = ?} guard is deliberate: an older action finishing late must never overwrite
   * the state of a newer action that replaced it.
   */
  public Optional<BusinessState> findById(UUID id) {
    return jdbc.query("select * from business_state where id = ?", STATE_MAPPER, id).stream()
        .findFirst();
  }

  /** Stamps the owning state id + version onto the action row (same transaction as creation). */
  public int linkActionToState(UUID actionId, UUID stateId, int stateVersion) {
    return jdbc.update(
        "update pending_action set business_state_id = ?, business_state_version = ?"
            + " where id = ? and status = 'PENDING'",
        stateId,
        stateVersion,
        actionId);
  }

  /** The state link recorded on an action, if it was created through the write-tool path. */
  public record ActionStateLink(UUID stateId, Integer version) {}

  public Optional<ActionStateLink> findActionStateLink(UUID actionId) {
    return jdbc
        .query(
            "select business_state_id, business_state_version from pending_action where id = ?",
            (rs, i) ->
                new ActionStateLink(
                    rs.getObject("business_state_id", UUID.class),
                    (Integer) rs.getObject("business_state_version")),
            actionId)
        .stream()
        .findFirst()
        .filter(l -> l.stateId() != null);
  }

  /**
   * Mirror a terminal PendingAction status onto the BusinessState that owns it. The {@code
   * pending_action_id = ?} guard is deliberate: an older action finishing late must never overwrite
   * the state of a newer action that replaced it.
   */
  public int syncActionStatus(UUID customerId, String sessionId, UUID actionId, String status) {
    return jdbc.update(
        "update business_state set status = ?, version = version + 1, updated_at = ?"
            + " where customer_id = ? and session_id = ? and pending_action_id = ?",
        status,
        Timestamp.from(Instant.now()),
        customerId,
        sessionId,
        actionId);
  }

  /**
   * Same mirror, without needing the caller: used by the scheduled paths (expiry, recovery) that
   * only hold the action row. Still guarded by {@code pending_action_id}, so a stale action that
   * finishes late cannot overwrite the state of the action that replaced it.
   */
  public int syncStatusByActionId(UUID actionId, String status) {
    return jdbc.update(
        "update business_state set status = ?, version = version + 1, updated_at = ?"
            + " where pending_action_id = ?",
        status,
        Timestamp.from(Instant.now()),
        actionId);
  }

  /**
   * Read-with-heal. If the action linked to this state already reached a terminal status but the
   * status mirror failed to write (a crashed instance, a dropped connection), the state would keep
   * telling the agent that the request is still waiting. The action row is the source of truth, so
   * we reconcile before reading: the agent can never act on a state that is behind its action.
   */
  public Optional<BusinessState> findReconciled(UUID customerId, String sessionId) {
    jdbc.update(
        "update business_state s set status = a.status, version = s.version + 1, updated_at = ?"
            + " from pending_action a"
            + " where s.customer_id = ? and s.session_id = ? and a.id = s.pending_action_id"
            + " and a.status in ('EXECUTED','FAILED','CANCELLED','SUPERSEDED','EXPIRED',"
            + "'REVIEW_REQUIRED')"
            + " and s.status <> a.status",
        Timestamp.from(Instant.now()),
        customerId,
        sessionId);
    return find(customerId, sessionId);
  }

  public void clear(UUID customerId, String sessionId) {
    jdbc.update(
        "delete from business_state where customer_id = ? and session_id = ?",
        customerId,
        sessionId);
  }

  public void updateVersion(UUID id, int newVersion) {
    jdbc.update(
        "update business_state set version = ?, updated_at = ? where id = ?",
        newVersion,
        Timestamp.from(Instant.now()),
        id);
  }

  private static UUID[] parseUuids(String[] arr) {
    UUID[] out = new UUID[arr.length];
    for (int i = 0; i < arr.length; i++) out[i] = UUID.fromString(arr[i]);
    return out;
  }
}
