# 03 入站实收作废与直派计划撤销收口

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `ready-for-agent`

**前置依赖 / Worktree** `#01` 已合入 `main`，`#02` 已集成至 `codex/stage4-integration`。从集成分支创建独立工作树 `codex/fulfillment-0003-03`，沿用已有作废字段。若确需新增迁移，从 `V22` 起排号。

## 必读范围（精准指针）

- **Spec**：`docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`、`docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md`、`docs/specs/planning/0002-release-home-pickup-authorizations.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、核心接口 L39–L77、异常与日志 L131–L169）
- **数据库 / 架构**：`docs/DATABASE.md`（`inbound_receipt`/`sort_credit` L134–L137、`delivery_plan`/`parcel_authorization` L146–L151）、`tickets/STATE.md`（L16、L27）
- **现状代码**：`fulfillment/InboundReceipts.java`、`fulfillment/SortCredits.java`、`fulfillment/InboundController.java`、`planning/DraftReleases.java`、`planning/DraftPlanController.java`

## 业务结果

1. **入站实收作废**：实现 `POST /api/v1/staff/inbound-receipts/{receiptId}/voids`，仅本网点调度可提交，带作废原因、`expectedVersion` 与 `Idempotency-Key`。在短事务内核对当前有效实收和包裹版本，且包裹尚未发生实物交接、无现行领件或分拨授权，才更新 `inbound_receipt.void_event_id` 与 `voided_at`。有对应有效计件时同步写入 `sort_credit.void_event_id` 扣回该笔计件，保留原实收和作废事件，以既有生成列 `active_parcel_id` 释放有效实收的唯一约束。作废后同一运单可再次确认实收。
2. **直派计划撤销**：实现 `POST /api/v1/staff/delivery-plans/{planId}/revocations`（本网点调度鉴权，校验 `expectedVersion` 与 `Idempotency-Key`）；短事务按锁序锁定 `operation_receipt → delivery_plan → parcel (升序) → parcel_authorization`，仅当本批关联包裹均未被扫码领走（无现行出站占用）时整批撤销现行 `parcel_authorization` 并将计划状态置为已撤销、保留审计流水；若任一包裹已领走或版本过期，整批返回 `409` 冲突并保持原状态不变。

## 验收场景

- [ ] 入站错录作废：操作员将 `0018` 手工误录成同一网点尚未实收的 `0019`，误录已形成有效实收并计件。本网点调度作废后，原批次有效实收和原操作员有效计件各减一，保留原实收和作废人、时间、原因。真实 `0019` 到站后可新建一笔有效实收。
- [ ] 入站作废权限与状态：本网点操作员和外网点调度提交作废均按现有权限契约拒绝。当前有效实收已有实物交接、仍有现行领件或分拨授权，或版本已过期时返回 `409`，实收和计件保持原值。
- [ ] 直派计划撤销：未领件时整批撤销使配送员候领列表清空、再次扫码领件失败；任一包裹已领走时撤销整批 `409` 回滚；并发“撤销 vs 配送员领件”在 Testcontainers MySQL 8.4 下双先序结果严格一致。
- [ ] 两入口均支持 `Idempotency-Key` 超时重放，同键不同内容返回 `409 IDEMPOTENCY_KEY_REUSED`。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：待实现及验证。作废岗位按[入站 Spec](../../../docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md#实现决定)与[模块业务流](../../../docs/MODULES.md)统一为本网点调度。

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：补齐 `STATE.md` 长期登记的两处收口待办，并全面走通 `ParcelStateMachine` 校验。
- **本轮约束**：严格沿用全局加锁序（`delivery_plan` 必须在 `parcel` 之前锁定，`parcel` 升序锁定）。两个写入口均限本网点调度。
- **下一步**：完成本票并通过独立审查后接续 `#04`，再汇总进行 Stage 4 批次验收。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无（待开发结束后按实际核填）
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：无（待开发结束后按实际核填）
