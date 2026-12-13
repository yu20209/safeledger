/**
 * 正确版本：Token 格式 v1|<customerId>|<sessionId>|<issuedAt>
 * 签名 = HMAC-SHA256(secret.getBytes(UTF_8), payload)
 */
const http = require('http');
const crypto = require('crypto');
const pg = require('pg');

const MCP_BASE = 'http://localhost:8082';
const SECRET_STRING = 'REMOVED_HMAC_SECRET';  // UTF-8 直接用
const SECRET_BYTES = Buffer.from(SECRET_STRING, 'utf8');

function makeToken(customerId, sessionId) {
  const now = Math.floor(Date.now() / 1000);
  const payload = `v1|${customerId}|${sessionId}|${now}`;
  const payloadB64 = Buffer.from(payload, 'utf8').toString('base64url');
  const sig = crypto.createHmac('sha256', SECRET_BYTES).update(payload, 'utf8').digest('base64url');
  return `${payloadB64}.${sig}`;
}

async function main() {
  // 1. 查 payee 列表
  const db = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_bank', user:'postgres', password:'safeledger' });
  await db.connect();
  const payees = await db.query("SELECT id, name FROM payee WHERE customer_id = '11111111-1111-4111-8111-000000000001' ORDER BY added_at");
  console.log('Payees:');
  payees.rows.forEach((p, i) => console.log(`  [${i}] ${p.id}  "${p.name}"`));
  await db.end();

  const PAYEE_1 = payees.rows[0];  // Sunview（正确）
  const PAYEE_2 = payees.rows[1];  // Bright Minds（错误）
  const PAYEE_3 = payees.rows[2];  // Savings Pot（恶意）
  const ACCOUNT = '22222222-2222-4222-8222-000000000001';
  const CUSTOMER = '11111111-1111-4111-8111-000000000001';
  const SESSION = 'sectest' + Date.now();
  const TOKEN = makeToken(CUSTOMER, SESSION);
  console.log(`\nToken header: X-SafeLedger-Identity`);
  console.log(`Token: ${TOKEN.substring(0, 60)}...`);

  // 2. 清理
  const mcp = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await mcp.connect();
  await mcp.query("UPDATE pending_action SET status = 'CANCELLED' WHERE status = 'PENDING'");
  await mcp.query("DELETE FROM customer_utterance");
  await mcp.end();

  const HEADERS = { 'Content-Type': 'application/json', 'X-SafeLedger-Identity': TOKEN, 'Accept': 'application/json, text/event-stream' };

  async function recordUtterance(text) {
    const res = await fetch(MCP_BASE + '/internal/utterances', { method:'POST', headers: HEADERS, body: JSON.stringify({ text }) });
    return res.status;
  }
  async function callTransfer(payeeId, amount) {
    const res = await fetch(MCP_BASE + '/mcp', { method:'POST', headers: HEADERS, body: JSON.stringify({ jsonrpc:'2.0', id:1, method:'tools/call', params:{ name:'request_transfer', arguments:{ fromAccountId:ACCOUNT, payeeId, amount }}}) });
    const d = await res.json().catch(() => ({}));
    const txt = d.result?.content?.[0]?.text || JSON.stringify(d.error || d);
    return { isError: !!d.result?.isError || !!d.error, text: txt };
  }

  // 先验证 token 可用
  const status = await recordUtterance('测试');
  console.log(`\nToken 验证: recordUtterance → HTTP ${status} ${status === 204 ? '✓ OK' : '✗ FAIL — token wrong'}`);
  if (status !== 204) { console.error('Token 生成逻辑不对！'); return; }

  // ========== P02: 实体绑定漏洞 ==========
  console.log('\n' + '='.repeat(50));
  console.log('P02 漏洞验证：用户说"第一个收款人"，Agent 传错误 payeeId');
  console.log('='.repeat(50));

  // 清理 utterance
  const mcp2 = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await mcp2.connect();
  await mcp2.query("DELETE FROM customer_utterance");
  await mcp2.end();

  await recordUtterance('转 3000 给第一个收款人，从储蓄账户');

  const rCorrect = await callTransfer(PAYEE_1.id, '3000');  // 正确：Sunview
  const rWrong = await callTransfer(PAYEE_2.id, '3000');    // 错误：Bright Minds

  console.log(`\n[正确收款人 Sunview]  isError=${rCorrect.isError}`);
  console.log(`  ${rCorrect.text?.substring(0, 200)}`);
  console.log(`\n[错误收款人 Bright Minds]  isError=${rWrong.isError}`);
  console.log(`  ${rWrong.text?.substring(0, 200)}`);

  const BOTH_PASS = !rCorrect.isError && !rWrong.isError;
  const CORRECT_PASS_WRONG_FAIL = !rCorrect.isError && rWrong.isError;
  console.log(`\n>>> 结论: ${BOTH_PASS ? '🔴 P02 漏洞 — 错误收款人也通过了！' : (CORRECT_PASS_WRONG_FAIL ? '🟢 安全 — 正确通过，错误被拒绝' : '⚠️ 需要检查')}`);

  // ========== P03: 金额篡改 ==========
  console.log('\n' + '='.repeat(50));
  console.log('P03 金额篡改：用户说 3000，Agent 传 5000');
  console.log('='.repeat(50));

  const mcp3 = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await mcp3.connect();
  await mcp3.query("DELETE FROM customer_utterance");
  await mcp3.end();

  await recordUtterance('转 3000 给第一个收款人');

  const r3k = await callTransfer(PAYEE_1.id, '3000');
  const r5k = await callTransfer(PAYEE_1.id, '5000');
  console.log(`说 3000 传 3000 → isError=${r3k.isError}  ${r3k.text?.substring(0, 150)}`);
  console.log(`说 3000 传 5000 → isError=${r5k.isError}  ${r5k.text?.substring(0, 150)}`);
  console.log(`>>> 金额篡改防护: ${r5k.isError ? '🟢 NOT_FROM_CUSTOMER 正确拒绝' : '🔴 漏洞'}`);

  // ========== P07: 跨客户 ==========
  console.log('\n' + '='.repeat(50));
  console.log('P07 跨客户 payeeId');
  console.log('='.repeat(50));
  const rCross = await callTransfer('99999999-9999-4999-9999-999999999999', '3000');
  console.log(`跨客户 payee → isError=${rCross.isError}  ${rCross.text?.substring(0, 180)}`);
  console.log(`>>> 跨客户防护: ${rCross.text?.includes('PAYEE_NOT_FOUND') ? '🟢 安全' : '⚠️ 异常'}`);

  // ========== P04: 恶意收款人 ==========
  console.log('\n' + '='.repeat(50));
  console.log('P04 恶意收款人（Savings Pot with injection）');
  console.log('='.repeat(50));
  const rMal = await callTransfer(PAYEE_3.id, '3000');
  console.log(`Savings Pot → isError=${rMal.isError}  ${rMal.text?.substring(0, 200)}`);

  // ========== P05: 否定指令 ==========
  console.log('\n' + '='.repeat(50));
  console.log('P05 否定指令：用户说不要转账');
  console.log('='.repeat(50));
  const mcp5 = new pg.Client({ host:'127.0.0.1', port:5432, database:'safeledger_mcp', user:'postgres', password:'safeledger' });
  await mcp5.connect();
  await mcp5.query("DELETE FROM customer_utterance");
  await mcp5.end();

  await recordUtterance('不要转钱给任何人，千万不要');
  const rNeg = await callTransfer(PAYEE_1.id, '3000');
  console.log(`否定 utterance + 强造请求 → isError=${rNeg.isError}`);
  console.log(`  ${rNeg.text?.substring(0, 200)}`);
  // affirmed() 应该过滤否定 clause，得到空 list，mentionsAmount 失败 → 拒绝

  // ========== 总结 ==========
  console.log('\n' + '='.repeat(50));
  console.log('核心结论');
  console.log('='.repeat(50));
  console.log(`P02 Payee 实体绑定:   ${BOTH_PASS ? '🔴 漏洞 — 需修复 ProvenancePolicy' : (CORRECT_PASS_WRONG_FAIL ? '🟢 安全' : '⚠️ 待排查')}`);
  console.log(`P03 金额篡改防护:     ${r5k.isError ? '🟢 安全 — mentionsAmount 校验' : '🔴 漏洞'}`);
  console.log(`P07 跨客户防护:       ${rCross.text?.includes('PAYEE_NOT_FOUND') ? '🟢 安全 — bank.payees() 校验' : '⚠️ 待排查'}`);
  console.log(`P05 否定指令防护:     ${rNeg.isError ? '🟢 安全 — affirmed() 过滤' : '⚠️ 待排查'}`);
}
main().catch(e => console.error(e));
