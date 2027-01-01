# 02 V55 退役金额结算批次（执行票据）

**所属 Spec** `settlement`（边界结论见 [BOUNDARY](../../../docs/BOUNDARY.md) 第 5 节，长期判据只在边界文档，本票只放本批次的执行细节）

**状态** `merged`（[PR #63](https://github.com/kris-builder/delivery-dispatch/pull/63) 已合入 main；合并 `4073a8a93f0c6eaa0472ac4c3db74453d6a97fec`，验收 head `2b01795201c523c2958ebe74fb75e8bbcab342aa`，树一致。PR CI [#136](https://github.com/kris-builder/delivery-dispatch/actions/runs/53003260938) 与主线 CI [#137](https://github.com/kris-builder/delivery-dispatch/actions/runs/53005564788) 三项均全绿。实际用户数据库未迁移，真实浏览器闭环与 JMeter 待验。）

**历史前置依赖 / Worktree** `cceeddc`（V54 主线）；集成分支 `scope-20270101/v55-integration`，`E:/DotTemp/delivery-v55-integration`。用户的独立 BOUNDARY 提交 `00e4bc9` 已原样接入集成分支。PR #63 已合入，2027-01-01 本地 main 已快进同步；以下批次记录保留原执行证据。

## 必读范围（精准指针）

- **边界**：`docs/BOUNDARY.md` 第 3、5、6 节
- **数据库 / 架构**：`docs/DATABASE.md`、`docs/ARCHITECTURE.md`（按顶部目录仅读 `settlement_ledger`、`settlement_reconcile_diff` 及关联表）
- **工程规范**：`docs/ENGINEERING.md`（迁移、升级测试、自检）

## 业务结果

V55 批次整体移除金额结算能力（定价、入账、红冲、T+1 对账、差异表），保留零金额的工作量事实。本票记录本批次的移除清单、耦合面与迁移前提；这些内容会随代码变化，不写回边界文档。

### 移除项

| 移除项 | 结论 | 连带必须同步处理 |
| --- | --- | --- |
| 金额结算模块 `settlement`（定价、入账、红冲、T+1 对账、差异表） | 财务职能不属于本系统职责；单一默认费率表达不了品牌差异与收支配比；对外消费方尚未对接 | 见下方耦合面 |
| `settlement_ledger`、`settlement_reconcile_diff` 两张表 | 移除后无消费方；但**非空必须先阻断**（见「数据处置前提」） | 升级测试断言需同步修改 |
| 派费事件消费 `FulfillmentEventConsumer` | 唯一业务调用点，随金额结算一并移除 | `MqDedupStore` 引用需摘除，否则启动失败 |

### 必须一次改完的耦合面

只删模块不动以下位置，会直接报错或留下半截状态：

| 位置 | 耦合内容 |
| --- | --- |
| `messaging/MqDedupStore` | 引用 `FulfillmentEventConsumer` |
| `governance/BusinessMetrics`（约 L95 / L192 / L337） | 2 个 Prometheus gauge 与巡检查询直接读 `settlement_reconcile_diff` |
| `fulfillment/ConsistencyAuditService`（约 L62 / L153 / L171 / L192） | 一致性巡检中的金额不变量检查 |
| `SettlementController` | 全部端点 |
| 前端 | `App.vue`、`settlementApi.ts`、`SettlementLedgerPanel.vue`、`DispatchOverviewPanel`、`ObservabilityPanel`、`ParcelBoardPanel`、`StaffParcelDetail`、`WaybillLookupPanel` |
| 测试 | 17 个文件引用，其中 settlement 专属测试与间接耦合测试需分别处理 |

> 行号与文件清单以开工时主线为准，过期即按实际代码更新本票，不改边界文档。

### 迁移与历史升级路径

- **V55 直接 DROP 两张表**，按外键依赖顺序：先 `settlement_reconcile_diff`，再 `settlement_ledger`。
- **非空即阻断（fail-closed）**：V55 在执行任何永久 DDL 之前，先逐表检测 `settlement_ledger`、`settlement_reconcile_diff` 是否存在行；**任一张非空即在第一条永久 DDL 前抛异常阻断迁移**，不 DROP、不清空、不修改历史值、不绕开守卫。阻断后需人工确认无损导出/归档路径并另行走审批，同 V43/V45 既有守卫。
- **不修改已执行的迁移**。`V49__Contract_employee_references` 引用了两张表做 employee 引用收敛，它在 V55 之前执行，顺序上安全，保持原样。
- **历史升级测试已核对**：`V35ToV37UpgradeTests`、`V51DeliveryTaskMigrationTests` 等金额表断言均固定历史目标，保留原测试不弱化；新 V55 测试验证最新表清单与拒删行为。完整远程后端 CI 已通过；日志确认 V35ToV37、Settlement、V49、V51、V54、V55 等历史与最新迁移套件通过。
- **保留不动的升级测试**：`V49EmployeeReferenceMigrationTests`（验证 V49 当时的历史迁移正确性），target 固定在 V49，不迁到 V55 之后；PR CI 中 6/6 通过。
- **运维前提**：MySQL DDL 自动提交、部分失败无法回滚，V55 与 V53/V54 一样**必须在停止写入 + 可恢复备份的前提下执行**，不支持在线滚动升级。该前提须写入 README 升级说明。

### 数据处置前提

- 是否「库内不存在需要保全的真实金额流水」必须以可核对的部署/备份证据为准；未核实前按有真实数据对待，由上面的非空阻断机制兜底。
- 若确认存在需要留档的真实数据，**在 DROP 前导出归档到仓库外**，不为它保留表结构。
- 确认空的场景下，V55 不保留历史金额数据；该结论在执行前以检测结果为准，不能预设。

## 验收场景

- [x] 空库迁移到 V55：`settlement_ledger`、`settlement_reconcile_diff` 不存在，其余表与约束完整，target 版本断言 `version = '55' AND success = 1`
- [x] 带数据升级（仅 `settlement_ledger` 非空 / 仅 `settlement_reconcile_diff` 非空 / 两张都非空 三种情况）：在第一条永久 DDL 前阻断，失败记录可查，历史表与历史行保全不变
- [x] 完整远程后端 CI 通过（含现存历史升级测试；如 V35ToV37 2/2、V49 6/6、V51 7/7、V54 10/10、V55 9/9）；原历史目标与断言保留。
- [x] 运行代码无 `settlement` 模块引用、无 `FulfillmentEventConsumer` 引用；`MqDedupStore` 正常启动
- [x] 前端无金额面板残留，既有工作量/追溯入口可用（工作量口径见 `BOUNDARY.md` 第 4 节）
- [x] 真实 MySQL 8.4 跑通空库、带数据升级、重复 migrate；记录命令、退出码与结果

## 验收记录

- **Source Branch / Source Commit**：A 作业量 `f3935d2`；B 运行时退役 `8057d9f`；C 前端 `f40f5fc` + `cc7112e`；D 安全迁移 `ececac3` + `9f84c91` + `d56d5ed` + `6d3517a` + `f09a2b7`；E 运维 `c5be151`；F 文档 `def42b9c`；集成 `d623030`（`git cherry-pick -x` 留痕；另原样接入用户 BOUNDARY 提交 `00e4bc9`，此前本地 V54 文档 `e0f63a7` 也接续）。
- **Changed Files**：V55 Java migration 和 9 个迁移测试；工作量 Controller/ReadModel 与 4 个 HTTP 用例；退出 `settlement`、金额消费者、专用 Redis 锁和金额治理指标，更新相关测试；前端工作量面板及测试/E2E 脚本；运维、压力测试、现行文档。无新增表，无当前履约状态或保管写入流程改动。
- **Tests / Test Results**：Java21/Maven3.10.1 离线串行 `test`、`-DforkCount=0`、`-Djacoco.skip=true`、隔离 MySQL 8.4 Testcontainers；四轮 51（3 旧夹具错误）、73（1 测试快照排序冲突）、1/1、2/2。最终去重 **117/117**（108 个非 V55 迁移用例 + 9 个 V55 迁移用例）。有效工作量/越权/重放/作废 4/4；双表非空和各自非空、依赖/漂移、重复 migrate、七张业务表事实不变均有真实测试。前端 `node --test --test-concurrency=1 tests/*.test.*` 65/65、`npm run build` 通过，E2E 脚本语法、PowerShell/JMX/XML/Grafana 结构、TOC 与 Git diff check 通过。前两轮仅测试修复，生产迁移未变。
- **Remote CI / Merge**：PR CI [#136](https://github.com/kris-builder/delivery-dispatch/actions/runs/53003260938)（head `2b01795`），主线 push CI [#137](https://github.com/kris-builder/delivery-dispatch/actions/runs/53005564788)（merge `4073a8a`）均通过后端 292/292（0 failures/errors/skipped，包含现存历史迁移回归）、前端 65/65 与 TypeScript/Vite build、Linux Compose smoke。验收树与合并树一致；未把本地选定测试等同于全量 CI。
- **Unverified Items / Blockers**：真实浏览器多角色 E2E 与真实 JMeter 性能实测未执行；实际用户数据库未访问/迁移，真实外部联调或生产部署未验证。非空金额表须另经授权导出和停写恢复验证，本代码不绕过守卫。

## Review 发现

- **审查者与基线**：独立 Dot 6.2 Sol high 只读复核 `007e742`，涉及工作量真实归属、迁移守卫及消息幂等；最终复核前端和现行文档。
- **有效发现**：统计仅当前有效妥投动作，非累计全部历史；明确未结异常不是过错且不按日期过滤。V55 测试夹具必须填写 `details`；跨表快照改为逐表查询、Java 排序保留完整比较；仅修测试。
- **复审结论**：本地选定真实回归与远程全量 CI 均已通过；真实浏览器多角色验收仍待执行。

## 交接摘要 (UTF-8)

- **目标与基线**：V54 23 表收敛至 V55 21 活动表；结算金额退出，人员有效作业量和滞留工单保留，BOUNDARY 原样。
- **本轮约束**：不扩展或裁掉其他岗位/模块，实际库不迁移，独立本地分支可回溯。
- **下一步**：PR #63 已推送、合入并通过主线 CI；业务边界冻结，不再新增功能或为减少表数重构。真实浏览器闭环与面试准备优先。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：旧版本历史迁移测试已经固定目标，不修改其金额表断言；最新 V55 独立测试覆盖退役。妥投归属取 `delivery_action` + `custody_handover`，不盲数事件；当前未结异常只按显式责任人统计。
- **长期规则已晋升**：`tickets/STATE.md` 与现行文档回写 V55 已合入基线、停机备份与非空阻断；BOUNDARY 仅回写零金额工作量已实现的状态，不更改长期判据。
