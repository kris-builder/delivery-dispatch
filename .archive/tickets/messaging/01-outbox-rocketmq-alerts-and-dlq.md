# S6-01 Outbox + RocketMQ 顺序/延时滞留预警、通知与 DLQ 重放

**所属 Spec** `messaging/S6-01`（关联：[路线图](../../../docs/ROADMAP.md#mvp-过关后怎么补) · [架构设计](../../../docs/ARCHITECTURE.md#异常待办与可靠投递) · [数据库设计](../../../docs/DATABASE.md#redisrocketmq-与规划演进v20)）

**状态** `merged`（PR #31 · Merge Commit `885c92bb11a83b6bdbb3f4a0e56816d6d3b596fa`）

**前置依赖 / Worktree** 基于 `main`（`V24`）；工作树分支 `codex/messaging-s6-01-outbox-rocketmq-dlq`

## 必读范围（精准指针）

- **协作规则与活记忆**：`AGENTS.md`、`tickets/STATE.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、时间约定 L33–L38、异常处理和日志规范 L143–L181、开发验证与自检 L209–L218）
- **数据库 / 架构**：`docs/DATABASE.md`（L169–L207）、`docs/ARCHITECTURE.md`（L90–L100，ADR-047 L159）
- **切入源码**：
  - `delivery/src/main/java/org/example/delivery/fulfillment/InboundReceipts.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/CourierPickups.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/CourierDelivery.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/ParcelStateMachine.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/ExternalIntercepts.java`（参考 `parcel_exception` / `exception_action` 写法）
  - `delivery/src/main/java/org/example/delivery/identity/EmployeeSecurity.java`（只读：`/api/v1/staff/**` 已有权限边界）
  - `delivery/src/test/java/org/example/delivery/PickupPointCoordinatesMigrationTests.java`（参考 Flyway 升级测试写法）

## 业务结果

搭建 Stage 6 的事务发件箱与 RocketMQ 异步消息骨干（默认内置本地兼容实现 `LocalRocketMqTransport`，不改 `delivery/pom.xml` 引入重型外部依赖），确保核心入站、领件、签收/失败/返站写入在原 MySQL 短事务内零增锁提交 `outbox_event`，并在事务提交后可靠投递、保序消费、延时预警滞留与支持死信人工重放：

1. **Flyway 迁移 `V25__create_outbox_mq_dedup_and_notify_records.sql`**：
   - `outbox_event`：`id BIGINT AI PK`、`network_id BIGINT NOT NULL FK(org_unit)`、`parcel_id BIGINT FK(parcel)`、`waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL`、`event_type VARCHAR(64) NOT NULL`、`topic VARCHAR(64) NOT NULL`、`sharding_key VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL`、`delay_seconds INT NOT NULL DEFAULT 0`、`deliver_after DATETIME(6) NOT NULL`、`payload_json JSON NOT NULL`、`status VARCHAR(16) NOT NULL DEFAULT 'PENDING'`（CHECK IN `PENDING`/`SENT`/`FAILED`）、`retry_count INT NOT NULL DEFAULT 0`、`last_error VARCHAR(512)`、`created_at DATETIME(6) NOT NULL`、`sent_at DATETIME(6)`；索引 `KEY ix_outbox_poll (status, deliver_after, id)`、`KEY ix_outbox_waybill (waybill_no, id)`。
   - `mq_consume_dedup`：`id BIGINT AI PK`、`biz_key VARCHAR(160) NOT NULL`、`consumer_group VARCHAR(64) NOT NULL`、`topic VARCHAR(64) NOT NULL`、`waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL`、`consume_status VARCHAR(16) NOT NULL`（CHECK IN `PROCESSING`/`DONE`/`DLQ`）、`attempt_count INT NOT NULL DEFAULT 1`、`last_error VARCHAR(512)`、`payload_json JSON NOT NULL`、`created_at DATETIME(6) NOT NULL`、`updated_at DATETIME(6) NOT NULL`、`completed_at DATETIME(6)`；唯一键 `UQ uq_mq_dedup_biz_key (biz_key)`、索引 `KEY ix_mq_dedup_dlq (consume_status, updated_at, id)`、`KEY ix_mq_dedup_waybill (waybill_no, id)`。
   - `notify_record`：`id BIGINT AI PK`、`network_id BIGINT NOT NULL FK(org_unit)`、`parcel_id BIGINT NOT NULL FK(parcel)`、`waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL`、`channel VARCHAR(32) NOT NULL`（`MOCK_SMS`/`MOCK_PUSH`）、`template_code VARCHAR(64) NOT NULL`、`recipient_target VARCHAR(64) NOT NULL`、`content VARCHAR(512) NOT NULL`、`source_event_key VARCHAR(160) NOT NULL`、`status VARCHAR(16) NOT NULL DEFAULT 'SENT'`、`created_at DATETIME(6) NOT NULL`；唯一键 `UQ uq_notify_source_event (source_event_key)`、索引 `KEY ix_notify_parcel (parcel_id, created_at, id)`。
2. **文件与包归属（严禁修改 `delivery/pom.xml`、`EmployeeSecurity.java`、`settlement` 或 `redis`）**：
   - 新增包 `org.example.delivery.messaging`：
     - `OutboxEventService`（`Propagation.MANDATORY`）：在调用方 `@Transactional` 内插入 `outbox_event`（使用 `BeijingTime.now()`），并发布事务事件由 `@TransactionalEventListener` 在 `AFTER_COMMIT` 触发异步 `OutboxRelay`；绝不在现有 `parcel` / `worker_profile` 等表上额外加锁。
     - `RocketMqProperties` & `RocketMqTransport` SPI + `LocalRocketMqTransport` 默认实现（配置前缀 `delivery.rocketmq.*`，`delivery.rocketmq.enabled=false` 时仍可用本地实现或按开关决定自动 relay；按 `sharding_key` 即 `waybill_no` 分槽单线程顺序投递，支持 `deliver_after` 延时与最多 3 次重试进 DLQ）。
     - `OutboxRelay`：在履约事务外轮询到期且 `status='PENDING'` 的 `outbox_event`（立即消息 `deliver_after <= now` 或到期延时消息），投递成功后标记 `SENT` 与 `sent_at`；提供可被测试直接调用的 `relayPending(LocalDateTime now)` 与定时调度入口（可配置开关）。
     - `MqDedupStore`：通过 `INSERT IGNORE` + 行锁/状态判断实现并发消费占位：`PROCESSING` 状态并发隔离（已 `DONE` 直接幂等跳过；`PROCESSING` 抛异常触发退避不双写），连续失败达到 3 次（`attempt_count >= 3`）落为 `consume_status='DLQ'`。
     - `FulfillmentEventConsumer`：按 `waybill_no` 分区顺序消费履约事件（`PARCEL_INBOUND_RECEIVED`、`PARCEL_PICKED_UP`、`PARCEL_DELIVERED`、`PARCEL_DELIVERY_FAILED`、`PARCEL_RETURNED_TO_STATION`），结合 MySQL 当前 `parcel.stage` 单调性抑制乱序旧消息（例如已 `DELIVERED` 时收到迟到的 `PARCEL_PICKED_UP` 跳过通知），并在有效进展时幂等写入 `notify_record`（注意脱敏，不暴露完整敏感门牌，手机号掩码如 `138****5678`）。
     - `RetentionAlertConsumer`：消费 `RETENTION_CHECK_6H`（默认延时 21600s）与 `RETENTION_CHECK_24H`（默认延时 86400s）。消费时回查 MySQL `parcel` 当前 `stage` 与 `network_id`：
       - `RETENTION_CHECK_6H`：仅当包裹仍处于 `IN_STATION` 时写入 `parcel_exception`（`kind='RETENTION_6H_UNASSIGNED'`、`discovered_phase='DELAY_ALERT'`、`status='OPEN'`，同一包裹同一 `kind` Open 状态幂等不重复插）+ `exception_action` + `notify_record` 预警；若已领件/已签收/已退回则自动抑制（不落告警异常、仍记 `mq_consume_dedup` 为 `DONE`）。
       - `RETENTION_CHECK_24H`：仅当包裹仍处于 `OUT_FOR_DELIVERY` 或 `PENDING_STATION_RETURN`（即「有派无签」）时写入/升级 `parcel_exception`（`kind='RETENTION_24H_UNDELIVERED'`、`discovered_phase='DELAY_ALERT'`、`status='OPEN'`）+ `exception_action` + `notify_record` 告警；若已 `DELIVERED` / `STATION_RETURNED` / `RETURNED_UPSTREAM` 则自动抑制。
     - `MessagingController`（路径全在 `/api/v1/staff/**`，由 `EmployeeSecurity` 自动鉴权）：
       - `GET /api/v1/staff/retention-alerts`（网点调度员/管理员或操作员可读本网点分级「有派无签/滞留」工作清单，支持 `?level=6H|24H` 与 `?status=OPEN|CLOSED` 筛选及标准 `{items, page, pageSize, total}` 分页）。
       - `GET /api/v1/staff/mq/dlq`（限网点调度员 `NETWORK_DISPATCHER` 查看本网点关联运单的 `consume_status='DLQ'` 记录，分页）。
       - `POST /api/v1/staff/mq/dlq/{dedupId}/replay`（限本网点 `NETWORK_DISPATCHER` 授权重放死信；跨网点返回 404，非法角色返回 403，非 `DLQ` 返回 409；重放成功标记 `DONE`、写 `completed_at` 并完成对应业务投影/通知）。
       - `GET /api/v1/staff/notifications`（本网点员工按 `waybillNo` 或 `parcelId` 分页查询 `notify_record`）。
   - **最小增量埋点（仅 3 处、严禁改锁序）**：
     - `InboundReceipts.createReceipt(...)`：写入 `parcel_event` 与 `inbound_receipt` 后，调用 `OutboxEventService` 插入 `PARCEL_INBOUND_RECEIVED`（`delay=0`）与 `RETENTION_CHECK_6H`（`delay=21600s`）。
     - `CourierPickups.pickup(...)`：写入 `COURIER_PICKED_UP` 与 `trip_parcel` 后，插入 `PARCEL_PICKED_UP`（`delay=0`）与 `RETENTION_CHECK_24H`（`delay=86400s`）。
     - `CourierDelivery.record(...)`：写入 `parcel_event` 与投递/返站事实后，按动作插入 `PARCEL_DELIVERED` / `PARCEL_DELIVERY_FAILED` / `PARCEL_RETURNED_TO_STATION`（`delay=0`）。

## 验收场景

- [ ] **Outbox 事务原子性**：核心入站/领件/签收业务异常回滚时 `outbox_event` 0 写入；提交成功则 `outbox_event` 同事务落库并可通过 Relay 投递为 `SENT`。
- [x] **10 并发去重**：模拟 10 个线程并发投递相同 `biz_key` 消息，`mq_consume_dedup` 与 `uq_notify_source_event` 确保仅产生 1 条 `notify_record` 且 `consume_status='DONE'`。
- [x] **同运单乱序抑制**：包裹已 `DELIVERED` 后迟到投递的 `PARCEL_PICKED_UP` 被消费端识别并抑制，不覆写状态且不误发「派送中」通知。
- [x] **6h/24h 分级滞留预警（「有派无签」清单）与自动抑制**：入站 6h 仍在站生成 `RETENTION_6H_UNASSIGNED`；领件 24h 仍未签收生成 `RETENTION_24H_UNDELIVERED`；若到期前已领件或已签收则抑制不告警；网点员工可分页按 `level` 查询且跨网点隔离。
- [ ] **3 次重试进 DLQ 与授权重放**：模拟消费处理前 3 次抛出异常后落入 `consume_status='DLQ'`，清除故障后由本网点调度员调用 `POST /api/v1/staff/mq/dlq/{dedupId}/replay` 成功转为 `DONE` 并落库结果；非调度员/外网点调用被拒绝。
- [x] **V25 迁移升级测试**：空库与从 V24 升级均可成功迁移，`flyway_schema_history` 断言 `version = '25' AND success = 1`。

## 验收记录

- **Source Branch / Source Commit**：`codex/messaging-s6-01-outbox-rocketmq-dlq` / `e6bf7c5e1afa4dc683a96ee9a8e71e12785b70eb`
- **Changed Files**：`fulfillment/{InboundReceipts,CourierPickups,CourierDelivery}.java`；`messaging/` 内发件箱、Relay、本地 Transport、消费去重、两个消费者及员工 API 共 10 个 Java 文件；V25 迁移；`S6OutboxTests.java`、`S6OutboxMigrationTests.java`。
- **Tests / Test Results**：dot-source `e:/delivery-dispatch/scripts/use-local-tools.ps1` 后在 `delivery/` 执行 `./mvnw.cmd '-Dtest=S6OutboxTests,S6OutboxMigrationTests' package`，退出码 0，7 项通过（MySQL 8.4.13；5 项消息集成、2 项迁移），编译、测试编译和打包通过。空库与 V24 升级均用 `version = '25' AND success = 1` 断言。事务夹具验证业务状态和 Outbox 同时回滚、提交后 Relay 落库并标为 SENT；3 次注入失败后进入 DLQ，直接调用控制器验证跨网点、岗位授权、成功及重复重放。完整日志 `logs/s6-01-test.log`。
- **开发自检**：`git diff --cached --check` 通过。核对三个履约入口的既有显式锁顺序及禁改路径。V25 外键检查由 InnoDB 执行。
- **Unverified Items / Blockers**：逐个从实际入站、领件、签收入口注入回滚，以及通过真实员工会话和 CSRF 走 HTTP DLQ 重放、后台周期自动 Relay 与外部 RocketMQ Broker 联调仍待后续联调/验收。
- **Integration Branch / Integration Tests**：`codex/stage6-batch`，单容器全量 `./mvnw.cmd verify` 通过（**183 tests run, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**）。

## Review 发现

- **审查者与基线**：`antigravity / gemini-4-hydrogen`（`thought_level=medium`，Thread `mcp:4503f2e9-95b8-43c2-9473-9f3c4f08370e`），只读审计 `4096796..cc3d047`（零 Maven/Docker 重跑）。
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：`0 Critical / 0 High / 0 Medium / 0 Low`。无代码、权限、锁序、事务或迁移缺陷；并发去重锁升级规避、乱序抑制与跨网点/角色隔离已核验。
- **复审结论**：`PASS WITH MERGE CHECKLIST`（合并清单：更新 `tickets/STATE.md` V25 基线与 `ON DUPLICATE KEY` 锁模式、登记消息接口至 `docs/` 并执行 `sync-doc-toc.mjs`、集成批次全量 `mvnw verify` 验证）。

## 交接摘要 (UTF-8)

- **目标与基线**：基于 `main`（`V24`）交付 `V25` 与 `org.example.delivery.messaging.*` 异步发件箱、保序消费、6h/24h 滞留预警、模拟通知与 DLQ 重放。
- **本轮约束**：严禁修改 `delivery/pom.xml`、`EmployeeSecurity.java` 与 `settlement`/`redis` 模块；禁止改变现有 `fulfillment` 锁序；使用 `BeijingTime.now()` 与 `TestcontainersConfiguration` 单例 MySQL；仅跑本票定向测试与打包构建并将全量输出重定向到 `logs/`。
- **下一步**：Developer 在独立 worktree 实现、跑定向测试并回写验收记录，提交分支等待独立只读 Review。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：首轮 10 并发测试复现 `INSERT IGNORE` 后 `FOR UPDATE` 的锁升级死锁，改用 `INSERT ... ON DUPLICATE KEY UPDATE id = id`，在唯一键冲突时取得排他锁，复测通过。隔离入站保持原有隔离流程，常规入站事件仅在非隔离收货时写入。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：建议协调者将 MySQL 消费去重占位的锁升级实证纳入并发写约束，并登记员工查询及重放 API 契约。
