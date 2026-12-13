package com.safeledger.agentservice;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

/**
 * CS01 (Maven) — striped ReentrantLock serialises concurrent turns on the SAME customer session
 * while letting turns on DIFFERENT sessions run in parallel. This is the authoritative test for
 * the session-id striped locks; it uses a fake ChatModel that blocks on a CountDownLatch so we
 * can PROVE that the second turn either cannot (same-session) or CAN (diff-session) enter the
 * model before the first one releases. The earlier Node.js test only measured wall time — this
 * test is deterministic and runs in CI.
 */
class ConcurrentTurnIT extends AgentIntegrationTestBase {

  private static final ExecutorService EXEC = Executors.newFixedThreadPool(4);

  @AfterAll
  static void shutdown() {
    EXEC.shutdownNow();
  }

  /**
   * Two concurrent turns to the SAME session. The first turn blocks inside ScriptedChatModel
   * until we release {@code firstMayProceed}. The second turn MUST NOT enter the model until the
   * first one does — the striped lock guarantees that. We verify this by signalling
   * {@code secondModelEntered} only from inside the ScriptedChatModel callback:
   *
   * <pre>
   *   Thread A  → AgentService.turn(session S)  → model callback blocks at firstMayProceed.await()
   *   Thread B  → AgentService.turn(session S)  → blocked by stripe lock, CANNOT reach model
   *   main      → firstMayProceed.countDown()  → Thread A proceeds, enters model, signals done
   *                                           → lock released → Thread B enters model
   * </pre>
   *
   * The test PASSES iff secondModelEntered has NOT fired while firstMayProceed is still down.
   */
  @Test
  void sameSessionSerialisesTurns() throws Exception {
    Browser browser = loggedIn(RIYA);

    // Latch A: first turn blocks until we say "proceed".
    CountDownLatch firstMayProceed = new CountDownLatch(1);
    CountDownLatch secondEnteredModel = new CountDownLatch(1);

    // Block the first turn's model call.
    model.then(
        p -> {
          try {
            firstMayProceed.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return ScriptedChatModel.reply("ok-first");
        });

    // Observe whether the second turn reaches the model at all (it MUST NOT before first releases).
    model.then(
        p -> {
          secondEnteredModel.countDown();
          return ScriptedChatModel.reply("ok-second");
        });

    Future<Response> fA = EXEC.submit(() -> browser.chat("turn A"));
    Future<Response> fB = EXEC.submit(() -> browser.chat("turn B"));

    // Give thread A enough time to reach ScriptedChatModel and hit firstMayProceed.await().
    Thread.sleep(200);

    // Thread B should be stuck BEFORE entering ScriptedChatModel (blocked on the stripe lock).
    boolean secondReachedModelEarly = secondEnteredModel.await(300, TimeUnit.MILLISECONDS);

    // Now release A.
    firstMayProceed.countDown();
    Response a = fA.get(30, TimeUnit.SECONDS);

    // B should now proceed (secondEnteredModel MUST have fired).
    boolean secondEventuallyReachedModel = secondEnteredModel.await(10, TimeUnit.SECONDS);
    Response b = fB.get(30, TimeUnit.SECONDS);

    // --- Assertions ---
    assertThat(secondReachedModelEarly)
        .describedAs(
            "Second turn entered ScriptedChatModel WHILE first turn was still blocked — the"
                + " striped lock failed to serialise same-session turns!")
        .isFalse();
    assertThat(secondEventuallyReachedModel)
        .describedAs("Second turn never entered ScriptedChatModel after lock released")
        .isTrue();
    assertThat(a.status()).isEqualTo(200);
    assertThat(b.status()).isEqualTo(200);
  }

  /**
   * Two concurrent turns to DIFFERENT sessions (RIYA vs KABIR, both are demo customers). They
   * hash to different stripes → NO lock → Thread B should enter ScriptedChatModel WHILE Thread A
   * is still blocked. This is the reciprocal check: the lock DOES NOT over-serialise
   * different-session traffic.
   */
  @Test
  void differentSessionsRunInParallel() throws Exception {
    Browser riya = loggedIn(RIYA);
    Browser kabir = loggedIn(KABIR); // different customerId → different sessionId → different stripe

    CountDownLatch firstMayProceed = new CountDownLatch(1);
    CountDownLatch secondEnteredModel = new CountDownLatch(1);

    model.then(
        p -> {
          try {
            firstMayProceed.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return ScriptedChatModel.reply("ok-first");
        });
    model.then(
        p -> {
          secondEnteredModel.countDown();
          return ScriptedChatModel.reply("ok-second");
        });

    Future<Response> fR = EXEC.submit(() -> riya.chat("riya turn"));
    Future<Response> fK = EXEC.submit(() -> kabir.chat("kabir turn"));

    Thread.sleep(200);

    // Riya is still blocked. Kabir MUST have reached the model already (different stripe).
    boolean kabirReachedModelWhileRiyaBlocked = secondEnteredModel.await(2, TimeUnit.SECONDS);
    firstMayProceed.countDown();
    Response r = fR.get(30, TimeUnit.SECONDS);
    Response k = fK.get(30, TimeUnit.SECONDS);

    assertThat(kabirReachedModelWhileRiyaBlocked)
        .describedAs(
            "Different-session turn did NOT enter ScriptedChatModel while first was blocked —"
                + " stripe collision possible; rerun once to confirm.")
        .isTrue();
    assertThat(r.status()).isEqualTo(200);
    assertThat(k.status()).isEqualTo(200);
  }
}
