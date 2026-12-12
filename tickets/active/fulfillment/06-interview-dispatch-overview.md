# C 调度与运单统一事实查询

**所属 Spec** [fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md](../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md)

**状态** `dev-complete`（独立 API、共享页面接线与隔离栈验收完成）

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
- [x] 接线后以真实服务复跑首页、全指标下钻、分页、查件、会话、跨网点空数据及失败行为，保留网络证据和截图。

## 验收记录

- **Source Branch / Source Commit**：`codex/interview-c-dashboard`。独立实现 `1f2decd5bc71bcca303a79dc5fdc372a819ecfad`（开发基线 `45245af`），C 接线 `116d60269e339a448b9de8aebf8921ef2b359d1b`（第一批集成在 C 工作树 cherry-pick 至 `0db6abd`）。
- **Changed Files**：独立实现涉及 `InboundController.java`、`WaybillLookup.java`、`DispatchOverviewTests.java`、`IndustryAlignmentTests.java`、`DispatchOverviewPanel.vue`、`dispatchOverview.ts`、`ParcelBoardPanel.vue`、`parcelBoard.ts`、`consoleWorkbench.test.mjs` 和所属 Spec 的员工查询章节。接线涉及 `App.vue`、`DispatchOverviewPanel.vue`、`ParcelBoardPanel.vue`、`WaybillLookupPanel.vue`、`demoData.ts`、`parcelBoard.ts`、`consoleWorkbench.test.mjs`。
- **Tests / Test Results**：
  - 基线先跑 `mvnw.cmd -B -ntp -Dtest=DispatchOverviewTests test`，登录后的新增概览路径返回 403，测试以退出码 1 失败。完整日志 `%TEMP%/delivery-c-red.log`。
  - `mvnw.cmd -B -ntp -Dtest=DispatchOverviewTests,IndustryAlignmentTests,InboundReceiptTests,CourierTripClosureHttpTests package` 通过，退出码 0，38 项测试通过。MySQL 8.4.13 独立容器，按上下文隔离库，Java 使用随机端口。覆盖 40 票三页、双网点同单号、昨日待返站、作废、北京零点、自取核销、重复妥投事实去重、旧备货轮次、旧筛选和角色权限。日志 `%TEMP%/delivery-c-final-java.log`。
  - `node --test tests/*.test.*` 50 项通过，退出码 0。`npm run build` 通过，退出码 0。Vite 5519 对两个 Vue 组件模块转换均返回 HTTP 200。日志 `%TEMP%/delivery-c-web-test.log`、`%TEMP%/delivery-c-web-build.log`、`%TEMP%/delivery-c-vite.log`。
  - 前端行为测试记录每次概览刷新一次 GET，运单列表用日期下钻参数初始化时一次 GET。空数据由真库返回，HTTP 503 用前端行为测试复现。概览初次失败无计数，刷新失败显示上次成功时间及旧结果，运单列表失败不显示空列表。
  - 执行计划见 Java 日志的 `OVERVIEW_COUNTS` 和 `OVERVIEW_QUEUE`。41 票夹具上 MySQL 对包裹做全表扫描后按网点选出 40 票，实收通过 `uq_inbound_active_parcel` 唯一索引连接，待办先筛出两票并按 `ix_parcel_event_timeline` 查履约事件，结果上限 8 票。该计划来自功能夹具。
  - 接线后运行 `mvnw.cmd -B -ntp -Dtest=DispatchOverviewTests,IndustryAlignmentTests,InboundReceiptTests,CourierTripClosureHttpTests,ShowcaseAccessTests,ShowcaseDefaultsTests test`，退出码 0，43 项通过。北京跨日和实际自取仍由 MySQL 集成测试覆盖。完整日志 `%TEMP%/delivery-interview-c-wired-java.log`。前端 `node --test tests/*.test.*` 50 项、`npm run build` 均通过，日志 `%TEMP%/delivery-interview-c-wired-web.log`、`%TEMP%/delivery-interview-c-wired-build.log`。
  - 接线前后均运行 `pwsh -File scripts/demo.ps1 -ProjectName delivery-interview-c -WebPort 5519`，退出码 0，五个服务健康，模型配置为空。同栈同一批 8 票下，旧概览发 10 次员工业务 GET（批次清单、批次详情、8 次查件），新概览发 1 次。对照 [旧概览](E:/delivery-dispatch/logs/interview-c/01-before-overview.png)、[新概览](E:/delivery-dispatch/logs/interview-c/02-after-overview.png) 和 [旧请求记录](E:/delivery-dispatch/logs/interview-c/01-before-requests.json)。
  - Playwright + Edge 通过真实接口补收两批 36 票。浏览器逐一点击 10 张卡，全部匹配分页 `total`，每张卡首次查询 1 次，今日入站三页为 20/20/4 票且 ID 无重复。并发刷新和实物收回后再刷新，待返站 2→1、已收回 0→1，查件历史同时保留投递失败和收回事件。另一网点 10 项均为 0，跨网点运单和不存在运单均返回 404，退出登录后概览返回 401。浏览器注入 HTTP 503 验证初次失败没有计数，刷新失败保留上次成功时间和指标。证据见 [新请求记录](E:/delivery-dispatch/logs/interview-c/after-requests.json)、[分页](E:/delivery-dispatch/logs/interview-c/03-after-pagination.png)、[查件侧栏](E:/delivery-dispatch/logs/interview-c/04-after-drawer.png)、[刷新失败](E:/delivery-dispatch/logs/interview-c/05-after-refresh-error.png) 和 [另一网点空态](E:/delivery-dispatch/logs/interview-c/06-other-network-empty.png)。
- **Unverified Items / Blockers**：C 无开发阻塞。独立审查和第二批集成验收由协调者安排。浏览器 HTTP 503 通过拦截注入，跨日和驿站自取的自动化证据来自独立真库。

## Review 发现

- **开发自检**：检查暂存差异、兼容查询、现有角色范围及批次文件边界，`git diff --cached --check` 通过。
- **审查者与基线**：待协调者安排独立审查。
- **有效发现**：
- **复审结论**：

## 交接摘要

- `App.vue` 已挂载 `DispatchOverviewPanel`，将 `open-parcels` 发出的 `ParcelFilter` 原样交给运单台 `initialFilter`。员工会话切换回到概览，第一批演示入口继续按服务端可用性显示。D 可从 C 接线后的共享页面处理客服工单与结算。
- 5519 隔离演示栈保留为验收完成后的场景，包含 44 票实收及 1 票已收回。浏览器脚本及证据在 `E:/delivery-dispatch/logs/interview-c/`，复跑 8 票前后对照使用初始场景。
- `GET /api/v1/staff/dashboard/overview` 返回北京时间 `asOf` 及 `businessDate`。按 `filter` 下钻时保留日期原值，即使期间跨过北京零点。两次请求之间有履约状态变更时，刷新可获得最新结果。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。

## 协调者确认的查询契约

- `staff/parcels` 现有 `status` 返回值和筛选行为已有客户端依赖。用独立履约阶段或展示状态与筛选表达“已收回”等新口径；旧筛选的 `IN_STATION` 当前也匹配 `STATION_RETURNED`，新口径应能分别下钻。
- 概览与列表共用服务端查询判定。驿站备好沿用现行有效授权、交接轮次与备货事件的核对。待返站以 `parcel.stage` 和当前保管为准。保证时间轴与当前状态各自表达历史和事实。
- 今日入站计有效实收，无效或撤销扫描不计；今日签收计确已完成交付（含驿站自取），同票去重；待办按当前全量存量。保管方来自真实 holder 字段，受现有网点/岗位约束。
