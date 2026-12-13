package com.safeledger.bankmcpserver.business;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Structured business state per (customer, session), decoupled from ChatMemory natural
 *  language. One row tracks whichever business intent is currently being prepared. Created
 *  and updated by agent-service through /internal/business endpoints; read by bank-mcp-server
 *  write tools (request_transfer, ...) to verify parameter provenance beyond lexical matching. */
public record BusinessState(
    UUID id,
    UUID customerId,
    String sessionId,
    String intent,                    // "TRANSFER", "FREEZE_CARD", "DISPUTE", null
    UUID fromAccountId,
    UUID payeeId,
    BigDecimal amount,
    UUID cardId,
    UUID transactionId,
    Integer payeeIndex,              // 0-based index the customer selected via referent
    UUID payeeSnapshotId,            // which ToolSnapshot this index refers to
    String referentText,             // "第一个收款人" — the user's original referent
    String status,                    // DRAFT → PARAMS_READY → WAITING_CONFIRM → ...
    int version,
    UUID pendingActionId,
    Instant createdAt,
    Instant updatedAt) {

  public boolean isTransfer() { return "TRANSFER".equals(intent); }
}
