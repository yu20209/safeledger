const pg = require('pg');
async function main() {
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c.connect();
  const r = await c.query("UPDATE pending_action SET status = 'CANCELLED' WHERE status = 'PENDING'");
  console.log(`Cancelled ${r.rowCount} stale PENDING actions`);
  const c2 = await c.query("DELETE FROM customer_utterance");
  console.log(`Cleaned ${c2.rowCount} old utterances`);
  await c.end();
}
main();
