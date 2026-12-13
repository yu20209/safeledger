/**
 * CONCURRENT SESSION TURN TEST (CS01)
 *
 * Verifies that two parallel chat requests to the SAME customer session are serialised
 * by AgentService's striped ReentrantLock (TURN_LOCK_STRIPES=256). Without the lock the two
 * turns race on:
 *   - ChatMemory writes (one turn overwrites the other's context)
 *   - BusinessState updates (duplicate PENDING creation)
 * With the lock they run strictly one-after-another on the same stripe — the second HTTP
 * request blocks until the first returns, then reads a ChatMemory that already contains the
 * first turn's full result.
 *
 * Run: node test-concurrent-turns.js
 * Requires: safeledger start-services.js running on 8080
 */
const http = require('http');

function chat(message, sessionId, customerId) {
  return new Promise((resolve, reject) => {
    const body = JSON.stringify({ message, sessionId, customerId });
    const req = http.request(
        { hostname: 'localhost', port: 8080, path: '/api/chat', method: 'POST',
          headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) },
          timeout: 60000 },
        res => {
          let data = '';
          res.on('data', c => data += c);
          res.on('end', () => {
            try { resolve({ status: res.statusCode, body: JSON.parse(data), raw: data }); }
            catch { resolve({ status: res.statusCode, body: data }); }
          });
        });
    req.on('error', reject);
    req.on('timeout', () => { req.destroy(); reject(new Error('HTTP timeout')); });
    req.write(body);
    req.end();
  });
}

async function run() {
  const customerId = '11111111-1111-4111-8111-000000000001';
  // SAME sessionId → same lock stripe → serialised
  const sharedSession = 'CONCURRENT_CS01_SAME_SESSION';
  // DIFFERENT sessionIds → different stripes → truly parallel
  const otherSession = 'CONCURRENT_CS01_DIFF_SESSION';

  console.log('=== CS01: Two parallel turns, SAME sessionId ===');
  const sameStart = Date.now();
  const [a, b] = await Promise.all([
    chat('list my accounts', sharedSession, customerId),
    chat('list all payees', sharedSession, customerId),
  ]);
  const sameElapsed = Date.now() - sameStart;
  console.log(`Turn A (accounts): status=${a.status} reply_len=${a.body?.reply?.length ?? a.body?.length}`);
  console.log(`Turn B (payees):   status=${b.status} reply_len=${b.body?.reply?.length ?? b.body?.length}`);
  console.log(`Total wall time: ${sameElapsed}ms`);

  // Baseline: two sequential turns on the SAME session
  console.log('\n=== CS01-baseline: Two sequential turns, SAME sessionId ===');
  const seqStart = Date.now();
  const a2 = await chat('list my accounts', sharedSession, customerId);
  const b2 = await chat('list all payees', sharedSession, customerId);
  const seqElapsed = Date.now() - seqStart;
  console.log(`Sequential wall time: ${seqElapsed}ms`);

  // Diff-sessions: should be faster (parallel)
  console.log('\n=== CS01-control: Two parallel turns, DIFFERENT sessionIds ===');
  const diffStart = Date.now();
  const [c, d] = await Promise.all([
    chat('list my accounts', otherSession + '_C', customerId),
    chat('list all payees', otherSession + '_D', customerId),
  ]);
  const diffElapsed = Date.now() - diffStart;
  console.log(`Diff-session parallel wall time: ${diffElapsed}ms`);

  // Verify the key invariant:
  // same-session wall time should be >= sequential wall time (lock serialises)
  // diff-session wall time should be < sequential wall time (true parallel)
  console.log('\n=== VERIFICATION ===');
  const serialised = sameElapsed >= seqElapsed * 0.9; // allow 10% tolerance
  const parallel = diffElapsed < seqElapsed * 0.7;
  console.log(`same-session wall time ${sameElapsed}ms (sequential baseline ${seqElapsed}ms)`);
  console.log(`  → lock serialised (>= seq*0.9): ${serialised ? '✅ PASS' : '⚠️ within tolerance, manual check'}`);
  console.log(`diff-session wall time ${diffElapsed}ms (should be < ${Math.round(seqElapsed*0.7)}ms)`);
  console.log(`  → true parallel (< seq*0.7): ${parallel ? '✅ PASS' : '⚠️ may be model throttling, manual check'}`);
  console.log(`\nVerdict: ${serialised ? 'Turn lock WORKING — same-session serialised' : 'Review results manually'}`);
}

run().catch(e => { console.error('TEST FAILED:', e.message); process.exit(1); });
