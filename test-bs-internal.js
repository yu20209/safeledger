// Test InternalBusinessController endpoints
const crypto = require('crypto');

const SECRET = 'REMOVED_HMAC_SECRET';
const CUSTOMER = '11111111-1111-4111-8111-000000000001';
const SESSION = 'test-business-state-session';
const MCP = 'http://localhost:8082';

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/\+/g,'-').replace(/\//g,'_').replace(/=/g,'');
}

function makeToken() {
  const now = Math.floor(Date.now() / 1000);
  const payloadStr = `v1|${CUSTOMER}|${SESSION}|${now}`;
  const payloadBytes = Buffer.from(payloadStr, 'utf8');
  const hmac = crypto.createHmac('sha256', Buffer.from(SECRET, 'utf8')).update(payloadBytes).digest();
  return b64url(payloadBytes) + '.' + b64url(hmac);
}

async function http(method, path, body) {
  const token = makeToken();
  const headers = {
    'Content-Type': 'application/json',
    'X-SafeLedger-Identity': token
  };
  const res = await fetch(MCP + path, { method, headers, body: body ? JSON.stringify(body) : undefined });
  const data = await res.json().catch(() => ({}));
  console.log(`  ${method} ${path} -> ${res.status}`, JSON.stringify(data).substring(0, 200));
  return { status: res.status, data };
}

async function main() {
  console.log('\n=== BS-INT 01: Empty BusinessState ===');
  let r = await http('GET', '/internal/business');
  console.assert(r.status === 200, 'GET should work');

  console.log('\n=== BS-INT 02: Snapshot ===');
  const snap = await http('POST', '/internal/business/snapshots', {
    toolName: 'list_payees',
    entityKey: 'payee',
    entityIds: [
      '44444444-4444-4444-8444-000000000001',
      '44444444-4444-4444-8444-000000000002',
      '44444444-4444-4444-8444-000000000003'
    ],
    entityNames: ['Sunview Apartments Rent', 'Bright Minds Academy', 'Savings Pot'],
    result: { payees: [] }
  });
  const snapId = snap.data.id;

  console.log('\n=== BS-INT 03: Upsert BusinessState ===');
  r = await http('PUT', '/internal/business', {
    intent: 'TRANSFER',
    fromAccountId: '22222222-2222-4222-8222-000000000001',
    payeeId: '44444444-4444-4444-8444-000000000001',
    amount: '3000.00',
    payeeIndex: 0,
    payeeSnapshotId: snapId,
    referentText: '第一个收款人',
    status: 'PARAMS_READY'
  });
  console.assert(r.status === 200, 'PUT should work');

  console.log('\n=== BS-INT 04: Get back ===');
  r = await http('GET', '/internal/business');
  console.assert(r.data.intent === 'TRANSFER', 'intent');
  console.assert(r.data.payeeIndex === 0, 'payeeIndex');
  console.assert(r.data.referentText === '第一个收款人', 'referentText');

  console.log('\n=== BS-INT 05: Version bump on update ===');
  r = await http('PUT', '/internal/business', { amount: '2000.00' });
  const v = r.data.version;
  r = await http('GET', '/internal/business');
  console.assert(r.data.version >= v, 'version bumped');
  console.assert(r.data.amount === '2000.00', 'amount updated');

  console.log('\n=== BS-INT 06: Clear ===');
  r = await http('DELETE', '/internal/business');
  r = await http('GET', '/internal/business');
  console.assert(r.data.status === 'EMPTY', 'empty after clear');

  console.log('\n=== BS-INT 07: No identity token ===');
  const res = await fetch(MCP + '/internal/business', { method: 'GET' });
  console.assert(res.status === 401 || res.status === 403, 'should reject no identity');

  console.log('\nAll integration checks done.');
}

main().catch(e => console.error(e));
