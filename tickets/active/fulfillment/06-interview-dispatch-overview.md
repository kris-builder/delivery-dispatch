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

## 第二批 C · 独立逐票保管与异常追溯

- **切片状态** `dev-complete`。既有 C 的整体状态和接线验收沿用上文。
- **Source Branch / Source Commit** `codex/interview-trace` / `10977fb8d159b662f3157b1c23e3ec897acb2754`，基线 `153d88f`。
- **Changed Files** `ParcelTraceController.java`、`ParcelTrace.java`、`ParcelTraceHttpTests.java`、`ParcelTracePanel.vue`、`parcel-trace.browser.mjs` 及所属 Spec 的「员工逐票保管与异常追溯」。
- **业务结果** 打开任一已获授权的运单详情时可按需查询当前保管、实物交接双方、失败原因、异常责任及处理单位和动作。授权只展示有现行记录支持的对象；当前保管、交接和异常均来自已提交数据。保管及责任对象用结构化角色与业务 ID 表示。

### 真实 MySQL 与 HTTP 证据

- MySQL 8.4.13 Testcontainers，从空库执行 V28 及前置迁移。四个测试类各用独立库及 Spring Boot 随机端口，业务数据和账号为合成夹具。
- 以本网点调度、操作员及配送员操作合成票 `000726081810`。从真实入站、计划发布、领件、登记联系不上，到操作员逐票确认收回，追溯先返回网点保管及领件授权，再返回配送员保管、一次失败及一条实物交接，收回后返回网点保管和第二条实物交接，原失败记录保留。签名改址请求产生 `OPEN` 异常和 `WEBHOOK_RECEIVED` 动作，验证处理单位、空责任方及地址脱敏。返站和异常动作的时间与库内原始列一致，响应带 `+08:00`。
- 对合成票 `000726081812`、`000726081813` 走真实分拨发布、司机确认、网点装车和驿站验收。接收票的保管及授权对象指向实际取件点；破损拒收票仍由司机保管，记录同一司机及网点责任、处理单位及 `STATION_ARRIVAL_REJECTED`，应答无验收自由文本。
- 刚入站票 `000726081811` 的三个历史数组为空，本网点调度和操作员得到相同响应。其他网点用实际存在的票 ID 返回与不存在 ID 同形的 `404 PARCEL_NOT_FOUND`，驿站站长及配送员为 `403`，匿名为 `401`。成功响应为 `Cache-Control: no-store`。

### 浏览器模拟证据与复跑

- Edge 独立组件挂载，拦截 HTTP 并提供合成响应。390px 和 1366px 检查面板呈现，窄屏断言无横向溢出。六次请求依次覆盖首屏记录、慢请求、切票空态、503、重试成功、401。旧请求刻意忽略取消并最后到达，当前票仍保持空态，会话失效仅上报一次。日志 `%TEMP%/delivery-c-trace-browser.log`，截图 `%TEMP%/delivery-parcel-trace-mXaFdC/trace-390.png` 和 `trace-1366.png`。

~~~powershell
# 在对应目录运行前加载共享本地工具
. E:/delivery-dispatch/scripts/use-local-tools.ps1

# delivery/
.\mvnw.cmd -o -B -ntp '-Dtest=ParcelTraceHttpTests,DispatchOverviewTests,CourierTripClosureHttpTests,StationPickupClosureHttpTests' package

# web/
npm.cmd ci
node --test tests/*.test.*
npm.cmd run build
node tests/parcel-trace.browser.mjs 'E:/delivery-dispatch/logs/ui-acceptance-tools/node_modules/playwright/index.mjs'

# 仓库根目录
node scripts/sync-doc-toc.mjs --check
git diff --check
~~~

- **Tests / Test Results** 最终 Maven 退出码 0，18 项通过，含新增追溯用例 3 项，后端打包成功。日志 `%TEMP%/delivery-c-trace-final-java.log`。前端 52 项、类型检查及构建、Edge 模拟用例均通过，退出码 0。前端日志 `%TEMP%/delivery-c-trace-web-test.log`、`%TEMP%/delivery-c-trace-web-build.log`。文档目录和暂存差异检查通过。
- **首轮验证修正** 第一次定向运行时，合成配送员账号继承了首登改密限制，领件返回 `403 PASSWORD_CHANGE_REQUIRED`，命令退出码 1。只修正测试账号夹具并保留既有断言。日志 `%TEMP%/delivery-c-trace-first-java.log`。
- **接线交接** 在运单详情挂载 `<ParcelTracePanel :parcel-id="detail.parcelId" @session-expired="emit('session-expired')" />`，并导入组件。接线后可在演示库打开 `000726080003`，核对失败原因和当前保管方，再由其他网点会话复验直接查询拒绝。
- **Unverified Items** 共享抽屉挂载后的浏览器与真实 API 联调、独立审查、CI 及本人现场复验待协调者执行。
