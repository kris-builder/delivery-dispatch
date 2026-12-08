# S9-02 前端 UI v2 全面对接 V28 真实后端契约

**所属 Spec** `docs/ui-v2-backend-gaps.md`

**状态** `ready-for-agent`

**前置依赖 / Worktree** `main`（`e82f874`）；Worktree：`.worktrees/s9-02-ui-v2-wiring`，分支：`codex/s9-02-ui-v2-wiring`

## 必读范围（精准指针）

- **缺口清单与契约**：`docs/ui-v2-backend-gaps.md`、`tickets/active/fulfillment/01-v28-industry-alignment-backend.md`
- **全局约束**：`AGENTS.md`、`tickets/STATE.md`
- **受影响前端源码**：
  - `web/src/ParcelBoardPanel.vue`、`web/src/parcelBoard.ts`
  - `web/src/RecipientPage.vue`、`web/src/recipientApi.ts`
  - `web/src/etaApi.ts`
  - `web/src/App.vue`、`web/src/StationReturnPanel.vue`、`web/src/WaybillLookupPanel.vue`
  - `web/tests/consoleWorkbench.test.mjs`、`web/tests/recipientSupport.test.mjs`

## 业务结果

仅改动 `web/`，将 `exp/ui-v2` 合并进 `main` 后的前端页面全面对接 S9-01 的真实 V28 后端契约，彻底消除前端抽样、演示硬编码兜底和只读偏好假象：

1. **运单工作台真实服务端分页检索与内嵌 ETA（`ParcelBoardPanel.vue`, `parcelBoard.ts`）**：
   - 将 `ParcelBoardPanel.vue` 的数据加载从“取首批次 expected + 前端限并发逐票查”切换为真实服务端分页接口：`GET /api/v1/staff/parcels?status=&area=&q=&page=&pageSize=`（返回 `{ items, page, pageSize, total }`）。
   - 支持状态桶切换、搜索框（防抖或回车触发服务端 `q` 查询）与分页切换（上一页/下一页 + 总数显示）。
   - 表格列直接展示后端返回的真实 `recipientName`、`maskedPhone`、`address`（不再依赖 `DEMO_WAYBILL_MAP` 假姓名或仅截取批次小区名）以及列表项内嵌的 `estimate` 预计时段（兼容 `route-estimate` 单票或 `:batch` 兜底）。
   - 侧滑详情时间线展示 `actorName` / `actorRole`（如“操作员 徐\*\*”“配送员 陈\*\*”），已送达时展示 `actualDelivery.proofUrl` 签收凭证提示。
2. **收件人端真实信息、取件码卡片与结构化偏好（`RecipientPage.vue`, `recipientApi.ts`, `etaApi.ts`）**：
   - `RecipientParcelDetail` 类型扩展 `recipientName`、`maskedPhone`、`address`、`preferenceTimeWindow`、`preferenceLeaveAtDoor`、`preferenceContactMode`；`TrackingEvent` 扩展 `actorName`、`actorRole`；`ActualDelivery` 扩展 `proofUrl`。
   - 首屏与详情页展示真实 `recipientName` / `maskedPhone` / `address`、时间线操作人（如“配送员 陈\*\*”）与签收凭证提示。
   - 当包裹处于 `STATION_PICKUP_READY`（驿站已备好待取）时，调用 `GET /api/v1/me/parcels/{parcelId}/pickup-code` 渲染菜鸟式 **取件码卡片**（展示醒目 `pickupCode` + 一键复制按钮；若返回 409 或暂不可用，优雅回落到运单号+手机号人工核验提示）。
   - 收件偏好区升级为完整可编辑表单：`homeOnly`（必须上门 / 允许驿站自取）、`timeWindow`（不限 / 上午 09:00-12:00 / 下午 14:00-18:00 / 晚间 18:00-21:00）、`leaveAtDoor`（允许放门口）、`contactPreference`（`CALL_BEFORE` 派前电联 / `SMS_ONLY` 短信通知 / `DO_NOT_CALL` 勿电联），通过 `PUT /api/v1/recipient/preferences` 持久化保存并回显。
3. **驿站核销与查件页同步升级**：
   - `StationReturnPanel.vue`（或现有驿站核销入口）支持可选输入 `pickupCode` 一并提交至 `POST /api/v1/staff/pickup-stations/{stationId}/pickup-confirmations`；
   - `WaybillLookupPanel.vue` 同步展示 `recipientName`、`maskedPhone`、`address` 与时间线 `actorName`/`actorRole`。
   - `App.vue` 等处去掉对 `DEMO_WAYBILL_MAP` 补充收件人姓名的硬编码依赖，优先使用后端返回的真实 `recipientName`、`maskedPhone`、`address`。
4. **单测与构建验证**：
   - 同步更新并扩充 `web/tests/` 单元测试（覆盖服务端分页检索参数、客户/操作人/凭证字段渲染、取件码卡片、结构化偏好保存，且保持原 41 项测试覆盖的业务断言不丢失）。
   - 实跑 `node --test tests/*.test.*` 与 `npm run build`（`vue-tsc --noEmit && vite build`），全部退出码 0。

### 负边界与禁止改动清单
- 严禁修改 `delivery/`、`ai-agent-service/` 或 `docs/`。
- 严禁破坏 Cookie 会话、CSRF（`X-XSRF-TOKEN`）、员工/收件人会话互斥提示、Vite `/__demo/recipient-otp` 演示桥接及 Stage 8 AI 客服抽屉。

## 验收场景

- [ ] `ParcelBoardPanel.vue` 调用 `GET /api/v1/staff/parcels?page=...` 服务端分页，展示真实 `recipientName`/`maskedPhone`/`address`、内嵌 `estimate` 与 `actorName`/`actorRole`。
- [ ] `RecipientPage.vue` 在备好待取态拉取 `GET /api/v1/me/parcels/{id}/pickup-code` 并渲染取件码卡片与复制动作；结构化偏好支持读写 `homeOnly`/`timeWindow`/`leaveAtDoor`/`contactPreference`。
- [ ] 本地命令（开发必须实跑）：在 worktree `web/` 下加载 `. ..\scripts\use-local-tools.ps1`，执行 `node --test tests/*.test.*` 与 `npm run build`，全部通过。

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

- **目标与基线**：基于 `main`（`e82f874`）在 `web/` 内将 UI v2 全面接入 S9-01 V28 真实后端契约。
- **本轮约束**：严守 `web/` 单目录边界，保持既有测试、CSRF 与 AI 客服抽屉完整可用。
- **下一步**：提交分支后交独立只读审查，并与 S9-01 合批联调及真实浏览器端到端验收。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：
