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

async function main() {
  const sess = await http('/api/session', 'POST', { customerId: '11111111-1111-4111-8111-000000000001' });
  let cookie = sess.newCookie;
  const sessionId = cookie.replace('SAFELEDGER_SESSION=', '');
  console.log('Session ID:', sessionId);
  
  const r1 = await http('/api/chat', 'POST', { message: '列出我的所有收款人' }, cookie);
  console.log('list_payees status:', r1.status);
  
  const pg = require('pg');
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c.connect();
  
  const snaps = await c.query('SELECT * FROM tool_snapshot ORDER BY created_at DESC LIMIT 5');
  console.log('\nAll snapshots:');
  snaps.rows.forEach(r => console.log(' ', r.session_id, r.tool_name, r.entity_key, 'n=' + r.n));
  
  // Wait a second and check
  await new Promise(r => setTimeout(r, 1000));
  const pa = await c.query('SELECT session_id, tool_name, status FROM pending_action ORDER BY created_at DESC LIMIT 3');
  console.log('\nRecent pending_action:');
  pa.rows.forEach(r => console.log(' ', JSON.stringify(r)));
  
  await c.end();
}
main();
