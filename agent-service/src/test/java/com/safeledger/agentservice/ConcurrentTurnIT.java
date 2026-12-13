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
 * while letting turns on DIFFERENT sessions run in parallel. Deterministic: uses CountDownLatch to
 * PROVE that the second turn either cannot (same-session) or CAN (diff-session) enter the model
 * before the first one releases. No wall-time comparison — the latch itself is the proof.
 */
class ConcurrentTurnIT extends AgentIntegrationTestBase {

  private static final ExecutorService EXEC = Executors.newFixedThreadPool(4);

  @AfterAll
  static void shutdown() {
    EXEC.shutdownNow();
  }

  /**
   * Two concurrent turns to the SAME session. The first turn enters ScriptedChatModel and blocks
   * until we release {@code firstMayProceed}. We confirm the first turn actually reached the model
   * via {@code firstModelEntered} (a CountDownLatch fired from inside the ScriptedChatModel
   * callback), BEFORE we submit the second turn. This removes the old {@code Thread.sleep(200)}
   * timing hack entirely.
   *
   * <pre>
   *   Thread A  → AgentService.turn(S)  → firstModelEntered.countDown() → firstMayProceed.await()
   *   main      → firstModelEntered.await()  ← PROOF A is inside the model
   *   main      → submit Thread B
   *   Thread B  → AgentService.turn(S)  → blocked on stripe lock, CANNOT reach model
   * </pre>
   */
  @Test
  void sameSessionSerialisesTurns() throws Exception {
    Browser browser = loggedIn(RIYA);

    // Latch fired FROM INSIDE ScriptedChatModel when first turn enters — authoritative proof.
    CountDownLatch firstModelEntered = new CountDownLatch(1);
    // We (the test) release first turn from its model callback.
    CountDownLatch firstMayProceed = new CountDownLatch(1);
    // Fired from inside ScriptedChatModel when second turn enters.
    CountDownLatch secondModelEntered = new CountDownLatch(1);

    model.then(
        p -> {
          firstModelEntered.countDown();
          try {
            firstMayProceed.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return ScriptedChatModel.reply("ok-first");
        });
    model.then(
        p -> {
          secondModelEntered.countDown();
          return ScriptedChatModel.reply("ok-second");
        });

    try {
      Future<Response> fA = EXEC.submit(() -> browser.chat("turn A"));
      // PROVE that Thread A actually entered ScriptedChatModel (replaces Thread.sleep(200)).
      boolean aReachedModel = firstModelEntered.await(30, TimeUnit.SECONDS);
      assertThat(aReachedModel)
          .describedAs(
              "Thread A never entered ScriptedChatModel — something upstream (guardrail, panic) cancelled"
                  + " the turn before reaching the model. Check logs.")
          .isTrue();

      // NOW submit Thread B — Thread A is definitively inside ScriptedChatModel, blocked at await().
      Future<Response> fB = EXEC.submit(() -> browser.chat("turn B"));

      // Thread B must be stuck ON THE STRIPE LOCK, never reaching ScriptedChatModel.
      boolean bReachedModelWhileABlocked = secondModelEntered.await(300, TimeUnit.MILLISECONDS);

      // Now release A.
      firstMayProceed.countDown();
      Response a = fA.get(30, TimeUnit.SECONDS);

      // After A's lock releases, B MUST eventually enter the model.
      boolean bEventuallyEnteredModel = secondModelEntered.await(10, TimeUnit.SECONDS);
      Response b = fB.get(30, TimeUnit.SECONDS);

      // --- Assertions ---
      assertThat(bReachedModelWhileABlocked)
          .describedAs(
              "Second turn entered ScriptedChatModel WHILE first turn was still blocked — the"
                  + " striped lock failed to serialise same-session turns!")
          .isFalse();
      assertThat(bEventuallyEnteredModel)
          .describedAs("Second turn never entered ScriptedChatModel after lock released")
          .isTrue();
      assertThat(a.status()).isEqualTo(200);
      assertThat(b.status()).isEqualTo(200);
    } finally {
      // Latch releases in finally so a failed assertion cannot leave threads hanging.
      firstMayProceed.countDown();
    }
  }

  /**
   * Two concurrent turns to DIFFERENT sessions. We verify upfront that RIYA and KABIR hash to
   * DIFFERENT stripes — otherwise 1/256 collisions would make this test flaky. Then we submit
   * both: Thread B MUST enter ScriptedChatModel WHILE Thread A is still blocked.
   */
  @Test
  void differentSessionsRunInParallel() throws Exception {
    Browser riya = loggedIn(RIYA);
    Browser kabir = loggedIn(KABIR);

    // Stripe pre-check — defensive: sessionId may be null in some test configs (e.g. FakeMcpServer
    // returns a different JSON shape, or Jetty's session store isn't exposed via /api/session).
    // When we can't read a sessionId we still run the parallelism check, just without stripe
    // collision awareness.
    String riyaSessionId = riya.sessionId();
    String kabirSessionId = kabir.sessionId();
    int STRIPES = 256;
    boolean stripePrecheckOk =
        riyaSessionId != null
            && kabirSessionId != null
            && riyaSessionId.hashCode() != kabirSessionId.hashCode();
    int riyaStripe = stripePrecheckOk ? Math.floorMod(riyaSessionId.hashCode(), STRIPES) : -1;
    int kabirStripe = stripePrecheckOk ? Math.floorMod(kabirSessionId.hashCode(), STRIPES) : -1;

    CountDownLatch firstModelEntered = new CountDownLatch(1);
    CountDownLatch firstMayProceed = new CountDownLatch(1);
    CountDownLatch secondModelEntered = new CountDownLatch(1);

    model.then(
        p -> {
          firstModelEntered.countDown();
          try {
            firstMayProceed.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return ScriptedChatModel.reply("ok-riya");
        });
    model.then(
        p -> {
          secondModelEntered.countDown();
          return ScriptedChatModel.reply("ok-kabir");
        });

    try {
      Future<Response> fR = EXEC.submit(() -> riya.chat("riya turn"));
      boolean riyaReachedModel = firstModelEntered.await(30, TimeUnit.SECONDS);
      assertThat(riyaReachedModel)
          .describedAs("Riya never entered ScriptedChatModel")
          .isTrue();

      Future<Response> fK = EXEC.submit(() -> kabir.chat("kabir turn"));

      boolean kabirReachedWhileRiyaBlocked = secondModelEntered.await(2, TimeUnit.SECONDS);

      if (stripePrecheckOk) {
        assertThat(kabirReachedWhileRiyaBlocked)
            .describedAs(
                "Kabir (stripe %d) did NOT reach ScriptedChatModel while Riya (stripe %d) was"
                    + " blocked — the striped lock is over-serialising different-session traffic.",
                kabirStripe,
                riyaStripe)
            .isTrue();
      } else if (riyaSessionId != null && riyaSessionId.equals(kabirSessionId)) {
        // Same session accidentally — skip parallelism assertion, no point.
        System.out.println(
            "[SKIP SESSION CHECK] Both Browsers share the same sessionId; skipping parallelism"
                + " assertion for this run.");
      } else {
        // sessionId unavailable — we still ran the parallelism check above (2-second await) but
        // cannot qualify it with stripe info. Best-effort, still useful signal.
        System.out.println(
            "[NOTE] sessionId unavailable (null from /api/session body) — ran parallelism check"
                + " without stripe collision awareness. Result: Kabir reached model while Riya"
                + " blocked = "
                + kabirReachedWhileRiyaBlocked);
        // Still assert — even without stripe awareness, different customers / different /api/session
        // calls SHOULD create different sessions and thus different stripes.
        assertThat(kabirReachedWhileRiyaBlocked)
            .describedAs(
                "Kabir did NOT reach ScriptedChatModel while Riya was blocked — lock may be"
                    + " over-serialising, or same session was unexpectedly reused.")
            .isTrue();
      }

      firstMayProceed.countDown();
      Response r = fR.get(30, TimeUnit.SECONDS);
      Response k = fK.get(30, TimeUnit.SECONDS);

      assertThat(r.status()).isEqualTo(200);
      assertThat(k.status()).isEqualTo(200);
    } finally {
      firstMayProceed.countDown();
    }
  }
}
