# S6-02 不可变派费红冲流水 `settlement_ledger` 与 XXL-JOB T+1 对账补偿

**所属 Spec** `settlement/S6-02`（关联：[路线图](../../../docs/ROADMAP.md#mvp-过关后怎么补) · [架构设计](../../../docs/ARCHITECTURE.md#异常待办与可靠投递) · [数据库设计](../../../docs/DATABASE.md#redisrocketmq-与规划演进v20)）

**状态** `merged`（PR #31 · Merge Commit `885c92bb11a83b6bdbb3f4a0e56816d6d3b596fa`）

**前置依赖 / Worktree** 基于 `main`（`V24`）；工作树分支 `codex/settlement-s6-02-ledger-reconcile`

## 必读范围（精准指针）

- **协作规则与活记忆**：`AGENTS.md`、`tickets/STATE.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、时间约定 L33–L38、异常处理和日志规范 L143–L181、开发验证与自检 L209–L218）
- **数据库 / 架构**：`docs/DATABASE.md`（L169–L207）、`docs/ARCHITECTURE.md`（L90–L100，ADR-047 L159）
- **切入源码**：
  - `delivery/src/main/java/org/example/delivery/redis/DistributedLockService.java`（只读复用：`withLock(...)`）
  - `delivery/src/main/java/org/example/delivery/planning/DraftPlanController.java`（参考：Redisson 锁在 `@Transactional` 外层调用）
  - `delivery/src/main/java/org/example/delivery/fulfillment/CourierDelivery.java`（只读：确认 `delivery_result` 与 `custody_handover` 落库口径）
  - `delivery/src/main/java/org/example/delivery/identity/EmployeeSecurity.java`（只读：`/api/v1/staff/**` 已有权限边界）
  - `delivery/src/test/java/org/example/delivery/PickupPointCoordinatesMigrationTests.java`（参考 Flyway 升级测试写法）

## 业务结果

搭建 Stage 6 不可变派费流水账与 T+1 自动对账补偿能力（不改 `delivery/pom.xml`、`fulfillment/`、`redis/`、`EmployeeSecurity.java`，XXL-JOB 作业以可插拔配置 + 标准可触发执行器落地，避免引入不兼容的第三方 Starter 冲突）：

1. **Flyway 迁移 `V26__create_settlement_ledger_and_reconcile_diff.sql`**：
   - `settlement_ledger`：`id BIGINT AI PK`、`network_id BIGINT NOT NULL FK(org_unit)`、`parcel_id BIGINT NOT NULL FK(parcel)`、`waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL`、`account_id BIGINT NOT NULL FK(worker_profile)`、`biz_type VARCHAR(32) NOT NULL`（CHECK IN `DELIVERY_FEE`/`PENALTY_DEDUCTION`/`APPEAL_REVERSAL`/`RECONCILE_COMPENSATION`）、`amount DECIMAL(12,2) NOT NULL`、`currency CHAR(3) NOT NULL DEFAULT 'CNY'`、`business_date DATE NOT NULL`、`ref_ledger_id BIGINT FK(settlement_ledger)`、`source_event_id BIGINT FK(parcel_event)`、`operator_account_id BIGINT FK(employee_account)`、`remark VARCHAR(255)`、`created_at DATETIME(6) NOT NULL`；
     - CHECK 约束：`amount <> 0` 且方向一致（`biz_type = 'PENALTY_DEDUCTION'` 时 `amount < 0`，其余三类 `amount > 0`）。
     - 唯一键与索引：`UQ uq_settlement_ledger_biz (waybill_no, biz_type, account_id)`、`KEY ix_settlement_account_date (network_id, account_id, business_date, id)`、`KEY ix_settlement_date (network_id, business_date, biz_type, id)`。
     - **严禁对该表执行任何 `UPDATE` 或 `DELETE`**，所有更正与申诉通过追加正数红冲流水完成。
   - `settlement_reconcile_diff`：`id BIGINT AI PK`、`network_id BIGINT NOT NULL FK(org_unit)`、`business_date DATE NOT NULL`、`parcel_id BIGINT NOT NULL FK(parcel)`、`waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL`、`account_id BIGINT NOT NULL FK(worker_profile)`、`diff_type VARCHAR(32) NOT NULL`（`MISSING_DELIVERY_FEE`/`AMOUNT_MISMATCH`）、`expected_amount DECIMAL(12,2) NOT NULL`、`actual_amount DECIMAL(12,2) NOT NULL`、`status VARCHAR(16) NOT NULL DEFAULT 'OPEN'`（CHECK IN `OPEN`/`COMPENSATED`/`IGNORED`）、`compensated_ledger_id BIGINT FK(settlement_ledger)`、`detected_at DATETIME(6) NOT NULL`、`resolved_at DATETIME(6)`；唯一键 `UQ uq_reconcile_diff (network_id, business_date, waybill_no, diff_type)`、索引 `KEY ix_reconcile_diff_date (network_id, business_date, status, id)`。
2. **文件与包归属（严禁修改 `delivery/pom.xml`、`fulfillment/`、`redis/`、`EmployeeSecurity.java`）**：
   - 新增包 `org.example.delivery.settlement`：
     - `SettlementLedgerService` & 事务外锁封装：
       - **分布式锁边界**：通过 `DistributedLockService.withLock("settlement:waybill:" + waybillNo, Duration.ofMillis(500), ...)` 在 `@Transactional` **外层**获取与释放（建议通过独立 Facade / `TransactionTemplate` 或 Spring 代理分层确保先拿 Redisson 锁再开数据库事务，避免持事务占锁与死锁）。
       - `accrueDeliveryFee(...)`：校验本网点包裹已 `DELIVERED`；通过 `delivery_result dr`（`dr.kind = 'DELIVERED_TO_RECIPIENT'`）关联 `custody_handover ch`（`ch.event_id = dr.event_id AND ch.from_kind = 'WORKER' AND ch.from_worker_id IS NOT NULL`）解析真实妥投配送员 `worker_profile.id`、`source_event_id` 与北京时间 `business_date`（`dr.completed_at` 转 `LocalDate`）。幂等追加 `DELIVERY_FEE`（默认金额来自 `delivery.settlement.default-delivery-fee: 1.50`，支持合法正数覆盖；`uq_settlement_ledger_biz` 冲突时幂等返回已存在流水）。
       - `recordPenalty(...)`：仅本网点调度员 `NETWORK_DISPATCHER` 可录入，校验运单与本网点 `worker_profile.id` 归属后，写入负数 `PENALTY_DEDUCTION` 流水（传入正数扣款额转负或显式校验金额范围）。
       - `approveAppealReversal(...)`：仅本网点 `NETWORK_DISPATCHER` 可对指定 `penaltyLedgerId` 申诉通过；校验原流水属于本网点且为 `PENALTY_DEDUCTION`、原记录不可修改，插入 `biz_type='APPEAL_REVERSAL'`、`amount = penalty.amount.abs()`、`ref_ledger_id = penalty.id` 的红冲流水；利用 `uq_settlement_ledger_biz` + 事务外 Redisson 锁保证并发重放绝对幂等，不重复红冲。
       - `queryLedger(...)` & `querySummary(...)`：按北京时间 `businessDate`（可选起止日期、默认当天）汇总 `SUM(amount)` 与明细条目。调度员可查本网点或指定本网点配送员；配送员（`NETWORK_COURIER`）只允许查本人 `employee.workerId()`，越权指定其他 `workerId` 返回 `403 FORBIDDEN` 或 `404`。金额 JSON 统一输出两位小数字符串（如 `"1.50"`）+ `"CNY"`。
     - `SettlementReconcileService` & `SettlementReconcileJob`（XXL-JOB T+1 对账兼容组件，配置 `delivery.xxl-job.enabled=false` 默认关闭定时外连）：
       - 对指定 `networkId` 与北京时间 `businessDate`（`[dayStart, dayEnd)`），精准查询应结清包裹：
         ```sql
         SELECT p.id AS parcel_id, p.waybill_no, ch.from_worker_id AS account_id, dr.event_id AS source_event_id
         FROM delivery_result dr
         JOIN parcel p ON p.id = dr.parcel_id
         JOIN custody_handover ch ON ch.event_id = dr.event_id
         WHERE p.network_id = :networkId
           AND dr.kind = 'DELIVERED_TO_RECIPIENT'
           AND ch.from_kind = 'WORKER'
           AND ch.from_worker_id IS NOT NULL
           AND dr.completed_at >= :dayStart AND dr.completed_at < :dayEnd
         ```
       - 对比 `settlement_ledger` 中该包裹及配送员是否已存在 `DELIVERY_FEE` 或 `RECONCILE_COMPENSATION` 流水；对缺失者幂等写入 `settlement_reconcile_diff`（`diff_type='MISSING_DELIVERY_FEE'`、`expected_amount` 默认派费、`actual_amount=0.00`）；当 `autoCompensate=true` 时加 Redisson 锁并在新短事务内追加 `RECONCILE_COMPENSATION` 流水并更新差异表 `status='COMPENSATED'`、`compensated_ledger_id`、`resolved_at`。
       - 提供 `runTPlusOne()`（默认对前一日 `BeijingTime.now().toLocalDate().minusDays(1)` 全网点对账）及 `@XxlJob` 元数据兼容方法（若无 xxl-job jar 则保留纯 Spring 可调度 + `@Scheduled` 受开关控的兼容实现与清晰注释）。
     - `SettlementController`（路径全部位于 `/api/v1/staff/settlement/**`，受 `EmployeeSecurity` 保护）：
       - `POST /api/v1/staff/settlement/accrue`（本网点调度员触发单票派费记账）
       - `POST /api/v1/staff/settlement/penalties`（本网点调度员录入扣款流水）
       - `POST /api/v1/staff/settlement/appeals/{penaltyLedgerId}/approve`（本网点调度员申诉通过红冲）
       - `GET /api/v1/staff/settlement/ledger`（分页查询不可变流水）
       - `GET /api/v1/staff/settlement/summary`（汇总当前净派费余额与分项统计）
       - `POST /api/v1/staff/settlement/reconcile/run`（本网点调度员手工/测试触发指定日期 T+1 对账与补偿）
       - `GET /api/v1/staff/settlement/reconcile/diffs`（本网点调度员分页查看对账差异明细）

## 验收场景

- [x] **百并发派费结算零差错**：100 线程并发对同一已妥投包裹调用 `accrueDeliveryFee`，`settlement_ledger` 仅生成 1 条 `DELIVERY_FEE`，金额为精确两位小数，0 死锁、净额准确。
- [x] **不可变扣款与百并发申诉红冲**：先落一笔 `-20.00` `PENALTY_DEDUCTION`，随后 100 线程并发调用 `approveAppealReversal`，验证原 `-20.00` 记录完全未被 `UPDATE`/`DELETE`，仅新增 1 条 `+20.00` `APPEAL_REVERSAL`（`ref_ledger_id` 指向原扣款），扣罚净影响为 `0.00`。
- [x] **岗位与网点/配送员隔离**：配送员不可录入扣款、审批申诉或查询他人明细（403/404）；跨网点调度员不可操作外网点流水或对账（404）。
- [x] **T+1 对账检出漏账并幂等补偿**：造出 `DELIVERED_TO_RECIPIENT` 但未写入 `DELIVERY_FEE` 的包裹，执行 T+1 对账（`autoCompensate=true`）检出 `MISSING_DELIVERY_FEE` 差异、自动追加 `RECONCILE_COMPENSATION` 并将差异置为 `COMPENSATED`；重复执行对账不新增重复流水或差异。
- [x] **V26 迁移升级测试**：空库与从 V24 升级均可成功迁移，验证正负金额 CHECK 约束拦截非法写入，`flyway_schema_history` 断言 `version = '26' AND success = 1`。

## 验收记录

- **Source Branch / Source Commit**：`codex/settlement-s6-02-ledger-reconcile` / `cbad0d89efe7e563be74eed8a13d1bf7b18d95df`（实现与测试提交，验收记录另提交）。
- **Changed Files**：`settlement/SettlementController.java`、`SettlementLedgerService.java`、`SettlementReconcileService.java`、`SettlementReconcileJob.java`、`V26__create_settlement_ledger_and_reconcile_diff.sql`、`SettlementMigrationTests.java`、`SettlementServiceTests.java` 及本票。
- **Tests / Test Results**：加载 `E:\delivery-dispatch\scripts\use-local-tools.ps1`，在 `delivery/` 执行 `./mvnw.cmd -o '-Dtest=SettlementMigrationTests,SettlementServiceTests' package`，退出码 0。MySQL 8.4.13 上 3 项通过，0 失败、0 错误、0 跳过，编译、测试编译及打包成功。完整日志 `logs/s6-02-test.log`。
- **并发与隔离证据**：派费与红冲各 100 个并发任务使用不同幂等键，每类仅一笔流水且无报错。同键改金额拒绝。原 -20.00 扣款完整保留，+20.00 红冲指向原记录。服务层覆盖配送员本人查询与越权拒绝，以及调度员跨网点写入拒绝和对账隔离。
- **对账与迁移证据**：先检出 OPEN 差异，再运行 T+1 作业补偿，复跑只有一笔补偿和一条差异；补偿后派费入口复用原流水。空库与 V24 升级均断言 `version = '26' AND success = 1`，校验运单 collation 及金额方向 CHECK。
- **开发自检**：暂存差异通过 `git diff --cached --check`。流水 SQL 仅追加，Redisson 包裹键在事务模板外获取与释放，受保护目录无改动。
- **Unverified Items / Blockers**：无开发阻塞。HTTP 会话端到端、真实 Redis 高并发与外部 XXL-JOB 联调待后续扩展验证。
- **Integration Branch / Integration Tests**：`codex/stage6-batch`，单容器全量 `./mvnw.cmd verify` 通过（**183 tests run, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**）。

## Review 发现

- **审查者与基线**：`antigravity / gemini-4-hydrogen`（`thought_level=medium`，Thread `mcp:a1b73682-2def-46d1-b6d6-40af84896571`），只读审计 `4096796..de0e162`（零 Maven/Docker 重跑）。
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：`0 Critical / 0 High / 0 Medium / 0 Low`。无代码、权限、不可变流水、事务外 Redisson 锁或 V26 迁移缺陷；百并发派费与红冲、金额精度及 T+1 补偿均已核验。
- **复审结论**：`PASS WITH MERGE CHECKLIST`（合并清单：更新 `tickets/STATE.md` V26 基线及结算契约、登记结算表与接口至 `docs/` 并执行 `sync-doc-toc.mjs`、集成批次全量 `mvnw verify` 验证）。

## 交接摘要 (UTF-8)

- **目标与基线**：基于 `main`（`V24`）交付 `V26` 与 `org.example.delivery.settlement.*` 不可变派费账务、红冲与 T+1 对账补偿。
- **本轮约束**：严禁修改 `delivery/pom.xml`、`fulfillment/`、`redis/`、`EmployeeSecurity.java`；Redisson 锁必须在 `@Transactional` 外层获取与释放；严禁 `UPDATE`/`DELETE` `settlement_ledger`；使用 `BeijingTime` 与 `TestcontainersConfiguration` 单例 MySQL；仅跑本票定向测试与打包构建并将全量输出重定向到 `logs/`。
- **下一步**：协调者安排独立只读 Review。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：采用票内授权的 Spring 定时兼容方案，默认 `delivery.xxl-job.enabled=false`，开启后按北京时间 02:00 调用 `runTPlusOne()`，可用 `delivery.xxl-job.cron` 覆盖。派费、扣款、红冲 HTTP 写入要求 `Idempotency-Key`，复用操作回执；手工对账按逐票短事务及业务唯一键重跑。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：合并时由协调者登记结算接口、幂等请求头和可配置调度入口。事务外 Redisson 规则已在 STATE。
