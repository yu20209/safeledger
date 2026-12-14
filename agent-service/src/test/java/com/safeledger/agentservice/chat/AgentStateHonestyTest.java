package com.safeledger.agentservice.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A reply must never describe a state the backend has not reached. These tests pin the two helpers
 * that enforce it: how a BusinessState is classified, and how a reply that claims completion is
 * detected.
 */
class AgentStateHonestyTest {

  @Test
  void waitingForConfirmationIsNotExecution() {
    String completion =
        AgentService.classifyBusinessStateCompletion(
            Map.of("intent", "TRANSFER", "status", "WAITING_CONFIRM", "pendingActionId", "abc"));

    assertThat(completion).isEqualTo("TASK_AWAITING_CONFIRMATION");
    assertThat(completion).isNotEqualTo("TASK_EXECUTED");
  }

  @Test
  void everyTerminalAndInFlightStateKeepsItsOwnBucket() {
    assertThat(state("EXECUTED")).isEqualTo("TASK_EXECUTED");
    assertThat(state("FAILED")).isEqualTo("TASK_FAILED");
    assertThat(state("UNKNOWN")).isEqualTo("TASK_UNKNOWN_RESULT");
    assertThat(state("REVIEW_REQUIRED")).isEqualTo("TASK_REVIEW_REQUIRED");
    assertThat(state("CANCELLED")).isEqualTo("TASK_CLOSED");
    assertThat(state("SUPERSEDED")).isEqualTo("TASK_CLOSED");
    assertThat(state("CONFIRMING")).isEqualTo("TASK_EXECUTING");
    assertThat(state("PARAMS_READY")).isEqualTo("TASK_PARAMS_READY");
  }

  @Test
  void aReplyThatClaimsTheMoneyMovedIsRecognised() {
    assertThat(AgentService.claimsCompletion("Done — I have transferred 500 to Alice.")).isTrue();
    assertThat(AgentService.claimsCompletion("转账成功，已从储蓄账户转出。")).isTrue();
    assertThat(AgentService.claimsCompletion("The payment succeeded.")).isTrue();
  }

  @Test
  void aReplyThatOnlyDescribesTheWaitingStateIsNotTreatedAsDone() {
    assertThat(
            AgentService.claimsCompletion(
                "I have created the transfer request. Nothing has left your account yet — press"
                    + " Confirm to send it."))
        .isFalse();
    assertThat(AgentService.claimsCompletion("Result unknown, please check your transactions."))
        .isFalse();
  }

  private static String state(String status) {
    return AgentService.classifyBusinessStateCompletion(
        Map.of("intent", "TRANSFER", "status", status));
  }
}
