package com.safeledger.bankmcpserver.provenance;

import com.safeledger.bankmcpserver.identity.CallerIdentity;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** What the customer typed in a session, as recorded by agent-service. */
@Repository
public class CustomerUtterances {

  /** Enough history for a conversation; older messages do not ground new requests. */
  static final int RECENT = 50;

  private final JdbcTemplate jdbc;

  public CustomerUtterances(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public void record(CallerIdentity caller, String text) {
    jdbc.update(
        "insert into customer_utterance (customer_id, session_id, text) values (?, ?, ?)",
        caller.customerId(),
        caller.sessionId(),
        text);
  }

  public List<String> recent(CallerIdentity caller) {
    return jdbc.queryForList(
        "select text from customer_utterance where customer_id = ? and session_id = ?"
            + " order by id desc limit ?",
        String.class,
        caller.customerId(),
        caller.sessionId(),
        RECENT);
  }

  /**
   * When the customer last spoke. A snapshot created after this moment cannot be the list the
   * customer was looking at when they said "the third payee".
   */
  public Optional<Instant> latestAt(CallerIdentity caller) {
    return jdbc
        .queryForList(
            "select created_at from customer_utterance where customer_id = ? and session_id = ?"
                + " order by id desc limit 1",
            Timestamp.class,
            caller.customerId(),
            caller.sessionId())
        .stream()
        .findFirst()
        .map(Timestamp::toInstant);
  }
}
