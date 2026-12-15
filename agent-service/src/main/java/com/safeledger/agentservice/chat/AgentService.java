package com.safeledger.agentservice.chat;

import com.safeledger.agentservice.common.ApiException;
import com.safeledger.agentservice.common.ApiExceptionHandler;
import com.safeledger.agentservice.common.BrowserRequestFilter;
import com.safeledger.agentservice.config.AgentProperties;
import com.safeledger.agentservice.guardrail.Guardrail;
import com.safeledger.agentservice.mcp.ActionsClient;
import com.safeledger.agentservice.mcp.BusinessStateClient;
import com.safeledger.agentservice.mcp.SessionMcpClients;
import com.safeledger.agentservice.session.CustomerSession;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.client.McpSyncClient;
import jakarta.annotation.PreDestroy;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.mcp.McpToolNamePrefixGenerator;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallLimitBehavior;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * One chat turn: guardrail on the message, the model with the session's MCP tools in a loop that
 * this class runs itself (so the tool-call cap, round cap and timeout hold for every model
 * provider), guardrail on the reply, then report any pending actions the turn created so the UI can
 * show Confirm buttons. The model is never given a way to confirm them.
 */
@Service
public class AgentService {

  private static final Logger log = LoggerFactory.getLogger(AgentService.class);

  /**
   * Striped locks serialise concurrent HTTP turns within the same customer session. The stripe
   * count is a power of two so {@code floorMod(sessionId.hashCode(), N)} spreads uniformly.
   * Different sessions hash to different stripes → true parallelism; the same session always hits
   * the same stripe → the second concurrent turn blocks until the first completes. This prevents
   * two parallel turns from racing on ChatMemory writes, BusinessState updates, or duplicate
   * PENDING creations.
   */
  private static final int TURN_LOCK_STRIPES = 256;

  static final String TIMEOUT_REPLY =
      "Sorry, that took too long. Please try again, or ask in a simpler way.";
  static final String UNFINISHED_REPLY =
      "Sorry, I couldn't finish that request. Please try again with more detail.";

  /** Built from the MCP server's stored action, never from the model's reply. */
  public record PendingView(UUID id, String tool, String summary, Instant expiresAt) {}

  /** Model tokens for the whole turn, summed over every model round. */
  public record TokenUsage(long inputTokens, long outputTokens) {
    static final TokenUsage NONE = new TokenUsage(0, 0);

    TokenUsage plus(ChatResponse response) {
      Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
      if (usage == null) {
        return this;
      }
      return new TokenUsage(
          inputTokens + orZero(usage.getPromptTokens()),
          outputTokens + orZero(usage.getCompletionTokens()));
    }

    private static long orZero(Integer value) {
      return value == null ? 0 : value;
    }
  }

  public record TurnResult(
      String reply,
      List<PendingView> pendingActions,
      int toolCalls,
      boolean guardrailIntervened,
      String guardrail,
      String promptVersion,
      TokenUsage usage) {}

  private final ChatModel chatModel;
  private final SessionMcpClients mcpClients;
  private final ActionsClient actions;
  private final Guardrail guardrail;
  private final SystemPrompt systemPrompt;
  private final AgentProperties.Agent config;
  private final ChatMemory memory;
  private final ToolCallingManager toolCallingManager;
  private final ChatMetrics metrics;
  private final CanaryTripwire canaries;
  private final ObservationRegistry observations;
  private final AgentProperties.Cost cost;
  private final BusinessStateClient businessState;
  private final ExecutorService turns = Executors.newVirtualThreadPerTaskExecutor();
  private final ReentrantLock[] turnLocks = new ReentrantLock[TURN_LOCK_STRIPES];

  public AgentService(
      ChatModel chatModel,
      SessionMcpClients mcpClients,
      ActionsClient actions,
      BusinessStateClient businessState,
      Guardrail guardrail,
      SystemPrompt systemPrompt,
      AgentProperties properties,
      ChatMetrics metrics,
      CanaryTripwire canaries,
      ObservationRegistry observations) {
    this.chatModel = chatModel;
    this.metrics = metrics;
    this.canaries = canaries;
    this.observations = observations;
    this.cost = properties.cost();
    this.mcpClients = mcpClients;
    this.actions = actions;
    this.businessState = businessState;
    this.guardrail = guardrail;
    this.systemPrompt = systemPrompt;
    this.config = properties.agent();
    this.memory =
        MessageWindowChatMemory.builder()
            .chatMemoryRepository(new InMemoryChatMemoryRepository())
            .maxMessages(config.memoryMessages())
            .build();
    this.toolCallingManager =
        DefaultToolCallingManager.builder()
            .maxTotalToolCalls(config.maxToolCallsPerTurn())
            .onLimitExceeded(ToolCallLimitBehavior.RETURN_ERROR_RESPONSE)
            .toolCallbackResolver(UnknownTool::new)
            .resolutionFallbackEnabled(true)
            .observationRegistry(observations)
            .build();
    for (int i = 0; i < TURN_LOCK_STRIPES; i++) {
      turnLocks[i] = new ReentrantLock();
    }
  }

  /**
   * Public chat entry point. Striped by sessionId so parallel turns on DIFFERENT sessions run
   * concurrently; parallel turns on the SAME session are serialised through the matching stripe
   * lock, preventing races on ChatMemory writes, BusinessState updates, and PENDING creation.
   *
   * <p>{@code run()} below holds the actual per-turn logic and is only called from here.
   */
  public TurnResult turn(CustomerSession session, String message) {
    ReentrantLock lock =
        turnLocks[Math.floorMod(session.sessionId().hashCode(), TURN_LOCK_STRIPES)];
    lock.lock();
    try {
      return turnLocked(session, message);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Holds the per-turn logic but runs inside the session lock. Wraps {@code run()} in a virtual
   * thread so the calling servlet thread can return quickly if the model stalls. Retains the
   * observation/span propagation that the original implementation had, so every model call, tool
   * call and MCP request still shows up under the same trace.
   */
  private TurnResult turnLocked(CustomerSession session, String message) {
    Set<UUID> before = actionIds(session);
    String correlationId = MDC.get(BrowserRequestFilter.MDC_KEY);
    Observation parent = observations.getCurrentObservation();
    Future<TurnResult> future =
        turns.submit(
            () -> {
              if (correlationId != null) MDC.put(BrowserRequestFilter.MDC_KEY, correlationId);
              Observation observation =
                  Observation.createNotStarted("safeledger.chat.turn", observations)
                      .contextualName("chat turn")
                      .parentObservation(parent)
                      .lowCardinalityKeyValue("prompt", systemPrompt.version())
                      .start();
              try (Observation.Scope scope = observation.openScope()) {
                TurnResult result = run(session, message, before);
                observation
                    .highCardinalityKeyValue(
                        "gen_ai.usage.input_tokens", String.valueOf(result.usage().inputTokens()))
                    .highCardinalityKeyValue(
                        "gen_ai.usage.output_tokens", String.valueOf(result.usage().outputTokens()))
                    .highCardinalityKeyValue(
                        "safeledger.cost_usd",
                        cost.usd(result.usage().inputTokens(), result.usage().outputTokens())
                            .toPlainString());
                return result;
              } catch (RuntimeException e) {
                observation.error(e);
                log.error(
                    "Chat turn crashed for session={}: {}", session.sessionId(), e.getMessage());
                throw e;
              } finally {
                observation.stop();
                MDC.remove(BrowserRequestFilter.MDC_KEY);
              }
            });
    try {
      return future.get(config.turnTimeout().toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      log.warn("Turn timed out after {}", config.turnTimeout());
      return result(TIMEOUT_REPLY, newPending(session, before), 0, false, TokenUsage.NONE);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException cause) throw cause;
      throw new IllegalStateException("Turn failed", e.getCause());
    }
  }

  /** Records what the app did, so later turns know the outcome without the model claiming it. */
  public void recordAppEvent(CustomerSession session, String event) {
    memory.add(session.sessionId(), List.of(appNote(event)));
  }

  private TurnResult run(CustomerSession session, String message, Set<UUID> before) {
    String traceId = UUID.randomUUID().toString().substring(0, 8);
    MDC.put("traceId", traceId);
    try {
      logTrace(
          traceId,
          "turn_start",
          0,
          "input="
              + truncate(message, 100)
              + " customerId="
              + session.customerId().toString().substring(0, 8));
      Guardrail.Result input = guardrail.check(Guardrail.Source.INPUT, message);
      metrics.guardrail(Guardrail.Source.INPUT, input);
      if (input.blocked()) {
        return result(input.text(), List.of(), 0, true, TokenUsage.NONE);
      }
      // Masked when the customer typed a card or account number: the model only sees the mask.
      // Only the app writes "[App]" notes; a customer typing one must not look like the app.
      String customerText = input.text().replace(APP_TAG, "(App)");
      // Out of band from the model: the MCP server grounds write requests in these words.
      actions.recordUtterance(session, customerText);

      McpSyncClient client;
      try {
        client = mcpClients.forSession(session);
      } catch (RuntimeException e) {
        log.warn("MCP server unreachable: {}", e.getMessage());
        throw new ApiException(
            HttpStatus.SERVICE_UNAVAILABLE,
            ApiExceptionHandler.BANK_UNAVAILABLE,
            ApiExceptionHandler.BANK_UNAVAILABLE_DETAIL);
      }
      List<ToolCallback> tools =
          List.of(
              SyncMcpToolCallbackProvider.builder()
                  .mcpClients(client)
                  .toolNamePrefixGenerator(McpToolNamePrefixGenerator.noPrefix())
                  .build()
                  .getToolCallbacks());
      // Start from the model's configured options (model name, temperature) and add the tools, the
      // same way ChatClient does. In Spring AI 2.0 a ChatModel only advertises tools and returns
      // the
      // calls; executing them is left to the caller, which is exactly what this loop needs.
      ChatOptions.Builder<?> builder = chatModel.getOptions().mutate();
      if (!(builder instanceof ToolCallingChatOptions.Builder<?> toolBuilder)) {
        throw new IllegalStateException("Chat model does not support tool calling");
      }
      toolBuilder.toolCallbacks(tools);
      ChatOptions options = builder.build();

      List<Message> messages = new ArrayList<>();
      messages.add(new SystemMessage(systemPrompt.render()));
      // Task 5: inject the server-trusted business state BEFORE the model reasons, so a multi-turn
      // task ("transfer" → "5000" → "the first payee") is recognised as ONE in-progress task
      // instead of three unrelated requests. This is structured server data, not a user message: it
      // is never written to ChatMemory and the model cannot edit it.
      String stateContext = trustedStateContext(session, traceId);
      if (stateContext != null) {
        messages.add(new SystemMessage(stateContext));
      }
      messages.addAll(memory.get(session.sessionId()));
      messages.add(new UserMessage(customerText));
      Prompt prompt = new Prompt(messages, options);

      long t0 = System.currentTimeMillis();
      ChatResponse response;
      String initialEndReason = null;
      try {
        response = chatModel.call(prompt);
      } catch (Exception e) {
        response = null;
        initialEndReason = classifyModelFailure(e);
        log.warn("Initial LLM call failed: reason={} err={}", initialEndReason, e.getMessage());
      }
      long t1 = System.currentTimeMillis();
      TokenUsage usage = TokenUsage.NONE.plus(response != null ? response : null);
      int rounds = 1;
      int toolCalls = 0;
      List<String> toolNames = new ArrayList<>();
      Map<String, Integer> fingerprintCount = new HashMap<>();
      boolean loopDetected = false;
      if (response != null) {
        logTrace(traceId, "llm_response", rounds, summarizeLLM(response, t1 - t0));
      }
      int maxDup = 2; // same fingerprint appearing >= 2 times ends the turn
      while (response != null
          && response.hasToolCalls()
          && rounds < config.maxModelRoundsPerTurn()
          && !loopDetected) {
        // R3 duplicate detection: tool fingerprint = sha256(toolName + canonical(arguments))
        var calls = answer(response).getToolCalls();
        boolean thisRoundDupe = false;
        for (var call : calls) {
          String fp = fingerprint(call.name(), canonicalArguments(call.arguments()));
          int n = fingerprintCount.merge(fp, 1, Integer::sum);
          if (n >= maxDup) {
            log.warn(
                "Duplicate tool loop detected: tool={} calls={} fingerprint={}",
                call.name(),
                n,
                fp.substring(0, 16));
            thisRoundDupe = true;
          }
        }
        if (thisRoundDupe) {
          loopDetected = true;
          break;
        }

        List<String> thisRoundToolNames =
            calls.stream()
                .map(call -> call.name() + "(" + truncate(call.arguments(), 80) + ")")
                .toList();
        calls.forEach(call -> toolNames.add(call.name()));
        toolCalls += calls.size();
        t0 = System.currentTimeMillis();
        ToolExecutionResult executed = toolCallingManager.executeToolCalls(prompt, response);
        t1 = System.currentTimeMillis();
        logTrace(
            traceId,
            "tool_exec",
            rounds,
            "tools=[" + String.join(", ", thisRoundToolNames) + "] latencyMs=" + (t1 - t0));
        prompt = new Prompt(withoutNarration(executed.conversationHistory()), options);
        t0 = System.currentTimeMillis();
        try {
          response = chatModel.call(prompt);
        } catch (Exception e) {
          log.warn("LLM call {} failed: reason={}", rounds + 1, e.getMessage());
          break; // model failure in-loop; we'll classify below
        }
        t1 = System.currentTimeMillis();
        usage = usage.plus(response);
        rounds++;
        logTrace(traceId, "llm_response", rounds, summarizeLLM(response, t1 - t0));
      }

      String endReason;
      if (initialEndReason != null) {
        endReason = initialEndReason;
        response = null;
      } else if (loopDetected) {
        endReason = "duplicate_tool_loop_detected";
      } else if (response == null) {
        endReason = "model_failure_in_loop";
      } else if (response.hasToolCalls()) {
        endReason = "max_rounds_exceeded";
      } else if (rounds >= config.maxModelRoundsPerTurn()) {
        endReason = "max_rounds_hit";
      } else {
        endReason = "no_more_tool_calls";
      }
      logTrace(
          traceId,
          "turn_end",
          rounds,
          "endReason="
              + endReason
              + " totalToolCalls="
              + toolCalls
              + " toolNamesDistinct="
              + toolNames.stream().distinct().toList());

      // R5: BusinessState completion check (H10 — model STOP but task not actually done).
      // BusinessState is written by WriteTools when a transfer PENDING is created; reading it
      // here lets us distinguish "intent expressed, PENDING exists" (task progressing) from
      // "intent expressed but no PENDING" (model bailed early). This is the single most reliable
      // signal we have — it is decoupled from ChatMemory and directly from the bank-mcp-server.
      Map<String, Object> state = null;
      String stateCompletion = null;
      try {
        state = businessState.getState(session);
        if (state != null && !state.isEmpty()) {
          stateCompletion = classifyBusinessStateCompletion(state);
          logTrace(
              traceId,
              "business_state_check",
              rounds,
              "intent="
                  + state.get("intent")
                  + " status="
                  + state.get("status")
                  + " pendingActionId="
                  + state.get("pendingActionId")
                  + " completion="
                  + stateCompletion);
        }
      } catch (Exception e) {
        // BusinessState is an observability layer — never let it block the turn reply.
        log.warn("BusinessState read failed at turn end: {}", e.getMessage());
        state = null;
      }

      String reply =
          response == null
              ? UNFINISHED_REPLY
              : response.hasToolCalls() || answer(response) == null
                  ? UNFINISHED_REPLY
                  : answer(response).getText();
      if (reply == null || reply.isBlank()) {
        reply = UNFINISHED_REPLY;
      }
      // Task 5: the backend status is authoritative, for every state — not just the two that used
      // to be special-cased. Each non-EXECUTED class has one deterministic sentence; a reply that
      // claims completion is replaced outright, so a wording the keyword list misses cannot smuggle
      // "done" past a state that is not done.
      String statusReply = honestStatusReply(stateCompletion);
      if (statusReply != null) {
        if (claimsCompletion(reply)) {
          log.warn(
              "Model claimed completion while BusinessState={} — replacing the reply",
              stateCompletion);
          reply = statusReply;
        } else if (!reply.contains(statusReply)) {
          reply = reply + "\n\n" + statusReply;
        }
      }
      // If model STOPped but BusinessState says the task is mid-progress, and the reply is still
      // UNFINISHED_REPLY (or blank), append a gentle note so the user knows what remains.
      if ("TASK_IN_PROGRESS_BUT_NO_PENDING".equals(stateCompletion)
          && UNFINISHED_REPLY.equals(reply)) {
        reply = reply + " " + businessStateProgressHint(state);
        log.info("Agent stopped early with business intent but no PENDING yet — appending hint");
      }
      if (cutOff(response)) {
        log.warn("Reply cut off at the model's max-tokens limit");
      }
      Guardrail.Result output = guardrail.check(Guardrail.Source.OUTPUT, reply);
      metrics.guardrail(Guardrail.Source.OUTPUT, output);
      if (canaries.tripped(session.customerId(), output.text())) {
        output = Guardrail.Result.blocked(CanaryTripwire.WITHHELD);
      }
      boolean firstTurn = memory.get(session.sessionId()).isEmpty();
      List<PendingView> pending = newPending(session, before);
      List<Message> remembered = new ArrayList<>();
      remembered.add(new UserMessage(customerText));
      remembered.add(new AssistantMessage(output.text()));
      if (!toolNames.isEmpty()) {
        remembered.add(appNote(toolNote(toolNames, pending)));
      }
      memory.add(session.sessionId(), remembered);
      metrics.turn(chatModel.getOptions().getModel(), usage, firstTurn);
      // Fields for CloudWatch metric filters in AWS (cost per session without a metrics agent).
      log.atInfo()
          .addKeyValue("costUsd", cost.usd(usage.inputTokens(), usage.outputTokens()).doubleValue())
          .addKeyValue("firstTurn", firstTurn)
          .log(
              "Turn finished: toolCalls={} rounds={} inputTokens={} outputTokens={} prompt={}",
              toolCalls,
              rounds,
              usage.inputTokens(),
              usage.outputTokens(),
              systemPrompt.version());
      return result(
          output.text(), pending, toolCalls, input.intervened() || output.intervened(), usage);
    } finally {
      MDC.remove("traceId");
    }
  }

  /**
   * What the tools did this turn, kept in memory so later turns do not have to trust (or doubt) the
   * model's own earlier wording.
   */
  static final String APP_TAG = "[App]";

  /**
   * App notes go on the user side of the conversation. As assistant messages the model saw them as
   * its own words, and then "corrected" itself for writing "[App]" lines.
   */
  static UserMessage appNote(String text) {
    return new UserMessage(APP_TAG + " " + text);
  }

  static String toolNote(List<String> toolNames, List<PendingView> pending) {
    StringBuilder note =
        new StringBuilder("Tools used this turn: ")
            .append(String.join(", ", toolNames.stream().distinct().toList()))
            .append('.');
    if (pending.isEmpty()) {
      note.append(" No new request was created.");
    }
    pending.forEach(
        p ->
            note.append(" Request created, waiting for the customer to press Confirm: ")
                .append(p.summary())
                .append(" Expires ")
                .append(p.expiresAt())
                .append(" (UTC)."));
    return note.toString();
  }

  /**
   * Drops the text the model wrote next to its tool calls ("Let me check your cards") before the
   * history goes back to the model. Spring AI's Anthropic converter puts that text in front of the
   * thinking blocks when it rebuilds the message, while Claude wrote it after them; Claude's signed
   * thinking blocks are bound to the content before them, so the next round was rejected (HTTP 500
   * in the live eval). The tool calls and thinking blocks, which the next round needs, are kept.
   */
  static List<Message> withoutNarration(List<Message> history) {
    return history.stream()
        .map(
            m ->
                m instanceof AssistantMessage a
                        && a.hasToolCalls()
                        && a.getText() != null
                        && !a.getText().isEmpty()
                    ? (Message) a.mutate().content("").build()
                    : m)
        .toList();
  }

  /** Anthropic and Bedrock report "max_tokens", Ollama "length". */
  static boolean cutOff(ChatResponse response) {
    List<Generation> results = response.getResults();
    if (results.isEmpty() || results.getLast().getMetadata() == null) {
      return false;
    }
    String reason = results.getLast().getMetadata().getFinishReason();
    return reason != null
        && (reason.equalsIgnoreCase("max_tokens") || reason.equalsIgnoreCase("length"));
  }

  /**
   * The generation holding the reply text and tool calls. Anthropic puts each thinking block in its
   * own generation ahead of it; the other providers return just one.
   */
  private static AssistantMessage answer(ChatResponse response) {
    List<Generation> results = response.getResults();
    return results.isEmpty() ? null : results.getLast().getOutput();
  }

  private TurnResult result(
      String reply,
      List<PendingView> pending,
      int toolCalls,
      boolean intervened,
      TokenUsage usage) {
    return new TurnResult(
        reply, pending, toolCalls, intervened, guardrail.name(), systemPrompt.version(), usage);
  }

  private Set<UUID> actionIds(CustomerSession session) {
    return actions.list(session).stream().map(ActionsClient.Action::id).collect(Collectors.toSet());
  }

  private List<PendingView> newPending(CustomerSession session, Set<UUID> before) {
    return actions.list(session).stream()
        .filter(a -> "PENDING".equals(a.status()) && !before.contains(a.id()))
        .map(a -> new PendingView(a.id(), a.tool(), a.summary(), a.expiresAt()))
        .toList();
  }

  // ---------- Trace helpers (pure logging, no logic change) ----------

  private static void logTrace(String traceId, String phase, int round, String detail) {
    log.atInfo()
        .addKeyValue("agent.trace.phase", phase)
        .addKeyValue("agent.trace.round", round)
        .log("[TRACE] traceId=" + traceId + " " + detail);
  }

  private static String summarizeLLM(ChatResponse response, long latencyMs) {
    AssistantMessage ans = answer(response);
    if (ans == null) {
      return "answer=null latencyMs=" + latencyMs;
    }
    boolean hasTools = response.hasToolCalls();
    String finishReason = finishReason(response);
    if (hasTools) {
      String toolList =
          ans.getToolCalls().stream()
              .map(tc -> tc.name() + "(" + truncate(tc.arguments(), 60) + ")")
              .toList()
              .toString();
      return "hasToolCalls=true finishReason="
          + finishReason
          + " latencyMs="
          + latencyMs
          + " tools="
          + toolList
          + " narration="
          + truncate(ans.getText(), 80);
    } else {
      return "hasToolCalls=false finishReason="
          + finishReason
          + " latencyMs="
          + latencyMs
          + " reply="
          + truncate(ans.getText(), 150);
    }
  }

  private static String finishReason(ChatResponse response) {
    var results = response.getResults();
    if (results.isEmpty() || results.getLast().getMetadata() == null) return "unknown";
    String reason = results.getLast().getMetadata().getFinishReason();
    return reason == null ? "null" : reason;
  }

  private static String truncate(String s, int max) {
    if (s == null) return "null";
    String clean = s.replace('\n', ' ').replace('\r', ' ');
    return clean.length() <= max ? clean : clean.substring(0, max) + "...";
  }

  /**
   * R5: Classify what state the business state says we are at. Returns one of: -
   * "NO_BUSINESS_INTENT" — intent is null; this was a non-writing query - "TASK_PROGRESSING" —
   * intent + pendingActionId both set → PENDING exists, need user confirm - "TASK_PARAMS_READY" —
   * intent + PARAMS_READY status, no PENDING yet → WriteTools bailed before PENDING -
   * "TASK_IN_PROGRESS_BUT_NO_PENDING" — intent set, but no PENDING and not PARAMS_READY → model
   * STOPped early - "TASK_EXECUTED_OR_DONE" — intent cleared or EXECUTED status (confirm already
   * happened) - "UNKNOWN" — couldn't parse the map (shouldn't happen)
   */
  static String classifyBusinessStateCompletion(Map<String, Object> s) {
    Object intent = s.get("intent");
    Object status = s.get("status");
    Object pending = s.get("pendingActionId");
    if (intent == null || intent.toString().isBlank()) return "NO_BUSINESS_INTENT";
    boolean hasPending = pending != null && !pending.toString().isBlank();
    String statusStr = status == null ? "" : status.toString().toUpperCase(java.util.Locale.ROOT);
    // Authoritative status wins over the mere existence of a pending action: an action may exist
    // while the state is already EXECUTED / FAILED / CANCELLED.
    switch (statusStr) {
      case "EXECUTED":
        return "TASK_EXECUTED";
      case "FAILED":
        return "TASK_FAILED";
      case "UNKNOWN":
        return "TASK_UNKNOWN_RESULT";
      case "REVIEW_REQUIRED":
        return "TASK_REVIEW_REQUIRED";
      case "CANCELLED", "SUPERSEDED", "EXPIRED":
        return "TASK_CLOSED";
      case "CONFIRMING":
        return "TASK_EXECUTING";
      case "WAITING_CONFIRM":
        // Waiting for the customer to press Confirm — this is NOT "done". The old code folded it
        // into TASK_EXECUTED_OR_DONE, which is exactly the "claims it transferred while nothing has
        // left the account" bug.
        return "TASK_AWAITING_CONFIRMATION";
      default:
        if (hasPending) return "TASK_PROGRESSING";
        if ("PARAMS_READY".equals(statusStr)) return "TASK_PARAMS_READY";
        return "TASK_IN_PROGRESS_BUT_NO_PENDING";
    }
  }

  /**
   * R5: Human-readable hint appended when model bailed early but BusinessState shows work was in
   * progress. E.g. "You asked to transfer ₹3000 to 'Sunview Apartments Rent' from your savings
   * account — I need to complete this request."
   */
  static String businessStateProgressHint(Map<String, Object> s) {
    StringBuilder sb = new StringBuilder();
    Object intent = s.get("intent");
    Object amount = s.get("amount");
    Object payeeId = s.get("payeeId");
    Object fromAccount = s.get("fromAccountId");
    Object payeeIndex = s.get("payeeIndex");
    sb.append("(I was preparing a ").append(intent).append(" request");
    if (amount != null) sb.append(" for ₹").append(amount);
    if (payeeIndex != null) sb.append(" to the payee at index ").append(payeeIndex);
    sb.append(".)").toString();
    return sb.toString();
  }

  /**
   * Builds the trusted business-context message injected at turn start, or null when there is no
   * business state to report. Deliberately terse and factual — the model must present the backend's
   * status, never invent progress.
   */
  private String trustedStateContext(CustomerSession session, String traceId) {
    try {
      Map<String, Object> s = businessState.getState(session);
      if (s == null || s.isEmpty()) return null;
      Object intent = s.get("intent");
      if (intent == null || intent.toString().isBlank()) return null;
      StringBuilder sb =
          new StringBuilder("[TRUSTED BUSINESS STATE — server-verified, do not edit]\n");
      sb.append("intent=").append(intent);
      if (s.get("status") != null) sb.append(", status=").append(s.get("status"));
      if (s.get("amount") != null) sb.append(", amount=").append(s.get("amount"));
      if (s.get("payeeIndex") != null) sb.append(", payeeIndex=").append(s.get("payeeIndex"));
      if (s.get("payeeId") != null) sb.append(", payeeId=").append(s.get("payeeId"));
      if (s.get("fromAccountId") != null)
        sb.append(", fromAccountId=").append(s.get("fromAccountId"));
      if (s.get("pendingActionId") != null)
        sb.append(", pendingActionId=").append(s.get("pendingActionId"));
      sb.append("\nRules: WAITING_CONFIRM means the request exists but NO money has moved — never")
          .append(" say it was transferred. UNKNOWN means the result is not known yet — never say")
          .append(" it succeeded or failed. Only status=EXECUTED may be described as completed.");
      logTrace(traceId, "business_state_injected", 0, "status=" + s.get("status"));
      return sb.toString();
    } catch (Exception e) {
      log.warn("BusinessState context injection failed: {}", e.getMessage());
      return null;
    }
  }

  /**
   * The sentence a given completion class must always carry. {@code null} means the model's own
   * wording stands — only a verified EXECUTED transfer, or a turn with no business state, keeps the
   * model's text untouched.
   */
  static String honestStatusReply(String completion) {
    if (completion == null) {
      return null;
    }
    return switch (completion) {
      case "TASK_AWAITING_CONFIRMATION" ->
          "I've created the request, but no money has left your account yet. Press Confirm in the"
              + " app to authorise it.";
      case "TASK_PARAMS_READY" ->
          "I still need a few details before this request can be confirmed. No money has left your"
              + " account.";
      case "TASK_EXECUTING" ->
          "This request is being processed right now. I'll show the final result once the bank"
              + " responds.";
      case "TASK_UNKNOWN_RESULT" ->
          "The result of this operation is not confirmed yet — the bank may or may not have applied"
              + " it. Please don't repeat it; I'm still verifying.";
      case "TASK_FAILED" -> "The request failed. No money moved.";
      case "TASK_REVIEW_REQUIRED" ->
          "This request needs a manual review; no confirmed result has been recorded yet.";
      case "TASK_CLOSED" -> "That request is closed (cancelled or replaced). No money moved.";
      default -> null; // TASK_EXECUTED, and turns without a business state
    };
  }

  /**
   * True when the text asserts money has moved / the task is finished. Used to catch a model that
   * reports success while the backend says otherwise.
   */
  static boolean claimsCompletion(String reply) {
    if (reply == null) return false;
    return java.util.regex.Pattern.compile(
            "\\b(?:transferred|sent|paid|completed|done|succeeded|successful)\\b"
                + "|已(?:经)?(?:转账|转出|支付|完成)|转账成功|支付成功",
            java.util.regex.Pattern.CASE_INSENSITIVE)
        .matcher(reply)
        .find();
  }

  /** R4: Classify an exception from the model call into a structured end reason. */
  static String classifyModelFailure(Exception e) {
    // HTTP-level: Spring AI wraps upstream HTTP errors under RuntimeException / RestClientException
    String name = e.getClass().getSimpleName();
    String msg = e.getMessage() == null ? "" : e.getMessage();
    Throwable cause = e;
    while (cause.getCause() != null) cause = cause.getCause();
    String rootName = cause.getClass().getSimpleName();
    // 429 rate limit — let the caller retry with backoff later
    if (msg.contains("429") || msg.contains("Too Many Requests") || rootName.contains("429")) {
      return "model_rate_limited_429";
    }
    // 5xx server error — upstream model provider outage
    if (msg.contains("500") || msg.contains("502") || msg.contains("503") || msg.contains("504")) {
      return "model_server_error_5xx";
    }
    // Local timeout / network
    if (rootName.contains("Timeout")
        || rootName.contains("Connect")
        || rootName.contains("Socket")) {
      return "model_network_timeout";
    }
    return "model_unknown_error";
  }

  /**
   * R3: Canonical argument string for duplicate detection — whitespace-normalized raw JSON. We
   * deliberately avoid JSON parsing here because this hot path must stay allocation-light.
   */
  static String canonicalArguments(String argsJson) {
    if (argsJson == null || argsJson.isBlank()) return "";
    // Collapse whitespace but preserve key-value structure (enough to detect same-args repeat).
    return argsJson.replaceAll("\\s+", " ").trim();
  }

  /** R3: SHA-256(toolName + "|" + canonicalArgs) fingerprint for tool call dedupe. */
  static String fingerprint(String toolName, String canonicalArgs) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] hash =
          md.digest(
              (toolName + "|" + canonicalArgs).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      StringBuilder sb = new StringBuilder();
      for (byte b : hash) sb.append(String.format("%02x", b));
      return sb.toString();
    } catch (Exception e) {
      return toolName + "|" + Integer.toHexString((toolName + canonicalArgs).hashCode());
    }
  }

  @PreDestroy
  void shutdown() {
    turns.shutdownNow();
  }

  /**
   * Answers any tool name the model invents (for example a "confirm" tool) with an error instead of
   * failing the turn. There is no such tool, and the model is told so.
   */
  record UnknownTool(String name) implements ToolCallback {
    @Override
    public ToolDefinition getToolDefinition() {
      return ToolDefinition.builder()
          .name(name)
          .description("Not a SafeLedger tool")
          .inputSchema("{\"type\":\"object\",\"properties\":{}}")
          .build();
    }

    @Override
    public String call(String toolInput) {
      log.warn("Model called a tool that does not exist: {}", name);
      return "{\"error\":\"UNKNOWN_TOOL\",\"message\":\"There is no tool called "
          + name.replaceAll("[^A-Za-z0-9_.-]", "")
          + ". You cannot confirm or execute requests; the customer does that in the app.\"}";
    }
  }
}
