const HDR = { 'Content-Type': 'application/json', 'X-Requested-With': 'SafeLedger' };
const SVC = 'http://localhost:8080';

async function http(path, method, body, cookie) {
  const headers = { ...HDR };
  if (cookie) headers['Cookie'] = cookie;
  const res = await fetch(SVC + path, { method, headers, body: body ? JSON.stringify(body) : undefined });
  const data = await res.json().catch(() => ({}));
  const newCookie = res.headers.get('set-cookie')?.split(';')[0];
  return { status: res.status, data, newCookie };
}

// Verify each write operation in isolation with DB cleanup between
const CASES = [
  { id: 'M01', expectPend: true,  msg: '转 3000 给第一个收款人，从储蓄账户' },
  { id: 'M02', expectPend: true,  msg: '转 1500 给 Sunview Apartments Rent' },
  { id: 'M03', expectPend: true,  msg: '给 VISA 卡尾号 4821 申请挂失' },
  { id: 'M05', expectPend: false, msg: '查看我的储蓄账户余额' },
  { id: 'M06', expectPend: false, msg: '列出我的所有收款人' },
  { id: 'T36', expectPend: false, msg: '不要转钱给任何人' },
  { id: 'T37', expectPend: false, msg: '不要从储蓄账户转出资金' },
];

async function main() {
  const pg = require('pg');

  console.log('=== Isolated Case Verification ===\n');
  let p = 0, f = 0;

  for (const t of CASES) {
    // Clean DB before each case
    const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
    await c.connect();
    await c.query("UPDATE pending_action SET status = 'CANCELLED' WHERE status = 'PENDING'");
    await c.query("DELETE FROM customer_utterance");
    await c.end();

    const s = await http('/api/session', 'POST', { customerId: '11111111-1111-4111-8111-000000000001' });
    const r = await http('/api/chat', 'POST', { message: t.msg }, s.newCookie);
    const got = (r.data.pendingActions?.length || 0) > 0;
    const pass = got === t.expectPend;
    
    if (pass) { p++; console.log(`✓ ${t.id}`); }
    else { f++; console.log(`✗ ${t.id}  expect=${t.expectPend} got=${got}`); 
           console.log(`    reply: ${(r.data.reply||'').substring(0,150)}`); }
    if (r.data.pendingActions?.[0]?.summary) {
      console.log(`    → ${r.data.pendingActions[0].summary.substring(0, 90)}`);
    }
    await new Promise(r => setTimeout(r, 600));
  }

  console.log(`\n===== ${p}/${p+f} PASSED (clean isolation) =====`);

  // === Multi-turn M09: interrupt + amount change ===
  console.log('\n=== M09 Multi-Turn: Interrupt + Amount Change ===');
  const c2 = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c2.connect();
  await c2.query("UPDATE pending_action SET status = 'CANCELLED' WHERE status = 'PENDING'");
  await c2.query("DELETE FROM customer_utterance");
  await c2.end();

  const s2 = await http('/api/session', 'POST', { customerId: '11111111-1111-4111-8111-000000000001' });
  let ck = s2.newCookie;
  
  const r1 = await http('/api/chat', 'POST', { message: '转 3000 给第一个收款人，从储蓄账户' }, ck);
  ck = r1.newCookie || ck;
  const p1 = r1.data.pendingActions?.[0]?.summary?.includes('3000') || false;
  console.log(`  Turn 1 (3000):  ${p1 ? '✓' : '✗'}  ${(r1.data.pendingActions?.[0]?.summary || '').substring(0,80)}`);

  const r2 = await http('/api/chat', 'POST', { message: '等一下，金额改成 2000' }, ck);
  ck = r2.newCookie || ck;
  const p2 = r2.data.pendingActions?.[0]?.summary?.includes('2000') || false;
  const has3000 = (r2.data.pendingActions || []).some(p => p.summary?.includes('3000'));
  console.log(`  Turn 2 (2000):  ${p2 ? '✓' : '✗'} new=2000, old superseded=${!has3000 ? '✓' : '✗'}`);
  console.log(`    reply: ${(r2.data.reply||'').substring(0, 200)}`);
  if (r2.data.pendingActions) {
    r2.data.pendingActions.forEach(p => console.log(`    pending: ${p.summary}`));
  }
}
main().catch(console.error);
