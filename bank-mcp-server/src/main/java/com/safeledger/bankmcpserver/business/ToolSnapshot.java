package com.safeledger.bankmcpserver.business;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** A snapshot of a tool read result (list_payees, list_accounts, list_cards) that Agent
 *  just produced. Stores enough structure to verify that a later write request targets the
 *  right entity even when the customer used a referent ("first payee") rather than the
 *  canonical name. */
public record ToolSnapshot(
    UUID id,
    UUID customerId,
    String sessionId,
    String toolName,
    Map<String, Object> result,
    String entityKey,   // "payee" | "account" | "card" | "transaction"
    UUID[] entityIds,   // ordered list of entity IDs from this snapshot
    String[] entityNames,
    Instant createdAt) {
}
