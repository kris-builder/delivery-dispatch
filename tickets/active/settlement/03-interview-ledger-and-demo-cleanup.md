# D 真实结算与演示内容清理

**所属 Spec** [fulfillment/0002-exception-ownership-and-recovery.md](../../../docs/specs/fulfillment/0002-exception-ownership-and-recovery.md)

**状态** `batch-verified`

**前置依赖 / Worktree** C 的调度概览和分页运单已接线。D 在集成基线上接入共享页面，沿用现有 Controller 与追加式台账契约。初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 D 节为完整验收条件。

## 业务结果

调度可从任意运单核对真实关联流水及冲正。主导航剔除模拟工单和虚构结果，异常使用 C 的真实入口。

## 验收场景

- [x] 独立组件接入 ledger、summary、diffs，按各自查询契约传参。汇总独立于页，保留金额字符串、币种、原流水和独立空态、错误、权限。
- [x] 真实计提、独立扣减与冲正样例；验证追加、重复审批、网点隔离及 API 对库。000726080003 保持张先生、失败待返站起始事实。
- [x] C 接线后，从真实运单列表或概览查件进入该票结算流水。移除模拟工单导航，复核异常详情、会话失效透传、刷新和截图。

## 验收记录

- **Source Branch / Source Commit** `codex/interview-d-ledger`，基线 `1ca4f81`，接口、组件与脚本提交 `b6f36c19612e1f13dc16e8d6c547e97524fb0216`。
- **共享页面接线起止** 在上轮原票提交 `4c66f25084006b6cea13a6e9ebd540bdc2984131` 上依次 cherry-pick `1ca4f81..8c80fdf`、`75dc04f..e683922`。接线起点 `1dfebd362b2e5ae2a6708c30b87f378222ab8351`，`git diff --exit-code e683922` 退出 0，树一致。接线终点 `1c7fe9185fda8622868e11bc54bc1e909f38b162`，原票记录在紧随其后的提交。
- **Changed Files** `SettlementController.java`、`SettlementLedgerService.java`、`SettlementServiceTests.java`、`SettlementLedgerPanel.vue`、`settlementApi.ts`、`settlementLedgerPanel.test.mjs`、`seed-settlement-demo.ps1`。
- **共享页面接线文件** `App.vue`、`ParcelBoardPanel.vue`、`DispatchOverviewPanel.vue`、`SettlementLedgerPanel.vue`、`consoleWorkbench.test.mjs`、`seed-settlement-demo.ps1`、README 与调度概览截图。删除无调用的 `ExceptionPoolPanel.vue` 和 `HitlDeskPanel.vue`。
- **Tests / Test Results**
  - 真实 HTTP 与 Testcontainers MySQL 8.4.13。先跑 `.\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=SettlementServiceTests' test`，退出 1，基线对指定运单只返回当天 2 条，预期精确运单历史 3 条。实现后同参数改用 `'-Dtest=SettlementServiceTests,SettlementMigrationTests' package`，退出 0，3 项通过。JBR 25 运行项目的 Java 21 构建。覆盖大小写、前导零、日期和人员组合、分页总数、汇总、默认业务日、对账差异、网点/配送员/岗位/匿名权限，并保留原有 100 并发计提与审批断言。完整输出为 `%TEMP%/d-ledger-red.log` 与 `%TEMP%/d-ledger-java.log`。
  - 独立演示栈 `delivery-interview-d`，Web 5521、API 18521、MySQL 13521（`delivery_interview_d`）、Redis 16521。原装载脚本预置 8 票后，两次执行 `.\scripts\seed-settlement-demo.ps1 -ApiPort 5521` 成功。经 Vite 同源代理登录并复查 14 条断言。MySQL 与 HTTP 逐条一致，`000726080001` 流水 1 计提 2.40 CNY 并关联妥投事件 19，`000726080007` 流水 2 扣减 -3.00 CNY、流水 3 冲正 3.00 CNY 并引用 2。新幂等键再次审批仍返回 3，库内合计 3 条。异网点查询返回空，操作员 403、未登录 401，配送员只能查本人。完整断言输出为 `%TEMP%/d-ledger-smoke.log`。
  - `000726080003` 在独立库为 `PENDING_STATION_RETURN / WORKER`，合成上门地址以张先生开头，绑定原张先生手机号，流水与汇总为空。基线装载脚本的独立 `parcel.recipient_name` 字段仍为空，演示姓名来自上门地址，留给 A 的装载契约验收。
  - `node --test tests/*.test.*` 退出 0，51 项通过，含 2 项新增 Vue 组件渲染与交互测试。覆盖筛选、分页与独立汇总、不同对账筛选、带大 ID 的原流水与金额、迟到响应、空态、失败、权限、会话失效。`npm run build` 退出 0（类型检查及生产构建）。完整输出为 `%TEMP%/d-ledger-web-tests.log` 与 `%TEMP%/d-ledger-web-build.log`。
  - 开发自检 `git diff --cached --check` 退出 0，逐项核对提交只包含本轮独立结算范围。真实演示仅启动 Java、Web、MySQL、Redis。
  - 接线后复跑 `.\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=SettlementServiceTests,SettlementMigrationTests,DispatchOverviewTests,ShowcaseAccessTests' test`，退出 0，7 项通过。前端 `node --test tests/*.test.*` 退出 0，52 项通过，`npm run build` 退出 0，最终 Compose 重建亦通过类型检查及生产构建。日志为 `%TEMP%/d-ledger-ui-java.log`、`%TEMP%/d-ledger-ui-web-tests.log`、`%TEMP%/d-ledger-ui-compose-final.log`。
  - `pwsh -File scripts/demo.ps1 -ProjectName delivery-interview-d-ui -WebPort 5531` 及对应 `-Action Check` 退出 0。MySQL 独立场景 `delivery_demo_671d9ab13a10`，五个服务健康。用 `pwsh -File scripts/seed-settlement-demo.ps1 -EnvFile .env.demo` 连续装载，稳定返回流水 ID 1、2、3。模型密钥和模型名为空。
  - Playwright 指定环境与 Edge 在 5531 实测三票。键盘打开 001 查计提，007 按票查看扣减和冲正原流水，003 从概览待办和运单侧栏均显示真实空态。总台账可看全范围汇总和对账空态。三条流水逐字段与 MySQL 一致，新键重复审批仍返回流水 3。异网点按票流水和汇总为空，运单详情 404，操作员查结算 403。实际注销会话后，运单结算抽屉与总台账收到 401 并回登录页。通过注入 503 核对汇总失败时流水空态仍独立显示。
  - 操作员从「补分·返站」输入 003 并确认收回，真实请求 200。MySQL 由 `PENDING_STATION_RETURN / WORKER` 变为 `STATION_RETURNED / NETWORK`，保留一条失败事件并新增一条收回事件，张先生地址标签和手机号绑定一致。调度刷新后待返站队列移除此票，运单详情保留两事件，结算仍为空。张先生从收件人快捷入口进入，刷新后公开时间线新增收回事件。概览新截图已替换旧假工单导航截图。
  - 浏览器复跑命令 `node E:/delivery-dispatch/logs/interview-d-ui/acceptance.mjs`，退出 0。证据 [请求及 API 对库](E:/delivery-dispatch/logs/interview-d-ui/requests.json)、[返站库状态](E:/delivery-dispatch/logs/interview-d-ui/return-transition.json)、[冲正详情](E:/delivery-dispatch/logs/interview-d-ui/02-parcel-reversal.png)、[返站后结算空态](E:/delivery-dispatch/logs/interview-d-ui/05-returned-ledger-empty.png)、[收件人刷新](E:/delivery-dispatch/logs/interview-d-ui/06-recipient-after-return.png)。复跑返站完整前后过程需要初始场景，当前验收库保留已返站结果。
- **Unverified Items / Blockers** 独立 Review 与批次集成验收待协调者发起。应用故障 UI 通过浏览器注入验证，业务数据、会话和返站均来自真实服务与 MySQL。

## Review 发现

- **审查基线** `78c93ef`。
- **有效发现** 中等。概览刷新只更新指标与待办，已打开的运单详情与结算、估时、配送进度子面板仍展示旧数据。
- **开发返修** 刷新同时重查已选运单，保留结算展开状态。详情加载结束后按当前履约状态重新挂载对应子面板。查件失败可原地重试，切单、关闭或会话失效时取消过期请求。真实 MySQL HTTP 测试补充对账差异跨网点为空的断言。
- **返修验证** `node --test tests/*.test.*` 53 项通过，`npm run build` 通过。命令 `.\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=SettlementServiceTests' test` 退出 0，真实 MySQL 测试 1 项通过。日志为 `%TEMP%/d-ledger-review-web.log`、`%TEMP%/d-ledger-review-build.log` 和 `%TEMP%/d-ledger-review-java.log`。
- **复审结论** 待协调者批次验证。

## 交接摘要

- 总台账与运单详情共用 `SettlementLedgerPanel` 和员工会话失效处理。概览查件和运单列表按需挂载该票结算视图，切换运单先回履约视图。总台账提供按业务日读取对账差异。
- 运单工作台的履约视图提供 `parcel-trace` 命名插槽，传出 `parcelId` 和 `waybillNo`。默认使用现有履约事件列表，后续协调者可在这里挂载 `ParcelTracePanel`。
- `ledger` 和 `summary` 传 `waybillNo` 且留空两个日期时查该票全历史，保证能看到跨日计提及冲正。省略运单号和日期时保持北京时间当天默认。只给一个日期时按该业务日；对账日期省略时保持北京时间昨天。
- 工单入口、模拟人工会话、虚构罚款、品牌比例及模拟建单反馈均已清理。待办沿用调度概览的真实状态、列表和详情。
- 复演先用 `demo.ps1` 装载合成运单，再以同一 `-EnvFile` 运行 `seed-settlement-demo.ps1`。脚本兼容本机源码联调用的 `-ApiPort` 和演示密码，两种方式均走既有结算写 API。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。

## 协调者确认的只读接线

- `ledger` 支持 `workerId/startDate/endDate/page/pageSize`，`summary` 支持相同业务范围但不含分页，`reconcile/diffs` 独立用 `businessDate/page/pageSize`。
- 从任意运单定位流水需要精确运单过滤。现有 ledger/summary 无此入参，允许增量添加可选 `waybillNo`，复用网点/岗位及精确大小写语义，保持无参数旧契约。数据库完成所有筛选与汇总。
- 对 `000726080003` 禁止用任何金额或签收争议假设填充页面或造数。追加流水及冲正必须用另一个合成样例走已有写接口。

## 第二批集成验证

- C 概览独立审查 PASS，追溯独立审查通过并要求完成页面联调。追溯已接入概览查件、调度运单台与操作员查件。浏览器确认运单 003 返站后保留投递失败原因和实际交接记录。追溯 API 与网点权限由真实 HTTP 和 MySQL 测试覆盖。
- D 采用不同执行线程的 Codex 复核。自动审批阻止了本次向 Antigravity 发送上下文。初审发现概览原地刷新后详情滞后，修复后定向复核通过。结构化合成收件人经原入站清单 API 写入新演示场景，旧卷保留。
- 集成 Java 定向命令包含 DispatchOverviewTests、ParcelTraceHttpTests、SettlementServiceTests、CourierTripClosureHttpTests、ShowcaseAccessTests、ShowcaseDefaultsTests、RecipientAiSupportTests。退出 0，32 项通过；新增跨网点对账差异断言后 SettlementServiceTests 单独通过。集成前端测试 53 项通过，类型检查和构建退出 0。
- 建议 PR 标题为 feat(fulfillment) 打通运单履约追溯与真实结算。按票展示实际交接、异常处理与资金流水。
