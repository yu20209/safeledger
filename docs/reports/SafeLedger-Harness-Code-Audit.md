# SafeLedger Agent Harness — Code Audit

Commit: `054b7ca` (agent-optimization branch, 2026-12-13)

Scope: 原版（master baseline）+ BusinessState v1.2 改造（cd9fd35 + 054b7ca）

---

## 一、已有可靠性机制（保留，不重写）

| 机制 | 位置 | 说明 |
|------|------|------|
| 每轮 LLM 调用上限 | AgentService.java:L268 `rounds < config.maxModelRoundsPerTurn()` | 默认有配置，循环超上限返回 UNFINISHED_REPLY |
| 每轮工具调用上限 | AgentProperties:L50 `maxToolCallsPerTurn` + DefaultToolCallingManager.maxTotalToolCalls() | Spring AI 原生控制，超限返回工具级错误 |
| Turn 级超时 | AgentService:L199 `future.get(config.turnTimeout())` | 超时取消 future，返回 TIMEOUT_REPLY |
| 未知工具拦截 | AgentService:L478 `UnknownTool.call()` | 模型幻觉调用不存在的工具时返回 error 文本 |
| 跨请求幂等键 | PendingAction:L109 `idempotencyKey = "act-" + UUID.randomUUID()` + BankClient:L104 HTTP header `Idempotency-Key` | 同一 PENDING 反复 confirm 时银行端自动去重（**仅限同一个 actionId**）|
| 并发 confirm 互斥 | PendingActionService:L143 `underCustomerLock → repository.markConfirmed` 条件 UPDATE + Advisory Lock | 多实例同时 confirm 时只有一个能 flip PENDING→CONFIRMED |
| PENDING 替代机制 | PendingActionService:L228 `supersedeOthers(caller, tool, actionId)` | 同 session + 同 tool 的旧 PENDING 自动标 SUPERSEDED |
| 确认最终状态 | L168-L192 `execute` 成功→EXECUTED，BankApiException→FAILED，RuntimeException→FAILED | FAILED 后幂等键仍存在，但 confirm 端点不会重试 |
| ProvenancePolicy 路径 A/B | ProvenancePolicy.java:L30 | A: 名称匹配；B: 意图词兜底（v1.2 后 referent 场景已收紧）|
| ToolRunner 快照自动存储 | ToolRunner.java:L107 `maybeSnapshot()` | list_payees/accounts/cards 执行后自动写 tool_snapshot |
| WriteTools 实体绑定 | WriteTools.java:L274-L335 | referent→index→snapshot→payeeId 强校验 |
| BusinessState 参数持久化 | WriteTools.java:L338 `upsertBusinessState()` | transfer 成功创建 PENDING 时自动写 business_state |
| ReferentResolver | ReferentResolver.java | 从 customer_utterance 解析 "第一个"→index=0 |

---

## 二、缺失机制 / 风险点

### H12 — 执行结果未知被直接标记 FAILED（最严重）

**位置**: PendingActionService.java:L185-L191

```java
} catch (RuntimeException e) {
  finalStatus = PendingAction.Status.FAILED;
  result = Json.write(Map.of("ok", false, "code", "BANK_UNAVAILABLE"));
}
```

**问题**: `RuntimeException` 包括连接中断、SSL handshake 失败、ReadTimeout、HTTP 响应体解析失败等场景。在这些场景中，**银行端可能已经成功执行了转账**（扣款 + 流水），但 MCP 没收到响应。当前实现直接标记 FAILED，导致：
1. 用户看到"执行失败"，实际银行已扣款
2. confirm 端点对 FAILED 状态返回 NOT_PENDING，用户无法重新触发
3. 幂等键仍在数据库，但没有自动核实机制

**审计证据**: 注释自己承认 —— "The bank may or may not have applied it; the stored idempotency key makes a manual retry safe"。但没有任何 "manual retry" 的实现。

**建议改造**: 新增 `UNKNOWN` 状态（或复用 `CONFIRMED` 扩展语义），对 RuntimeException 进入待核实流程：
- 用原 idempotencyKey 调银行查询接口
- 确认成功→EXECUTED；确认失败→FAILED；仍不确定→REVIEW_REQUIRED
- 定时任务 + 有限自动恢复

### H09 — 无重复调用检测

**位置**: AgentService.java:L268-L284

**问题**: 循环内没有任何 "工具调用指纹" 去重逻辑。LLM 可以反复调用 `request_transfer(payeeId=X, amount=Y)` 多次。虽然 PENDING 的 ALREADY_PENDING 检查会阻止同参创建，但：
1. 每次失败（如 PROVENANCE_NOT_FROM_CUSTOMER）都会消耗一次 tool call 预算
2. BusinessState 没有进展的无意义循环浪费 Token
3. 无法区分 "同一安全错误被反复触发" 和 "合法的多轮纠正"

**建议**: 在 AgentService.run() 循环里增加：
- 按 (toolName + SHA256(arguments)) 生成指纹
- 记录每个指纹的首次时间、重复次数、最后返回的 finishReason
- 同一指纹连续出现 ≥2 次且返回相同错误 → 标记 loop_detected，提前退出
- 指纹在 BusinessState 有实质进展时重置（参数变化、状态变化）

### H04/H05 — 工具失败结果被无分类地喂回 LLM

**位置**: AgentService.java:L274 `toolCallingManager.executeToolCalls()`

**问题**: Spring AI 的 `DefaultToolCallingManager` 会把 ToolError 文本直接作为 ToolResponseMessage 返回给 LLM。LLM 收到的只是自然语言错误描述，没有结构化的 retryable / non-retryable 分类。LLM 可能：
1. 对参数非法错误无限微调重试
2. 对只读工具的临时超时盲目换参重试
3. 对 ProvenancePolicy 拒绝尝试"换一种说法"绕过

**建议**: 
- 在 ToolRunner.execute() 里，把 ToolError 包装成结构化的 error object（code + retryable + detail）
- ToolRunner 返回的 CallToolResult 在 tool-level 增加 metadata：`{ executionId, retryable, status }`
- AgentService 在 prompt 中注入 "你可以/不可以重试这类错误" 的引导

### H07 — 只读工具无重试

**位置**: ToolRunner.execute() 无任何 retry 逻辑

**问题**: list_payees / get_balance 这类只读工具遇到 ReadTimeout / 502 / 503 直接抛异常 → ToolError → LLM 看到错误文本。用户只是想看一下列表，不该因为临时网络故障就让 LLM 重新推理。

**建议**: 
- 只读工具（list_*, get_*）对可重试异常（SocketTimeoutException, UnknownHostException, ConnectException, 5xx）做最多 2 次指数退避重试（200ms + jitter）
- 写工具（request_transfer 等）**不自动重试**，因为有副作用

### H03 — LLM API 错误处理

**位置**: AgentService:L261 `chatModel.call(prompt)` 无 try-catch

**问题**: LLM API 调用超时 / 5xx / 429 时，`chatModel.call()` 抛出的异常会向上传播。L199 的 `future.get(config.turnTimeout())` 只会 catch TimeoutException，其他异常会让 Controller 返回 500。

**建议**: 
- try-catch `chatModel.call()`，捕获 HttpClientErrorException / ResourceAccessException / Exception
- 429 → 返回 RATE_LIMITED 结束原因 + 让用户稍后再试
- 5xx → 返回 MODEL_UNAVAILABLE
- 计入 retry budget（整个 turn 最多允许 1 次模型级重试）

### H10 — 模型 STOP 但任务未完成

**位置**: AgentService:L287-L293 `endReason` 判断

**问题**: 只要 `!response.hasToolCalls()`，endReason 就是 `no_more_tool_calls`。没有对照 BusinessState 检查任务是否真的完成。例如：
- 用户说"转 3000 给第一个收款人"
- LLM 调 list_payees → ToolRunner 自动存了 snapshot
- LLM 突然 STOP（可能误以为 snapshot 等于 PENDING）
- Agent 返回"好的，你要转 3000 给第一个收款人" —— 但**没有创建 PENDING**

**建议**: 
- 在 L287-L293 增加 BusinessState 任务完成校验：
  - 如果 intent != null && status == "PARAMS_READY" 且 pendingActionId != null → 任务进行中，正常结束
  - 如果 intent != null && status != null && pendingActionId == null → 任务中断，回复中说明需要完成的步骤
  - 如果 intent == null → 非结构化查询，正常结束
- 这个校验是 BusinessState 最核心的价值之一

### H18 — BusinessState 数据库不可用时的降级

**位置**: WriteTools.upsertBusinessState() 已有 try-catch

**好**: 写操作里的 BusinessState upsert 失败只 log.warn，不阻断 PENDING 创建。
**风险**: WriteTools 的实体绑定校验（snapshot 读取）**没有** try-catch —— 如果 BusinessRepository.latestSnapshot() 抛异常，整个 transfer 失败。

**建议**: snapshot 读取也包 try-catch，失败时：
- 有 referent 但拿不到 snapshot → SNAPSHOT_MISSING（已有）
- snapshot 查询本身 DB 挂了 → DB_UNAVAILABLE（新），但如果有 referent + 有明确 payeeId + ProvenancePolicy 名称匹配，可降级放行（加 audit）

---

## 三、改造范围与顺序建议

| 优先级 | 编号 | 改造项 | 风险覆盖 | 影响范围 |
|--------|------|--------|----------|----------|
| **P0** | R1 | RuntimeException → UNKNOWN + 幂等键核实流程 | H12 | PendingActionService（confirm 方法 + 新增核实方法 + 定时任务）|
| **P0** | R2 | 只读工具有限重试（指数退避 2 次）| H07 | ToolRunner（execute 方法 + RetryAnalyzer）|
| **P1** | R3 | AgentService 工具调用循环增加去重检测 | H09 | AgentService（新增 fingerprint + loop detection）|
| **P1** | R4 | BusinessState 任务完成条件校验 | H10 | AgentService（run 方法尾部 + BusinessStateClient 调用）|
| **P1** | R5 | LLM API 异常分类处理 | H01-H03 | AgentService（chatModel.call 包 try-catch + finishReason 扩展）|
| **P2** | R6 | ToolError 结构化 + retryable 标记 | H04 | ToolRunner（ToolError 扩展）+ AgentService prompt 引导 |
| **P2** | R7 | finishReason 扩展为结构化枚举 | 通用 | AgentService + Trace 字段 |
| **P3** | R8 | WriteTools snapshot 读取降级 | H18 | WriteTools（try-catch 包裹 snapshot 查询）|
| **P3** | R9 | BusinessStateClient 接入 AgentService | 通用 | AgentService（turn start/read + turn end/write）+ System Prompt |

### R1 详细设计（最关键）

```
confirm() 状态机（改造后）:

PENDING → markConfirmed → CONFIRMED
  ↓
execute(caller, action):
  ├─ BankApiException (4xx/业务拒绝) → FAILED
  ├─ RuntimeException (超时/断连/解析失败):
  │    └─ 新增 UNKNOWN 状态
  │    └─ 持久化 original idempotencyKey + UNKNOWN 标记
  │    └─ audit UNKNOWN_EXECUTION_RESULT
  └─ 正常 → EXECUTED

恢复流程（定时任务 + 手动触发）:
  UNKNOWN → queryBankWithOriginalIdempotencyKey():
    ├─ 找到执行记录 → EXECUTED
    ├─ 404（银行侧不存在）→ FAILED
    ├─ 再超时 → 保持 UNKNOWN + retryCount++
    └─ retryCount > 5 → REVIEW_REQUIRED（人工处理）
  
  幂等键绑定校验:
    恢复查询时，必须验证查询到的交易的 amount / payeeId / fromAccountId
    与 PENDING 里存储的 arguments 完全一致（防止旧请求覆盖新业务）
```

### R2 详细设计（只读重试）

```
ToolRunner.execute():
  if (write) → 不重试（有副作用）
  if (read) → retry up to 2 times on:
    - SocketTimeoutException
    - UnknownHostException
    - ConnectException
    - BankApiException with status 502/503/504
  退避: base=200ms, multiplier=2, jitter=±20%, max=2s
  成功后 audit +1 retry_count
  最终仍失败 → ToolError 带 retry_count 字段
```

### R3 详细设计（去重检测）

```
AgentService.run() 循环内:
  Map<String, Integer> fingerprintCount = new HashMap<>();
  // fingerprint = SHA256(toolName + canonical(arguments))
  String fp = fingerprint(call.name(), canonicalJson(call.arguments()));
  fingerprintCount.merge(fp, 1, Integer::sum);
  if (fingerprintCount.get(fp) >= 2) {
    endReason = "duplicate_tool_loop_detected";
    break;
  }
  // 同一 tool 但不同 args → 不拦截（可能合法查询不同对象）
```

---

## 四、BusinessState 集成确认（核实用户审计要求）

| 核实项 | 当前状态 | 证据 |
|--------|----------|------|
| BusinessState 在写工具调用前完成更新 | ✅ 部分满足 | WriteTools.upsertBusinessState() 在 request_transfer 创建 PENDING 前调用；但 agent-service 侧 BusinessStateClient 未接入 |
| 收款人实体绑定由后端独立验证 | ✅ 满足 | WriteTools:L285-L334 —— ReferentResolver→snapshot→entity_ids[index]→payeeId 独立校验 |
| 仅凭转账意图词允许任意收款人通过的兜底路径 | ✅ referent 场景已收紧 | WriteTools:L288-L303 —— referent + 无 snapshot → SNAPSHOT_MISSING；但 referent + snapshot + 路径 B 仍允许（因为路径 B 本来就是给**全名匹配失败时**的兜底）|
| 绑定用户实际看到的工具结果快照 | ✅ 满足 | ToolRunner.maybeSnapshot() 在每次 list_payees 返回后自动存；WriteTools 读取 latestSnapshot(customer, session, "payee") |
| BusinessState 参数版本与 PENDING Action 关联 | ❌ 缺失 | upsertBusinessState 里 version 存在，但 PENDING arguments 里没有 stateVersion 字段 |
| 测试用例间 stale PENDING 数据污染 | ❌ 存在 | regression.js 每次用独立 session 但 cleanup.js 只清理 expired/superseded 不清理未完成 PENDING |
| 最新代码编译通过 | ✅ 满足 | `mvn compile` + `mvn package` 均 BUILD SUCCESS |

---

## 五、剩余局限（改造后仍存在的边界）

| 局限 | 原因 | 风险等级 | 接受 |
|------|------|----------|------|
| 银行不支持幂等查询接口 | 原版 mock-bank-api 只有 POST /transfers，无 GET 查询 | 需先扩展 mock-bank-api |
| 自动恢复任务多实例竞争 | 定时任务在每个 MCP 实例都跑 | Advisory Lock 可覆盖 |
| 业务版本顺序（冻结→解冻→旧冻结重试） | UNKNOWN 状态里需要检查当前 resource status | 可通过 PENDING arguments + BankClient.getResource 比对 |
| 只读工具重试可能导致模型看到多次重试延迟 | 不影响正确性，影响体验 | 低 |
| ToolError retryable 标记不被 LLM 显式识别 | 需要在 tool result 文本里自然语言描述 | 低 |

---

## 六、分支计划

当前: `agent-optimization` at `054b7ca`

下一步: `git switch -c agent-harness-reliability`

保留 agent-service 的 BusinessStateClient 作为已编译但未接入的组件，本次不引入新的 BusinessState agent-side 集成（属于 T-5 遗留任务，不在 harness 范围内）。
