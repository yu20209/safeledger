const pg = require('pg');
async function main() {
  const c = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await c.connect();
  
  // Check current perms on business_state
  const perms = await c.query(`SELECT grantee, privilege_type FROM information_schema.role_table_grants 
    WHERE table_name IN ('business_state', 'tool_snapshot') ORDER BY table_name, grantee`);
  console.log('Current grants:');
  perms.rows.forEach(r => console.log(' ', JSON.stringify(r)));
  
  // Ensure safeledger has full perms on new tables
  await c.query('GRANT ALL PRIVILEGES ON TABLE business_state TO safeledger');
  await c.query('GRANT ALL PRIVILEGES ON TABLE tool_snapshot TO safeledger');
  await c.query('GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public TO safeledger');
  await c.query('ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO safeledger');
  await c.query('ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON SEQUENCES TO safeledger');
  
  console.log('Grants applied.');
  
  await c.end();
}
main();
