package com.safeledger.bankmcpserver.tools;

import com.safeledger.bankmcpserver.audit.AuditLog;
import com.safeledger.bankmcpserver.bank.BankApiException;
import com.safeledger.bankmcpserver.business.BusinessRepository;
import com.safeledger.bankmcpserver.common.CorrelationIdFilter;
import com.safeledger.bankmcpserver.common.Json;
import com.safeledger.bankmcpserver.identity.CallerIdentity;
import com.safeledger.bankmcpserver.identity.McpTransportConfig;
import com.safeledger.bankmcpserver.policy.LimitService;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Wraps every tool call: identity from the transport context only, rate and session limits, audit,
 * and turning failures into clear error results the model can relay.
 *
 * <p>Also auto-snapshots read tools that return entity lists (list_payees, list_accounts,
 * list_cards) so later write operations can bind an index referent ("first payee") to the concrete
 * entity ID it referred to.
 */
@Component
public class ToolRunner {

  private static final Logger log = LoggerFactory.getLogger(ToolRunner.class);

  private static final List<String> SNAPSHOT_TOOLS =
      List.of("list_payees", "list_accounts", "list_cards");

  private final LimitService limits;
  private final AuditLog audit;
  private final ObservationRegistry observations;
  private final BusinessRepository businessRepo;

  public ToolRunner(
      LimitService limits,
      AuditLog audit,
      ObservationRegistry observations,
      BusinessRepository businessRepo) {
    this.limits = limits;
    this.audit = audit;
    this.observations = observations;
    this.businessRepo = businessRepo;
  }

  public CallToolResult read(
      String tool,
      McpTransportContext context,
      Map<String, Object> arguments,
      Function<CallerIdentity, Object> body) {
    return run(tool, context, arguments, false, body);
  }

  public CallToolResult write(
      String tool,
      McpTransportContext context,
      Map<String, Object> arguments,
      Function<CallerIdentity, Object> body) {
    return run(tool, context, arguments, true, body);
  }

  private CallToolResult run(
      String tool,
      McpTransportContext context,
      Map<String, Object> arguments,
      boolean write,
      Function<CallerIdentity, Object> body) {
    Object identity = context == null ? null : context.get(McpTransportConfig.IDENTITY_KEY);
    if (!(identity instanceof CallerIdentity caller)) {
      // The identity filter makes this unreachable over HTTP; fail closed anyway.
      return error("UNAUTHENTICATED", "No verified customer identity for this request.");
    }
    Object correlationId = context.get(McpTransportConfig.CORRELATION_KEY);
    if (correlationId != null) {
      MDC.put(CorrelationIdFilter.MDC_KEY, correlationId.toString());
    }
    // One span and one timer per tool call: safeledger.tool{tool, outcome}.
    Observation observation =
        Observation.createNotStarted("safeledger.tool", observations)
            .contextualName("tool " + tool)
            .lowCardinalityKeyValue("tool", tool)
            .lowCardinalityKeyValue("outcome", "OK");
    if (context.get(McpTransportConfig.OBSERVATION_KEY) instanceof Observation parent) {
      observation.parentObservation(parent);
    }
    observation.start();
    try (Observation.Scope scope = observation.openScope()) {
      return execute(tool, caller, arguments, write, body, observation);
    } finally {
      observation.stop();
      MDC.remove(CorrelationIdFilter.MDC_KEY);
    }
  }

  /** Read tools retry transient network failures; write tools never do (they have side effects). */
  private static final int MAX_READ_RETRIES = 2;

  private static final long RETRY_BASE_MS = 200L;
  private static final double RETRY_JITTER = 0.20;

  private CallToolResult execute(
      String tool,
      CallerIdentity caller,
      Map<String, Object> arguments,
      boolean write,
      Function<CallerIdentity, Object> body,
      Observation observation) {
    long started = System.nanoTime();
    int attempt = 0;
    RuntimeException last = null;
    try {
      limits.checkRate(caller, Instant.now());
      if (write) {
        limits.checkWriteRequests(caller);
      }
      // Read-only tools: bounded retry on transient failures. Writes: no retry, ever.
      for (; attempt <= MAX_READ_RETRIES; attempt++) {
        try {
          Object result = body.apply(caller);
          if (attempt > 0) {
            log.info("Tool succeeded on retry: tool={} attempt={}", tool, attempt + 1);
          }
          audit.toolCall(caller, tool, arguments, "OK", null, elapsedMs(started));
          // Auto-snapshot entity-list read tools for BusinessState referential binding.
          Object snapshotPayload =
              result instanceof Map ? result : Json.read(Json.write(result), Map.class);
          maybeSnapshot(caller, tool, snapshotPayload);
          return CallToolResult.builder().addTextContent(Json.write(result)).build();
        } catch (RuntimeException e) {
          last = e;
          // Read-only: decide whether this error is worth retrying.
          if (!write && isRetryable(e) && attempt < MAX_READ_RETRIES) {
            long sleep = retryBackoff(attempt);
            log.warn(
                "Read tool transient failure, retrying: tool={} attempt={} sleepMs={} reason={}",
                tool,
                attempt + 1,
                sleep,
                rootCauseName(e));
            try {
              Thread.sleep(sleep);
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
            }
            continue;
          }
          // Not retryable (or write tool): fall through to handler below.
          break;
        }
      }
      // Exhausted retries or non-retryable: handle the final exception.
      throw last;
    } catch (ToolError e) {
      observation.lowCardinalityKeyValue("outcome", e.code());
      audit.toolCall(caller, tool, arguments, e.code(), e.getMessage(), elapsedMs(started));
      return error(e.code(), e.getMessage());
    } catch (BankApiException e) {
      ToolError mapped = fromBank(e);
      observation.lowCardinalityKeyValue("outcome", mapped.code());
      audit.toolCall(caller, tool, arguments, mapped.code(), e.getMessage(), elapsedMs(started));
      return error(mapped.code(), mapped.getMessage());
    } catch (RuntimeException e) {
      log.error(
          "Tool failed{}: tool={}", attempt > 0 ? " after " + attempt + " retries" : "", tool, e);
      observation.lowCardinalityKeyValue("outcome", "INTERNAL_ERROR");
      observation.error(e);
      audit.toolCall(caller, tool, arguments, "INTERNAL_ERROR", null, elapsedMs(started));
      return error(
          "INTERNAL_ERROR", "The bank service could not complete this request. Try again later.");
    }
  }

  /** Only thrown for the retryable class of transient failures we choose to tolerate. */
  static boolean isRetryable(RuntimeException e) {
    Throwable cause = e;
    while (cause != null) {
      if (cause instanceof SocketTimeoutException) return true;
      if (cause instanceof ConnectException) return true;
      if (cause instanceof UnknownHostException) return true;
      if (cause instanceof java.net.NoRouteToHostException) return true;
      if (cause instanceof BankApiException b) {
        return b.status() >= 500; // 5xx server errors
      }
      cause = cause.getCause();
    }
    return false;
  }

  static long retryBackoff(int attempt) {
    // attempt 0 → 200ms, attempt 1 → 400ms, capped at 2s, with ±20% jitter.
    long base = Math.min(RETRY_BASE_MS * (1L << attempt), 2000L);
    double jitterFactor = 1.0 + (Math.random() * 2 - 1) * RETRY_JITTER;
    return Math.max(50L, (long) (base * jitterFactor));
  }

  private static String rootCauseName(RuntimeException e) {
    Throwable c = e;
    while (c.getCause() != null) c = c.getCause();
    return c.getClass().getSimpleName();
  }

  private static ToolError fromBank(BankApiException e) {
    if (e.isNotFound()) {
      return new ToolError("NOT_FOUND", "Nothing with that ID belongs to this customer.");
    }
    if (e.isClientError()) {
      return new ToolError(e.code() == null ? "BANK_REJECTED" : e.code(), e.getMessage());
    }
    return new ToolError("BANK_UNAVAILABLE", "The bank is not responding. Try again later.");
  }

  private static CallToolResult error(String code, String message) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("error", code);
    body.put("message", message);
    return CallToolResult.builder().isError(true).addTextContent(Json.write(body)).build();
  }

  private static long elapsedMs(long startedNanos) {
    return (System.nanoTime() - startedNanos) / 1_000_000;
  }

  /**
   * After a successful entity-list read, persist an ordered snapshot so that later a referent
   * ("first payee") can be bound to the exact entity the customer was shown. Safe to call on
   * non-list tools — they are filtered out by name. Never throws; snapshot failures are logged but
   * never block the tool result.
   */
  @SuppressWarnings("unchecked")
  private void maybeSnapshot(CallerIdentity caller, String tool, Object result) {
    log.info(
        "[SNAPSHOT-TRY] tool={} inSnapshotList={} isMap={}",
        tool,
        SNAPSHOT_TOOLS.contains(tool),
        result instanceof Map);
    if (!SNAPSHOT_TOOLS.contains(tool) || !(result instanceof Map)) return;
    try {
      Map<String, Object> map = (Map<String, Object>) result;
      List<?> items = (List<?>) map.get("items");
      if (items == null || items.isEmpty()) return;

      String entityKey =
          tool.replace("list_", "")
              .replace("s", ""); // payees → payee, accounts→account, cards→card
      // Normalize: list_payees → payee, list_accounts → account, list_cards → card
      entityKey =
          switch (tool) {
            case "list_payees" -> "payee";
            case "list_accounts" -> "account";
            case "list_cards" -> "card";
            default -> tool;
          };

      List<UUID> ids = new ArrayList<>();
      List<String> names = new ArrayList<>();
      for (Object item : items) {
        if (!(item instanceof Map)) continue;
        Map<String, Object> itemMap = (Map<String, Object>) item;
        Object idObj = itemMap.get("id");
        if (idObj == null) continue;
        ids.add(UUID.fromString(idObj.toString()));
        // Try to extract a display name for correlation:
        // payees have untrusted_text.name, accounts have type, cards have last4+network
        String displayName =
            switch (entityKey) {
              case "payee" -> {
                Object ut = itemMap.get("untrusted_text");
                if (ut instanceof Map) {
                  Object name = ((Map<String, Object>) ut).get("name");
                  if (name != null) yield name.toString();
                }
                yield itemMap.get("maskedAccount") != null
                    ? itemMap.get("maskedAccount").toString()
                    : "";
              }
              case "account" -> {
                String type =
                    itemMap.get("type") != null ? itemMap.get("type").toString() : "Account";
                String cur =
                    itemMap.get("currency") != null ? itemMap.get("currency").toString() : "";
                yield type + (cur.isEmpty() ? "" : " " + cur);
              }
              case "card" -> {
                String last4 = itemMap.get("last4") != null ? "****" + itemMap.get("last4") : "";
                String net =
                    itemMap.get("network") != null ? itemMap.get("network").toString() : "";
                yield last4 + " " + net;
              }
              default -> "";
            };
        names.add(displayName);
      }
      businessRepo.insertSnapshot(
          caller.customerId(),
          caller.sessionId(),
          tool,
          map,
          entityKey,
          ids.toArray(new UUID[0]),
          names.toArray(new String[0]),
          Instant.now());
      log.debug("Snapshot stored: tool={} entityKey={} count={}", tool, entityKey, ids.size());
    } catch (Exception e) {
      log.warn("Snapshot failed silently for tool={}: {}", tool, e.getMessage());
    }
  }
}
