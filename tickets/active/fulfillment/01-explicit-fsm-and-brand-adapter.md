# 01 显式状态机收敛与多品牌共配适配器

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `ready-for-agent`

**前置依赖 / Worktree** 基于 `main`（`800409f`，Flyway 已落地至 `V19`）；从 `main` 新建 `codex/fulfillment-0003-01` 独立工作树开发

## 必读范围（精准指针）

- **Spec**：`docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、异常与日志 L131–L169）
- **数据库 / 架构**：`docs/DATABASE.md`（表结构 L127–L141、演进规划 L184–L196）、`docs/ARCHITECTURE.md`（ADR-047 L159）
- **现状代码**：`delivery/src/main/java/org/example/delivery/fulfillment/`（`InboundBatches.java`、`InboundReceipts.java`、`CourierPickups.java`、`CourierDelivery.java`）

## 业务结果

1. 新增 Flyway 迁移 `V20__add_parcel_brand_and_grid_code.sql`，为 `parcel` 增补 `brand_code VARCHAR(32) NULL`、`grid_code VARCHAR(32) NULL`（向后兼容既有存量与测试数据）。
2. 在 `fulfillment` 抽取出显式有限状态机 `ParcelStateMachine`（基于 `EnumMap` / 不可变转移矩阵定义合法跃迁动作与允许前置状态），取代分散的零散状态判断，非法跃迁抛出结构化业务异常（`409 PARCEL_STATE_CONFLICT`），且不改动任何既有合法业务规则与锁序。
3. 定义 `BrandWaybillAdapter` 接口与 `BrandWaybillAdapterFactory`（策略 + 工厂模式），至少实现 2 个主流共配品牌适配器与 1 个标准默认适配器，按品牌规则解析运单扩展属性与三段码（`grid_code`），入站导入与实收 Service 只依赖接口，新增品牌满足开闭原则。

## 验收场景

- [ ] 单元测试覆盖 `ParcelStateMachine` 全量合法跃迁与关键非法跃迁（如 `DELIVERED` 回退到领件/在途、`STATION_RETURNED` 未复入站直接送达等），均精确放行或拒绝。
- [ ] 多品牌入站（带 `brandCode` 与品牌专属报文结构）能正确落库 `parcel.brand_code` 与 `parcel.grid_code`；未传 `brandCode` 的存量请求走默认适配器完全向后兼容，原有回归全部通过。
- [ ] Flyway `V20` 在 Testcontainers MySQL 8.4 上通过空库迁移与既有 `V19` 存量数据升级验证。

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

- **目标与基线**：从 `800409f` 开工，确保作为 Stage 4 首张切片不破坏既有 Stage 1–3 全量测试。
- **本轮约束**：严禁改变 `parcel.stage` 现有枚举语义、既有锁序（`operation_receipt → delivery_plan → parcel → ...`）与 `waybill_no` 前导零精确匹配；`brand_code`/`grid_code` 必须兼容未显式传参的旧接口请求。
- **下一步**：提交并合入 `01` 后，解封 `02`（外部拦截 Webhook）与 `03`（入站作废/计划撤销）。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无（待开发结束后按实际核填）
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：无（待开发结束后按实际核填）
