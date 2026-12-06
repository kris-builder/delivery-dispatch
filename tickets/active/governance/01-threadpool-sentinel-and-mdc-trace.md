# 01 线程池隔离、Sentinel 限流熔断与 MDC TraceID 全链路透传

**所属 Spec** `ROADMAP Stage 7`（关联：`../../docs/ROADMAP.md`、`../../docs/ARCHITECTURE.md`、`../../docs/ENGINEERING.md`）

**状态** `ready-for-agent`

**前置依赖 / Worktree** `main` 基线（`V26__create_settlement_ledger_and_reconcile_diff.sql`）

## 必读范围（精准指针）

- **全局规则与活记忆**：`AGENTS.md`、`tickets/STATE.md`
- **构建与配置**：`delivery/pom.xml`、`delivery/src/main/resources/application.yaml`
- **Web 与安全边界**：`delivery/src/main/java/org/example/delivery/web/ApiProblems.java`、`delivery/src/main/java/org/example/delivery/identity/EmployeeSecurity.java`、`delivery/src/main/java/org/example/delivery/fulfillment/EcommerceWebhookSecurity.java`
- **现有异步/事件写入点**：
  - `delivery/src/main/java/org/example/delivery/fulfillment/CourierInterceptNotifications.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/InboundReceipts.java`（L218–L231 `writeEvent`）
  - `delivery/src/main/java/org/example/delivery/fulfillment/TransferCustody.java`（L41–L64 `transfer`）
  - `delivery/src/main/java/org/example/delivery/pickupstation/TransferBatches.java`（L189–L200）
  - `delivery/src/main/java/org/example/delivery/messaging/OutboxEventService.java`、`OutboxRelay.java`、`OutboxMessage.java`

## 业务结果

为单体交付引擎补齐生产级工程治理护栏，严格防止 AI/人工代码在并发与异常下发生雪崩、错号与降级失真：

1. **Flyway 迁移（`V27__add_trace_id_to_parcel_event_and_outbox.sql`）**：
   - `ALTER TABLE parcel_event ADD COLUMN trace_id VARCHAR(64) NULL, ADD KEY ix_parcel_event_trace_id (trace_id);`
   - `ALTER TABLE outbox_event ADD COLUMN trace_id VARCHAR(64) NULL, ADD KEY ix_outbox_event_trace_id (trace_id);`
   - 迁移测试必须断言目标版本 `version = '27' AND success = 1`（禁止硬编码 `ORDER BY installed_rank DESC LIMIT 1`）。

2. **MDC + TraceID 全链路透传（`org.example.delivery.governance.TraceContext` + `TraceIdFilter`）**：
   - 最高优先级 `OncePerRequestFilter`（`@Order(Ordered.HIGHEST_PRECEDENCE)`）：读取请求头 `X-Trace-Id`（仅允许 `[A-Za-z0-9_-]{1,64}`；缺失或非法时生成 32 位小写无横杠 UUID），写入响应头 `X-Trace-Id` 并 `MDC.put("traceId", traceId)`，必须在 `finally` 块严格 `MDC.remove("traceId")` 防复用线程串号或泄漏。
   - `application.yaml` 显式配置日志 pattern（如 `logging.pattern.console` 包含 `[traceId=%X{traceId:-}]`）。
   - **契约零破坏铁律**：完整保留既有 `X-Request-Id` 逻辑不变；`RecipientTrackingController` 对不存在与越权访问的同构 `404 RESOURCE_NOT_FOUND` 响应体**严禁**新增字段（TraceID 仅在响应头 `X-Trace-Id` 与日志中可见）。
   - **落库与异步透传**：仅修改现有 4 处事件写入点——`InboundReceipts.writeEvent`、`TransferCustody.transfer`、`TransferBatches`（`STATION_TRANSFER_AUTHORIZED` 插入点）写入 `parcel_event.trace_id`，`OutboxEventService.append` 写入 `outbox_event.trace_id`（无 HTTP 上下文时允许 `NULL`）；`OutboxMessage` 增加 `String traceId` 字段，`OutboxRelay` 投递与消费端执行时以 `try-with-resources` 绑定并清理 `traceId` MDC。

3. **三类隔离 `ThreadPoolExecutor` 与运行监控（`org.example.delivery.governance.ExecutorConfig` + `GovernanceMetricsController`）**：
   - 封装 MDC 透传工具并显式装配三个独立有界 `ThreadPoolExecutor` Bean，全部注册 `@PreDestroy` 优雅停机（`shutdown()` + `awaitTermination`）及拒绝计数（`AtomicLong rejectedCount`）：
     - `batchInboundExecutor`（线程前缀 `batch-inbound-`，core=4, max=8, 有界队列 128，`CallerRunsPolicy` 反压不丢单）
     - `externalWebhookExecutor`（线程前缀 `ext-webhook-`，core=2, max=4, 有界队列 256，`AbortPolicy` 快速失败并递增 `rejectedCount`）
     - `crossLanguageExecutor`（线程前缀 `cross-lang-`，core=2, max=4, 有界队列 64，`AbortPolicy` 快速失败并递增 `rejectedCount`，为 Stage 8 Python AI 预留）
   - 重构 `CourierInterceptNotifications` 改为注入 `externalWebhookExecutor`，移除其类内私建的 `ThreadPoolExecutor`。
   - 新增受员工鉴权保护的只读端点 `GET /api/v1/staff/governance/metrics`（复用 `/api/v1/staff/**` 现有员工鉴权边界，无需修改 `EmployeeSecurity.java`），返回三类线程池实时快照（`poolName`, `corePoolSize`, `maxPoolSize`, `activeCount`, `poolSize`, `queueSize`, `queueCapacity`, `completedTaskCount`, `rejectedCount`）及 Sentinel 4 条受保护资源的实时计数快照（`resource`, `passedCount`, `blockedCount`, `degradedCount`）。

4. **纯 `sentinel-core` 限流与熔断降级（`SentinelConfig` + `SentinelGuardInterceptor`）**：
   - 仅在 `delivery/pom.xml` 引入纯 Java 核心库 `com.alibaba.csp:sentinel-core:1.8.8`（**严禁**引入旧版 `spring-cloud-starter-alibaba-sentinel` 或任何 `javax.*` 依赖）。
   - 通过可配置属性 `delivery.sentinel.*`（支持测试与压测按需覆写阈值）为以下 4 条热点链路注册 `FlowRule`（QPS 限流）与 `DegradeRule`（异常比例/异常数熔断）：
     - `inbound:scan`（`POST /api/v1/staff/inbound-batches/*/receipts`、`POST /api/v1/staff/scan-events/batch-sync`、`POST /api/v1/staff/delivery-signoffs/batch`、`POST /api/v1/staff/delivery-failures/batch`）
     - `tracking:recipient`（`GET /api/v1/me/parcels`、`GET /api/v1/me/parcels/*`）
     - `webhook:intercept`（`POST /api/v1/integrations/ecommerce/intercepts`）
     - `settlement:query`（`GET /api/v1/staff/settlement/**`、`POST /api/v1/staff/settlement/**`）
   - 限流触发 `FlowException` 统一返回 `429 Too Many Requests`（`application/problem+json`，`code = "RATE_LIMITED"`）；熔断触发 `DegradeException` 统一返回 `503 Service Unavailable`（`application/problem+json`，`code = "SERVICE_DEGRADED"`）。
   - **异常隔离铁律**：仅将非预期系统异常（即非 `ApiProblems.Failure`、非 `SecurityException`、非参数校验异常的 5xx 运行时/存储异常）通过 `Tracer.traceEntry(ex, entry)` 计入熔断指标；正常业务异常（400/403/404/409）**绝不**计入 Sentinel 异常熔断；`finally` 保证 `entry.exit()` 成对释放。

5. **禁止改动文件清单**：
   - 禁止修改 `delivery/src/main/resources/db/migration/V1..V26` 任何历史迁移；
   - 禁止修改 `EmployeeSecurity.java` 安全规则与 `RecipientParcels.java` 404 同构响应契约；
   - 禁止修改 `settlement/` 下任何记账、红冲或对账事务与锁逻辑；
   - 禁止修改 `ParcelStateMachine.java` 与任何既有表锁序。

## 验收场景

- [ ] **V27 迁移与 TraceID 透传**：`GovernanceMigrationTests` 在独立测试库验证空库建表与 `V26 -> V27` 升级，`flyway_schema_history` 存在 `version = '27' AND success = 1`；`GovernanceTests` 发送携带 `X-Trace-Id` 的入库/Outbox 请求，验证响应头 `X-Trace-Id` 原样回传、`parcel_event.trace_id` 与 `outbox_event.trace_id` 精确落库、Outbox 异步消费线程日志/上下文读取到相同 `traceId` 且任务完成后 MDC 彻底清空不污染后续任务。
- [ ] **线程池隔离与反压/拒绝验证**：`GovernanceTests` 验证 `batchInboundExecutor` 队列饱和后触发 `CallerRunsPolicy` 在调用线程完成执行不丢单；`externalWebhookExecutor` / `crossLanguageExecutor` 队列饱和后触发 `AbortPolicy` 快速失败并准确递增 `rejectedCount`；非员工或未登录访问 `GET /api/v1/staff/governance/metrics` 被拒绝，员工登录后读取到全部 3 个线程池与 4 个 Sentinel 资源快照。
- [ ] **Sentinel 限流（429）、熔断（503）与业务异常隔离**：`GovernanceTests` 验证超出 QPS 阈值触发 `429 RATE_LIMITED`（Problem JSON）；验证连续系统异常触发 `503 SERVICE_DEGRADED`；验证连续业务 404 / 409（如收件人查不存在运单或重复扫码冲突）**不会**触发熔断跳闸。
- [ ] **定向测试与打包**：在独立工作树执行定向测试（`GovernanceMigrationTests,GovernanceTests,S6OutboxTests,Inbound*Tests`）及 `./mvnw.cmd package -DskipTests`，日志重定向 `logs/` 且全部通过（开发阶段禁止跑全量 `verify`）。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：基于 `main`（`V26`）落地 Stage 7 工程治理底座（`V27` TraceID 透传 + 三类隔离线程池 + 纯 `sentinel-core` 限流熔断），全部隔离在 `governance` 新包与极小侵入点。
- **本轮约束**：严禁引入 Spring Cloud Alibaba Sentinel 旧 starter；严格 `CallerRunsPolicy` vs `AbortPolicy` 区分；MDC `finally` 必清理；400/403/404/409 业务异常绝不触发 Sentinel 熔断；`RecipientTracking` 404 响应体零字段改动。
- **下一步**：提交并推送 Ticket 至 `origin/main` 后通过 `t3` 派发开发与只读审查。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无（待实现后核对）
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：待合入后补充 `V27` 基线、`governance` 线程池/Sentinel/MDC 约束至 `tickets/STATE.md`、`docs/DATABASE.md`、`docs/ARCHITECTURE.md`、`docs/ENGINEERING.md` 并执行 `node scripts/sync-doc-toc.mjs`。
