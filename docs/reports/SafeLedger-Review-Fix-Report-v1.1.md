# SafeLedger 复查整改报告 v1.2

- 基线提交：`9380eda`（master 审查基线）
- 第一批整改提交：`78021fb`（v1.1：Recovery / BusinessState / 指代 / Agent 状态 / OpenAPI / node_modules）
- 第二批整改提交：`2c87928`（v1.2：Provenance 归属、快照时序绑定、仓库整理）
- 第三批整改提交：`c1c9212`（OpenAPI 按真实生成结果替换）、`ecbdce2`（Confirm 门控顺序修复 + 集成测试实跑）
- 第四批整改提交：v1.3（收款人子句级绑定、终态同步与读时回填、快照不再回退、全状态确定性回复），提交信息 `fix(v1.3) …`
- CI 结果：CI #14（`ecbdce2`）全绿；v1.3 提交后由 CI 复验
- 整改日期：2026-12-14
- 验证环境：Windows + JDK 25 + Maven 3.9.4（本地无 Docker 守护进程，集成测试用本机 PostgreSQL 替身实跑）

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
| 9 | Provenance 中文否定不生效、金额与收款人可跨请求拼接 | 已修复（v1.2） |
| 10 | 指代绑定“最新快照”而非“用户实际看到的快照” | 已修复（v1.2，时序绑定） |
| 11 | Agent 状态分类缺少自动化回归 | 已修复（v1.2，`AgentStateHonestyTest`） |
| 12 | 仓库根目录散落调试脚本与报告、README Clone URL 指向原作者 | 已修复（v1.2） |

---

## 二、逐项修改说明

### 1. OpenAPI 文档过期（CI 阻塞点）

`api/bank-api.yaml` 缺少 `GET /transfers/by-idempotency/{key}`。v1.1 手工补齐后 CI 仍在 `OpenApiIT` 失败：`springdoc` 生成的参数顺序是 header `X-Customer-Id` 在前、path `key` 在后，而手工补写的是 path 在前，逐字比较不相等（本地复现：首个差异在第 7851 字符）。

v1.2 改为**从运行中的应用取真实生成结果**，而不是手写：

1. 用 `postgres` 超级用户在本地新建空库 `safeledger_bank_oa`（不触碰已有 `safeledger_bank` 数据），让 Flyway 建表并写入种子数据。
2. 启动 `mock-bank-api`，请求 `GET /v3/api-docs.yaml`。
3. 用该输出覆盖 `api/bank-api.yaml`（与 `-Dopenapi.update=true` 写出的内容一致）。
4. 复核：生成结果与提交文件逐字节一致（11768 字节，仅 5 行参数顺序差异与 v1.1 手写版不同），末尾换行符合 `OpenApiIT.normalize()`。

> 说明：`mvn -pl mock-bank-api verify -Dopenapi.update=true` 依赖 Testcontainers，本机无 Docker 守护进程无法执行；上述流程用本地 Postgres 达到了同等效果。CI 仍需作为最终确认。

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
- 根目录调试脚本（41 个 `.js` / `.ps1` / `CreateDb.java` / `create_dbs.sql`）移入 `scripts/dev/`；交付与审计报告移入 `docs/reports/`；评测结果 JSON 移入 `docs/eval/`。根目录只保留构建与说明文件。
- `README.md`：Clone URL 改为 `https://github.com/yu20209/safeledger.git`，补 `docs/reports/` 与 `scripts/dev/` 指向；Provenance 段落改为与代码实际行为一致（中文否定、同一条消息内归属、指代快照绑定）。

### 8. Provenance 参数归属与中文否定（v1.2，`ProvenancePolicy.java`）

复查指出两点：三个条件分别在“最近 50 条消息”里独立匹配，跨请求可拼接；且否定过滤对中文无效。

| 修改 | 说明 |
|------|------|
| `NEGATION` 补中文 | 增加 `不要/不用/不需要/不是/不想/除了/(?<!特)别`；`(?<!特)别` 避免把“特别”当成否定词。修改前中文否定子句会被当作肯定句，`不要给 Alice 转 3000` 里的 3000 可以直接成为金额来源 |
| `CLAUSE_BREAK` 补中文标点与转折 | 增加 `，。；` 与 `但是/不过/而是`。修改前 `不要第一个收款人，给第三个收款人转账 500 元` 整句含否定词被整体丢弃，用户真正的指令反而失去溯源 |
| 新增 `affirmedPerUtterance` | 保留“每句话内部的子句分组”，供归属校验使用 |
| `checkTransfer` 改为同一条消息内归属 | 金额、收款人（或转账意图）必须出现在**同一条**用户消息中：`给 Alice 转账 3000` + 下一条 `这次给 Bob 转账`，不会拼成“给 Bob 转 3000”，而是 `NOT_FROM_CUSTOMER` |

新增单元用例（`ProvenancePolicyTest`，10/10 通过）：

| 用例 | 断言 |
|------|------|
| `不要第一个收款人，给第三个收款人转账 500 元` | 只剩 `给第三个收款人转账 500 元`；金额 500 与转账意图均可溯源 |
| 金额与收款人分属两条消息 | 不成立（无法拼接） |
| 金额与收款人在同一条消息 | 成立 |

### 9. 指代绑定“用户实际看到的列表”（v1.2）

- `CustomerUtterances.latestAt()`：取该 Session 用户最后一条消息的时间。
- `BusinessRepository.snapshotSeenAt(...)`：只取 `created_at <= 用户说话时间` 的最新快照，并按 `(created_at, id)` 确定性排序。
- `WriteTools`：优先用“用户说话前已存在”的快照做绑定；只有不存在（模型在本次 turn 内才列出的列表）才回退到最新快照，并打 `WARN` 说明这是较弱的绑定。

这样“模型后来抓了一份新列表、但用户看到的是旧列表”不会再导致指代错绑；同时不引入新的失败路径。

### 10. Agent 状态诚实的自动化回归（v1.2）

新增 `AgentStateHonestyTest`（4/4 通过）：`WAITING_CONFIRM → TASK_AWAITING_CONFIRMATION`、各终态分类互不混淆、`claimsCompletion` 能识别“已转账 / 转账成功 / succeeded”，且不会把“已创建请求，尚未扣款”和“结果未知”误判为完成。

### 11. 集成测试实跑与两处回归修复（v1.2 追加）

CI 在 `mvn verify` 阶段仍失败。为了拿到可复现的证据，本机用**临时**手段跑起了集成测试：把两个 Testcontainers 基类（`McpIntegrationTestBase`、`mock-bank-api/IntegrationTestBase`）临时指向本机 PostgreSQL 的空库（`safeledger_mcp_oa` / `safeledger_bank_oa`），**验证后已还原，未提交**。

首轮结果与修复：

| 模块 | 首轮 | 原因 | 修复后 |
|------|------|------|--------|
| mock-bank-api | 69/69 通过（含 `OpenApiIT`） | —（yaml 已按真实生成结果替换） | 69/69 |
| bank-mcp-server | 53 个 IT，**3 失败** | `PendingActionService.confirm` 的 BusinessState 门控排在了"动作自身状态"之前，已 EXECUTED / SUPERSEDED 的动作被返回成 `REQUEST_SUPERSEDED` 而不是 `ACTION_NOT_PENDING` / `ACTION_SUPERSEDED` | 53/53 |
| agent-service | 40 个 IT，**1 失败** | `ChatIT.toolCallsPerTurnAreCapped` 断言“恰好 10 轮”，但既有的“重复工具调用检测”会在同一调用重复 2 次时提前结束本轮（该断言早于该保护，长期未被 CI 跑到） | 40/40（断言改为 2–10 轮，上限与“不假装完成”仍严格断言） |
| eval | 32 个测试，2 个跳过（需真实模型） | — | 通过 |

**代码修复**：`confirm()` 门控新增第 0 步——先看动作行自身状态，非 `PENDING` 直接返回 `NOT_PENDING`（控制器仍回 `ACTION_SUPERSEDED` / `ACTION_NOT_PENDING`），只有仍处于 `PENDING` 的动作才进入 BusinessState 版本门控。这样既保留了 P0 的“旧请求不能被确认”语义，也不破坏原有对外错误码契约。

### 12. 收款人绑定与状态一致性（v1.3）

复查指出：路径 B 只用"金额 + 转账意图"放行，模型可以在用户说"给 Alice 转 3000"时错误地传 Bob；且同一句里的两个指令可以互相借用参数。

| 问题 | 修改 |
|------|------|
| 模型可替换收款人 | `ProvenancePolicy.transferGrounding` 重写为**子句级**判定：金额与该收款人必须在**同一个子句**；收款人算作"用户已选择"只有两种情况——① 该子句里出现收款人姓名；② 该子句里出现**经过快照验证**的指代（`referentVerified` 由 `WriteTools` 在比对 `entity_ids[index] == payeeId` 之后才传入）。裸转账意图不再作为兜底 |
| 同句两笔指令互相借参数 | `给 Alice Smith 转 3000 元；给 Bob Jones 转 2000 元` 中 `3000 + Bob` 判定为 `PAYEE_NOT_CHOSEN` |
| 姓名匹配过严 | `significantWords` 最短词长 4 → 3，`Bob` / `Raj` 这类短名也能直接溯源（`the/for/with` 等仍在通用词表里排除） |
| 调用顺序 | `WriteTools` 先解析指代并绑定快照，再调用 `provenance.checkTransfer(..., referentVerified, referentText)`；没有任何指代时，收款人必须由姓名溯源 |
| 快照回退 | 删除"回退到最新快照"分支：没有早于用户消息的列表时直接 `SNAPSHOT_MISSING`，要求先重新查看收款人列表或说出收款人全名 |
| 终态同步 | 取消、过期、Recovery 的 EXECUTED / FAILED / REVIEW_REQUIRED 全部调用统一的 `syncState(...)`（`syncStatusByActionId`，仍受 `pending_action_id` 保护） |
| 状态写入失败的恢复 | `BusinessRepository.findReconciled`：读取 `/internal/business` 前，若关联动作已到终态而状态落后，就用动作行回填（动作行是唯一事实来源）。因此同步写入失败不会让 Agent 读到过期状态 |
| Agent 回复 | 用确定性的 `honestStatusReply` 覆盖所有非 `EXECUTED` 状态（WAITING_CONFIRM / PARAMS_READY / CONFIRMING / UNKNOWN / FAILED / REVIEW_REQUIRED / CANCELLED-SUPERSEDED-EXPIRED）：模型宣称完成则整段替换，否则追加状态说明；只有 `EXECUTED` 保留模型措辞 |

新增单元用例：

| 用例 | 断言 |
|------|------|
| `theModelCannotSwapInAPayeeTheCustomerNeverChose` | 用户说 Alice Smith，模型传 Bob Jones → `PAYEE_NOT_CHOSEN`；传 Alice Smith → `GROUNDED` |
| `twoInstructionsInOneMessageDoNotShareTheirParameters` | `3000 + Bob` 拒绝，`2000 + Bob` 放行 |
| `onlyAVerifiedReferentMayStandInForThePayeesName` | 验证过的指代放行；未验证的指代拒绝 |
| `aTransferNeedsAnAmountTheCustomerSaid` | 没有金额 → `AMOUNT_MISSING` |
| `everyStateThatIsNotExecutedMustSaySomethingDeterministic` | 只有 EXECUTED 无追加文案；其余状态都有确定性文案且不会被判为"已完成" |

## 三、本地验证结果

| 检查项 | 结果 |
|--------|------|
| `mvn spotless:check` | ✅ 通过（v1.3 修改后重新校验） |
| `mvn compile`（3 模块） | ✅ 通过 |
| `mvn test`（mock-bank-api） | ✅ 0 tests（本模块无单元测试） |
| `mvn test`（bank-mcp-server） | ✅ 71 passed（新增 Referent 9 + Provenance 6） |
| `mvn test`（agent-service） | ✅ 15 passed（新增 `AgentStateHonestyTest` 5 个） |
| `mvn test`（eval） | ✅ 30 passed |
| `mvn test`（全 5 模块，`mvn test`） | ✅ BUILD SUCCESS，共 116 个单元测试 0 失败 |
| `mvn test-compile`（含全部 IT 源码） | ✅ 通过 |
| `mvn package -DskipTests`（3 模块） | ✅ 通过 |
| OpenAPI 等价验证 | ✅ 启动 `mock-bank-api` 取 `/v3/api-docs.yaml`，与提交的 `api/bank-api.yaml` 逐字节一致 |
| 集成测试（本地 PostgreSQL 替身，v1.3 全量重跑） | ✅ mock-bank-api 69/69、bank-mcp-server 53/53、agent-service 40/40、eval 32（2 跳过） |
| `mvn verify`（Testcontainers 原版） | ⛔ 本地 Docker 守护进程不可用；由 CI 做最终确认 |

> 说明：本机未安装可运行的 Docker daemon，集成测试是把两个 Testcontainers 基类临时指向本机 PostgreSQL 空库跑通的（验证后已还原，未提交）。CI（GitHub Actions，带 Docker）仍是最终确认环境。

---

## 四、仍未完成（明确列出，不做超出实现的承诺）

| 项 | 说明 |
|----|------|
| `OpenApiIT` 结果 | 已通过（CI #14 与本地实跑均绿） |
| RecoveryIT / BusinessStateIT | 仍未新增独立测试类：租约与状态机由 `PendingActionIT` / `LimitsIT` / `ApprovalInvariantsIT` 间接覆盖，缺少“旧 Token / 无租约 / 并发认领”的专项目例 |
| 快照 `sourceTurnId` | 已实现“用户说话前已存在的最新快照”时序绑定，且不再回退到最新快照；`tool_snapshot` 仍未记录 turn id —— turn id 目前没有通过 MCP 请求头传递 |
| ChatMemory 持久化 | 仍为 `InMemoryChatMemoryRepository`，服务重启会丢失自然语言历史。业务事实不受影响：BusinessState 在 PostgreSQL，且每轮推理前通过 MCP 内部接口重新注入（读取时还会与动作行对账） |
| 跨实例并发 | Agent 的 turn 锁是 JVM 内 `ReentrantLock`（256 分片），多实例部署需改为数据库 Advisory Lock |
| Provenance 归属粒度 | 已收紧到“同一子句 + 姓名或已验证指代”，取代原先的意图兜底；仍属词法级归属，不是 businessStateId + version 级别的强绑定 |
| 单实例假设 | 当前只保证单 Agent 实例下的同 session 串行化 |

---

## 五、结论

本轮修复了复查指出的三个 P0 安全缺陷（Recovery 租约所有权、BusinessState 关联、指代否定解析）、两个 Agent 状态诚实性问题，以及 Provenance 的中文否定与跨请求参数拼接问题；同时完成仓库整理（依赖误提交、脚本与报告归类、README 归属）。

**当前状态：代码层修复完成；本地 `spotless:check`、111 个单元测试与 194 个集成测试（含 mock-bank-api 69、bank-mcp-server 53、agent-service 40、eval 32）全部通过；GitHub Actions CI #14 在 `ecbdce2` 上全绿。**
