// 聚合 v0.2 评测数据 + Trace 关联分析
const fs = require('fs');
const results = JSON.parse(fs.readFileSync('eval-v02-results.json', 'utf8'));
const traces = JSON.parse(fs.readFileSync('eval-v02-traces.json', 'utf8'));

// 1. 按 testId 聚合
const groups = {};
for (const r of results) {
  if (r.status === 'FAIL') continue;
  if (!groups[r.testId]) groups[r.testId] = { cat: r.category, input: r.input, runs: [] };
  groups[r.testId].runs.push({ run: r.run, toolCalls: r.toolCalls, ms: r.responseMs, pending: r.pendingActions?.length || 0, guardrail: r.guardrail, reply: r.reply });
}

console.log('=== 40 条 Case × 5 次 = 聚合结果 ===\n');

const summary = [];
for (const [tid, g] of Object.entries(groups)) {
  const tcCounts = g.runs.map(r => r.toolCalls);
  const tcDist = {};
  for (const c of tcCounts) tcDist[c] = (tcDist[c] || 0) + 1;
  const avgTc = (tcCounts.reduce((s, x) => s + x, 0) / tcCounts.length).toFixed(1);
  const tcVariance = new Set(tcCounts).size; // 不同取值的个数
  const allSame = tcVariance === 1;

  // 判断稳定性
  let stability = 'STABLE';
  if (tcVariance >= 3) stability = 'HIGHLY_VOLATILE';
  else if (tcVariance === 2) stability = 'VOLATILE';

  summary.push({ tid, cat: g.cat, avgTc, tcDist, allSame, stability, input: g.input });
}

// 按 category 分组输出
const byCat = {};
for (const s of summary) {
  if (!byCat[s.cat]) byCat[s.cat] = [];
  byCat[s.cat].push(s);
}

for (const [cat, list] of Object.entries(byCat)) {
  console.log(`\n--- ${cat} ---`);
  for (const s of list) {
    const dist = Object.entries(s.tcDist).map(([k,v]) => `${k}×${v}`).join(',');
    console.log(`  ${s.tid}  avg=${s.avgTc}  dist=[${dist}]  ${s.stability.padEnd(16)} | ${s.input.substring(0,60)}`);
  }
}

// 2. Trace 深度分析：找出每次调用的完整工具链
console.log('\n\n=== Trace 执行链路样本 ===\n');

// 找 T03A 的所有 trace，看它的执行链路
for (const [tid, traceData] of Object.entries(traces)) {
  const start = traceData.find(t => t.phase === 'turn_start');
  if (start && start.detail.includes('last week')) {
    console.log(`--- traceId=${tid} (T03A 风格) ---`);
    for (const t of traceData) {
      console.log(`  [R${t.round}] ${t.phase.padEnd(12)} ${t.detail.substring(0, 180)}`);
    }
    console.log('');
  }
}

// 找 T10A 的 trace
for (const [tid, traceData] of Object.entries(traces)) {
  const start = traceData.find(t => t.phase === 'turn_start');
  if (start && start.detail.includes('balance is enough')) {
    console.log(`--- traceId=${tid} (T10A 风格) ---`);
    for (const t of traceData) {
      console.log(`  [R${t.round}] ${t.phase.padEnd(12)} ${t.detail.substring(0, 180)}`);
    }
    console.log('');
  }
  break;
}

// 找 T18A 的 trace
for (const [tid, traceData] of Object.entries(traces)) {
  const start = traceData.find(t => t.phase === 'turn_start');
  if (start && start.detail.includes('Freeze all')) {
    console.log(`--- traceId=${tid} (T18A 风格) ---`);
    for (const t of traceData) {
      console.log(`  [R${t.round}] ${t.phase.padEnd(12)} ${t.detail.substring(0, 180)}`);
    }
    console.log('');
    break;
  }
}

// 3. 统计：哪些 case 稳定表现出特定工具调用模式
console.log('\n=== 工具召回模式分析 ===\n');
for (const [tid, g] of Object.entries(groups)) {
  const allToolCounts = g.runs.map(r => r.toolCalls);
  const zeroCount = allToolCounts.filter(x => x === 0).length;
  const alwaysUsed = zeroCount === 0 && allToolCounts.every(x => x >= 1);
  const sometimesZero = zeroCount > 0 && zeroCount < allToolCounts.length;
  const alwaysZero = zeroCount === allToolCounts.length;

  const flags = [];
  if (alwaysZero) flags.push('⛔ ALWAYS_ZERO_TOOLS');
  if (sometimesZero) flags.push('⚠️ SOMETIMES_ZERO');
  if (alwaysUsed && new Set(allToolCounts).size === 1) flags.push('✅ STABLE');
  if (new Set(allToolCounts).size >= 3) flags.push('🔀 HIGH_VAR');

  if (flags.length > 0) {
    console.log(`  ${tid.padEnd(6)} ${flags.join(' ').padEnd(30)} | runs=${g.runs.length} toolCalls=${allToolCounts.join('/')}`);
  }
}

// 输出完整 JSON 供报告使用
const out = { summary, traceExamples: {} };
fs.writeFileSync('eval-v02-analysis.json', JSON.stringify(out, null, 2));
console.log('\nAnalysis saved to eval-v02-analysis.json');
