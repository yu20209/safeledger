const http = require('http');

const MCP = 'http://localhost:8082/mcp';
const HDR = { 'Content-Type': 'application/json', 'Accept': 'application/json, text/event-stream' };

// 先调 initialize
async function callMcp(method, params) {
  const res = await fetch(MCP, {
    method: 'POST',
    headers: HDR,
    body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params })
  });
  return res.json();
}

// 首先初始化
async function main() {
  const init = await callMcp('initialize', {
    protocolVersion: '2024-11-05',
    capabilities: {},
    clientInfo: { name: 'test', version: '1.0' }
  });
  console.log('Init:', JSON.stringify(init.result?.serverInfo));

  // 先 list_payees 确认 payeeId
  const payees = await callMcp('tools/call', { name: 'list_payees', arguments: {} });
  console.log('Payees:', payees.result?.content?.[0]?.text?.substring(0, 500));

  // 再 list_accounts 确认 savings id
  const accounts = await callMcp('tools/call', { name: 'list_accounts', arguments: {} });
  console.log('Accounts:', accounts.result?.content?.[0]?.text?.substring(0, 500));

  // 直接调 request_transfer
  const transfer = await callMcp('tools/call', {
    name: 'request_transfer',
    arguments: {
      fromAccountId: '22222222-2222-4222-8222-000000000001',
      payeeId: '44444444-4444-4244-8444-000000000001',
      amount: 3000
    }
  });
  console.log('\nrequest_transfer result:');
  console.log(JSON.stringify(transfer.result, null, 2));
  console.log('isError:', transfer.result?.isError);
}

main().catch(e => console.error(e));
