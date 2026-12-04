# 01 显式状态机收敛与多品牌共配适配器

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `dev-complete`

**前置依赖 / Worktree** 基于 `main`（`800409f`，Flyway 已落地至 `V19`）；从 `main` 新建 `codex/fulfillment-0003-01` 独立工作树开发

## 必读范围（精准指针）

- **Spec**：`docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、异常与日志 L131–L169）
- **数据库 / 架构**：`docs/DATABASE.md`（表结构 L127–L141、演进规划 L184–L196）、`docs/ARCHITECTURE.md`（ADR-047 L159）
- **现状代码**：`delivery/src/main/java/org/example/delivery/fulfillment/`（`InboundBatches.java`、`InboundReceipts.java`、`CourierPickups.java`、`CourierDelivery.java`）

## 业务结果

1. 新增 Flyway 迁移 `V20__add_parcel_brand_and_grid_code.sql`，为 `parcel` 增补 `brand_code VARCHAR(32) NULL`、`grid_code VARCHAR(32) NULL`（向后兼容既有存量与测试数据）。
2. 在 `fulfillment` 抽取出显式有限状态机 `ParcelStateMachine`（基于 `EnumMap` / 不可变转移矩阵定义合法跃迁动作与允许前置状态），取代分散的零散状态判断，非法跃迁抛出结构化业务异常（`409 PARCEL_STATE_CONFLICT`），且不改动任何既有合法业务规则与锁序。
3. 定义 `BrandWaybillAdapter` 接口与 `BrandWaybillAdapterFactory`（策略 + 工厂模式），至少实现 2 个主流共配品牌适配器与 1 个标准默认适配器，按品牌规则解析运单扩展属性与三段码（`grid_code`），入站导入与实收 Service 只依赖接口，新增品牌满足开闭原则。

## 验收场景

- [x] 单元测试覆盖 `ParcelStateMachine` 全量合法跃迁与关键非法跃迁（如 `DELIVERED` 回退到领件/在途、`STATION_RETURNED` 未复入站直接送达等），均精确放行或拒绝。
- [x] 多品牌入站（带 `brandCode` 与品牌专属报文结构）能正确落库 `parcel.brand_code` 与 `parcel.grid_code`；未传 `brandCode` 的存量请求走默认适配器完全向后兼容，原有回归全部通过。
- [x] Flyway `V20` 在 Testcontainers MySQL 8.4 上通过空库迁移与既有 `V19` 存量数据升级验证。

## 验收记录

- **Source Branch** `codex/fulfillment-0003-01`
- **Source Commit** `57dc3a3989f45f6b981e32671447c394f3c1e487`
- **Changed Files**：生产代码位于 `delivery/src/main/java/org/example/delivery/`。`fulfillment` 新增 `ParcelStateMachine`、`BrandWaybillAdapter`、`BrandWaybillAdapterFactory` 和 SF、ZTO、默认策略，改动入站清单、实收、隔离与复核、配送员领件与投递、驿站核销与转运保管。另改动 `pickupstation/TransferHandoverRecords.java`、`pickupstation/TransferReturns.java`。新增 `V20__add_parcel_brand_and_grid_code.sql`、`ParcelStateMachineTests`、`BrandWaybillAdapterFactoryTests`、`BrandParcelMigrationTests`，扩充 `InboundBatchTests`。
- **Tests**：从工作树根目录先执行 `. .\scripts\use-local-tools.ps1`，本工作树脚本未发现本地工具链，使用临时目录中的 Corretto 21.0.13.1。执行命令如下。

  ```powershell
  .\delivery\mvnw.cmd -f delivery/pom.xml '-Dtest=ParcelStateMachineTests,BrandWaybillAdapterFactoryTests,BrandParcelMigrationTests,InboundBatchTests,InboundReceiptTests,InboundMigrationTests,CourierPickupHttpTests,CourierLoadReturnHttpTests,CourierTripClosureHttpTests,TransferBatchHttpTests,TransferReceivingHttpTests,StationPickupClosureHttpTests,Wave1CrossTrackIntegrationTests,TripEtaMySqlTests' test-compile test *> logs/s4-01-tests.log
  ```

- **Test Results**：退出码 0，测试编译通过。共 66 项通过（4 项单元测试、62 项 MySQL 集成测试），失败、错误、跳过各 0 项。MySQL 8.4.13 空库与 V19 存量升级均断言 `version = '20' AND success = 1`。HTTP 回归核对品牌落库、旧清单指纹、旧格式扫码、精确运单匹配及非法阶段的回滚。
- **开发自检**：逐个核对包裹阶段写入口、原有前置校验、事务锁顺序和作用域。状态机不发起数据库查询。共用的运单字段依然按数据库二进制排序规则精确匹配。执行 `git diff --cached --check`。
- **Unverified Items**：Full main verify pending merge。独立审查待批次协调。真实承运方报文字段待对接验证。
- **Blockers**：无。

## Review 发现

- **审查者与基线**：Independent Reviewer（只读静态审查，未执行任何 Maven/Docker 命令）；审查范围 `3d61789b988eb06432a0f1676df4820e6a7919b1..a8b426c1517b2cc3b7af98f8a728c92418acef59`（分支 `codex/fulfillment-0003-01`，代码提交 `57dc3a39`，验证记录 `a8b426c1`）；核对测试日志 `logs/s4-01-tests.log`（66 passed, 0 failed, 0 errors, 0 skipped）。
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
  - 无代码、事务锁序、迁移或 Spec 违例发现（`ParcelStateMachine` 覆盖全部 10 个阶段与 14 个跃迁动作并抛出 `409 PARCEL_STATE_CONFLICT`；全局锁序及 `waybill_no` 大小写/前导零精确匹配、`SourceParcel` `@JsonInclude(NON_NULL)` 与 `InboundReceipts` 无品牌 `request_hash` 均保持向后兼容；`BrandWaybillAdapter` + `BrandWaybillAdapterFactory` 满足 Strategy+Factory 开闭原则；`V20__add_parcel_brand_and_grid_code.sql` 可空增量并通过 `version = '20' AND success = 1` 空库/V19 升级验证）。
  - 仅余合并文档同步清单（Merge Checklist）：
    1. `docs/DATABASE.md:131,189`：补充 `parcel.brand_code? VARCHAR(32)` / `grid_code? VARCHAR(32)` 并标注 `V20 已落地`。
    2. `docs/ENGINEERING.md:52,143`：入站实收接口补充可选 `brandCode`/`brandPayload`，`409` 错误码列表补充 `WAYBILL_BRAND_CONFLICT`；更新上述文档后运行 `node scripts/sync-doc-toc.mjs`。
    3. `tickets/STATE.md:8-9`：合入 `main` 后更新基线迁移版本至 `V20__add_parcel_brand_and_grid_code.sql` 并归档本子票。
- **复审结论**：`PASS WITH MERGE CHECKLIST`（代码与测试证据完备，无阻塞缺陷；由协调者合入 `main` 时落地上述文档同步与全量回归）。

## 交接摘要 (UTF-8)

- **目标与基线**：从 `800409f` 开工，确保作为 Stage 4 首张切片不破坏既有 Stage 1–3 全量测试。
- **本轮约束**：严禁改变 `parcel.stage` 现有枚举语义、既有锁序（`operation_receipt → delivery_plan → parcel → ...`）与 `waybill_no` 前导零精确匹配；`brand_code`/`grid_code` 必须兼容未显式传参的旧接口请求。
- **下一步**：提交并合入 `01` 后，解封 `02`（外部拦截 Webhook）与 `03`（入站作废/计划撤销）。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无（待开发结束后按实际核填）
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：无（待开发结束后按实际核填）
