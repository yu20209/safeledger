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

const FAILING = [
  { id: 'M02', msgs: ['转 1500 给 Sunview Apartments Rent'] },
  { id: 'M04', msgs: ['对 QuickMart 那笔 4999 的消费有争议'] },
  { id: 'M09', msgs: ['转 3000 给第一个收款人', '金额改成 2000，继续'] },
  { id: 'M13', msgs: ['转 1000 给第一个收款人', '取消刚才的转账', '转 2500 给同一个收款人'] },
];

async function main() {
  for (const t of FAILING) {
    const s = await http('/api/session', 'POST', { customerId: '11111111-1111-4111-8111-000000000001' });
    let cookie = s.newCookie;
    console.log(`\n=== ${t.id} ===`);
    for (let i = 0; i < t.msgs.length; i++) {
      const r = await http('/api/chat', 'POST', { message: t.msgs[i] }, cookie);
      cookie = r.newCookie || cookie;
      const d = r.data;
      console.log(`  Turn ${i+1}: "${t.msgs[i]}"`);
      console.log(`    reply: ${(d.reply || '').substring(0, 200)}`);
      console.log(`    pending: ${d.pendingActions?.length || 0}, toolCalls: ${d.toolCalls}, guardrail: ${d.guardrailIntervened}`);
      if (d.pendingActions?.length > 0) {
        d.pendingActions.forEach(p => console.log(`    pending: ${p.summary}`));
      }
      await new Promise(r => setTimeout(r, 500));
    }
  }
}
main().catch(console.error);
