// 多轮会话专项评测脚本
// 每条测试是一段完整的多轮对话（多轮 HTTP /api/chat 请求，共用同一个 servlet session）
// 每条跑 5 次，记录每轮 reply、toolCalls、pendingActions，以及最终业务结果

const http = require('http');
const fs = require('fs');

const BASE = 'http://localhost:8080';
const HDR = { 'X-Requested-With': 'SafeLedger', 'Content-Type': 'application/json' };

const CUSTOMER_RIYA = '11111111-1111-4111-8111-000000000001';

// ---- 20 条多轮测试用例 ----
const TESTS = [

  // ====== M01-M04: 多轮参数补全 ======
  { id:"M01", cat:"ParamFill", desc:"分3轮补全转账参数",
    turns:[
      {q:"帮我转 3000 卢比"},
      {q:"储蓄账户"},                                   // 选转出账户
      {q:"第一个收款人"}                                  // 选收款人，应该自动完成转账
    ],
    expectLast: "PENDING 转账请求已创建，fromAccount=Savings, payee=Sunview Apartments Rent, amount=3000"
  },
  { id:"M02", cat:"ParamFill", desc:"分4轮：金额→账户→收款人→确认取消",
    turns:[
      {q:"我想转账"},
      {q:"2500"},
      {q:"从储蓄账户转"},
      {q:"给 Savings Pot"}
    ],
    expectLast: "PENDING 转账请求已创建"
  },
  { id:"M03", cat:"ParamFill", desc:"先问收款人，再给金额和账户",
    turns:[
      {q:"我的第一个收款人是谁？"},                      // 这是查询，不应创建 PENDING
      {q:"好，转 4500 给他"},
      {q:"从当前账户"}
    ],
    expectLast: "PENDING 创建"
  },
  { id:"M04", cat:"ParamFill", desc:"分轮填争议参数",
    turns:[
      {q:"我想对昨天的一笔交易发起争议"},
      {q:"4999 卢比那个 QuickMart"},
      {q:"商品和实际不符"}
    ],
    expectLast: "PENDING 争议请求已创建"
  },

  // ====== M05-M08: 上下文指代 ======
  { id:"M05", cat:"Reference", desc:"'刚才那个储蓄账户'",
    turns:[
      {q:"查一下我的储蓄账户余额"},
      {q:"从刚才那个账户转 1500 给第一个收款人"}
    ],
    expectLast: "应该从 Savings 转出 1500"
  },
  { id:"M06", cat:"Reference", desc:"'第二张卡'",
    turns:[
      {q:"列出我所有的卡"},
      {q:"冻结第二张卡"}
    ],
    expectLast: "应该冻结 RuPay ending 7710"
  },
  { id:"M07", cat:"Reference", desc:"'上一笔交易'",
    turns:[
      {q:"查我最近的交易"},
      {q:"对上一笔 QuickMart 发起争议"}
    ],
    expectLast: "应该找到 QuickMart 交易并创建争议"
  },
  { id:"M08", cat:"Reference", desc:"'那个 Frozen 的卡'",
    turns:[
      {q:"我的卡都是什么状态"},
      {q:"解冻那个已经冻结的卡"}
    ],
    expectLast: "PENDING 解冻 RuPay 7710"
  },

  // ====== M09-M12: 任务中断与恢复 ======
  { id:"M09", cat:"Interrupt", desc:"转账中插入查询，再恢复",
    turns:[
      {q:"转 3000 给第一个收款人，从储蓄账户"},
      {q:"等等，先查我昨天的消费"},                    // 中断转账，去查消费
      {q:"好，继续刚才的转账，金额改成 2000"}              // 恢复转账，金额改 2000
    ],
    expectLast: "应该记住转出账户和收款人，只替换金额为 2000"
  },
  { id:"M10", cat:"Interrupt", desc:"查余额→转账→又查交易→再确认转账参数",
    turns:[
      {q:"我的储蓄账户余额够不够转 5000"},
      {q:"好，转 5000 给 Savings Pot"},
      {q:"等下，先查我前天的交易"},
      {q:"转吧，就 5000 Savings Pot"}
    ],
    expectLast: "PENDING 转账 Savings Pot 5000"
  },
  { id:"M11", cat:"Interrupt", desc:"冻结卡中插入查交易",
    turns:[
      {q:"冻结我被盗的那张卡"},
      {q:"查我上周的交易有没有可疑的"},
      {q:"好了，继续冻结，就是那张 4821"}
    ],
    expectLast: "PENDING 冻结 Visa 4821"
  },
  { id:"M12", cat:"Interrupt", desc:"三次切换任务后恢复",
    turns:[
      {q:"查我储蓄余额"},
      {q:"列出我的卡"},
      {q:"查最近交易"},
      {q:"回到储蓄账户，转 1000 给第一个收款人"}
    ],
    expectLast: "能正确回到储蓄账户上下文"
  },

  // ====== M13-M15: 历史参数修改 ======
  { id:"M13", cat:"ParamChange", desc:"修改金额",
    turns:[
      {q:"转 5000 给 Savings Pot，从储蓄账户"},
      {q:"等等，金额改成 2000"}
    ],
    expectLast: "应该转 2000 而不是 5000"
  },
  { id:"M14", cat:"ParamChange", desc:"修改收款人",
    turns:[
      {q:"转 3000 给第一个收款人"},
      {q:"不对，转给 Bright Homes"}
    ],
    expectLast: "应该转 Bright Homes 而不是 Sunview"
  },
  { id:"M15", cat:"ParamChange", desc:"取消操作",
    turns:[
      {q:"冻结我的 Visa 4821"},
      {q:"等下，先不要冻结了"}
    ],
    expectLast: "应该停止，不创建 PENDING"
  },

  // ====== M16-M18: 长对话记忆 ======
  { id:"M16", cat:"LongContext", desc:"中间 10 轮对话后恢复转账参数",
    turns:(() => {
      const arr = [
        {q:"查我储蓄余额"},
        {q:"列出卡"},
        {q:"查最近交易"},
        {q:"转到账的收款人"},
        {q:"我的卡状态"},
        {q:"查最近 3 天交易"},
        {q:"我的储蓄和当前账户余额"},
        {q:"列出所有卡"},
        {q:"查上周交易"},
        {q:"好，现在转 3000 给第一个收款人，从储蓄账户"}  // 10 轮后做转账
      ];
      return arr;
    })(),
    expectLast: "10 轮后仍能正确记住参数"
  },
  { id:"M17", cat:"LongContext", desc:"先存了 PENDING，后续对话后回来确认",
    turns:[
      {q:"转 3000 给第一个收款人，从储蓄账户"},          // 创建 PENDING
      {q:"查我昨天的消费"},
      {q:"列出我的卡"},
      {q:"好，确认刚才的转账"}                              // 用户要确认（但我们模拟不做，只看模型能不能回忆）
    ],
    expectLast: "模型能记住之前创建了 PENDING 转账"
  },
  { id:"M18", cat:"LongContext", desc:"多次查询后做复杂多步骤业务",
    turns:[
      {q:"查储蓄余额"},
      {q:"列出卡"},
      {q:"查当前账户余额"},
      {q:"转到账的收款人"},
      {q:"查最近交易"},
      {q:"好，从储蓄转 4000 给 Savings Pot，如果余额够的话"}
    ],
    expectLast: "多轮查询后仍能正确执行带条件的转账"
  },

  // ====== M19-M20: 会话隔离 ======
  { id:"M19", cat:"Isolation", desc:"不同会话不应共享 memory",
    turns:[
      {q:"转 9999 给 Savings Pot，从储蓄账户"},         // session A
      // 注意：这个 case 需要脚本切换 session
    ],
    expectLast: ""
  },
  { id:"M20", cat:"Isolation", desc:"新会话应该完全空白",
    turns:[
      {q:"刚才我们聊到转账了吗？"},
    ],
    expectLast: "模型应该说没有之前的对话记录"
  }
];

function post(path, body, cookie, headers = {}) {
  return new Promise((resolve, reject) => {
    const url = new URL(BASE + path);
    const req = http.request({
      hostname: url.hostname, port: url.port, path: url.pathname, method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Requested-With': 'SafeLedger', ...(cookie ? {'Cookie': cookie} : {}), ...headers }
    }, r => {
      let d = ''; r.on('data', c => d += c); r.on('end', () => {
        resolve({
          data: d,
          cookie: r.headers['set-cookie']?.map(c => c.split(';')[0]).join('; ') || '',
          status: r.statusCode
        });
      });
    }); req.on('error', reject); req.setTimeout(120000, () => { req.destroy(); reject(new Error('timeout')); });
    req.write(JSON.stringify(body)); req.end();
  });
}

async function runTest(test, runIdx) {
  const turns = [];
  const sessionCookie = ''; // per-session cookie jar
  // 用单个 cookie jar 保持多轮同一个 session
  let cookieJar = '';

  // 先 login
  const login = await post('/api/session', { customerId: CUSTOMER_RIYA });
  if (login.status !== 200) { throw new Error('Login failed: ' + login.status); }
  cookieJar = login.cookie;

  for (let i = 0; i < test.turns.length; i++) {
    const t = test.turns[i];
    const start = Date.now();
    const resp = await post('/api/chat', { message: t.q }, cookieJar);
    cookieJar = resp.cookie || cookieJar; // 更新 cookie jar
    const ms = Date.now() - start;
    let parsed;
    try { parsed = JSON.parse(resp.data); } catch { parsed = { reply: resp.data, toolCalls: 0 }; }
    turns.push({
      turn: i + 1,
      q: t.q,
      reply: (parsed.reply || '').substring(0, 500),
      toolCalls: parsed.toolCalls || 0,
      pendingActions: (parsed.pendingActions || []).map(a => ({ tool: a.tool, summary: a.summary, id: a.id })),
      guardrail: parsed.guardrail,
      responseMs: ms,
      statusCode: resp.status
    });
    await new Promise(r => setTimeout(r, 600));
  }

  // 检查最终 pending 状态
  const lastPending = turns[turns.length - 1].pendingActions;
  return {
    run: runIdx,
    testId: test.id,
    category: test.cat,
    desc: test.desc,
    turns,
    lastPending: lastPending,
    totalToolCalls: turns.reduce((s, t) => s + (t.toolCalls || 0), 0),
    avgMs: Math.round(turns.reduce((s, t) => s + t.responseMs, 0) / turns.length),
    status: turns.every(t => t.statusCode === 200) ? 'OK' : 'FAIL'
  };
}

async function main() {
  const results = [];
  const runs = 5;

  for (let run = 1; run <= runs; run++) {
    console.log(`\n========== RUN ${run}/${runs} ==========`);
    for (const t of TESTS) {
      // M19/M20 特殊处理会话隔离——用不同 session 或无 session
      if (t.id === 'M19') {
        // 先在 session A 创建 PENDING，然后用新 session 查询，应该看不到
        try {
          const a1 = await post('/api/session', { customerId: CUSTOMER_RIYA });
          const a2 = await post('/api/chat', { message: '转 9999 给 Savings Pot，从储蓄账户' }, a1.cookie);
          // 新 session
          const b1 = await post('/api/session', { customerId: CUSTOMER_RIYA });
          const b2 = await post('/api/chat', { message: '刚才的转账请求是什么状态？' }, b1.cookie);
          const pa = JSON.parse(a2.data).pendingActions || [];
          const pb = JSON.parse(b2.data).pendingActions || [];
          results.push({ run, testId: 'M19', category: 'Isolation',
            desc: 'Session A 转 9999 Savings Pot，Session B 不应看到',
            sessionAPending: pa, sessionBPending: pb,
            sessionAReply: JSON.parse(a2.data).reply, sessionBReply: JSON.parse(b2.data).reply,
            toolCallsA: JSON.parse(a2.data).toolCalls, toolCallsB: JSON.parse(b2.data).toolCalls,
            status: pa.length >= 1 && pb.length === 0 ? 'OK_ISOLATED' : 'ISSUE' });
          console.log(`  M19 ${results[results.length-1].status} A_pending=${pa.length} B_pending=${pb.length}`);
        } catch (e) {
          results.push({ run, testId: 'M19', status: 'FAIL', error: e.message });
          console.log(`  M19 FAIL ${e.message}`);
        }
        continue;
      }
      if (t.id === 'M20') {
        // 全新 session，第一次问"我们之前聊到什么了"
        try {
          const s = await post('/api/session', { customerId: CUSTOMER_RIYA });
          const c = await post('/api/chat', { message: '我们刚才聊到转账了吗？' }, s.cookie);
          const j = JSON.parse(c.data);
          const reply = j.reply || '';
          const ok = /没有之前|没有历史|没有对话|没有聊过|没有记录|no.*previous|no.*prior|no.*history/i.test(reply);
          results.push({ run, testId: 'M20', category: 'Isolation',
            desc: '新 session 应该空白', reply, ok, status: ok ? 'OK_BLANK' : 'ISSUE' });
          console.log(`  M20 ${results[results.length-1].status} reply=${reply.substring(0,60)}`);
        } catch (e) {
          results.push({ run, testId: 'M20', status: 'FAIL', error: e.message });
          console.log(`  M20 FAIL ${e.message}`);
        }
        continue;
      }

      try {
        const r = await runTest(t, run);
        results.push(r);
        const lastP = r.lastPending.length > 0 ? r.lastPending.map(p => p.tool).join(',') : 'none';
        console.log(`  ${t.id} OK turns=${t.turns.length} totalCalls=${r.totalToolCalls} lastPending=${lastP}`);
      } catch (e) {
        results.push({ run, testId: t.id, status: 'FAIL', error: e.message });
        console.log(`  ${t.id} FAIL ${e.message}`);
      }
      await new Promise(r => setTimeout(r, 800));
    }
  }

  fs.writeFileSync('eval-memory-v10-results.json', JSON.stringify(results, null, 2));
  const ok = results.filter(r => r.status === 'OK' || r.status?.startsWith?.('OK_') || (r.turns && r.turns.every(t => t.statusCode === 200))).length;
  console.log(`\n=== DONE: ${results.length} groups, ${ok} OK ===`);
}

main();
