const pg = require('pg');
const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
async function main() {
  await c.connect();
  // 看最近的 pending_action
  const r = await c.query(`SELECT id, status, tool_name, customer_id, amount, summary, created_at, session_id FROM pending_action ORDER BY created_at DESC LIMIT 10`);
  console.log('Latest pending_action rows:');
  r.rows.forEach(row => {
    console.log(`  ${row.created_at} | ${row.status.padEnd(12)} | ${row.tool_name.padEnd(20)} | amount=${row.amount} | session=${row.session_id?.substring(0,8) || 'null'} | summary=${(row.summary||'').substring(0,60)}`);
  });
  await c.end();
}
main();
