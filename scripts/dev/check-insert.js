const pg = require('pg');
async function main() {
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'safeledger', password:'safeledger' });
  try {
    await c.connect();
    await c.query("INSERT INTO customer_utterance (customer_id, session_id, text) VALUES ('11111111-1111-4111-8111-000000000001', 'test-session', '测试')");
    console.log('INSERT OK');
  } catch(e) {
    console.error('INSERT FAILED:', e.message);
  }
  await c.end();
}
main();
