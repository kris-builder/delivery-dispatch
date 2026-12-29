# 06 体验精简 B4：调度端收敛

**所属 Spec** `planning/0001`（配送草案）；工程契约见 `docs/ENGINEERING.md` 计划接口行。

**状态** `merged`（PR #55 · Merge Commit `128cbdf`）

**前置依赖 / Worktree** 基线 B3（`e0500c3`，分支 `refactor/ux-simplify-eta-removal`）；工作树 `E:\delivery-dispatch-worktrees\ux-simplify`。

## 必读范围（精准指针）

- **Spec**：`docs/specs/planning/0001-area-pickup-plan.md` 实现决定（草案页默认时间、最近草案列表、隐藏包裹版本、补分记忆）。
- **工程规范**：`docs/ENGINEERING.md` 计划接口行（`GET /staff/delivery-plans` 最近草案列表）。
- **全局约束**：`tickets/STATE.md` 体验精简批次条目（B4 已记录）。

## 业务结果

真实调度员不愿手填时间、记草案编号，也不关心包裹版本号。本批收敛调度端过度设计：

- **S9 草案页贴现实**：默认以当前北京时间查询班次（原已默认，保留）；新增本网点**最近草案列表**（`GET /staff/delivery-plans?limit=`，只读、按网点隔离，含批次号/创建时间/总·已拟派·待安排件数），一键重开，保留「按编号打开」折叠兜底；逐票表格**隐藏包裹版本列**（`parcelVersion` 仍随发布请求做并发校验，仅不再作为可见列）。
- **S8 补分记忆**：人工补分成功后保留上次目标片区，连续补分到同一片区无需重复选择（原每次清空）。片区规则降级（目标片区不可用提示与可编辑）经核查现状已具备，未重复改造。

保留不动：草案版本并发校验、发布幂等与锁序、按网点隔离、调整流水、片区规则匹配。

## 验收场景

- [x] 最近草案列表按网点隔离（外网点不可见本网点草案），`limit=0` 返回 400，total=assigned+pending。
- [x] 草案页模板不含「包裹版本」列，含「最近草案」与一键重开；openRecent 读取对应草案。
- [x] 补分后目标片区保留。
- [x] 前端 76/76 + 构建通过；Java 草案 24/24。

## 验收记录

- **Source Branch / Source Commit**：`refactor/ux-simplify-eta-removal` / 见本票所在提交。
- **Changed Files**：后端 `DraftPlanController`（+GET 列表）、`DraftPlans`（+recent）、`DraftPlanStore`（+recent 查询与 Summary record）、`DraftPlanHttpTests`（+listsRecentDraftsScopedToOwnNetwork）。前端 `PlanningDraftPage.vue`（最近草案列表 + 隐藏版本列 + openRecent/refreshRecent）、`AreaAssignmentPanel.vue`（补分记忆）；测试 `planningDraftPage.test.mjs`（+隐藏版本列与最近草案用例）。文档 `ENGINEERING.md`、planning/0001、`STATE.md`。
- **Tests / Test Results**：Java 定向 `DraftPlanHttpTests,DraftAdjustmentHttpTests`（JDK 21 corretto，真实 MySQL Testcontainers）：DraftPlanHttpTests 24/24（含新增最近草案列表用例）、DraftAdjustmentHttpTests 9/9。前端 `node --test tests/*.test.*` 76/76；`npm run build` 通过。
- **Unverified Items / Blockers**：全量 `mvnw verify` 未跑（STATE 规则，合入后协调者跑）。无阻塞。

## Review 发现

- **审查者与基线**：待用户审查（本批为用户亲自验收的精简批次）。
- **有效发现**：待填。
- **复审结论**：待填。

## 交接摘要 (UTF-8)

- **目标与基线**：体验精简 B4，基于 B3（e0500c3）。完成后做 B5 收件人与文档收尾，每批独立提交可回滚。
- **本轮约束**：最近草案列表为只读新增端点，不改草案生成/发布业务规则；包裹版本仅隐藏展示，发布并发校验保持。
- **下一步**：用户审查 B4 → B5（S11 删 UTC 注释与 node-raw/S12 偏好只留必须上门/M10 详情页联系按钮）+ 全量文档收尾。

## 偏差登记与知识晋升（Deviations & Promotion）

- **S5/S7/S8 部分经核查已具备**：原清单 S5（监控独立路由）现状已是独立 `consoleView==='observability'` 侧栏入口；S7（今日在岗开关）现状 `StationSchedulingPanel` 已有逐人「登记请假/恢复在岗」与「安排当日在岗」；S8 片区规则降级现状 `AreaRulePanel` 已处理目标片区不可用。本批未重复改造，仅落地 S8 补分记忆与 S9。
- **S10 暂缓（需用户确认）**：司机兼岗演示账号收敛涉及 `DemoEmployeeData` 共享夹具（`courier-chen`/`demo-transfer-driver`）与大量身份/转运测试，属结构性变更，超出 UX 精简批次的安全范围，留待用户单独确认后再做。
- **观察到但未改的文档超前**：planning/0001 与 DraftGenerator 仍描述「投快递柜/交商铺」草案分组，而现行 `delivery_agreement` 仅 HOME/PICKUP（与 B2 courier Spec 修正同源）。属草案生成业务规则，非本 UX 批次范围，未改；建议后续单独核对 DraftGenerator 与文档一致性。
- **需晋升的长期规则**：已写入 STATE 体验精简批次条目（最近草案列表、隐藏包裹版本、补分记忆；S5/S7/S8 现状已具备；S10 暂缓）。