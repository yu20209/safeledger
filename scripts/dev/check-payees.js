const pg = require('pg');
async function main() {
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_bank', user:'postgres', password:'safeledger' });
  await c.connect();
  const r = await c.query("SELECT column_name, data_type FROM information_schema.columns WHERE table_name='payee' ORDER BY ordinal_position");
  console.log('payee columns:');
  r.rows.forEach(row => console.log(`  ${row.column_name}: ${row.data_type}`));
  
  const r2 = await c.query("SELECT id, name FROM payee WHERE customer_id = '11111111-1111-4111-8111-000000000001'");
  console.log('\nPayees:');
  r2.rows.forEach((p,i) => console.log(`  [${i}] ${p.id.substring(0,8)}... "${p.name}"`));
  await c.end();
}
main();
