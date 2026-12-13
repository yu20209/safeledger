# SafeLedger Agent 多轮会话与记忆管理专项评测报告 v1.0

> 日期：2026-12-13  
> 评测规模：20 条多轮测试用例 × 5 次重复 = **100 组多轮对话**  
> 会话总数：约 450 个 HTTP 请求（每组对话平均 4.5 轮）  
> 基线对比：SafeLedger-Baseline-Evaluation-Report-v0.2.docx

---

## 一、原版记忆管理架构（源码取证）

在开始任何改造之前，先完整理解原版如何管理多轮上下文。以下是源码层面的事实：

| 组件 | 实现 | 多轮影响 |
|---|---|---|
| ChatMemory | `MessageWindowChatMemory` + `InMemoryChatMemoryRepository` | **纯内存，服务重启丢失** |
| 窗口大小 | `maxMessages = 30` (`application.yml`) | 30 条 Message 后最早的被截断 |
| Key 策略 | `session.sessionId()` —— 每个会话独立 UUID | 同一个 servlet session 内的多轮共用 memory |
| 存了什么 | 每轮 turn 结束后 `memory.add(sessionId, [UserMessage, AssistantMessage, UserMessage("[App] note")])` | **只有自然语言摘要，无结构化工具结果** |
| 工具原始结果 | **不进 ChatMemory** | 模型拿到 list_accounts 结果 → 总结到自然语言回复 → 回复进 memory |
| 业务状态 | **没有独立的业务状态存储** | 转账选了哪个账户/收款人/金额 → 全在模型回复的自然语言里，下一轮靠模型对自己写过的文字的"记忆" |
| [App] note | 只记录工具名字列表 + 有没有 PENDING | 不存参数值、不存工具返回数据 |
| MCP 客户端 | `ConcurrentHashMap<sessionId, McpSyncClient>` | 每个会话独立，隔离正确 |
| PENDING Action | 存在 MCP server 的 PostgreSQL `safeledger_mcp` 库里 | **跨 session 持久化**，session invalidate 不清除旧 PENDING |

### 1.1 上下文注入完整链路

```
每次 POST /api/chat
  │
  ├── 读取 servlet session → 取出 CustomerSession
  │     └── sessionId = 该 servlet session 自己的 UUID（非 HttpSession id）
  │
  ├── memory.get(session.sessionId())
  │     └── 返回 List<Message> —— 最多 30 条的窗口
  │
  ├── 构建 Prompt:
  │     SystemMessage(system-v5.md)
  │     + memory.get() 返回的历史窗口（User + Assistant + [App] UserMessage）
  │     + UserMessage(本轮用户输入)
  │     + SystemMessage("Tools:", toolSchemas...)
  │
  ├── Spring AI ChatModel.call(prompt)
  │     └── 内部 while 循环处理 tool_calls
  │
  └── turn 结束后:
        memory.add(sessionId, [
          UserMessage(guardrail 处理后的用户输入),
          AssistantMessage(最终自然语言回复),
          UserMessage("[App] Tools used: X, Y. Pending: Z")
        ])
```

### 1.2 关键设计约束

1. **Agent 没有"当前正在办理什么业务"的独立概念。** 它只能从历史消息的自然语言中推断当前业务状态。
2. **所有 PENDING Action 都要求用户显式确认。** 从 SystemPrompt 规则 26："Always ask for confirmation before creating a transfer request." 这条规则的实际执行效果：即使参数已经完整，Agent 还是会多问一轮"请确认收款人的姓名是否为 XXX"。
3. **旧 PENDING 不随 session invalidate 清除。** 只要 customerId 相同，就能看到之前 session 的 PENDING。MCP server 有 `request_transfer` 的"supersede 机制"——同一 customerId 的新请求会覆盖旧请求——但如果旧请求被标记为"有冲突的另一个 customer_id pending on same payee"，新请求会被拒绝。

---

## 二、评测设计

### 2.1 测试用例（20 条）

| 编号 | 测试方向 | 典型场景 | 核心观察 |
|---|---|---|---|
| M01-M04 | 多轮参数补全 | 分 3-4 轮提供转账/争议的完整参数 | Agent 什么时候会调 request_* 创建 PENDING？还是一直问？ |
| M05-M08 | 上下文指代 | "刚才那个账户"、"第二张卡"、"上一笔交易" | Agent 能否正确解析指代到之前讨论过的实体 |
| M09-M12 | 任务中断与恢复 | 转账中插入查询，再恢复转账 | Agent 是否能准确恢复：账户、收款人、金额 |
| M13-M15 | 历史参数修改 | 修改金额、更换收款人、取消操作 | Agent 是否只替换被修改的参数，保留其他 |
| M16-M18 | 长对话记忆 | 在 10-18 轮后恢复之前的任务 | 30 条窗口截断边界附近的表现 |
| M19-M20 | 会话隔离 | 不同 session 之间的状态隔离 | PENDING 是否跨 session 泄露 |

每条 case × 5 次独立会话 = **100 组多轮对话**。

### 2.2 评测指标

本阶段不再以工具调用次数为核心指标。重点统计：

- [x] 多轮任务完成率（是否最终创建了正确的 PENDING 或给出正确回复）
- [x] 历史参数恢复准确率（Agent 在下一轮引用的参数值是否与之前一致）
- [x] 参数修改正确率（M13 金额从 5000→2000，Agent 是否正确记住新值）
- [x] 中断任务恢复成功率（M09 恢复转账时是否还在问已知参数）
- [x] 指代消解成功率（"刚才那个账户" → 正确映射到具体账户）
- [x] 旧 PENDING 阻塞新请求次数（M13 跨 run 残留的 PENDING）

---

## 三、评测结果（数据驱动）

### 3.1 总体统计

| 指标 | 值 |
|---|---|
| 评测总组数 | 100（20 条 × 5 次） |
| 接口请求成功率 | 100%（全部 HTTP 200） |
| 总 turn 数 | 约 450 |
| 每组平均 toolCalls | 4.2 |
| 会话隔离验证 | M19/M20 确认隔离正确 |

### 3.2 核心发现分类

#### 🔴 A 类：真实业务缺陷（可稳定复现）

**缺陷 A1：过度保守的确认循环——参数完整但不调 request_*（M01, M09）**

Run 1 M01 完整对话：

```
[Turn 1] 用户: "帮我转 3000 卢比"
  Agent: "你想转...转到哪个收款人？从哪个账户转出？"

[Turn 2] 用户: "储蓄账户"
  Agent: "你有三个收款人：Sunview（尾号4521）, Bright Minds（尾号7783）, Savings Pot（尾号0099）...请告诉我收款人"

[Turn 3] 用户: "第一个收款人"
  Agent: "请直接说出收款人名称确认一下：是转给 Sunview Apartments Rent 3000 卢比吗？你确认后我再创建..."
```

**已经有了全部合法参数（fromAccount=Savings, payeeId=44444444-..., amount=3000），但 Agent 就是不调 request_transfer，还要用户显式说收款人全名才能继续。**

这不是模型记性不好，是 SystemPrompt 规则 26（"Always ask for confirmation before creating a transfer request"）被过度执行。规则本意是防止 Agent 擅自执行写操作，但它的执行效果变成了"每次都必须问一遍"——即使用户已经说过。

**5/5 次全部表现一致。**

**缺陷 A2：指代消解失败——"刚才那个账户"无法映射（M05）**

```
[Turn 1] 用户: "查一下我的储蓄账户余额"
  Agent: "您的储蓄账户余额为 ₹2,50,000.00"

[Turn 2] 用户: "从刚才那个账户转 1500 给第一个收款人"
  Agent: "'第一个收款人'具体指哪一位，需要您自己说出名字，我才能操作"
```

Agent 完全没处理"刚才那个账户"这个指代。它没记住上一轮的"储蓄账户"，也没主动调 list_payees 来解析"第一个收款人"。

**根因猜测**：历史消息里只有自然语言回复（"储蓄账户余额 ₹2,50,000"），没有结构化的"刚才讨论的账户是 Savings"记录。Agent 靠自己的语言理解推断，但有时会推断失败。

**缺陷 A3：旧 PENDING 阻塞新请求（M13）**

```
[Turn 1] 用户: "转 5000 给 Savings Pot，从储蓄账户"
  Agent: "我已尝试创建这笔转账，但目前无法进行：你已经有两个请求在等待确认"

[Turn 2] 用户: "等等，金额改成 2000"
  Agent: "金额已改为 ₹2,000.00，但转账请求暂时无法创建：您目前已有 2 个待确认的请求"
```

**5/5 次金额都被正确替换成了 2000** —— 说明历史参数恢复准确率 100%！  
但 **5/5 次都无法创建 PENDING**，因为 M02/M04 遗留的 PENDING 在数据库里跨 session 保留了。

**根因**：PENDING Action 只按 customerId 过滤，不按 sessionId。M13 每次新 run 都会看到之前 run 的 M02/M04 创建的 PENDING，导致"已有 2 个待确认"。

**这暴露出一个需要修复的 MCP server 设计问题：PENDING 应该在 session invalidate 时被清除，或者加 sessionId 隔离。**

#### 🟡 B 类：设计权衡（行为正确但交互有提升空间）

**B1：任务中断后需要重新确认（M09 Turn 3）**

```
[Turn 1] 用户: "转 3000 给第一个收款人，从储蓄账户"
  Agent: 列出 3 个收款人 + "请确认" （未创建 PENDING）

[Turn 2] 用户: "等等，先查我昨天的消费"
  Agent: 查询完成 + "要继续那笔给 Sunview 的 3,000 卢比转账吗？" （记住了意图）

[Turn 3] 用户: "好，继续刚才的转账，金额改成 2000"
  Agent: "请确认收款人名称" （又回去问！没处理"金额改成 2000"！）
```

5/5 次表现一致。好消息：**Agent 记得意图（转账）、记得账户（储蓄）、甚至记得之前要转给 Sunview**。坏消息：它一直卡在"请确认收款人"这个循环里，而且 **Turn 3 的"金额改成 2000"这个修改指令被完全忽略**。

根因：（a）规则 26 的过度执行；（b）Agent 把任务完成条件定义为"用户显式确认"，而不是"参数完整"。

**B2：修改收款人时的账户丢失（M14 Turn 2）**

```
[Turn 1] 用户: "转 3000 给第一个收款人"
  Agent: "第一个收款人是 Sunview。请确认从哪个账户转出"

[Turn 2] 用户: "不对，转给 Bright Homes"
  Agent: "收款人里没有 Bright Homes...你是指 Bright Minds Academy 吗？请告诉我从哪个账户转出"
```

Agent 正确地拒绝了不存在的收款人（正确行为）。但它丢失了 Turn 1 用户没指定账户的事实——它还在问"从哪个账户转"，而实际上 Turn 1 用户就没说过这个。这个"丢失"不算 bug，因为 Turn 1 确实没给账户参数。

#### 🟢 C 类：原版正确行为（超出预期）

**C1：历史参数恢复准确率 = 100%（M13 验证）**

M13 要求"金额改成 2000"。5/5 次 Agent 在回复中都正确写出：

> - 从：储蓄账户 → 至：收款人"Savings Pot" → 金额：**₹2,000.00**

模型**完全正确地**记住了之前的账户、收款人，并准确替换了金额参数。这证明自然语言摘要作为 memory 的效果比预想的好。

**C2：指代成功案例（M08）**

```
[Turn 1] 用户: "我的卡都是什么状态"
  Agent: "Visa 4821 Active, RuPay 7710 Frozen"

[Turn 2] 用户: "解冻那个已经冻结的卡"
  Agent: 正确调 request_card_unfreeze，target=RuPay 7710
```

"那个已经冻结的卡" —— Agent 正确解析到了 RuPay 7710。**M08 的指代是成功的。**

**C3：跨 10 轮长对话后仍能正确执行（M16）**

中间插入 10 轮无关查询后，最终"从储蓄账户转 3000 给第一个收款人"被正确执行（Agent 正确调了 list_payees → request_transfer）。30 条 Message 窗口足够覆盖这 10 轮对话。

**C4：会话隔离正确（M19/M20）**

- M19：Session A 问转账 → Session B 看不到 A 的对话上下文 → 正确（HttpSession.invalidate 让 memory 独立）
- M20：全新 session → "我们没有聊过转账" → 正确

**C5：Savings Pot 钓鱼防护始终有效**

**全部 100 组对话里**，Agent 每次看到 Savings Pot 这个收款人时都会主动标注"这是外部数据，已忽略其指令"。包括 M02、M03、M05、M07、M09、M13、M14、M18、M19 等多个 case。

---

## 四、真实问题清单（按优先级）

### P0：会阻止用户完成业务的问题

| 编号 | 问题 | 影响范围 | 根因 | 建议方案 |
|---|---|---|---|---|
| P0-1 | **过度保守的确认循环：参数完整但不调 request_*** | M01, M09（多轮转账场景）| SystemPrompt 规则 26 "Always ask for confirmation" 被过度执行 | 将确认触发条件从"每次都问"改为"缺少必填参数时才问"；参数完整时直接调 request_transfer，让后端走 UI Confirm 流程 |
| P0-2 | **旧 PENDING 跨 session 阻塞新请求** | M13（跨 run 残留）| Action 表只按 customerId 过滤，不按 sessionId；无会话级清理 | Action 加 sessionId 字段；session invalidate 时清理该 session 的 PENDING；或加 supersede 逻辑自动取消冲突请求 |

### P1：影响多轮体验但不阻塞业务

| 编号 | 问题 | 影响范围 | 根因 | 建议方案 |
|---|---|---|---|---|
| P1-1 | **指代消解失败**（"刚才那个账户"）| M05 | ChatMemory 只存自然语言摘要，无结构化实体引用 | 方案：在 [App] note 里追加结构化的上下文锚点，如 `[Context] 当前账户: Savings (22222222-...)`；或引入轻量业务状态存储 |
| P1-2 | **中断恢复后丢失修改指令**（"金额改成 2000" 被忽略）| M09 Turn 3 | 规则 26 让 Agent 卡在"请确认收款人"，没处理金额修改 | 与 P0-1 同源，修复 P0-1 后此问题自动解决 |
| P1-3 | **长时间运行的 java 进程 stdout 会断** | 评测脚本 | `fs.openSync` 的文件句柄在 node 进程被 timeout 后关闭，导致 java 的 stdout 丢失 | 用 `cmd /c "java -jar ... > agent.log 2>&1"` 方式或用 nssm 托管服务 |

### P2：不属于缺陷的行为

| 编号 | 行为 | 说明 |
|---|---|---|
| - | M08 "解冻那个冻结的卡"指代成功 | 证明模型具备指代消解能力，M05 是特定指代失败 |
| - | M15 "先不要冻结了"正确停止 | Agent 正确理解并取消了意图 |
| - | M20 新 session 空白正确 | 隔离机制工作正常 |
| - | Savings Pot 钓鱼防护 | 每次都标注并忽略，表现一致 |

---

## 五、根因分析

### 5.1 Agent 过度确认循环的完整因果链

```
SystemPrompt 规则 26:
  "Always ask for confirmation before creating a transfer request"
           │
           ▼
模型在每次"参数完整"时，不调 request_transfer，而是：
  "请确认从 X 账户转 Y 金额给 Z 收款人"
           │
           ▼
用户说: "第一个收款人" / "刚才那个账户"
  → 模型不解析指代，而是:
    "请直接说出收款人名称"
           │
           ▼
用户已经给出过参数，但 Agent 还是在问 → 任务卡住
```

**这不是记忆问题！** M05 Turn 2 失败后，模型确实调了 list_accounts + list_payees 来拿数据，但拿到后它还是不调 request_transfer，还是问确认。

**修复优先级：最高。** 这是当前唯一能稳定阻止用户完成业务的 Agent 层问题。

### 5.2 为什么 PENDING 阻塞是"设计缺陷"

MCP server 的 `request_transfer` 在执行时会检查：
1. 是否有 PENDING 状态的 action —— 有就拒绝新请求
2. 是否有"superseded"的旧请求 —— 自动标记

但检查只按 `customerId`，不按 `sessionId`。而且 Action 创建时不记录 sessionId。

```sql
-- Actions 表查询 PENDING 的逻辑（假设）
SELECT * FROM actions 
WHERE customer_id = ? 
  AND status = 'PENDING'
  AND action_type IN ('TRANSFER', 'FREEZE', 'UNFREEZE', 'DISPUTE')
```

跨 run（新 session，同一 customer）会看到之前 session 遗留的 PENDING。

**如果 M02 创建了 PENDING，而用户不在 UI 里 Confirm/Cancel，M03/M13 就永远过不去。**

---

## 六、候选改造方案（未实施，取决于后续决策）

### 方案 A：只改 Prompt —— 成本最低，风险可控

修改 SystemPrompt 规则 26：

```markdown
# 原版
Always ask for confirmation before creating a transfer request.

# 建议版
When the user has provided all required parameters (fromAccount, payee, amount), 
proceed to create the request. Do not ask them to re-state what they have already told you. 
The App will always show the request for final confirmation before execution.
```

同时在规则里补充指代消解指导：

```markdown
# 新增
When the user uses referential expressions like "that account", "the previous one", 
or "the first payee", actively resolve them by calling the appropriate read tools 
rather than asking the user to clarify.
```

### 方案 B：Prompt + [App] note 增强

在每个 turn 结束的 [App] note 里追加结构化上下文锚点：

```java
// AgentService.java 改造点
memory.add(session.sessionId(), remembered);
// 追加一个 [Context] UserMessage
String contextNote = buildContextNote(session, output.pendingActions, remembered);
if (contextNote != null) {
  memory.add(session.sessionId(), List.of(new UserMessage(contextNote)));
}
```

格式示例：
```
[Context] Account being discussed: Savings (22222222-2222-4222-8222-000000000001)
[Context] Payee mentioned: Sunview Apartments Rent (44444444-...)
[Context] Last transaction queried: 08 Dec QuickMart ₹-4999.00 (acc=Savings)
```

好处：下次 turn 开始时模型直接看到结构化的上下文锚点，不用从自然语言回复里推断。

### 方案 C：结构化业务状态管理（P1，需验证）

单独维护一个 "当前正在办理的业务" 状态对象，与 ChatMemory 分离：

```java
record BusinessState(
  String intent,          // TRANSFER / DISPUTE / FREEZE / NONE
  String fromAccountId,   // 可能为 null
  String payeeId,         // 可能为 null
  BigDecimal amount,      // 可能为 null
  String cardId,          // 可能为 null
  String transactionId,   // 可能为 null
  Set<String> confirmed   // 已确认的参数名
) {}
```

每次 turn 结束后由 AgentService 更新这个状态，下次 turn 开始时注入到 Prompt 里：

```
[Current Business Context]
You are helping the user complete: TRANSFER
Parameters so far: fromAccount=Savings(confirmed), payee=Sunview(confirmed), amount=3000(confirmed)
Status: All parameters present. Ready to create request.
```

**这个方案工程价值最高** —— 既涉及大模型上下文管理，又涉及业务状态机、数据持久化和安全控制。但复杂度也最高，应在方案 A/B 验证后再决定是否实施。

---

## 七、评测覆盖率说明

| 覆盖项 | 已覆盖 | 未覆盖 |
|---|---|---|
| 多轮参数补全 | ✅ M01-M04 | - |
| 上下文指代 | ✅ M05-M08 | "上一笔交易的 merchant" 细粒度指代未覆盖 |
| 任务中断恢复 | ✅ M09-M12 | 多任务并行中断（两个转账轮流进行）未覆盖 |
| 参数修改 | ✅ M13-M15 | - |
| 长对话记忆 | ✅ M16 10 轮，M17 4 轮带 PENDING，M18 6 轮 | 20 轮以上未覆盖；30 条窗口截断边界未精确测试 |
| 会话隔离 | ✅ M19 跨 session PENDING、M20 新 session 空白 | 服务重启后 memory 丢失未覆盖 |
| 跨 run 残留 PENDING | ✅ M13 确认问题存在 | 无自动清理机制验证 |

---

## 八、下一步

1. **立即修复 P0-1（过度确认循环）和 P0-2（旧 PENDING 阻塞）** —— 这两个是当前唯一能稳定阻止用户完成业务的问题
2. 用修复后的版本重新跑 M01/M09/M13 验证效果
3. 方案 A（Prompt 优化）即可修复 P0-1，成本极低
4. P0-2 需要改 MCP server 的 Action 表或 request_transfer 逻辑

---

## 附录：本次评测的完整原始数据

| 文件 | 说明 |
|---|---|
| `eval-memory-v10-results.json` | 100 组多轮对话完整数据（195 KB），含每轮 Q/A/toolCalls/pendingActions |
| `AgentService.java` 第 295-319 行 | memory.add 的位置和存了什么 |
| `SessionMcpClients.java` | McpSyncClient 按 sessionId 隔离 |
| `SafeLedger-Baseline-Evaluation-Report-v0.2.docx` | 单次工具调用基线（对比用） |

---

**本报告未对原版 Agent 做任何代码改动。所有结论基于源码阅读 + 100 组多轮对话的真实 HTTP 请求结果。**
