const pg = require('pg');
async function main() {
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c.connect();
  // Check if customer_utterance table exists
  const r1 = await c.query("SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY tablename");
  console.log('Tables in safeledger_mcp:');
  r1.rows.forEach(r => console.log('  ' + r.tablename));
  await c.end();
}
main();
