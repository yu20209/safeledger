package com.safeledger.agentservice.mcp;

import com.safeledger.agentservice.common.BrowserRequestFilter;
import com.safeledger.agentservice.config.AgentProperties;
import com.safeledger.agentservice.identity.IdentitySigner;
import com.safeledger.agentservice.session.CustomerSession;
import java.util.List;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Calls bank-mcp-server /internal/business/* endpoints for structured business state management.
 * Used by AgentService to snapshot tool read results (so referential entities can be bound later)
 * and to persist transfer parameters decoupled from ChatMemory.
 */
@Component
public class BusinessStateClient {

  private final RestClient client;
  private final IdentitySigner signer;

  public BusinessStateClient(
      RestClient.Builder builder, AgentProperties properties, IdentitySigner signer) {
    this.client = builder.baseUrl(properties.mcpUrl()).build();
    this.signer = signer;
  }

  /** Store a tool result snapshot (list_payees / list_accounts / list_cards). */
  public Map<String, Object> storeSnapshot(
      CustomerSession session,
      String toolName,
      String entityKey,
      List<String> entityIds,
      List<String> entityNames,
      Map<String, Object> result) {
    return client
        .post()
        .uri("/internal/business/snapshots")
        .headers(h -> headers(h, session))
        .contentType(MediaType.APPLICATION_JSON)
        .body(
            Map.of(
                "toolName", toolName,
                "entityKey", entityKey,
                "entityIds", entityIds,
                "entityNames", entityNames,
                "result", result))
        .retrieve()
        .body(Map.class);
  }

  public Map<String, Object> getState(CustomerSession session) {
    return client
        .get()
        .uri("/internal/business")
        .headers(h -> headers(h, session))
        .retrieve()
        .body(Map.class);
  }

  public Map<String, Object> upsert(CustomerSession session, Map<String, Object> fields) {
    return client
        .put()
        .uri("/internal/business")
        .headers(h -> headers(h, session))
        .contentType(MediaType.APPLICATION_JSON)
        .body(fields)
        .retrieve()
        .body(Map.class);
  }

  public Map<String, Object> clear(CustomerSession session) {
    return client
        .delete()
        .uri("/internal/business")
        .headers(h -> headers(h, session))
        .retrieve()
        .body(Map.class);
  }

  private void headers(HttpHeaders h, CustomerSession session) {
    h.set(IdentitySigner.HEADER, signer.sign(session.customerId(), session.sessionId()));
    String correlationId = MDC.get(BrowserRequestFilter.MDC_KEY);
    if (correlationId != null) {
      h.set(BrowserRequestFilter.CORRELATION_HEADER, correlationId);
    }
  }
}
