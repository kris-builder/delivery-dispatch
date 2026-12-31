# 02 V55 退役金额结算批次（执行票据）

**所属 Spec** `settlement`（边界结论见 [BOUNDARY](../../../docs/BOUNDARY.md) 第 5 节，长期判据只在边界文档，本票只放本批次的执行细节）

**状态** `ready-for-agent`

**前置依赖 / Worktree** 待主协调者按当前主线基线指定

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
- **需要同步修改的升级测试**：`V35ToV37UpgradeTests`、`V51DeliveryTaskMigrationTests` 中对金额表的存在性与数据断言。
- **保留不动的升级测试**：`V49EmployeeReferenceMigrationTests`（验证 V49 当时的历史迁移正确性），但须确认其 target 停在 V49、不迁到 V55 之后。
- **运维前提**：MySQL DDL 自动提交、部分失败无法回滚，V55 与 V53/V54 一样**必须在停止写入 + 可恢复备份的前提下执行**，不支持在线滚动升级。该前提须写入 README 升级说明。

### 数据处置前提

- 是否「库内不存在需要保全的真实金额流水」必须以可核对的部署/备份证据为准；未核实前按有真实数据对待，由上面的非空阻断机制兜底。
- 若确认存在需要留档的真实数据，**在 DROP 前导出归档到仓库外**，不为它保留表结构。
- 确认空的场景下，V55 不保留历史金额数据；该结论在执行前以检测结果为准，不能预设。

## 验收场景

- [ ] 空库迁移到 V55：`settlement_ledger`、`settlement_reconcile_diff` 不存在，其余表与约束完整，target 版本断言 `version = '55' AND success = 1`
- [ ] 带数据升级（仅 `settlement_ledger` 非空 / 仅 `settlement_reconcile_diff` 非空 / 两张都非空 三种情况）：在第一条永久 DDL 前阻断，失败记录可查，历史表与历史行保全不变
- [ ] 历史升级测试按上述规则同步修改后全部通过；`V49EmployeeReferenceMigrationTests` 仍锁定 V49
- [ ] 运行代码无 `settlement` 模块引用、无 `FulfillmentEventConsumer` 引用；`MqDedupStore` 正常启动
- [ ] 前端无金额面板残留，既有工作量/追溯入口可用（工作量口径见 `BOUNDARY.md` 第 4 节）
- [ ] 真实 MySQL 8.4 跑通空库、带数据升级、重复 migrate；记录命令、退出码与结果

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：
- **本轮约束**：
- **下一步**：

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
