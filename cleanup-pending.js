const pg = require('pg');
const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
async function main() {
  await c.connect();
  // 看表结构
  const cols = await c.query(`SELECT column_name, data_type FROM information_schema.columns WHERE table_name='pending_action'`);
  console.log('Columns:', cols.rows.map(x=>`${x.column_name}:${x.data_type}`));
  // 现有状态分布
  const dist = await c.query(`SELECT status, count(*) FROM pending_action GROUP BY status`);
  console.log('Before:', dist.rows);
  // 清所有 PENDING（测试污染）
  const r = await c.query(`UPDATE pending_action SET status='CANCELLED', updated_at=NOW() WHERE status='PENDING'`);
  console.log(`Cancelled ${r.rowCount} PENDING rows`);
  const after = await c.query(`SELECT status, count(*) FROM pending_action GROUP BY status`);
  console.log('After:', after.rows);
  await c.end();
}
main();
