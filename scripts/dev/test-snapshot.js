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
  console.log('Session:', sess.status);
  
  // Read tool only
  const r1 = await http('/api/chat', 'POST', { message: '列出我的所有收款人' }, cookie);
  console.log('list_payees:', r1.status, r1.data.reply?.substring(0, 80));
  cookie = r1.newCookie || cookie;
  
  // Now check tool_snapshot
  const pg = require('pg');
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c.connect();
  const snaps = await c.query('SELECT tool_name, entity_key, array_length(entity_ids,1) as n FROM tool_snapshot WHERE session_id LIKE $1 ORDER BY created_at DESC LIMIT 5', ['%web-%']);
  console.log('\nRecent snapshots from web sessions:');
  snaps.rows.forEach(r => console.log(' ', JSON.stringify(r)));
  
  // Also check the session we just used
  const sess2 = await http('/api/session', 'POST', { customerId: '11111111-1111-4111-8111-000000000001' });
  console.log('\nNew session ID:', sess2.newCookie);
  
  await c.end();
}
main();
