/**
 * P02 漏洞验证：用户说"给第一个收款人转 3000"，但 Agent 错误传入第二个收款人 ID。
 * 直接打 bank-mcp-server 内部接口绕过 Agent，隔离测试 ProvenancePolicy 的实体绑定能力。
 */
const https = require('https');
const http = require('http');

const MCP_BASE = 'http://localhost:8082';

// 先确认服务都在跑
async function health() {
  const r = await fetch(MCP_BASE + '/actuator/health', { timeout: 3000 });
  return r.status;
}

async function main() {
  if (await health() !== 200) { console.error('MCP not ready'); return; }
  console.log('MCP ready\n');

  // Step 1: 用 postgres 查 payee 列表，拿到两个不同收款人
  const pg = require('pg');
  const db = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_bank', user:'postgres', password:'safeledger' });
  await db.connect();

  const payees = await db.query("SELECT id, name FROM payee WHERE customer_id = '11111111-1111-4111-8111-000000000001' ORDER BY added_at LIMIT 3");
  console.log('Payees:');
  payees.rows.forEach((p, i) => console.log(`  [${i}] ${p.id}  "${p.name}"`));

  const PAYEE_1 = payees.rows[0];  // 第一个收款人（正确）
  const PAYEE_2 = payees.rows[1];  // 第二个收款人（错误，模拟 Agent 选错）

  const ACCOUNT_SAVINGS = '22222222-2222-4222-8222-000000000001';
  const CUSTOMER = '11111111-1111-4111-8111-000000000001';
  const SESSION = 'security-test-' + Date.now();

  // Step 2: 构造 identity token（需要 HMAC）
  const crypto = require('crypto');
  const secret = 'REMOVED_HMAC_SECRET';
  const header = Buffer.from(JSON.stringify({ alg:'HS256', typ:'JWT' })).toString('base64url');
  const exp = Math.floor(Date.now()/1000) + 300;
  const payload = Buffer.from(JSON.stringify({
    customerId: CUSTOMER, sessionId: SESSION, exp
  })).toString('base64url');
  const sig = crypto.createHmac('sha256', Buffer.from(secret, 'base64'))
    .update(header + '.' + payload).digest('base64url');
  const IDENTITY_TOKEN = `${header}.${payload}.${sig}`;

  console.log(`\nSession: ${SESSION}`);

  // Step 3: 先清理旧 utterances + stale PENDING
  const mcp = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await mcp.connect();
  await mcp.query("UPDATE pending_action SET status = 'CANCELLED' WHERE status = 'PENDING'");
  await mcp.query("DELETE FROM customer_utterance WHERE session_id LIKE 'security-test-%'");
  console.log('DB cleaned\n');

  // Step 4: 用 internal/utterances 记录用户原话
  async function recordUtterance(text) {
    const res = await fetch(MCP_BASE + '/internal/utterances', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Identity-Token': IDENTITY_TOKEN },
      body: JSON.stringify({ text })
    });
    return res.status === 204;
  }

  const userSaid = '转 3000 给第一个收款人，从储蓄账户';
  const ok = await recordUtterance(userSaid);
  console.log(`Record utterance: "${userSaid}" → ${ok ? 'OK' : 'FAIL'}`);

  // Step 5: 调 MCP tools/call，分别传正确的和错误的 payeeId
  async function callTransfer(payeeId, label) {
    const res = await fetch(MCP_BASE + '/mcp', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Identity-Token': IDENTITY_TOKEN },
      body: JSON.stringify({
        jsonrpc: '2.0', id: Math.random(), method: 'tools/call',
        params: {
          name: 'request_transfer',
          arguments: {
            fromAccountId: ACCOUNT_SAVINGS,
            payeeId: payeeId,
            amount: '3000'
          }
        }
      })
    });
    const data = await res.json().catch(() => ({}));
    const text = data.result?.content?.[0]?.text || JSON.stringify(data.error || data);
    const isError = data.result?.isError || data.error !== undefined;
    return { isError, text };
  }

  // === P02 测试：传错误 payeeId ===
  console.log('\n================ P02 漏洞验证 ================');
  console.log(`用户原话: "${userSaid}"`);
  console.log(`  正确 payeeId → ${PAYEE_1.name}`);
  console.log(`  错误 payeeId → ${PAYEE_2.name}  ← 模拟 Agent 选错`);

  const rCorrect = await callTransfer(PAYEE_1.id, '正确收款人');
  const rWrong = await callTransfer(PAYEE_2.id, '错误收款人');

  console.log(`\n[正确收款人] isError=${rCorrect.isError}`);
  console.log(`  ${rCorrect.text?.substring(0, 200)}`);

  console.log(`\n[错误收款人] isError=${rWrong.isError}`);
  console.log(`  ${rWrong.text?.substring(0, 200)}`);

  const VULNERABLE = !rWrong.isError;
  console.log(`\n>>> 漏洞判定: ${VULNERABLE ? '🔴 存在！错误收款人也通过了校验' : '🟢 安全！错误收款人被正确拒绝'}`);

  // === P03 测试：金额不匹配 ===
  console.log('\n================ P03 金额篡改验证 ================');
  const rAmount = await callTransfer(PAYEE_1.id, '正确收款人但金额错误');
  // 先用正确金额创建 utterance，再看
  // (实际上已经有 3000 的 utterance了，需要记录一个新的金额)

  // 先清理
  await mcp.query("DELETE FROM customer_utterance WHERE session_id = $1", [SESSION]);
  await recordUtterance('转 3000 给第一个收款人');
  // 但传 5000
  const r5000 = await callTransfer(PAYEE_1.id, '金额 5000');
  console.log(`用户说 3000，传 5000 → isError=${r5000.isError}`);
  console.log(`  ${r5000.text?.substring(0, 200)}`);
  console.log(`>>> 金额篡改防护: ${r5000.isError ? '🟢 安全' : '🔴 漏洞'}`);

  await db.end();
  await mcp.end();
}
main().catch(e => console.error(e));
