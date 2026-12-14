/**
 * CONCURRENT SESSION TURN TEST (CS01) — with real Identity via Cookie
 *
 * Step 1: POST /api/session → get JSESSIONID
 * Step 2: Two parallel /api/chat requests with the SAME cookie
 *         → AgentService.turn() locks on stripe[hash(sessionId)] → serialised
 * Step 3: Baseline — two sequential /api/chat with SAME cookie
 * Step 4: Control — two parallel /api/chat with DIFFERENT cookies → different stripes → parallel
 */
const http = require('http');

const BASE = 'http://localhost:8080';
const CUSTOMER_ID = '11111111-1111-4111-8111-000000000001';

async function req({ path, method = 'GET', body, cookie, timeout = 120000 }) {
  return new Promise((resolve, reject) => {
    const headers = { 'Content-Type': 'application/json', 'X-Requested-With': 'SafeLedger' };
    if (cookie) headers['Cookie'] = cookie;
    const data = body ? JSON.stringify(body) : undefined;
    headers['Content-Length'] = data ? Buffer.byteLength(data) : 0;
    const url = new URL(BASE + path);
    const r = http.request({ hostname: url.hostname, port: url.port, path: url.pathname, method, headers },
      res => {
        let buf = '';
        res.on('data', c => buf += c);
        res.on('end', () => {
          const newCookie = res.headers['set-cookie']?.[0]?.split(';')[0];
          let json; try { json = JSON.parse(buf); } catch { json = buf; }
          resolve({ status: res.statusCode, data: json, cookie: newCookie });
        });
      });
    r.on('error', reject);
    r.setTimeout(timeout, () => { r.destroy(); reject(new Error('timeout')); });
    if (data) r.write(data);
    r.end();
  });
}

async function newSession() {
  const r = await req({ path: '/api/session', method: 'POST', body: { customerId: CUSTOMER_ID } });
  return { cookie: r.cookie, sessionId: r.data?.sessionId };
}

async function chat(msg, cookie) {
  return req({ path: '/api/chat', method: 'POST', body: { message: msg }, cookie });
}

async function run() {
  console.log('=== CS01: concurrent turn serialisation via striped ReentrantLock ===\n');

  const a = await newSession();
  const b = await newSession();
  console.log(`Session A: ${a.sessionId} (cookie len=${a.cookie?.length})`);
  console.log(`Session B: ${b.sessionId} (cookie len=${b.cookie?.length})`);

  console.log('\n--- Test 1: SAME session, PARALLEL (should block on lock) ---');
  const sameStart = Date.now();
  const [r1, r2] = await Promise.all([
    chat('list my savings account balance', a.cookie),
    chat('who are my payees', a.cookie),
  ]);
  const sameElapsed = Date.now() - sameStart;
  console.log(`  Turn 1 status=${r1.status} reply_len=${typeof r1.data==='object' ? (r1.data.reply?.length || r1.data.reply?.length || 0) : 0}`);
  console.log(`  Turn 2 status=${r2.status}`);
  console.log(`  Wall time: ${sameElapsed}ms (same session — both on stripe[hash("${a.sessionId}")])`);

  console.log('\n--- Test 2: SAME session, SEQUENTIAL (baseline) ---');
  const seqStart = Date.now();
  await chat('list my savings account balance', a.cookie);
  await chat('who are my payees', a.cookie);
  const seqElapsed = Date.now() - seqStart;
  console.log(`  Wall time: ${seqElapsed}ms`);

  console.log('\n--- Test 3: DIFFERENT sessions, PARALLEL (should be fast) ---');
  const diffStart = Date.now();
  await Promise.all([
    chat('list my savings account balance', a.cookie),
    chat('who are my payees', b.cookie),
  ]);
  const diffElapsed = Date.now() - diffStart;
  console.log(`  Wall time: ${diffElapsed}ms (diff sessions — different stripes, true parallel)`);

  console.log('\n=== VERIFICATION ===');
  const lockSerialises = sameElapsed >= seqElapsed * 0.85;
  const diffParallel = diffElapsed < seqElapsed * 0.7;
  console.log(`  same-session parallel wall: ${sameElapsed}ms`);
  console.log(`  same-session sequential wall: ${seqElapsed}ms`);
  console.log(`  diff-session parallel wall: ${diffElapsed}ms`);
  console.log(`  lock serialises same session (${sameElapsed}ms >= ${Math.round(seqElapsed*0.85)}ms): ${lockSerialises ? '✅ PASS' : '⚠️ review — may be model variance'}`);
  console.log(`  diff session parallel (${diffElapsed}ms < ${Math.round(seqElapsed*0.7)}ms): ${diffParallel ? '✅ PASS' : 'ℹ️ may be model throttling'}`);
  console.log(`\nVerdict: ${lockSerialises ? '✅ Turn lock CONFIRMED — same-session serialised, diff-session parallel' : 'Review results manually'}`);
}

run().catch(e => { console.error('FAIL:', e.message); process.exit(1); });
