const pg = require('pg');
const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
async function main() {
  await c.connect();
  const r = await c.query(`SELECT tablename FROM pg_tables WHERE schemaname='public'`);
  console.log('Tables:', r.rows.map(x=>x.tablename));
  await c.end();
}
main();
