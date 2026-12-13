const HDR = { 'Content-Type': 'application/json', 'X-Requested-With': 'SafeLedger' };
(async () => {
  const s = await fetch('http://localhost:8080/api/session', { method:'POST', headers:HDR, body:JSON.stringify({customerId:'11111111-1111-4111-8111-000000000001'}) });
  let cookie = s.headers.get('set-cookie').split(';')[0];
  
  // Test M01 from scratch: fully specified
  let r = await fetch('http://localhost:8080/api/chat', { method:'POST', headers:{...HDR, Cookie:cookie}, body:JSON.stringify({message:'转 3000 给第一个收款人，从储蓄账户'}) });
  let d = await r.json();
  console.log('M01 result:', 'PENDING=' + d.pendingActions?.length, 'reply=' + d.reply?.substring(0, 100));
  
  // Now test DB state
  const pg = require('pg');
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c.connect();
  const snaps = await c.query('SELECT session_id, tool_name, entity_key, entity_ids, entity_names FROM tool_snapshot WHERE session_id LIKE $1 ORDER BY created_at DESC LIMIT 3', ['%web-%']);
  console.log('\nRecent snapshots:');
  snaps.rows.forEach(r => console.log(' ', r.session_id, r.tool_name, 'ids=' + r.entity_ids, 'names=' + r.entity_names));
  await c.end();
})();
