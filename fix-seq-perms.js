const pg = require('pg');
async function main() {
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c.connect();
  await c.query("GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public TO safeledger");
  await c.query("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON SEQUENCES TO safeledger");
  console.log('Sequence permissions fixed');
  await c.end();
}
main();
