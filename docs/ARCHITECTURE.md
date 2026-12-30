# 架构设计

业务目标见[项目手册](PROJECT.md)，模块归属见[模块设计](MODULES.md)，表结构见[数据库设计](DATABASE.md)，接口与测试规范见[工程规范](ENGINEERING.md)。当前入口见 [README](../README.md#7-详细文档索引)。

## 快速定位目录

- 当前有效决策：L16–L27
- 整体架构：L28–L38
- 技术栈：L39–L45
- 履约写入与重试：L46–L51
- 分配与交接一致性：L52–L58
- 异常待办与可靠投递：L59–L65
- 收件人授权与业务联系：L66–L71
- 决策记录：L72–L82

## 当前有效决策

| 范围 | 当前决定 |
| --- | --- |
| 主线底座 | 模块化单体 + MySQL（`JdbcClient` + Flyway `V1`–`V42` 增量演进，禁用 MyBatis-Plus 推翻重写）。 |
| 上门分配与回库 | **无草案、无精确班次、无趟次表、无人工关趟**（V41）：按片区负责人、请假与替班（V39）自动分配 `parcel.assigned_worker_id`；调度可逐票/批量改派。配送员扫码领取写入 `pickup_event_id`，普通或问题回库均为本人扫码一次完成交接（免网点二次确认）。 |
| 驿站分拨 | **网点直送驿站单交接，无转运司机**（ADR-050，V38）：在途保管归 `NETWORK`，站长实收才转 `PICKUP_STATION`；拒收/错件由网点操作员本人扫码一次收回。 |
| 身份与收件人 | 员工按所属单位、岗位与资源隔离；收件人用手机号验证码独立会话，保留查件、6 位取件码、当前保管方业务联系（`RecipientBusinessContacts`）与签收凭证，`homeOnly` 只读回显。**AI 客服已整体移除（ADR-049）**。 |
| 在途与估时 | **ETA 与在途位置已整体移除（ADR-048，V36）**：不做送达时间承诺，员工与收件人统一读实际交付事实。Redis 继续承接 GEO 围栏、热点只读缓存、取件码 Lua 防爆破与 Redisson 分布式锁。 |
| 异步、预警与对账 | **Transactional Outbox + RocketMQ**（演示/离线默认进程内替身 `LocalRocketMqTransport`，目标外部 RocketMQ）+ 消费去重 `mq_consume_dedup` + 只追加 `settlement_ledger` + 定时 T+1 对账（当前 Spring `@Scheduled` 默认关闭，目标外部 XXL-JOB）。 |
| 签收凭证存储 | 服务端本地私有目录 `DELIVERY_PROOF_ROOT`（Docker 卷 `proof-demo-data`），非对象存储。 |

## 整体架构

| 层 | 职责 |
| --- | --- |
| Web 前端（`web/`） | Vue 3 + TypeScript + Vite，Nginx 同源反代 `/api/v1`；提供员工工作台（调度/操作员/配送员/驿站）与独立收件人 H5（`recipient.html`）。 |
| Spring Boot 单体（`delivery/`） | 14 个业务/支撑包：`station`、`identity`、`fulfillment`、`courier`、`pickupstation`、`tracking`、`messaging`、`settlement`、`redis`、`governance`、`operation`、`time`、`demo`、`web`。 |
| MySQL 8.4 | 37 张现行表，以已提交事务为唯一履约与账务真相源。 |
| Redis 7 | GEO 驿站围栏、片区/查件热点只读缓存、取件码防爆破 Lua 脚本、Redisson 分布式锁；故障静默回源 MySQL。 |

模块调用关系见[模块依赖](MODULES.md#模块依赖)。

## 技术栈

- **后端**：Java 21、Spring Boot 4.2.0、Spring Security（服务端会话 + CSRF）、Spring JDBC（`JdbcClient`）、Flyway、MySQL 8.4.13、Redis 7 / Redisson、`sentinel-core`、SLF4J + MDC。
- **前端**：Vue 3、TypeScript、Vite、`@zxing/browser` 摄像头扫码，兼容键盘式扫码枪与手工录入。
- **构建与测试**：Maven Wrapper（`maven-surefire-plugin`，集成测试须命名 `*Tests.java`）、JUnit、Testcontainers（JVM 单例 `mysql:8.4.13` 容器 + 每上下文独立库）、Node 内置 `node --test`、Playwright E2E。
- **时区与环境**：全链路锁定北京时间（`Asia/Shanghai` / `+08:00`），MySQL 启动必带 `--default-time-zone=+08:00 --innodb-use-native-aio=OFF`，JDBC 显式携带 `connectionTimeZone=%2B08:00&forceConnectionTimeZoneToSession=true`。本地验证命令见 [README](../README.md#6-本地验证与测试入口)。

## 履约写入与重试

- **显式状态机与入站分区**：`fulfillment` 内状态转移经显式 FSM 校验；地址先按三段码（`area_grid_rule`）或「街道 + 小区」（`area_rule`）匹配片区，失败保留实收并记待补分原因。共配报文由 `BrandWaybillAdapter` 工厂路由。
- **幂等占位**：可重试写请求携带 `Idempotency-Key`（批量/离线接口逐条携带 `clientEventId`），在事务最先对 `operation_receipt` 执行 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` 占位并比对 SHA-256 `request_hash`；重放前先核归属与权限，同键异参返回 `409 IDEMPOTENCY_KEY_REUSED`。
- **异常隔离与作废**：缺单号/破损/清单外件写入 `inbound_quarantine`，由调度复核放行、退回或报损；错录实收在未交接前可作废并同步扣回 `sort_credit`。

## 分配与交接一致性

- **自动分配与改派**：入站命中片区后按当天生效负责人（替班人优先 → 固定负责人 → 待分配）写入 `parcel.assigned_worker_id` 与 `assigned_event_id`。随后登记的请假不回写存量，由调度在「请假未领」中批量/逐票改派。
- **扫码领取与本次领取校验**：短事务锁包裹后校验本人负责、当日在岗、在站且无阻断，写入 `COURIER_PICKED_UP` 事件、`custody_handover` 与 `pickup_event_id`。签收、受阻与回库均核对本次 `pickup_event_id`，防止重领前的延迟请求误操作当前手持件。
- **受阻与一次回库**：登记受阻后包裹仍由配送员本人手持，可恢复联系后直接签收（仅一笔派费）；普通回库清空 `pickup_event_id` 恢复在站可复领；问题回库登记开放 `DELIVERY_PROBLEM` 待网点调度/操作员核实处理。
- **驿站分拨单交接**：`parcel_authorization` 仅用于 `STATION_TRANSFER`；在途归 `NETWORK`，站长批签正常件转 `PICKUP_STATION`（逐票记缺失/破损/错件差异），拒收由网点操作员本人扫码一次收回；驿站备货在站锁下签发同站唯一 6 位 `pickup_code`，核销释放授权。

## 异常待办与可靠投递

- 履约事件、异常待办（含电商签名回调 `INTERCEPT_REFUND` / `REROUTE_REQUEST`）与 `outbox_event` 在同一 MySQL 事务提交；事务外 `OutboxRelay` 投递至 `RocketMqTransport`（支持演示故障暂停/恢复与受控重复投递）。
- 消费端以 `mq_consume_dedup` 做 `ON DUPLICATE KEY UPDATE id = id` + `FOR UPDATE` + `PROPAGATION_NESTED` 幂等隔离，3 次失败进入 DLQ 并提供授权重放。
- 派费与扣减写入只追加 `settlement_ledger`，申诉通过插正数 `APPEAL_REVERSAL`；`settlement:waybill:{waybill}` 分布式锁置于 `@Transactional` 外层。
- 治理层配置三类隔离有界线程池（`batchInboundExecutor` `CallerRunsPolicy`、`externalWebhookExecutor` / `crossLanguageExecutor` `AbortPolicy`，配合 `spring.task.execution.mode=force`）、纯 `sentinel-core` 限流/5xx 熔断与 `TraceIdFilter` MDC 全链路 `X-Trace-Id` 透传。

## 收件人授权与业务联系

- `recipient_login_challenge` 以手机号 SHA-256 为主键，登录端点受 `.anonymous()` 约束防员工会话混用（1 分钟冷却、5 分钟有效、5 次上限）。
- `RecipientParcels` 使用 `REPEATABLE_READ` 只读事务、`FORCE INDEX (ix_parcel_recipient_phone)` 与 `CAST(... AS BINARY)` 兼容 `+86` / 本地号；不存在与越权返回**完全同构的 `404 RESOURCE_NOT_FOUND`**（`requestId` 仅放 `X-Request-Id` 响应头）。
- 当前保管方业务联系由独立服务 `RecipientBusinessContacts` 随详情返回（热线配置项 `delivery.recipient-contact.service-hotline`，默认空）。

## 决策记录

以下为现行关键决策；早期已取代或已合入的 `ADR-001`–`ADR-046` 已完整归档至 [adr-history.md](../.archive/docs/adr-history.md)。

| 决策 | 原因与取舍 | 改动时重验 |
| --- | --- | --- |
| ADR-047 工程化增量补齐与 RocketMQ 选型（2026-12-03） | 保留 `JdbcClient + Flyway` 强一致底座增量演进，引入 FSM、多品牌适配、拦截 Webhook、Redis 治理、RocketMQ + Outbox、只追加派费账本/T+1 对账、线程池/Sentinel/MDC/JMeter。AI 客服条款已被 ADR-049 取代，在途/ETA 条款已被 ADR-048 取代。 | 验 FSM、Webhook 幂等、Redis 锁与降级、Outbox/MQ 去重与 DLQ、派费红冲与对账。 |
| ADR-048 移除 ETA 与在途位置（2026-12-28） | 末端网点不做送达时间承诺；`V36` 删除 `eta_estimate`、`trip_stop_item`、`trip_stop` 与 `delivery_trip.route_version`，统一读取实际交付事实。保留 Redis GEO 围栏、缓存与分布式锁。 | 验升级迁移、实际交付查询归属与无估时文案。 |
| ADR-049 移除 AI 客服、精简收件人查件（2026-12-28） | 删除 Java 客服链路、前端聊天、`ai-agent-service/` 与评测 CI；提取 `RecipientBusinessContacts`；退役 `PUT /recipient/preferences`，`homeOnly` 只读回显但保留分拨拦截规则。 | 验无 AI 启动、查件/取件码/业务联系/凭证及分拨拦截。 |
| ADR-050 移除转运司机、网点直送驿站（2026-12-29） | 取消独立转运司机岗位；在途归 `NETWORK`，站长实收转驿站，拒收/错件由网点操作员本人扫码一次收回。`V38` 清除 `transfer_batch.driver_id` 与 `transfer_check.driver_confirmed_at`。 | 验单交接实发/实收/收回、权限隔离与 V37→V38 在途升级保全。 |
