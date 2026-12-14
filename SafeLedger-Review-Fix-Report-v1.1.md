# SafeLedger 复查整改报告 v1.1

- 基线提交：`9380eda`
- 整改日期：2026-12-14
- 验证环境：Windows + JDK 25 + Maven 3.9.4（本地无 Docker 守护进程）

---

## 一、本轮整改范围

按复查意见，只做缺陷修复与验收，不新增业务功能。

| 编号 | 问题 | 状态 |
|------|------|------|
| 1 | CI 阻塞：`api/bank-api.yaml` 过期（缺 `GET /transfers/by-idempotency/{key}`） | 已修复（本地无法起 Docker，需 CI 复验） |
| 2 | Recovery 租约所有权不严格（`OR recovery_claim IS NULL`） | 已修复 |
| 3 | BusinessState 与 PendingAction 未形成可靠关联 | 已修复 |
| 4 | 指代解析未过滤否定/纠正表达 | 已修复 |
| 5 | Agent 完成状态误把 `WAITING_CONFIRM` 当作已完成 | 已修复 |
| 6 | Agent 未在推理前注入 BusinessState | 已修复 |
| 7 | `node_modules` 被纳入版本控制 | 已修复 |
| 8 | 缺少 Recovery / Referent 专项测试 | 部分完成（Referent 单元测试已加） |

---

## 二、逐项修改说明

### 1. OpenAPI 文档过期（CI 阻塞点）

`api/bank-api.yaml` 缺少 `GET /transfers/by-idempotency/{key}`。已补充该路径定义（path 参数 `key` + header `X-Customer-Id`，响应 `TransferResponse`）。

> 本地无法执行 `mvn -pl mock-bank-api verify -Dopenapi.update=true`：本机 Docker 守护进程未运行，Testcontainers 无法启动应用上下文。该验证需在 GitHub Actions 上完成。

### 2. Recovery 租约所有权（`PendingActionRepository.java`）

| 方法 | 修改前 | 修改后 |
|------|--------|--------|
| `claimRecoveryLease` | 仅 `id` + 租约过期 | 增加 `status IN ('UNKNOWN','CONFIRMED')` 守卫，避免认领已终结的行 |
| `recoverUnknown` | `recovery_claim = ? OR recovery_claim IS NULL` | 严格 `recovery_claim = ? AND recovery_claim_expires_at > now`，去掉 NULL 兜底 |
| `incrementRetry` | 先 SELECT 再 UPDATE（丢失更新），无租约过期校验 | 单条 `UPDATE ... RETURNING`，`retry_count = retry_count + 1` 原子递增，退避在 SQL 内计算（30s·2ⁿ，上限 24h），含租约过期校验，失败返回 `-1` |

`PendingActionService.reconcileOne / executeAndFinish`：所有终态写入都检查更新行数是否等于 1，否则视为“租约已被他人接管”，不再写审计、不再返回成功。

**验收对应**：旧 Token 更新 0 行；无租约更新 0 行；有效 Token 更新 1 行；并发恢复至多一个有效持有者。

### 3. BusinessState ↔ PendingAction 原子闭环

新增迁移 `V8__action_business_state_link.sql`：

```sql
ALTER TABLE pending_action ADD COLUMN business_state_id UUID;
ALTER TABLE pending_action ADD COLUMN business_state_version INTEGER;
```

`BusinessRepository` 新增：

- `linkPendingAction(...)`：在**创建 Action 的同一事务内**写入业务参数，`version = version + 1` 并用 `WHERE version = expected` 做乐观锁；冲突抛异常 → 整个事务（含 Action 插入）回滚。
- `linkActionToState(...)`：把 `business_state_id` / `business_state_version` 反向写到 Action 行。
- `findActionStateLink(...)`：Confirm 时读取该关联。
- `syncActionStatus(...)`：终态回写 BusinessState，带 `pending_action_id = ?` 守卫，旧 Action 不会覆盖新 Action 的状态。

`WriteTools.createPending`：Action 创建后立即绑定 BusinessState；绑定失败抛 `BUSINESS_STATE_UNAVAILABLE` 并回滚，不再“写失败也继续创建请求”。

`PendingActionService.confirm`：优先使用 Action 上记录的 `business_state_id + version` 校验（存在性、`pendingActionId == actionId`、版本一致、非 CANCELLED/SUPERSEDED），不再信任“会话最新状态”；无关联的旧/内部路径保留会话级校验（已移除原先 `pendingActionId == null && WAITING_CONFIRM` 继续放行的漏洞分支）。

### 4. 指代解析否定与纠正（`ReferentResolver.java`）

- 按中英文标点与转折词分句（含中文逗号、`但是/不过/而是`）。
- 子句内识别否定词（`不要/不是/不用/除了/别`，`not/n't/never/except/other than`），否定子句不参与选择。
- 最新一句话优先；同一句出现多个不同序号 → `UNRESOLVED`（要求澄清），不再“先扫到谁算谁”。

用例结果（`ReferentResolverTest`，9/9 通过）：

| 输入 | 结果 |
|------|------|
| 给第一个收款人转账 | index 0 |
| 给第三个收款人转账 | index 2 |
| 不要第一个收款人，给第三个收款人转账 | index 2 |
| 不是第一个收款人，是第二个收款人 | index 1 |
| 不要第一个收款人 | UNRESOLVED（不自动选择） |
| 给第一个还是第三个收款人转账 | UNRESOLVED（冲突） |
| 给第二个（最新）/ 给第一个（较早） | index 1（最新优先） |

### 5. Agent 完成状态分类（`AgentService.classifyBusinessStateCompletion`）

`WAITING_CONFIRM` 不再归入 `TASK_EXECUTED_OR_DONE`，改为独立分类：

| BusinessState.status | 分类 |
|----------------------|------|
| EXECUTED | TASK_EXECUTED |
| FAILED | TASK_FAILED |
| UNKNOWN | TASK_UNKNOWN_RESULT |
| REVIEW_REQUIRED | TASK_REVIEW_REQUIRED |
| CANCELLED / SUPERSEDED / EXPIRED | TASK_CLOSED |
| CONFIRMING | TASK_EXECUTING |
| WAITING_CONFIRM | TASK_AWAITING_CONFIRMATION |
| PARAMS_READY | TASK_PARAMS_READY |

### 6. Agent 推理前的可信状态注入（`AgentService`）

- `trustedStateContext()`：模型调用前读取 BusinessState，作为**独立 SystemMessage** 注入（不写入 ChatMemory，模型不可修改），并附带“WAITING_CONFIRM 不得说已转账 / UNKNOWN 不得说成功或失败”的规则。
- `claimsCompletion()`：当后端状态为 `WAITING_CONFIRM` 或 `UNKNOWN`，而模型回复断言已转账/已完成时，**重写回复**为与后端一致的事实描述。

### 7. 仓库整理

- `.gitignore` 增加 `node_modules/`、`npm-debug.log*`、`yarn-error.log*`。
- `git rm -r --cached node_modules`：从索引移除 373 个被误提交的依赖文件（本地目录保留）。

---

## 三、本地验证结果

| 检查项 | 结果 |
|--------|------|
| `mvn compile`（3 模块） | ✅ 通过 |
| `mvn test`（mock-bank-api） | ✅ 0 tests（本模块无单元测试） |
| `mvn test`（bank-mcp-server） | ✅ 56 passed |
| `mvn test`（agent-service） | ✅ 10 passed |
| `ReferentResolverTest` | ✅ 9/9 passed |
| `mvn test-compile`（含全部 IT 源码） | ✅ 通过 |
| `mvn package -DskipTests`（3 模块） | ✅ 通过 |
| `mvn verify`（Testcontainers IT） | ⛔ 本地未执行：Docker 守护进程不可用 |

> 说明：本机未安装可运行的 Docker Desktop/daemon，`mvn verify` 的集成测试阶段无法在本地执行。CI（GitHub Actions，带 Docker）是唯一可完成 `OpenApiIT`、`PendingActionIT`、`RecoveryIT` 等验证的环境。在 CI 全绿之前，不能宣称集成测试已通过。

---

## 四、仍未完成（明确列出，不做超出实现的承诺）

| 项 | 说明 |
|----|------|
| `OpenApiIT` 结果 | 本地无法验证，需 CI 复验 yaml 与生成结果完全一致 |
| RecoveryIT / BusinessStateIT | 需要 Testcontainers，本轮未新增；租约逻辑已按严格条件实现，但缺少自动化用例证明 |
| 快照 `sourceTurnId` 绑定 | 仍按 `created_at DESC` 取最新快照；`payeeIndex + snapshotId` 已随 BusinessState 持久化，但尚未记录“用户实际看到的是哪一版快照” |
| ChatMemory 持久化 | 仍为 `InMemoryChatMemoryRepository`，服务重启会丢失自然语言历史（业务事实已落库于 BusinessState/PendingAction） |
| 跨实例并发 | Agent 的 turn 锁是 JVM 内 `ReentrantLock`，多实例部署需改为数据库 Advisory Lock |
| Provenance 跨请求参数拼接 | 未引入 businessStateId 级别的参数归属校验，金额与收款人仍可能在多轮中被组合 |
| 单实例假设 | 当前只保证单 Agent 实例下的同 session 串行化 |

---

## 五、结论

本轮修复了复查指出的三个 P0 安全缺陷（Recovery 租约所有权、BusinessState 关联、指代否定解析）以及两个 Agent 状态诚实性问题，并清理了仓库中的依赖误提交。

**当前状态：代码层修复完成并通过本地编译/单元测试；集成测试需在带 Docker 的 CI 环境完成验证。** 在 CI 全绿前，`master` 仍为候选交付版本，不应作为已验收版本对外声明。
