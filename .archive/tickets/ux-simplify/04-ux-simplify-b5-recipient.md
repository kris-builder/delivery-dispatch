# 04 体验精简 B5：收件人端与文档收尾

**所属 Spec** `tracking/0001`（收件人查件）；工程契约见 `docs/ENGINEERING.md` 收件人接口行；数据模型见 `docs/DATABASE.md` parcel 行。

**状态** `merged`（PR #55 · Merge Commit `128cbdf`）

**前置依赖 / Worktree** 基线 B4（`65c6702`，分支 `refactor/ux-simplify-eta-removal`）；工作树 `E:\delivery-dispatch-worktrees\ux-simplify`。

## 必读范围（精准指针）

- **Spec**：`docs/specs/tracking/0001-recipient-parcel-tracking.md` 实现决定（送货要求仅 homeOnly、详情页直接联系入口、不承诺预计送达）。
- **工程规范**：`docs/ENGINEERING.md` 收件人接口行（`GET /me/parcels/{id}/contact`、`PUT /recipient/preferences` 仅 homeOnly）。
- **全局约束**：`tickets/STATE.md` 体验精简批次条目（B5 已记录）。

## 业务结果

真实收件人只关心「能不能送上门」和「出问题联系谁」，不关心时间窗/放门口/联系偏好这些无人执行的选项，也不关心 UTC 时区注释和原始事件标签。本批收尾收件人端并清理全量落后文档：

- **S12 偏好直接砍**：收件偏好仅保留「必须送货上门」（`homeOnly`，有真实业务——`TransferBatches` 拦截驿站分拨）。配送时间窗、允许放门口、联系偏好三项经核查仅回显给收件人、无任何作业侧消费，属死数据，整体移除：前端偏好卡只剩送货要求下拉 + 保存；`PUT /recipient/preferences` 仅收 `{parcelId, homeOnly}`；`RecipientParcels` 详情/更新/视图去三字段；**V37** drop `preference_time_window`/`preference_leave_at_door`/`preference_contact_mode` 三列与 `ck_parcel_preference_contact_mode` 约束。
- **M10 详情页联系按钮**：新增只读 `GET /api/v1/me/parcels/{id}/contact`（归属校验后返回当前保管方 `contactName`/`businessPhone`），复用 `AiSupportFacadeService.contact`（从 snapshot 抽出公共方法，AI 客服与详情页共用同一联系口径）。详情页直接渲染 `tel:` 联系入口，无需经 AI 客服会话即可联系网点/配送员；不可用时静默隐藏。
- **S11 去工程噪音**：删时间轴「所有节点均按北京时间（UTC+08:00）展示」注释与 `node-raw` 原始事件标签行（保留白话节点标题与操作人）。

保留不动：防枚举同构 404、本人归属校验、取件码、实际交付与凭证、AI 客服只读隔离与降级、homeOnly 拦截驿站分拨业务。

## 验收场景

- [x] 偏好 PUT 仅 homeOnly 生效并落库；缺 homeOnly 返回 400；详情不再返回三结构化偏好字段。
- [x] 详情页联系端点返回非空 contactName/businessPhone，越权/不存在同构 404。
- [x] V37 空库与已有数据升级迁移成功；V28 迁移测试 pin target=28 仍验证当时列与 CHECK 约束。
- [x] 前端偏好卡仅送货要求、含 tel: 联系入口、无 UTC 注释/node-raw/时间窗/联系偏好/放门口。
- [x] 前端 76/76 + 构建通过；Java 定向 21/21（1 跳过）。

## 验收记录

- **Source Branch / Source Commit**：`refactor/ux-simplify-eta-removal` / 见本票所在提交。
- **Changed Files**：后端 `RecipientParcels`（详情/更新/视图去三字段）、`RecipientTrackingController`（偏好简化 + 联系端点 + 注入 facade）、`AiSupportFacadeService`（抽出公共 contact）、`V37__drop_dead_recipient_preferences.sql`（新增）；测试 `IndustryAlignmentTests`（偏好 homeOnly + 联系断言）、`V28IndustryAlignmentMigrationTests`（pin target=28）。前端 `RecipientPage.vue`（偏好卡简化 + 联系入口 + 去 UTC/node-raw）、`recipientApi.ts`（类型去三字段 + getRecipientContact）；测试 `consoleWorkbench`/`recipientSupport`/`batch3-consolidation`。文档 `DATABASE.md`、`ENGINEERING.md`、`PROJECT.md`、tracking/0001、`ui-v2-backend-gaps.md`、`STATE.md`。
- **Tests / Test Results**：Java 定向 `IndustryAlignmentTests,V28IndustryAlignmentMigrationTests,RecipientAiSupportTests,RecipientAiCrossServiceTests,RecipientMigrationTests`（JDK 21 corretto，真实 MySQL Testcontainers）：21/21（1 跳过），BUILD SUCCESS。前端 `node --test tests/*.test.*` 76/76；`npm run build`（vue-tsc --noEmit + vite）通过。
- **Unverified Items / Blockers**：全量 `mvnw verify` 未跑（STATE 规则，合入后协调者跑）；pickup-station.e2e 等需演示栈的 E2E 未复跑（B1 遗留）。无阻塞。

## Review 发现

- **审查者与基线**：待用户审查（本批为用户亲自验收的精简批次）。
- **有效发现**：待填。
- **复审结论**：待填。

## 交接摘要 (UTF-8)

- **目标与基线**：体验精简 B5（末批），基于 B4（65c6702）。B1–B5 全部完成后由用户审查，再决定合入与全量 verify。
- **本轮约束**：联系端点为只读新增，复用 AI 客服同一联系口径，不改业务规则；偏好砍除经核查无作业侧消费，homeOnly 业务保持。
- **下一步**：用户审查 B1–B5 → 合入 main → 协调者跑全量 verify 与归档清理（scripts/archive-batch.ps1）。M5 自动授权单独票后做。

## 偏差登记与知识晋升（Deviations & Promotion）

- **叙述中「后端只收 homeOnly」需修正**：审查初期判断三偏好为「后端不接收的死数据」，实际核查 `RecipientParcels`/控制器会持久化三字段，但**无任何作业侧消费**（仅回显收件人），故仍属业务死数据，S12 全砍成立。homeOnly 有真实业务（拦截驿站分拨），保留。
- **V28 迁移测试隔离**：V28 测试原跑全链，V37 删列后会失败；改为 pin `target("28")`，只验证 V28 当时的迁移效果（列存在 + CHECK 约束），与 V37 前向删除解耦。历史迁移 V28 本身不改。
- **B1 遗漏的 ETA 文档残留**：tracking/0001 与 PROJECT 仍含未标注的 ETA/预计时段超前描述，本批一并清理或标注「已随体验精简移除（V36）」；ARCHITECTURE ADR 历史表与 ROADMAP「已移除」条目为正确历史记录，保留。
- **需晋升的长期规则**：已写入 STATE 体验精简批次条目（偏好仅 homeOnly + V37、详情页联系端点、去 UTC/node-raw、文档收尾）。