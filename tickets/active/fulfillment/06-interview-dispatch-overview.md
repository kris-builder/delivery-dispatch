# C 调度与运单统一事实查询

**所属 Spec** [fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md](../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md)

**状态** `in-progress`（独立 API 与组件已提交，共享页面待接线）

**前置依赖 / Worktree** 第二批；后端查询和独立组件可先在隔离工作树准备，共用页面在第一批集成后接线，C 先于改 App.vue 的 D。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 C 节为完整验收条件。

## 业务结果

当前待办按网点所有有效在途及待处理实物状态聚合，跨日未完成继续计入。今日发生量按北京时间 [00:00, 次日 00:00) 的有效实收、实际交付事件去重计票。移除无同一批分母的签收率。统计与列表同一状态判定及筛选语义。

## 验收场景

- [x] 服务端聚合并返回统计时间及下钻筛选。旧 `status` 保持兼容，新增履约展示状态区分待返站、已收回、驿站已接收、已备好和未知状态。
- [x] 独立概览只链接服务器返回的筛选，返站与隔离待办按最近可见履约事件距今时间排列。本轮省去 24 小时未更新指标和签收率。
- [x] 独立阶段验证两网点、多批多页、跨日、空数据、失败及所有静态卡片等于列表 `total`，记录请求数和执行计划。
- [ ] 接线后以真实服务复跑首页和分页下钻的浏览器操作，保留网络证据和前后截图。

## 验收记录

- **Source Branch / Source Commit**：`codex/interview-c-dashboard` / `1f2decd5bc71bcca303a79dc5fdc372a819ecfad`，开发基线 `45245af`。
- **Changed Files**：`InboundController.java`、`WaybillLookup.java`、`DispatchOverviewTests.java`、`IndustryAlignmentTests.java`、`DispatchOverviewPanel.vue`、`dispatchOverview.ts`、`ParcelBoardPanel.vue`、`parcelBoard.ts`、`consoleWorkbench.test.mjs` 和所属 Spec 的员工查询章节。
- **Tests / Test Results**：
  - 基线先跑 `mvnw.cmd -B -ntp -Dtest=DispatchOverviewTests test`，登录后的新增概览路径返回 403，测试以退出码 1 失败。完整日志 `%TEMP%/delivery-c-red.log`。
  - `mvnw.cmd -B -ntp -Dtest=DispatchOverviewTests,IndustryAlignmentTests,InboundReceiptTests,CourierTripClosureHttpTests package` 通过，退出码 0，38 项测试通过。MySQL 8.4.13 独立容器，按上下文隔离库，Java 使用随机端口。覆盖 40 票三页、双网点同单号、昨日待返站、作废、北京零点、自取核销、重复妥投事实去重、旧备货轮次、旧筛选和角色权限。日志 `%TEMP%/delivery-c-final-java.log`。
  - `node --test tests/*.test.*` 50 项通过，退出码 0。`npm run build` 通过，退出码 0。Vite 5519 对两个 Vue 组件模块转换均返回 HTTP 200。日志 `%TEMP%/delivery-c-web-test.log`、`%TEMP%/delivery-c-web-build.log`、`%TEMP%/delivery-c-vite.log`。
  - 前端行为测试记录每次概览刷新一次 GET，运单列表用日期下钻参数初始化时一次 GET。空数据由真库返回，HTTP 503 用前端行为测试复现。概览初次失败无计数，刷新失败显示上次成功时间及旧结果，运单列表失败不显示空列表。
  - 执行计划见 Java 日志的 `OVERVIEW_COUNTS` 和 `OVERVIEW_QUEUE`。41 票夹具上 MySQL 对包裹做全表扫描后按网点选出 40 票，实收通过 `uq_inbound_active_parcel` 唯一索引连接，待办先筛出两票并按 `ix_parcel_event_timeline` 查履约事件，结果上限 8 票。该计划来自功能夹具。
- **Unverified Items / Blockers**：共享页面接线依赖第一批集成。首页真实路由、登录会话切换、浏览器请求、指标与工作台交互及截图在接线后验收，独立审查由协调者安排。

## Review 发现

- **开发自检**：检查暂存差异、兼容查询、现有角色范围及批次文件边界，`git diff --cached --check` 通过。
- **审查者与基线**：待协调者安排独立审查。
- **有效发现**：
- **复审结论**：

## 交接摘要

- 第一批集成后，在概览分支挂载 `DispatchOverviewPanel`。把 `open-parcels` 发出的 `ParcelFilter` 原样传给 `ParcelBoardPanel` 的 `initialFilter` 并切换到运单页。两个组件的 `session-expired` 沿用共享会话处理。等旧首页替换后再更新 `consoleWorkbench.test.mjs` 中的共享页面结构断言。
- `GET /api/v1/staff/dashboard/overview` 返回北京时间 `asOf` 及 `businessDate`。按 `filter` 下钻时保留日期原值，即使期间跨过北京零点。两次请求之间有履约状态变更时，刷新可获得最新结果。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。

## 协调者确认的查询契约

- `staff/parcels` 现有 `status` 返回值和筛选行为已有客户端依赖。用独立履约阶段或展示状态与筛选表达“已收回”等新口径；旧筛选的 `IN_STATION` 当前也匹配 `STATION_RETURNED`，新口径应能分别下钻。
- 概览与列表共用服务端查询判定。驿站备好沿用现行有效授权、交接轮次与备货事件的核对。待返站以 `parcel.stage` 和当前保管为准。保证时间轴与当前状态各自表达历史和事实。
- 今日入站计有效实收，无效或撤销扫描不计；今日签收计确已完成交付（含驿站自取），同票去重；待办按当前全量存量。保管方来自真实 holder 字段，受现有网点/岗位约束。
