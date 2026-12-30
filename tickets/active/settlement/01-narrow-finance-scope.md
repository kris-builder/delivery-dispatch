# C1 共配网点账务边界收敛

**状态** `dev-complete`（未完成独立 Review / 真实 MySQL 批次验收）

**前置依赖 / Worktree** `main@09a7745bacb3a2c826b16bc33c9832efb30f7ed6`；`E:/delivery-scope-finance`；`scope-20261230/finance`；与 A/B 独立，无共享源码改动。

## 限定范围

依据用户最新 B2B 网点运营边界及 [全局硬约束](../../STATE.md)、[MODULES](../../../docs/MODULES.md)、[ENGINEERING](../../../docs/ENGINEERING.md) 的既有派费契约。只保留基于真实配送事件的默认派费、按业务日对账补差、计件与历史流水查询，以及已有扣减流水的红冲。无支付、审批工作流或新业务能力。

## 交付与验收

- [x] 移除 `POST /api/v1/staff/settlement/accrue` 和 `/penalties` 的 MVC 入口、服务方法、请求 DTO；不接收任意人工金额或新自由裁量扣减。运行代码和脚本无退役方法调用。
- [x] 保留 `accrueDeliveredParcel`、Outbox 消费者、T+1 漏账对账、账本查询/汇总和历史 `APPEAL_REVERSAL`；不改锁序、默认费率、岗位范围、历史流水或 Flyway。
- [x] 独立 MockMvc 验证退役入口 404 且无服务调用；旧红冲入口仍映射至原服务。定时配置/时区/调用测试通过。
- [ ] 真实 MySQL HTTP：有权调度不能经退役入口新增流水；并发自动入账一笔，历史扣减（测试库显式旧数据，仅为测试）并发唯一冲正，金额、引用、权限、账本历史及隔离不变；晚到自动入账与已补记流水不重复。测试已改并编译，Docker 未运行。
- [ ] 演示脚本由伪造扣减与任意费率写入改为只读轮询既有合成妥投的费账，区分现存历史人工入账、对账补记、事件关联派费与来源未核验行，不声称历史金额符合当前默认费率；PS parser 通过，待真实 demo 运行。不存在新造历史扣减样例。

## 交付记录

- **Source Branch / Source Commit**：`scope-20261230/finance` / `858a2cc240b3b5c6800f8cdc273ed2815f62bce8`（实现提交，本文件单独随分支提交）。
- **Changed Files**：
  - `delivery/src/main/java/org/example/delivery/settlement/SettlementController.java`
  - `delivery/src/main/java/org/example/delivery/settlement/SettlementLedgerService.java`
  - `delivery/src/test/java/org/example/delivery/SettlementAutoAccrualTests.java`
  - `delivery/src/test/java/org/example/delivery/SettlementServiceTests.java`
  - `delivery/src/test/java/org/example/delivery/settlement/SettlementScopeTests.java`（新增）
  - `scripts/seed-settlement-demo.ps1`
  - 此票。
- **Tests / Test Results**：
  - Corretto 21、缓存 Maven 3.9.16：`mvn -B -o -Daether.enhancedLocalRepository.trackingFilename=_finance_offline.repositories -Dtest=SettlementScopeTests,SettlementReconcileJobTests test`：退出 0，3 tests / 0 failures / 0 errors / 0 skipped。113 主代码、60 测试源文件编译成功。最初 standalone MVC 测试的原 principal resolver 未配置，修复测试配置后重新通过。
  - PowerShell `Parser.ParseFile`：脚本语法无错误；`git diff --check` 退出 0；运行代码 grep 无退役方法、操作类型调用。
- **Unverified Items / Blockers**：Docker 离线，按要求未启动或运行整套测试；上述 MySQL、历史数据升级、真实 MQ、demo 回放尚未执行。无迁移变更。未改 Web（没有扣减或人工入账控件，现有查询保留历史类型标签）。
- **Review**：开发自检完成，独立静态 Review 已通过；按 Review 补强两处测试证据，整批集成尚未执行；本分支未 push/merge。

## 偏差与交接（由协调者统一修订权威文档）

- 补录缺失费用只走默认费用与现有按日期补差；旧 `/accrue` 允许任意金额但不能改已入账金额，因此不再开放单票自定义金额。既有 `/appeals/{penaltyLedgerId}/approve` 只用于真实历史扣减纠正，禁止删除旧流水。
- `settlement_reconcile_diff` 当前实现只检查漏记（`AMOUNT_MISMATCH` 是历史表预留类型，不宣称支持实时金额差异校验）；当前费仅覆盖有配送员交接记录的妥投，不新增驿站费率。
- 协调者应更新共享 `README.md` 的旧自定义样例/扣减冲正回放说明，`docs/ENGINEERING.md` 现行 API 表、`docs/PROJECT.md` / `docs/MODULES.md` / `docs/DATABASE.md` 及受影响的 `tickets/STATE.md` 口径：新费用事实驱动，补差按日，旧扣减仅保留历史与纠正；V26、原历史账本、角色权限不变。文档目录同步依现有规范执行。
- 建议整批验证 `SettlementServiceTests`、`SettlementAutoAccrualTests`、`SettlementMigrationTests`、`FaultRecoveryAndConsistencyHttpTests`、`web/tests/settlementLedgerPanel.test.mjs` 及实际签收后自动费/对账 demo；共享文档本切片未改。

## Review 补强

- 已收敛独立静态 Review 的两处证据缺口：`SettlementServiceTests` 以尚无派费的精确区分大小写运单 `00ab` 验证错误网点和错误 parcel ID，分别断言无流水，随后原 T+1 补记、迟到自动事件去重断言仍保留。该集成测试需真实 MySQL 运行；本轮只编译。
- 演示脚本不假设旧卷的金额来自当前自动默认费率；展示已有人工入账/历史对账补记/事件关联但费率未核验/来源未核验的四类记录，保留原流水的操作账户及来源事件 ID。PowerShell parser 通过；只对脚本最终显示语句做 4 个合成记录分支检查，全部通过（不执行 HTTP、登录、演示数据写入）。
- Review 修正后同一离线 Maven 定向命令重新执行：退出 0，60 测试源文件重新编译，3/3 通过，无失败、错误或跳过；Docker 未启动。
