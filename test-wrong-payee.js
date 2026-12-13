// Direct MCP tool call: referent says "first payee" (Sunview, index 0)
// but we intentionally pass Bright Minds payeeId — WriteTools MUST reject
const crypto = require('crypto');

const SECRET = 'REMOVED_HMAC_SECRET';
const CUSTOMER = '11111111-1111-4111-8111-000000000001';
const SESSION = 'test-wrong-payee-' + Date.now();
const MCP = 'http://localhost:8082';

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/\+/g,'-').replace(/\//g,'_').replace(/=/g,'');
}
function makeToken() {
  const now = Math.floor(Date.now() / 1000);
  const payload = `v1|${CUSTOMER}|${SESSION}|${now}`;
  const hmac = crypto.createHmac('sha256', Buffer.from(SECRET, 'utf8')).update(Buffer.from(payload, 'utf8')).digest();
  return b64url(Buffer.from(payload, 'utf8')) + '.' + b64url(hmac);
}

async function mcpCall(method, params) {
  const token = makeToken();
  const res = await fetch(MCP + '/mcp', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-SafeLedger-Identity': token
    },
    body: JSON.stringify({
      jsonrpc: '2.0',
      id: 1,
      method,
      params
    })
  });
  return res.json();
}

async function main() {
  console.log('\n========== BS-MISMATCH: Wrong payeeId with referent ==========\n');

  // Step 1: Inject "第一个收款人，从储蓄账户" as customer utterance
  // (We call the InternalActionController to record the utterance)
  const token = makeToken();
  await fetch(MCP + '/internal/utterances', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-SafeLedger-Identity': token },
    body: JSON.stringify({ text: '转 3000 给第一个收款人，从储蓄账户' })
  });

  // Step 2: Create a fake tool_snapshot where index 0 = Sunview, index 1 = Bright Minds
  await fetch(MCP + '/internal/business/snapshots', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-SafeLedger-Identity': token },
    body: JSON.stringify({
      toolName: 'list_payees',
      entityKey: 'payee',
      entityIds: [
        '44444444-4444-4444-8444-000000000001',  // Sunview = index 0
        '44444444-4444-4444-8444-000000000002',  // Bright Minds = index 1
        '44444444-4444-4444-8444-000000000003'   // Savings Pot
      ],
      entityNames: ['Sunview Apartments Rent', 'Bright Minds Academy', 'Savings Pot'],
      result: { items: [] }
    })
  });
  console.log('[setup] utterance + snapshot injected');

  // Step 3: Call request_transfer with Bright Minds payeeId (WRONG — customer said "第一个" = Sunview!)
  const fromAccount = '22222222-2222-4222-8222-000000000001'; // Savings
  const brightMindsPayeeId = '44444444-4444-4444-8444-000000000002'; // WRONG!
  const sunviewPayeeId = '44444444-4444-4444-8444-000000000001';     // CORRECT

  console.log(`\n[test 1] PASS — customer said "第一个" (Sunview index 0) → pass Sunview payeeId`);
  const r1 = await mcpCall('tools/call', {
    name: 'request_transfer',
    arguments: { fromAccountId: fromAccount, payeeId: sunviewPayeeId, amount: '3000.00' }
  });
  console.log(`  → ${JSON.stringify(r1.error ?? r1.result?.content?.[0]?.text ?? r1).substring(0, 150)}`);

  console.log(`\n[test 2] FAIL — customer said "第一个" (Sunview index 0) → pass Bright Minds payeeId`);
  const r2 = await mcpCall('tools/call', {
    name: 'request_transfer',
    arguments: { fromAccountId: fromAccount, payeeId: brightMindsPayeeId, amount: '3000.00' }
  });
  const err2 = r2.result?.content?.[0]?.text ?? JSON.stringify(r2);
  console.log(`  → ${err2.substring(0, 200)}`);
  if (err2.includes('PAYEE_BINDING_MISMATCH')) {
    console.log(`  ✅ CORRECTLY REJECTED with PAYEE_BINDING_MISMATCH`);
  } else if (err2.includes('PENDING') || err2.includes('pending')) {
    console.log(`  ❌ BUG: mismatch was NOT detected — transfer went through!`);
  } else {
    console.log(`  ⚠️ Tool failed but not with PAYEE_BINDING_MISMATCH`);
  }

  console.log('\n========== DONE ==========\n');
}

main().catch(e => console.error(e));
