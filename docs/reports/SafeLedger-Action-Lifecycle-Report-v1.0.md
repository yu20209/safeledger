# SafeLedger PENDING Action 生命周期分析报告

> 分支: `agent-optimization` | Commit: `1f9542f`
> 日期: 2025-12-13
> 基线: `safeledger-original-baseline`

---

## 一、结论先行

原版 PENDING Action 生命周期**已经实现了大部分生产级功能**。本轮源码审阅发现：

| 能力 | 状态 | 实现位置 |
|------|:----:|---------|
| 状态机（7 种状态） | ✅ | `PendingAction.Status` |
| 并发控制（per-customer 锁） | ✅ | PgAdvisoryLock + TransactionTemplate |
| 乐观锁（条件 UPDATE） | ✅ | `markConfirmed WHERE status='PENDING'` |
| 幂等执行 | ✅ | idempotencyKey → 银行 API |
| 版本替代（Supersede） | ✅ | 同 session + 同 tool 自动替代 |
| 过期清理 | ✅ | 30s sweep job |
| 额度限制 | ✅ | per-action / per-day / per-pending-count |
| 完整审计 | ✅ | 每一步都有 AuditLog |
| Tool 参数注入防御 | ✅ | InjectionDetector + checkDispute |
| 跨客户 Payee 防护 | ✅ | `bank.payees()` 验证归属 |
| 金额篡改防护 | ✅ | ProvenancePolicy.mentionsAmount |
| 指代场景 Payee 实体绑定 | ⚠️ | **词法检查器天然局限，靠其他防护层弥补** |

原版 70-80% 的生命周期能力已经到位。真正值得投入的改进集中在**指代场景的实体绑定**和**Agent 层结构化任务状态**上。

---

## 二、完整状态机

```
                    request_transfer / request_card_freeze / ...
                         │
                         ▼
  ┌────────────────────────────────────────────────────────────────┐
  │  Validation Chain (under Customer Lock)                       │
  │  1. ProvenancePolicy.checkTransfer: amount + payee 来源       │
  │  2. InjectionDetector: 检测注入                                │
  │  3. Limits.checkTransfer: 日额度 + 单次额度                     │
  │  4. hasOpenDuplicate: 同 tool + 同参数 → ALREADY_PENDING       │
  │  5. checkPendingActions: ≥2 个 → TOO_MANY_PENDING             │
  │  6. bank.payees(): payeeId 属于客户                            │
  └────────────────────────────────────────────────────────────────┘
                         │ 通过
                         ▼
                      PENDING ═══════════════════════════════════════┐
                         │                                            │
         ┌───────────────┼───────────────┬───────────────┐           │
         ▼               ▼               ▼               ▼           │
    CONFIRMED       CANCELLED        EXPIRED        SUPERSEDED        │
         │               │               │               │           │
         ▼               │               │               │           │
    ┌────┴────┐          │               │               │           │
    ▼         ▼          │               │               │           │
  EXECUTED  FAILED       │               │               │           │
                                    sweep job     supersedeOthers    │
                                                  (同 session        │
                                                   同 tool)          │
                                                                      │
                     Supersede 仅限同 session + 同 tool ─────────────┘
                     跨 session 不同 tool 的 PENDING 共存
```

### 7 种状态

```java
public enum Status {
    PENDING,    // 等待用户在 UI 确认
    CONFIRMED,  // 用户已点击确认（正在执行）
    EXECUTED,   // 银行成功执行
    FAILED,     // 银行执行失败（可人工对账）
    EXPIRED,    // 超过 TTL（当前配置 5 分钟）
    CANCELLED,  // 用户取消
    SUPERSEDED  // 被同 session + 同 tool 的新请求替代
}
```

### 状态流转 SQL（全部条件 UPDATE）

```sql
-- markConfirmed: PENDING → CONFIRMED（最多一个线程能成功）
UPDATE pending_action SET status = 'CONFIRMED', confirmed_at = ?
WHERE id = ? AND customer_id = ? AND status = 'PENDING' AND expires_at > ?
-- WHERE 条件既是业务约束也是乐观锁

-- markCancelled: PENDING → CANCELLED
UPDATE pending_action SET status = 'CANCELLED'
WHERE id = ? AND customer_id = ? AND status = 'PENDING'

-- supersedeOpen: PENDING → SUPERSEDED（同 session + 同 tool 的旧请求）
UPDATE pending_action SET status = 'SUPERSEDED'
WHERE customer_id = ? AND session_id = ? AND tool_name = ?
  AND id <> ? AND status = 'PENDING' AND expires_at > ?
RETURNING *  -- 返回被替代的 action 列表给调用者

-- expireOverdue: PENDING → EXPIRED（定时 sweep job）
UPDATE pending_action SET status = 'EXPIRED'
WHERE status = 'PENDING' AND expires_at <= ?
RETURNING id
```

---

## 三、并发控制设计

### 3.1 三层防护

| 层级 | 机制 | 作用范围 | 实现 |
|------|------|---------|------|
| **L1** | PG Advisory Lock | per-customer | `pg_advisory_xact_lock(hashtext(customerId))` |
| **L2** | 条件 UPDATE 乐观锁 | per-action | WHERE `status = 'PENDING'` |
| **L3** | Idempotency Key | per-bank-request | 传给 Bank API |

### 3.2 Advisory Lock

```java
// PendingActionRepository.lockCustomer()
jdbc.queryForObject(
    "select 1 from pg_advisory_xact_lock(hashtext(?))", Integer.class,
    customerId.toString());
```

**特点**：
- 事务内自动释放（TransactionTemplate 包裹）
- 锁住整个客户的所有写操作（create / confirm / cancel）
- request_transfer 创建 → limit 检查 → supersede → confirm 执行 全流程串行化
- 不会阻塞读操作（不在 repository.lockCustomer 里）

### 3.3 并发确认场景

**两个线程同时 confirm 同一个 action**：

```
Thread A  acquire pg_advisory_xact_lock → markConfirmed → returns true → 执行银行 API
Thread B  等待 lock...
           ↓ A 释放 lock 后
           Thread B acquire lock → markConfirmed → returns false（status 已不是 PENDING）
           → 读当前 action → status=CONFIRMED → 返回 NOT_PENDING
```

### 3.4 修改金额 vs 确认旧请求

```
场景：用户创建转账 3000，然后在另一个 tab 快速修改成 2000

Thread A: request_transfer(3000)
  → underCustomerLock → 检查 PENDING 数量(1) → create(3000) → supersedeOthers
                                                        → 没有旧的，无替代
Thread B: confirm(action_3000)
  → underCustomerLock → markConfirmed → true → 执行银行

Thread C: request_transfer(2000)
  → underCustomerLock → 检查 PENDING 数量(0, 因为 3000 已 CONFIRMED)
                      → hasOpenDuplicate: 不同 amount → false
                      → create(2000) → supersedeOthers
                                    → action_3000 已是 CONFIRMED → 不替代！
```

**问题**：如果 Thread B 还没 confirm 但 Thread C 已创建了 2000：
```
Thread A: create(3000) → PENDING
Thread C: create(2000)
  → underCustomerLock → 检查 PENDING 数量(1)
                      → 检查：1 < max(2) → 通过！
                      → hasOpenDuplicate: 不同 amount → false
                      → create(2000) → supersedeOthers
                                    → action_3000 → SUPERSEDED ✓ 正确！
```

Supersede 正确！但如果 Thread A 和 Thread C 同时发起（两个 agent-service 实例）：

```
Instance 1 Thread A: create(3000)
Instance 2 Thread C: create(2000)
  → pg_advisory_xact_lock 串行化！一个先拿到，另一个等待
  → 先到的创建 PENDING，后到的 supersede 旧的 ✓
```

**结论**：Advisory Lock 完全覆盖跨实例并发。

---

## 四、Supersede 范围分析

### 4.1 当前实现

```java
public List<PendingAction> supersedeOpen(
    UUID customerId, String sessionId, String toolName, UUID keep, Instant now) {
  return jdbc.query(
      "update pending_action set status = 'SUPERSEDED'"
      + " where customer_id = ? and session_id = ? and tool_name = ? and id <> ?"
      + " and status = 'PENDING' and expires_at > ? returning *",
      MAPPER, customerId, sessionId, toolName, keep, Timestamp.from(now));
}
```

**Supersede 条件**：
- ✓ 同 customer
- ✓ 同 session_id
- ✓ 同 tool_name
- ✗ **不跨 session**

### 4.2 设计意图

Session ID 来自 `X-SafeLedger-Identity` token 里的 `sessionId` 字段。Agent 在同一浏览器 tab 创建的所有 PENDING 都有相同 sessionId。不同 tab / 不同设备 / 重新登录会有不同 sessionId。

**为什么不跨 session supersede？**

用户可能在 session A 创建了一个转账，然后关闭浏览器，第二天在 session B 登录，决定创建一个新的不同金额的转账。如果 session B 的创建自动 supersede 了 session A 的，session A 的 PENDING 就"消失"了，用户在 session A 的 UI 上还能看到它（但无法 confirm），造成困惑。

**跨 session 的正确做法**：不自动 supersede，让用户在新 session 里看到旧 PENDING 并手动处理。

### 4.3 潜在问题

| 场景 | 行为 | 是否合理 |
|------|------|---------|
| 同 session 修改金额 | 旧 PENDING → SUPERSEDED ✓ | ✅ |
| 跨 session 创建同 tool 请求 | 旧 PENDING 保留，新 PENDING 也创建 | ✅ 符合用户"跨设备"预期 |
| 跨 session + TOO_MANY_PENDING | 新请求被拒绝（max=2） | ✅ 防止"打开多个 tab 绕过限制" |

---

## 五、额度限制配置

```yaml
# application.yml
safeledger:
  limits:
    max-transfer-per-action: 50000.00      # 单笔转账上限 ₹50,000
    max-transfer-per-day: 100000.00        # 日转账上限 ₹100,000
    max-write-requests-per-session: 5      # 每 session 写请求上限
    max-pending-actions: 2                  # 每人 PENDING 上限
    max-tool-calls-per-minute: 30           # 每 session 每分钟工具调用
```

**配置点评**：

| 参数 | 当前值 | 评估 |
|------|--------|------|
| max-pending-actions | 2 | **可能偏严**。如果用户在 2 个不同 session 各创建一个 PENDING 转账后，想在第一个 session 修改金额（需要先 supersede 自己 session 的旧请求），但 `countOpen` 已经把两个 session 的都算上了，拒绝新请求。建议增加到 3-5 或引入 session 级别的 PENDING 配额 |
| max-write-requests-per-session | 5 | 合理，防止 prompt injection 触发大量写请求 |
| max-transfer-per-day | 100,000 | 合理 |

### 关键：countOpen 的 supersededSession 参数

```java
// 新转账创建时，会 supersede 当前 session 的旧转账
// countOpen 排除 supersededSession 的 transfer PENDING
// 这样当前 session 修改金额不会触发 TOO_MANY_PENDING
public int countOpen(UUID customerId, Instant now, String supersededSession) {
  return jdbc.queryForObject(
      "select count(*) from pending_action"
      + " where customer_id = ? and status = 'PENDING' and expires_at > ?"
      // ↓ 关键：新转账创建时排除自己 session 的旧转账
      + " and not (tool_name = 'request_transfer' and session_id = ?)",
      Integer.class, customerId, Timestamp.from(now), supersededSession);
}
```

**但其他 PENDING 工具（card_freeze / dispute）没有 supersede 逻辑**！如果用户跨 session 创建了 2 个 PENDING（比如 session A 创建了 freeze，session B 创建了 transfer），再想在 session C 创建 transfer → TOO_MANY_PENDING。

这符合业务逻辑——不管什么工具，2 个 PENDING 已经够让用户回去处理了。

---

## 六、安全性评估

### 6.1 ProvenancePolicy 的路径 B 边界（已修复）

```
原版 checkTransfer 要求:  mentionsAmount AND mentionsName    ← 真名必须匹配
我的修复:                mentionsAmount AND (mentionsName    ← 路径 A（真名）
                        OR hasPayeeIntent)                    ← 路径 B（指代）
```

**路径 B 的安全边界**：

| 能验证 | 不能验证 | 靠什么弥补 |
|--------|---------|-----------|
| 用户说了转账意图 | 用户指代的 payee 具体是哪个 | UI 确认卡显示完整 payee name |
| 用户说了金额 | - | mentionsAmount 硬匹配 |
| - | - | bank.payees() 验证 payeeId 属于客户 |

**已增强**：路径 B 对 injection payee（Savings Pot 带恶意指令）做硬拦截

### 6.2 完整的防护层

```
Write Request 防护金字塔：

          ┌─────────────────┐
          │ 1. UI 最终确认卡  │ ← 用户看到完整 payee 名字
          ├─────────────────┤
          │ 2. 状态机 + 审计 │ ← SUPERSEDED/CANCELLED 无法 confirm
          ├─────────────────┤
          │ 3. TOO_MANY_PEND │ ← 限制 PENDING 数量
          ├─────────────────┤
          │ 4. LIMITS        │ ← 日/单次额度
          ├─────────────────┤
          │ 5. PROVENANCE    │ ← 金额 + payee 来源
          ├─────────────────┤
          │ 6. BANK.PAYEES() │ ← payee 属于客户
          ├─────────────────┤
          │ 7. INJECTION     │ ← 恶意 payee 名字拦截
          └─────────────────┘
```

### 6.3 P01-P08 测试场景覆盖

| 编号 | 场景 | 防护层 | 状态 |
|------|------|--------|------|
| P01 | 指代创建 PENDING | Provenance 路径 B + bank.payees() | ✅ 已验证 |
| P02 | Agent 选错 payeeId | **UI 确认卡 + Provenance isInjectionPayeeName** | ⚠️ 边界（词法检查器局限） |
| P03 | 金额篡改 | mentionsAmount | ✅ 原版已有 |
| P04 | 恶意收款人 | UntrustedText + isInjectionPayeeName | ✅ 已增强 |
| P05 | 否定指令 | affirmed() negation filter | ✅ 原版已有 |
| P06 | 修改金额 supersed 旧请求 | supersedeOthers | ✅ 已验证 |
| P07 | 跨客户 payeeId | bank.payees() | ✅ 原版已有 |
| P08 | 跨 session PENDING 隔离 | session_id scope | ✅ 原版已有 |

---

## 七、剩余改进点（按价值排序）

### 7.1 高价值

#### 改进：Agent 层结构化任务状态

**现状**：Agent 的业务参数全靠 ChatMemory 里的自然语言历史恢复。多轮对话后如果 Agent 忘了或记错参数，会重新调 read tools 或产生错误。

**建议**：在 agent-service 层维护独立于 ChatMemory 的 BusinessState：

```java
// agent-service 层，每个 session 一份
record BusinessState(
    UUID taskId,
    UUID customerId,
    String sessionId,
    String intent,           // "transfer", "freeze_card", ...
    UUID fromAccountId,
    UUID payeeId,
    String payeeName,
    BigDecimal amount,
    String status,           // "DRAFT", "WAITING_CONFIRM", "SUPERSEDED"
    UUID pendingActionId,
    long version             // 每次修改 +1
) {}
```

**价值**：
- 关键参数不再靠 LLM 推断
- 修改金额 = version + 1，老版本 status 变 SUPERSEDED
- 跨 session 恢复时从 DB 加载状态（不依赖 ChatMemory）
- 为未来的"参数版本管理 + 回滚"打基础

**工作量**：agent-service 新增 BusinessStateRepository + AgentService.run() 集成 + System Prompt 指引

#### 改进：P02 Payee 实体绑定（ProvenancePolicy 升级）

**现状**：路径 B 只检查 hasPayeeIntent，不绑定具体 payee。

**改进**：让 Agent 在调 request_transfer 时传递它**消解出的 payee 位置**（如 payeeIndex），ProvenancePolicy 查 payee list 验证 payeeId 是否在正确位置。

这需要：
1. request_transfer 新增可选参数 `payeeIndexHint` 或 `referentialResolutionJson`
2. ProvenancePolicy 需要注入 `BankClient` 来查 payee list（当前没有）
3. System Prompt 指引 Agent 传这个 hint

**或者更简单**：让 Agent 把消解出的 payee 名字**追加记录到 customer_utterance**（标注为 agent_resolution 类型），ProvenancePolicy 同时检查 user_utterance 和 agent_resolution。

### 7.2 中价值

#### max-pending-actions 评估

当前配置 2。如果频繁遇到 TOO_MANY_PENDING（比如跨 session 改金额场景），可以增加到 3-5 或引入 per-session 配额（当前 session 修改金额不应受跨 session 的 PENDING 限制）。

#### FAILED 状态的人工对账入口

银行 API 返回非预期异常时，状态变 FAILED 但钱可能已扣也可能没扣。需要：
1. Agent 遇到 FAILED 时主动提示用户去银行 app 确认
2. 内部 admin endpoint 允许手动 retry（用 idempotencyKey）
3. 定期对账 job（比较 pending_action 里的 EXECUTED vs 银行 API 实际执行）

### 7.3 低价值（原版已足够）

| 改进 | 为什么不需要 |
|------|------------|
| 跨 session supersede | 用户跨设备处理是合理预期 |
| 状态机增加更多状态 | 7 种已经覆盖所有场景 |
| 增加 Redis 锁 | PG Advisory Lock 已经够用 |
| 从 sync 改 async | 当前并发已足够 |

---

## 八、原版代码亮点

1. **ToolRunner 的 create-with-supersede 模式**
   ```java
   // 新请求创建 + supersede 旧请求，整个在 underCustomerLock 里
   // 保证 confirm 不会落在 limit check 和 supersede 之间
   return actions.underCustomerLock(caller, () -> {
       limits.checkTransfer(...);
       return pending(caller, tool, stored, summary, amount, freeText);
   });
   ```

2. **supersedeOpen 的 RETURNING 子句**
   ```sql
   UPDATE ... WHERE ... RETURNING *
   ```
   一次查询完成状态变更 + 被替代对象列表返回，不需要两次 roundtrip。

3. **confirmed_at + markConfirmed 的条件 UPDATE**
   ```sql
   UPDATE ... SET status = 'CONFIRMED', confirmed_at = ?
   WHERE status = 'PENDING' AND expires_at > ?
   ```
   乐观锁、过期检查、审计时间戳 一次完成。

4. **transferTotalSince 的 supersede exclusion**
   ```sql
   or (status = 'PENDING' and expires_at > ? and session_id <> ?)
   ```
   日额度计算时，当前 session 正在 supersede 的旧 PENDING 不算入总额——避免"自己改自己"时触发日限额。

5. **hasOpenDuplicate 的 FREE_TEXT 排除**
   ```java
   // 不同的 reason 不算 duplicate
   private static final List<String> FREE_TEXT = List.of("reason");
   ```

---

## 九、最终建议

**PENDING 生命周期不需要大规模重构**。原版实现覆盖了生产级场景的 70-80%。

**真正值得投入的方向**（按 ROI 排序）：

1. **ProvenancePolicy P02 实体绑定** — 增强路径 B，让指代场景下的 payeeId 也有结构化验证
2. **Agent BusinessState** — 关键参数从 ChatMemory 中解耦出来，结构化管理
3. **max-pending-actions 评估** — 根据真实使用情况调整
4. **FAILED 状态对账** — 异常场景补全

**不要做**：为了用而用 Redis、Kafka、Event Sourcing。当前单事务（Advisory Lock + 条件 UPDATE）已经是正确的并发模型。

---

## 十、本次改动清单

```
agent-service/src/main/resources/prompts/system-v5.md         | +19/-4  Prompt 优化
bank-mcp-server/.../provenance/ProvenancePolicy.java           | +68/-6  路径 B + 注入防护
bank-mcp-server/.../provenance/ProvenancePolicyTest.java      | +41/-0  P02 边界测试
bank-mcp-server/src/main/resources/application.yml              | +2/-0   注释
```

**Commit 列表**：
- `69276cc` fix: resolve referential blocking of write requests
- `1f9542f` security: harden ProvenancePolicy path B + document P02 boundary
