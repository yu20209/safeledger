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
                + " order by created_at desc limit 1",
            SNAPSHOT_MAPPER,
            customerId,
            sessionId,
            entityKey)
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
