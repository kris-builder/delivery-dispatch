# D 真实结算与演示内容清理

**所属 Spec** [fulfillment/0002-exception-ownership-and-recovery.md](../../../docs/specs/fulfillment/0002-exception-ownership-and-recovery.md)

**状态** `in-progress`

**前置依赖 / Worktree** C 的统计与筛选口径已定；结算独立接口和组件可先开发。App.vue 接线与真实异常入口在 C 接入后完成。结算沿用现有 Controller 与追加式台账契约。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 D 节为完整验收条件。

## 业务结果

调度可从任意运单核对真实关联流水及冲正。主导航剔除模拟工单和虚构结果，异常使用 C 的真实入口。

## 验收场景

- [x] 独立组件接入 ledger、summary、diffs，按各自查询契约传参。汇总独立于页，保留金额字符串、币种、原流水和独立空态、错误、权限。
- [x] 真实计提、独立扣减与冲正样例；验证追加、重复审批、网点隔离及 API 对库。000726080003 保持张先生、失败待返站起始事实。
- [ ] C 接线后，从真实运单列表进入这票的结算流水，移除模拟工单导航，复核异常详情、会话失效透传、刷新和截图。

## 验收记录

- **Source Branch / Source Commit** `codex/interview-d-ledger`，基线 `1ca4f81`，接口、组件与脚本提交 `b6f36c19612e1f13dc16e8d6c547e97524fb0216`。
- **Changed Files** `SettlementController.java`、`SettlementLedgerService.java`、`SettlementServiceTests.java`、`SettlementLedgerPanel.vue`、`settlementApi.ts`、`settlementLedgerPanel.test.mjs`、`seed-settlement-demo.ps1`。
- **Tests / Test Results**
  - 真实 HTTP 与 Testcontainers MySQL 8.4.13。先跑 `.\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=SettlementServiceTests' test`，退出 1，基线对指定运单只返回当天 2 条，预期精确运单历史 3 条。实现后同参数改用 `'-Dtest=SettlementServiceTests,SettlementMigrationTests' package`，退出 0，3 项通过。JBR 25 运行项目的 Java 21 构建。覆盖大小写、前导零、日期和人员组合、分页总数、汇总、默认业务日、对账差异、网点/配送员/岗位/匿名权限，并保留原有 100 并发计提与审批断言。完整输出为 `%TEMP%/d-ledger-red.log` 与 `%TEMP%/d-ledger-java.log`。
  - 独立演示栈 `delivery-interview-d`，Web 5521、API 18521、MySQL 13521（`delivery_interview_d`）、Redis 16521。原装载脚本预置 8 票后，两次执行 `.\scripts\seed-settlement-demo.ps1 -ApiPort 5521` 成功。经 Vite 同源代理登录并复查 14 条断言。MySQL 与 HTTP 逐条一致，`000726080001` 流水 1 计提 2.40 CNY 并关联妥投事件 19，`000726080007` 流水 2 扣减 -3.00 CNY、流水 3 冲正 3.00 CNY 并引用 2。新幂等键再次审批仍返回 3，库内合计 3 条。异网点查询返回空，操作员 403、未登录 401，配送员只能查本人。完整断言输出为 `%TEMP%/d-ledger-smoke.log`。
  - `000726080003` 在独立库为 `PENDING_STATION_RETURN / WORKER`，合成上门地址以张先生开头，绑定原张先生手机号，流水与汇总为空。基线装载脚本的独立 `parcel.recipient_name` 字段仍为空，演示姓名来自上门地址，留给 A 的装载契约验收。
  - `node --test tests/*.test.*` 退出 0，51 项通过，含 2 项新增 Vue 组件渲染与交互测试。覆盖筛选、分页与独立汇总、不同对账筛选、带大 ID 的原流水与金额、迟到响应、空态、失败、权限、会话失效。`npm run build` 退出 0（类型检查及生产构建）。完整输出为 `%TEMP%/d-ledger-web-tests.log` 与 `%TEMP%/d-ledger-web-build.log`。
  - 开发自检 `git diff --cached --check` 退出 0，逐项核对提交只包含本轮独立结算范围。真实演示仅启动 Java、Web、MySQL、Redis。
- **Unverified Items / Blockers** C 接线后验浏览器运单详情到真实流水、会话失效透传、异常入口、刷新及演示截图和 README。独立 Review 与集成验收待协调者发起。

## Review 发现

- **审查者与基线**：
- **有效发现**：
- **复审结论**：

## 交接摘要

- 总台账挂载 `<SettlementLedgerPanel @session-expired="sessionExpired" />`。运单详情挂载同一组件，传 `:waybill-no="当前运单号"` 并用运单号作为 `key`，透传同一会话事件。运单模式展示该票流水和汇总，总台账提供按业务日读对账差异。
- `ledger` 和 `summary` 传 `waybillNo` 且留空两个日期时查该票全历史，保证能看到跨日计提及冲正。省略运单号和日期时保持北京时间当天默认。只给一个日期时按该业务日；对账日期省略时保持北京时间昨天。
- 剩余硬编码来源为 `App.vue` 的客服工单导航、`ExceptionPoolPanel.vue` 的申诉工单及 `HitlDeskPanel.vue` 的模拟会话与建单反馈。后两处仍把 `000726080003` 写成虚假签收争议。结算组件里的模拟罚款和共配品牌占比已移除。`demoData.ts` 的运单号数组为演示查件快捷输入，下一轮复验快捷入口对应真实详情。
- 复演先装载 A 的合成运单，再执行 `.\scripts\seed-settlement-demo.ps1 -ApiPort <演示 Web 端口>`。该脚本只经既有结算写 API 追加三条样例。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。

## 协调者确认的只读接线

- `ledger` 支持 `workerId/startDate/endDate/page/pageSize`，`summary` 支持相同业务范围但不含分页，`reconcile/diffs` 独立用 `businessDate/page/pageSize`。
- 从任意运单定位流水需要精确运单过滤。现有 ledger/summary 无此入参，允许增量添加可选 `waybillNo`，复用网点/岗位及精确大小写语义，保持无参数旧契约。数据库完成所有筛选与汇总。
- 对 `000726080003` 禁止用任何金额或签收争议假设填充页面或造数。追加流水及冲正必须用另一个合成样例走已有写接口。
