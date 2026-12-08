# S9-02 前端 UI v2 全面对接 V28 真实后端契约

**所属 Spec** `docs/ui-v2-backend-gaps.md`

**状态** `merged`（PR #36 · Merge Commit `0e2acce`）

**前置依赖 / Worktree** UI 合入基线 `e82f874`，执行起点 `42533a8`，联调依赖 S9-01 V28。工作树 `.worktrees/s9-02-ui-v2-wiring`，分支 `codex/s9-02-ui-v2-wiring`。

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

- [x] `ParcelBoardPanel.vue` 调用 `GET /api/v1/staff/parcels?page=...` 服务端分页，展示真实 `recipientName`/`maskedPhone`/`address`、内嵌 `estimate` 与 `actorName`/`actorRole`。
- [x] `RecipientPage.vue` 在备好待取态拉取 `GET /api/v1/me/parcels/{id}/pickup-code` 并渲染取件码卡片与复制动作；结构化偏好支持读写 `homeOnly`/`timeWindow`/`leaveAtDoor`/`contactPreference`。
- [x] 本地命令（开发必须实跑）：在 worktree `web/` 下加载 `. ..\scripts\use-local-tools.ps1`，执行 `node --test tests/*.test.*` 与 `npm run build`，全部通过。

## 验收记录

- **Source Branch** `codex/s9-02-ui-v2-wiring`
- **Source Commit** `655fd2e09ed70602b17388b4b4a0680cdfbb3d73`（实现和测试，本票验收记录另提交）
- **Changed Files**
  - 员工端与驿站：`web/src/App.vue`、`web/src/ParcelBoardPanel.vue`、`web/src/parcelBoard.ts`、`web/src/WaybillLookupPanel.vue`、`web/src/PickupStationWorkbench.vue`、`web/src/demoData.ts`
  - 收件人端与 ETA：`web/src/RecipientPage.vue`、`web/src/recipientApi.ts`、`web/src/EtaPanel.vue`、`web/src/etaApi.ts`
  - 测试与交接：`web/tests/consoleWorkbench.test.mjs`、`web/tests/recipientSupport.test.mjs`、S9-02 原票
- **Tests** 在工作树的 `web/` 下执行 `. ..\scripts\use-local-tools.ps1`、`npm ci`、`node --test tests/*.test.*` 和 `npm run build`。
- **Test Results** `npm ci` 退出码 0。原基线 41/41 通过。两条新增契约断言先复现缺口，最终全量 49/49 通过，退出码 0。覆盖查询参数与响应页、并发翻页、内嵌和批量估时、操作人/收件人及凭证渲染、取件码 409、偏好保存与回显、驿站核销前导零和 CSRF/幂等头。`npm run build` 退出码 0，包含 `vue-tsc --noEmit` 及 `vite build`。完整日志位于本工作树的 `web/.s9-02-tests.log` 和 `web/.s9-02-build.log`。
- **开发自检** 已核对暂存范围及 `git diff --cached --check`。取件码与偏好写入沿用现有同源 Cookie、CSRF 和站点动作幂等封装。会话互斥、OTP 桥接和 AI 客服抽屉沿用既有入口。
- **Unverified Items** 与 S9-01 Java 实际 DTO 的最终比对、V28 联调、真实浏览器剪贴板与凭证访问、MySQL 偏好落库及核销、独立审查。在实现提交时同仓库 S9-01 ref 仍为 `42533a8`，前端以 S9-01 原票和现有后端基线作契约对照，接口与渲染验证使用模拟响应。
- **Blockers** 前端本地交付无。真实联调依赖 S9-01 V28 可运行版本。

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：从 `42533a8` 在 `web/` 实现 S9-01 V28 接线。运单工作台按状态、片区及关键词服务端分页，查件和待返站候选使用真实字段。
- **本轮约束**：严守 `web/` 单目录边界，保持既有测试、CSRF 与 AI 客服抽屉完整可用。
- **下一步**：提交分支后交独立只读审查，并与 S9-01 合批联调及真实浏览器端到端验收。

## 偏差登记与知识晋升（Deviations & Promotion）

- **实现选择**：运单更新时间排序作用于当前页。调度员首页的最新批次概览继续使用其既有指标口径。收件人摘要只在列表接口提供真实字段时显示这些字段，收件详情直接使用详情 DTO。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：
