# 08 体验精简 B1：删除 ETA 与在途位置全链路

**所属 Spec** `fulfillment/0001`（链接：`../../../docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md`）；设计变更见 [ADR-048](../../../docs/ARCHITECTURE.md#决策记录)。原 `eta/0001`、`presence/0001` Spec 已随本批删除。

**状态** `merged`（PR #55 · Merge Commit `128cbdf`）

**前置依赖 / Worktree** 基线 `215c52d`（Task 05 分支 `refactor/remove-manual-trip-closure`，避免配送员工作台冲突）；工作树 `E:\delivery-dispatch-worktrees\ux-simplify`，分支 `refactor/ux-simplify-eta-removal`。

## 必读范围（精准指针）

- **决策**：`docs/ARCHITECTURE.md` ADR-048 与「当前有效决策 · 在途与估时」行。
- **工程规范**：`docs/ENGINEERING.md` 核心接口目录「实际交付」行与接口契约段（实际交付查询）。
- **数据库**：`docs/DATABASE.md`「体验精简（V36 已落地）」与 `delivery_trip` 行；迁移 `V36__drop_eta_and_trip_stops.sql`。
- **全局约束**：`tickets/STATE.md` 锁序行（已去除 eta 环节）与体验精简批次条目。

## 业务结果

真实末端网点不做送达时间承诺，配送员不被要求持续上报位置。本批整体下线 ETA 预测、停靠版控、在途点位与高德算路：

- 员工与收件人统一读**实际交付事实**：签收后显示实际交接时间、方式、去向与凭证；在途只显示实际进度。
- 新员工端点：`GET /api/v1/staff/parcels/{id}/delivery-outcome`、`POST /api/v1/staff/delivery-outcomes:batch`（1–100 票，响应 `{items:{id:{parcelStage, actualDelivery}}}`），权限沿用原估时查询口径（调度/操作员查本网点，配送员仅查本人实持件）。
- AI 客服收敛为 **facts / timeline / pickup 三工具**；「还要多久」类问题：已签收答实际交接时间，在途答「正在派送、具体送达以实际交接为准」，不编造时段。
- `V36` 删除 `eta_estimate`、`trip_stop_item`、`trip_stop` 三表及 `delivery_trip.route_version` 列；历史迁移 V15/V18/V23 不改。
- 保留不动：Redis GEO 围栏/只读缓存/Redisson 锁、幂等/锁序/Outbox/账本、防枚举 404、取件码防爆破。

## 验收场景

- [x] 空库与已有数据升级：V36 随 Testcontainers 全量迁移链执行，定向 HTTP 测试在升级后的库上通过。
- [x] 员工实际交付查询：`DeliveryProofHttpTests`、`IndustryAlignmentTests`（批量分页 1–100、`parcelStage` 断言）通过；越权/不存在维持同构 404。
- [x] 领件/回库/收尾去 ETA：`CourierPickupHttpTests` 22 项、`CourierTripClosureHttpTests` 15 项通过，无 stop-orders/eta 断言残留。
- [x] AI 三工具契约：`RecipientAiSupportTests` 10 项通过（含手工编辑后的 `java-facade-v1.json` 与 Java 实际响应逐字段比对）；Python pytest 62 项、离线 Eval 120/120（工具/事实准确率 1.0，PII 0）。
- [x] 前端：`node --test` 74/74；`vue-tsc --noEmit && vite build` 通过；签收凭证仅渲染可导航 HTTP 链接，在途显示「包裹尚未完成交接」。
- [x] 可观测：Sentinel 资源数 7→6（删 `eta:amap`），`ObservabilityMetricsHttpTests` 通过。

## 验收记录

- **Source Branch / Source Commit**：`refactor/ux-simplify-eta-removal` / 见本票所在提交（`git log -- tickets/active/fulfillment/08-ux-simplify-b1-eta-removal.md`）。
- **Changed Files**：87 项。后端删 `eta/` 整包 + `TripPresence*` + `AmapDirections` + 5 测试类，新增 `fulfillment/DeliveryOutcomes.java`、`DeliveryOutcomeController.java`、`V36` 迁移；`CourierDelivery/CourierPickups/CourierTripLifecycle/WaybillLookup/RecipientParcels/AiSupportFacadeService/AiSupportInternalFacadeController/SentinelConfig/application.yaml` 去 eta；11 个测试类与契约夹具 SQL 同步。Python `schemas/facts/agent/run_eval/test_agent_service` + dataset 24 条 eta 用例转 timing + 契约夹具 + 评测报告重跑。前端删 `EtaPanel/etaApi/TripStopOrderPanel/TripPositionPanel/TripPositionReport`，新增 `deliveryOutcomeApi.ts/DeliveryOutcomePanel.vue`，8 个组件/模块与 6 个测试文件同步。文档见偏差登记。
- **Tests / Test Results**：Java 定向 10 类（`mvnw -Dtest=CoreConcurrencyHttpTests,ObservabilityMetricsHttpTests,PickupCodeTtlAndProofTests,FaultRecoveryAndConsistencyHttpTests,DeliveryProofHttpTests,IndustryAlignmentTests,CourierPickupHttpTests,CourierTripClosureHttpTests,RecipientAiSupportTests,RecipientAiCrossServiceTests test`，JDK 21 corretto，真实 MySQL Testcontainers）：首轮 Observability sentinel 计数与契约夹具 SQL 两处失败，修复后重跑 11/11 通过，其余 8 类首轮即通过。Python `pytest` 62 过；`run_eval --mode offline` 120/120。前端 `node --test tests/*.test.*` 74/74；`npm run build` 通过。
- **Unverified Items / Blockers**：全量 `mvnw verify` 未跑（按 STATE 规则开发仅定向+构建，合入后由协调者跑全量）；`RecipientAiCrossServiceTests` 默认跳过（需 `-Dai.cross-service=true` 与独立 Python 进程，CI 同口径）；`pickup-station.e2e.mjs` 已同步改造但未起演示栈复跑；`PerformanceExperimentRunner` 仅编译验证。无阻塞。

## Review 发现

- **审查者与基线**：待用户审查（本批为用户亲自验收的精简批次）。
- **有效发现**：待填。
- **复审结论**：待填。

## 交接摘要 (UTF-8)

- **目标与基线**：体验精简 B1–B5 的第一批，基于 Task 05（215c52d）开分支；B1 完成后依次做 B2 配送员工作台、B3 操作员/驿站、B4 调度、B5 收件人与文档收尾，每批独立提交可回滚。
- **本轮约束**：不动后端幂等/锁序/Outbox/账本与取件码防爆破；M5 自动授权单独留票；历史 Flyway 迁移不改；`web/node_modules` 为指向主仓库的 junction（环境设施，不入库）。
- **下一步**：用户审查 B1 → B2（S3 术语/S4 自动查证重试/S6 回库降级/M1 拨号/M2 失败原因补拒收·电话错·地址错/M3 现场口头同意改投/M4 签收一键化）。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：整体移除 eta/presence 能力（用户拍板，ADR-048）。已同步：`docs/ARCHITECTURE.md`（决策行/技术栈/删故障处理节/ADR-048）、`docs/DATABASE.md`（ER/表结构/V36 条目）、`docs/ENGINEERING.md`（接口目录/契约段/错误码清单顺带清理 Task 05 已失效的 `TRIP_UNSETTLED_PARCELS`/`TRIP_ALREADY_CLOSED`/`TRIP_LOAD_RETURNED_PARCEL_CONFLICT`，示例改为现存的 `AUTHORIZATION_VERSION_CONFLICT`）、`docs/MODULES.md`、`docs/PROJECT.md`、`docs/ROADMAP.md`、`docs/specs/README.md`、courier/tracking Spec、`docs/ui-v2-backend-gaps.md` 历史注记、两份 README、`tickets/STATE.md`（基线 V36、锁序、批次条目）。三大文档已跑 `node scripts/sync-doc-toc.mjs`。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：已写入 STATE（基线迁移 V36、锁序去 eta、体验精简批次）；跨模块契约变更已落 ADR-048 与三大文档。