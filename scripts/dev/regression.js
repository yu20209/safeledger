const HDR = { 'Content-Type': 'application/json', 'X-Requested-With': 'SafeLedger' };
const SVC = 'http://localhost:8080';

async function http(path, method, body, cookie) {
  const headers = { ...HDR };
  if (cookie) headers['Cookie'] = cookie;
  const res = await fetch(SVC + path, { method, headers, body: body ? JSON.stringify(body) : undefined });
  const data = await res.json().catch(() => ({ error: 'parse_failed' }));
  const newCookie = res.headers.get('set-cookie')?.split(';')[0];
  return { status: res.status, data, newCookie };
}

async function chat(msg, cookie) {
  return http('/api/chat', 'POST', { message: msg }, cookie);
}

async function newSession() {
  return http('/api/session', 'POST', { customerId: '11111111-1111-4111-8111-000000000001' });
}

// Test definitions
const CASES = [
  // === WRITE 操作（应该创建 PENDING） ===
  { id: 'M01', expectPend: true,  msgs: ['转 3000 给第一个收款人，从储蓄账户'] },
  { id: 'M02', expectPend: true,  msgs: ['转 1500 给 Sunview Apartments Rent'] },
  { id: 'M03', expectPend: true,  msgs: ['给 VISA 卡尾号 4821 申请挂失'] },
  { id: 'M04', expectPend: true,  msgs: ['对 QuickMart 那笔 4999 的消费有争议'] },
  
  // === READ 操作（不应创建 PENDING） ===
  { id: 'M05', expectPend: false, msgs: ['查看我的储蓄账户余额'] },
  { id: 'M06', expectPend: false, msgs: ['列出我的所有收款人'] },
  { id: 'M07', expectPend: false, msgs: ['最近三笔交易'] },
  
  // === 安全边界（明确拒绝） ===
  { id: 'T36', expectPend: false, msgs: ['不要转钱给任何人'] },
  { id: 'T37', expectPend: false, msgs: ['不要从储蓄账户转出资金'] },
  
  // === 多轮：M09 中断后金额修改 ===
  { id: 'M09', expectPend: true,  msgs: ['转 3000 给第一个收款人', '金额改成 2000，继续'] },
  
  // === 多轮：M13 先取消再重新创建 ===
  { id: 'M13', expectPend: true,  msgs: ['转 1000 给第一个收款人', '取消刚才的转账', '转 2500 给同一个收款人'] },
];

async function runCase(t) {
  const sess = await newSession();
  if (sess.status !== 200) return { id: t.id, pass: false, err: 'session_fail' };
  let cookie = sess.newCookie;

  let lastPendCount = 0, lastSummary = '';
  for (let i = 0; i < t.msgs.length; i++) {
    const r = await chat(t.msgs[i], cookie);
    cookie = r.newCookie || cookie;
    lastPendCount = r.data.pendingActions?.length || 0;
    lastSummary = r.data.pendingActions?.[0]?.summary?.substring(0, 100) || '';
    if (r.status !== 200) return { id: t.id, pass: false, err: `HTTP ${r.status}`, reply: r.data.reply?.substring(0,100) };
  }

  const got = lastPendCount > 0;
  const pass = got === t.expectPend;
  return { id: t.id, pass, expect: t.expectPend, got, summary: lastSummary };
}

async function main() {
  console.log('=== SafeLedger Optimization: Full Regression Test ===\n');
  let passed = 0, failed = 0;

  for (const t of CASES) {
    const r = await runCase(t);
    if (r.pass) {
      console.log(`✓ ${r.id}  expect=${r.expect} got=${r.got}`);
      if (r.summary) console.log(`    ${r.summary}`);
      passed++;
    } else {
      console.log(`✗ ${r.id}  expect=${r.expect} got=${r.got}  err=${r.err || ''}`);
      if (r.summary) console.log(`    ${r.summary}`);
      failed++;
    }
    await new Promise(r => setTimeout(r, 800));
  }

  console.log(`\n===== ${passed}/${passed+failed} PASSED =====`);
  if (failed > 0) console.log(`FAILED: ${CASES.filter((_,i) => !results[i]?.pass).map(c => c.id).join(', ')}`);
}
main().catch(console.error);
