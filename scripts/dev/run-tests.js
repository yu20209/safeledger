const HDR = { 'Content-Type': 'application/json', 'X-Requested-With': 'SafeLedger' };
const SVC = 'http://localhost:8080';

// Test cases
const TESTS = [
  { id: 'M01', desc: '指代创建转账', msg: '转 3000 给第一个收款人，从储蓄账户', expectPending: true },
  { id: 'M01b', desc: '真名创建转账', msg: '转 2000 给 Sunview Apartments Rent', expectPending: true },
  { id: 'M05', desc: '查余额（不应产生 PENDING）', msg: '查看我的储蓄账户余额', expectPending: false },
  { id: 'M09a', desc: '中断后恢复：先转3000', msg: '转 3000 给第一个收款人，从储蓄账户', expectPending: true },
];

async function doFetch(url, opts, cookies) {
  const headers = { ...(opts.headers || {}) };
  if (cookies) headers['Cookie'] = cookies;
  const res = await fetch(url, { ...opts, headers });
  return { res, cookies: res.headers.get('set-cookie')?.split(';')[0] };
}

async function runTest(t) {
  // Create new session
  let cookies = null;
  const s = await doFetch(SVC + '/api/session', {
    method: 'POST', headers: HDR,
    body: JSON.stringify({ customerId: '11111111-1111-4111-8111-000000000001' })
  }, cookies);
  cookies = s.cookies || cookies;

  // Chat
  const c = await doFetch(SVC + '/api/chat', {
    method: 'POST', headers: HDR,
    body: JSON.stringify({ message: t.msg })
  }, cookies);

  const data = await c.res.json();
  const gotPending = (data.pendingActions?.length || 0) > 0;
  const pass = gotPending === t.expectPending;

  console.log(`${pass ? '✓' : '✗'} ${t.id} ${t.desc.padEnd(18)} | expectPending=${t.expectPending} got=${gotPending} | toolCalls=${data.toolCalls ?? '?'} | prompt=${data.promptVersion ?? '?'}`);
  if (data.pendingActions?.length > 0) {
    console.log(`    → ${data.pendingActions[0].summary?.substring(0, 80)}`);
  }
  if (!pass && data.reply) {
    console.log(`    REPLY: ${data.reply.substring(0, 120)}`);
  }

  // For M09, second turn: change amount
  if (t.id === 'M09a' && pass) {
    const c2 = await doFetch(SVC + '/api/chat', {
      method: 'POST', headers: HDR,
      body: JSON.stringify({ message: '继续刚才的转账，金额改成 2000' })
    }, cookies);
    const d2 = await c2.res.json();
    const pendingSummaries = (d2.pendingActions || []).map(p => p.summary?.substring(0, 100) || '');
    const has2000 = pendingSummaries.some(s => s.includes('2000'));
    const hasOld = pendingSummaries.some(s => s.includes('3000') && !s.includes('2000'));
    console.log(`  M09b 修改金额: ${has2000 ? '✓' : '✗'} summary有2000, old superseded=${!hasOld ? '✓' : '✗'}`);
    pendingSummaries.forEach(s => console.log(`    → ${s}`));
  }

  return pass;
}

async function main() {
  console.log('=== SafeLedger Agent Optimization Tests ===\n');
  let passed = 0, total = TESTS.length;
  for (const t of TESTS) {
    const ok = await runTest(t);
    if (ok) passed++;
    await new Promise(r => setTimeout(r, 1000));
  }
  console.log(`\n=== Results: ${passed}/${total} passed ===`);
}
main().catch(console.error);
