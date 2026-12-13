// End-to-end: ReferentResolver → WriteTools → ToolSnapshot → BusinessState binding test
const HDR = { 'Content-Type': 'application/json', 'X-Requested-With': 'SafeLedger' };
const pg = require('pg');

async function db(sql, ...params) {
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c.connect();
  const r = await c.query(sql, params);
  await c.end();
  return r.rows;
}

async function http(method, path, body, cookie) {
  const headers = { ...HDR };
  if (cookie) headers['Cookie'] = cookie;
  const res = await fetch('http://localhost:8080' + path, { method, headers, body: body ? JSON.stringify(body) : undefined });
  const data = await res.json().catch(() => ({ error: 'parse_failed' }));
  const newCookie = res.headers.get('set-cookie')?.split(';')[0];
  return { status: res.status, data, newCookie };
}

async function main() {
  console.log('\n========== BS-E2E: Trusted Entity Binding ==========\n');

  // Cleanup stale data
  await db("DELETE FROM pending_action WHERE status IN ('PENDING','EXPIRED','SUPERSEDED')");
  await db("DELETE FROM customer_utterance WHERE customer_id = '11111111-1111-4111-8111-000000000001'");
  await db("DELETE FROM business_state");
  await db("DELETE FROM tool_snapshot WHERE session_id LIKE 'web-%'");
  console.log('[cleanup] stale data cleared');

  // Fresh session
  const s = await http('POST', '/api/session', { customerId: '11111111-1111-4111-8111-000000000001' });
  let cookie = s.newCookie;
  console.log(`[1] session cookie: ${cookie.substring(0, 30)}...`);

  // Turn 1: referential transfer
  let r = await http('POST', '/api/chat', { message: '转 3000 给第一个收款人，从储蓄账户' }, cookie);
  cookie = r.newCookie || cookie;
  console.log(`[2] list_payees → request_transfer: PENDING=${r.data.pendingActions?.length ?? 0}`);
  console.log(`    reply: ${(r.data.reply || '').substring(0, 100)}`);

  // Verify PENDING was created with Sunview
  const [pa] = await db("SELECT tool_name, status, summary FROM pending_action ORDER BY created_at DESC LIMIT 1");
  console.log(`[3] PENDING in DB: tool=${pa.tool_name} status=${pa.status}`);
  console.log(`    summary: ${pa.summary?.substring(0, 80)}`);

  // Verify tool_snapshot was auto-stored
  const snaps = await db("SELECT tool_name, entity_key, entity_ids, entity_names FROM tool_snapshot WHERE session_id LIKE 'web-%' ORDER BY created_at DESC LIMIT 3");
  console.log(`[4] tool_snapshot rows: ${snaps.length}`);
  snaps.forEach(r => console.log(`    ${r.tool_name}: ${r.entity_key} entity_ids=${r.entity_ids}`));

  // Verify BusinessState was auto-upserted
  const bss = await db("SELECT intent, payee_index, payee_snapshot_id, amount, status, version FROM business_state LIMIT 1");
  console.log(`[5] business_state: ${JSON.stringify(bss[0])}`);

  // Verify referent was recorded in business_state
  if (bss[0]?.payee_index === 0) {
    console.log(`    ✓ payee_index=0 ("第一个" resolved correctly)`);
  } else {
    console.log(`    ✗ payee_index=${bss[0]?.payee_index} — expected 0`);
  }

  // Verify audit trail
  const aud = await db("SELECT event_type, detail FROM audit_event WHERE event_type='REFERENT_MISMATCH' ORDER BY created_at DESC LIMIT 1");
  if (aud.length > 0) {
    console.log(`[6] ⚠ REFERENT_MISMATCH audit row found: ${aud[0].detail}`);
  } else {
    console.log(`[6] ✓ No REFERENT_MISMATCH audit (correct — binding succeeded)`);
  }

  console.log('\n========== DONE ==========\n');
}

main().catch(e => console.error(e));
