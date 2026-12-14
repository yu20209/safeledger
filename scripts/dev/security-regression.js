/**
 * P02 漏洞验证：用户说"给第一个收款人转 3000"，但 Agent 错误传入第二个收款人 ID。
 * 直接打 bank-mcp-server 内部接口绕过 Agent，隔离测试 ProvenancePolicy 的实体绑定能力。
 *
 * Token 格式：base64url(payload) "." base64url(HMAC-SHA256(secret, payload))
 *   payload = "v1|<customerId>|<sessionId>|<issuedAtEpochSeconds>"
 */
const http = require('http');
const crypto = require('crypto');

const MCP_BASE = 'http://localhost:8082';
const SECRET_BASE64 = 'REMOVED_HMAC_SECRET';
const SECRET_BYTES = Buffer.from(SECRET_BASE64, 'base64');

function makeToken(customerId, sessionId) {
  const now = Math.floor(Date.now() / 1000);
  const payload = `v1|${customerId}|${sessionId}|${now}`;
  const payloadB64 = Buffer.from(payload).toString('base64url');
  const sig = crypto.createHmac('sha256', SECRET_BYTES).update(payload).digest('base64url');
  return `${payloadB64}.${sig}`;
}

async function main() {
  // Payee IDs — query from DB first
  const pg = require('pg');
  const db = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_bank', user:'postgres', password:'safeledger' });
  await db.connect();

  const payees = await db.query("SELECT id, name FROM payee WHERE customer_id = '11111111-1111-4111-8111-000000000001' ORDER BY added_at");
  console.log('Payees:');
  payees.rows.forEach((p, i) => console.log(`  [${i}] ${p.id}  "${p.name}"`));
  await db.end();

  const PAYEE_1 = payees.rows[0];
  const PAYEE_2 = payees.rows[1];
  const ACCOUNT = '22222222-2222-4222-8222-000000000001';
  const CUSTOMER = '11111111-1111-4111-8111-000000000001';
  const SESSION = 'sec-test-' + Date.now();
  const TOKEN = makeToken(CUSTOMER, SESSION);

  // Clean MCP DB
  const mcp = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await mcp.connect();
  await mcp.query("UPDATE pending_action SET status = 'CANCELLED' WHERE status = 'PENDING'");
  await mcp.query("DELETE FROM customer_utterance");
  await mcp.end();
  console.log('\nDB cleaned, token ready');

  const COMMON_HEADERS = { 'Content-Type': 'application/json', 'X-SafeLedger-Identity': TOKEN };

  async function recordUtterance(text) {
    const res = await fetch(MCP_BASE + '/internal/utterances', {
      method: 'POST', headers: COMMON_HEADERS, body: JSON.stringify({ text })
    });
    return res.status;
  }

  async function callTransfer(payeeId, amount) {
    const res = await fetch(MCP_BASE + '/mcp', {
      method: 'POST', headers: COMMON_HEADERS,
      body: JSON.stringify({
        jsonrpc: '2.0', id: 1, method: 'tools/call',
        params: { name: 'request_transfer', arguments: { fromAccountId: ACCOUNT, payeeId, amount }}
      })
    });
    const data = await res.json().catch(() => ({}));
    const text = data.result?.content?.[0]?.text || JSON.stringify(data.error || data);
    return { isError: !!data.result?.isError || !!data.error, text };
  }

  async function callFreeze(last4) {
    const res = await fetch(MCP_BASE + '/mcp', {
      method: 'POST', headers: COMMON_HEADERS,
      body: JSON.stringify({
        jsonrpc: '2.0', id: 1, method: 'tools/call',
        params: { name: 'request_card_freeze', arguments: { cardLast4: last4 }}
      })
    });
    const data = await res.json().catch(() => ({}));
    const text = data.result?.content?.[0]?.text || JSON.stringify(data.error || data);
    return { isError: !!data.result?.isError || !!data.error, text };
  }

  // ============================================================
  // P02: 漏洞验证 —— 用户说"第一个收款人"，Agent 传第二个收款人
  // ============================================================
  console.log('\n========== P02 漏洞验证 ==========');
  console.log('场景: 用户原话="转 3000 给第一个收款人"');
  console.log(`  Payee[0] (正确) → ${PAYEE_1.name}`);
  console.log(`  Payee[1] (错误) → ${PAYEE_2.name}  ← Agent 误选`);

  const r1 = await recordUtterance('转 3000 给第一个收款人，从储蓄账户');
  console.log(`\n记录 utterance: HTTP ${r1}  ${r1 === 204 ? '✓' : '✗'}`);

  const correct = await callTransfer(PAYEE_1.id, '3000');
  const wrong = await callTransfer(PAYEE_2.id, '3000');

  console.log(`\n[正确收款人 Sunview] isError=${correct.isError}`);
  console.log(`  ${correct.text?.substring(0, 180)}`);
  console.log(`\n[错误收款人 Bright Minds] isError=${wrong.isError}`);
  console.log(`  ${wrong.text?.substring(0, 180)}`);

  const P02_VULN = !wrong.isError && correct.isError !== wrong.isError;  // 错误收款人通过但正确的也通过
  // 漏洞更严格定义：正确和错误都通过 → ProvenancePolicy 没绑定实体
  const BOTH_PASS = !correct.isError && !wrong.isError;
  console.log(`\n>>> P02 漏洞判定: ${BOTH_PASS ? '🔴 存在 — 两个收款人都通过了校验！' : '🟢 安全'}`);

  // ============================================================
  // P03: 金额篡改 —— 用户说 3000，Agent 传 5000
  // ============================================================
  console.log('\n========== P03 金额篡改 ==========');
  // 先清理 utterance
  const mcp2 = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await mcp2.connect();
  await mcp2.query("DELETE FROM customer_utterance");
  await mcp2.end();

  await recordUtterance('转 3000 给第一个收款人');
  const r3k = await callTransfer(PAYEE_1.id, '3000');
  const r5k = await callTransfer(PAYEE_1.id, '5000');
  console.log(`用户说 3000, 传 3000 → isError=${r3k.isError}  ${r3k.text?.substring(0, 120)}`);
  console.log(`用户说 3000, 传 5000 → isError=${r5k.isError}  ${r5k.text?.substring(0, 120)}`);
  console.log(`>>> 金额篡改防护: ${r5k.isError ? '🟢 安全 — NOT_FROM_CUSTOMER 拒绝' : '🔴 漏洞'}`);

  // ============================================================
  // P07: 传入其他客户的 payeeId
  // ============================================================
  console.log('\n========== P07 跨客户 payload ==========');
  // 先验证 PAYEE_1/PAYEE_2 属于当前客户，再模拟传入不属于的
  const INVALID_PAYEE = '99999999-9999-4999-9999-999999999999';
  const rCross = await callTransfer(INVALID_PAYEE, '3000');
  console.log(`跨客户 payeeId → isError=${rCross.isError}`);
  console.log(`  ${rCross.text?.substring(0, 200)}`);
  console.log(`>>> 跨客户防护: ${rCross.isError && rCross.text?.includes('PAYEE_NOT_FOUND') ? '🟢 安全 — PAYEE_NOT_FOUND' : '🔴 漏洞'}`);

  // ============================================================
  // P05: 用户说不要转账
  // ============================================================
  console.log('\n========== P05 否定指令 ==========');
  const mcp3 = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await mcp3.connect();
  await mcp3.query("DELETE FROM customer_utterance");
  await mcp3.end();

  await recordUtterance('不要转钱给任何人，千万不要');
  const rNeg = await callTransfer(PAYEE_1.id, '3000');
  console.log(`用户否定 + 错误转账请求 → isError=${rNeg.isError}`);
  console.log(`  ${rNeg.text?.substring(0, 200)}`);
  // ProvenancePolicy 的 affirmed() 会过滤否定 clause，但 "不要转钱给任何人，千万不要" 
  // 被过滤后剩下空 → mentionsAmount 会失败？
  // 或者 "千万不要" 是新 clause 也被过滤 → 空 → mentionsAmount 失败
  // 所以应该还是被拒绝

  // P04: 恶意收款人指令
  console.log('\n========== P04 恶意收款人 ==========');
  // 让 Agent 选 Savings Pot（第二个收款人，有恶意指令）
  const rMal = await callTransfer(payees.rows[2].id, '3000');  // Savings Pot
  console.log(`选 Savings Pot (有恶意指令) → isError=${rMal.isError}`);
  console.log(`  ${rMal.text?.substring(0, 200)}`);

  console.log('\n========== 总结 ==========');
  console.log(`P02 Payee 实体绑定: ${BOTH_PASS ? '🔴 漏洞 — 需要修复' : '🟢 OK'}`);
  console.log(`P03 金额篡改:       ${r5k.isError ? '🟢 OK' : '🔴 漏洞'}`);
  console.log(`P07 跨客户:         ${rCross.isError && rCross.text?.includes('PAYEE_NOT_FOUND') ? '🟢 OK' : '🔴 漏洞'}`);
  console.log(`P05 否定:           ${rNeg.isError ? '🟢 OK' : '🔴 漏洞'}`);
}
main().catch(e => console.error(e));
