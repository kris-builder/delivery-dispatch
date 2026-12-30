# 工程规范

本页与现行 27 个 Java Controller 及测试体系对齐。业务规则见[模块 Spec](specs/README.md)，表结构见[数据库设计](DATABASE.md)，事务与锁边界见[架构设计](ARCHITECTURE.md)。

## 快速定位目录

- RESTful API 接口规范：L16–L62
- 通用契约：L18–L27
- 时间约定：L28–L31
- 核心接口目录：L32–L62
- 用户认证和权限设计：L63–L77
- 异常处理和日志规范：L78–L92
- 测试策略：L93–L108
- 开发验证与自检：L102–L108

## RESTful API 接口规范

### 通用契约

| 项目 | 约定 |
| --- | --- |
| 基础路径 | 浏览器同源访问 `/api/v1`（以下路径省略此前缀）。 |
| 字段与分页 | JSON 用 `lowerCamelCase`；运单号、`BIGINT` ID 与版本号用十进制字符串；时间带 `+08:00`（ISO 8601），日期 `YYYY-MM-DD`，金额两位小数字符串。列表返回 `{items, page, pageSize, total}`（`page` 从 1 起，默认 20、上限 100）。 |
| 状态码 | 查询/结果动作 `200`，创建独立资源 `201` + `Location`，注销/无体更新 `204`，模拟验证码受理 `202`。 |
| 幂等与追踪 | 可重试写请求带 `Idempotency-Key`（批量/离线用逐条 `clientEventId`）；先核权限再查 `operation_receipt`，同键异参返回 `409 IDEMPOTENCY_KEY_REUSED`。每次请求返回 `X-Request-Id` 与 `X-Trace-Id`（支持透传合法 `[A-Za-z0-9_-]{1,64}`）。 |
| 版本与冲突 | 并发写入口提交 `expectedVersion` 或当前领取事件标识；事务内锁后重查状态与归属，整批冲突返回 `409`，逐条批量接口把失败写入对应明细。 |

### 时间约定

全链路（页面输入/回显、Java `BeijingTime.now()`、JDBC、MySQL、业务日期筛选）统一北京时间 `Asia/Shanghai`（`+08:00`）。时长与超时按实际经过时间计算。

### 核心接口目录

> 路径均已核对现行 Java Controller（`delivery/src/main/java/org/example/delivery/**`）。已随 V41 / ADR-049 / ADR-050 移除的 `/staff/delivery-plans*`、`/staff/shifts*`、`/staff/me/delivery-trips/current`、`/staff/station-returns*`、`/staff/courier-transfers*`、`/staff/accounts*`、`PUT /recipient/preferences`、`ai` 客服接口均已从目录删除。

| 模块 | 方法与路径 | 说明 |
| --- | --- | --- |
| 身份（员工） | `GET /auth/csrf`、`GET /auth/session`、`POST /employee-auth/login`、`POST /employee-auth/password-changes`、`POST /auth/logout` | CSRF、会话、登录、首登/重置改密、注销。 |
| 身份（收件人） | `POST /recipient-auth/otp-challenges`、`POST /recipient-auth/login`、`GET /recipient-auth/session` | 手机号挑战、验证码登录（`.anonymous()` 隔离）、会话查询。 |
| 演示辅助 | `GET /demo/availability`、`POST /recipient-auth/demo-inbox`、`GET /demo-proof/signoff-sample` | 仅 `demo-showcase` profile 可用，生产禁用。 |
| 网点与规则 | `GET /staff/areas`、`GET /staff/workers`、`GET/POST /staff/area-rules`、`GET/PATCH /staff/area-rules/{id}`、`GET/POST /staff/area-grid-rules`、`GET/PATCH /staff/area-grid-rules/{id}` | 片区与人员查询、街道/小区规则、三段码规则。 |
| 出勤与替班 | `GET/POST /staff/courier-leaves`、`POST /staff/courier-leaves/{leaveId}/cancel`、`GET/POST /staff/area-substitutes`、`GET /staff/shift-couriers` | **V39**：请假与撤销、片区当日替班、本网点可安排配送员。 |
| 驿站名册与围栏 | `GET/POST /staff/pickup-stations`、`GET /staff/pickup-points/nearest`、`GET /staff/pickup-points/{pickupPointId}/fence-check` | 下属驿站名册、Redis GEO 最近驿站与电子围栏（故障回源 Haversine）。 |
| 入站与补分 | `POST/GET /staff/inbound-batches`、`POST /staff/inbound-batches/live`、`GET /staff/inbound-batches/locate`、`GET /staff/inbound-batches/{batchId}`、`GET /staff/inbound-batches/{batchId}/home-staging` | 导入/列表、现场新预报（仅演示调度）、`locate?waybillNo=` 单查定位、批次详情、上门候选。 |
| 扫码、隔离与作废 | `POST /staff/inbound-batches/{batchId}/receipts`、`GET /staff/inbound-receipts/{receiptId}`、`POST /staff/inbound-receipts/{receiptId}/voids`、`POST /staff/inbound-batches/{batchId}/quarantines`、`POST /staff/inbound-batches/{batchId}/quarantines/{quarantineId}/reviews` | 连续扫码（支持 `brandCode`/`quarantineIfUnlisted`）、实收查询与作废扣回计件、异常隔离与复核。 |
| 分拣与查件 | `GET /staff/parcels/pending-area`、`POST /staff/parcels/{parcelId}/area-assignments`、`GET /staff/me/sort-credits` | 待补分清单、人工补分、本人有效与作废计件明细。 |
| 调度与统一追溯 | `GET /staff/parcels`、`POST /staff/parcels/reassignments`、`GET /staff/dashboard/overview`、`GET /staff/parcels/{parcelId}/trace` | 运单分页/筛选检索、逐票与批量改派、调度概览、只读 `REPEATABLE_READ` 逐票保管与异常追溯。 |
| 操作回执 | `GET /operations/INBOUND_RECEIPT/{key}`、`GET /operations/COURIER_PICKUP/{key}`、`GET /operations/COURIER_LOAD_RETURN/{key}` | 查询本人对应命令已提交回执（结果未知时先查再原键重试）。 |
| 配送员作业 | `GET /staff/me/pickup-items`、`GET /staff/me/current-work`、`POST /staff/me/pickups`、`POST /staff/me/load-returns` | 本人待领、本人当前未处理与今日已处理（仅本人实持件附 `recipientPhone`）、扫码领取、本人扫码一次回库（普通/问题）。 |
| 投递与问题件 | `POST /staff/parcels/{parcelId}/delivery-attempts`、`POST /staff/parcels/{parcelId}/delivery-results`、`GET /staff/delivery-problems`、`POST /staff/delivery-problems/{exceptionId}/resolve` | 投递尝试、本人/代收签收、网点问题件清单与两岗核实处理。 |
| 批量与离线同步 | `GET /staff/scan-events/receipts/{clientEventId}`、`POST /staff/scan-events/batch-sync`、`POST /staff/delivery-signoffs/batch`、`POST /staff/delivery-failures/batch` | 每批 1–100 条逐条幂等；失败原因 6 码：`RECIPIENT_UNREACHABLE`、`ACCESS_BLOCKED`、`RECIPIENT_REFUSED`、`WRONG_PHONE`、`WRONG_ADDRESS`、`RECIPIENT_REQUESTED_STATION`。 |
| 实际交付与凭证 | `GET /staff/parcels/{parcelId}/delivery-outcome`、`POST /staff/delivery-outcomes:batch`、`POST/GET /staff/parcels/{parcelId}/proof`、`POST /staff/parcels/{parcelId}/proof/revoke`、`POST /staff/proofs/purge-expired` | 实际交付查询（无 ETA）、凭证上传（JPEG/PNG/WebP ≤6MB）/下载/作废/过期清理。 |
| 电商拦截与提醒 | `POST /integrations/ecommerce/intercepts`、`GET /staff/me/intercept-tasks`、`GET /staff/me/intercept-events` | HMAC-SHA256 签名回调（`X-Webhook-Signature`）、配送员本人实持件开放待办与 SSE 刷新信号。 |
| 分拨与驿站作业 | `GET/POST /staff/transfer-batches`、`GET /staff/transfer-batches/candidates`、`GET /staff/transfer-batches/{id}`、`GET /staff/transfer-batches/{id}/handover`、`POST /staff/transfer-batches/{id}/loads`、`POST /staff/transfer-batches/{id}/receipts`、`POST /staff/transfer-batches/{id}/return-receipts` | 网点直送驿站单交接（ADR-050）；候选/发布拦 `409 PREFERENCE_HOME_ONLY`。 |
| 驿站站内 | `GET /staff/pickup-stations/{stationId}/inventory`、`POST /staff/pickup-stations/{stationId}/shelvings`、`POST /staff/pickup-stations/{stationId}/pickup-confirmations`、`POST /staff/pickup-stations/{stationId}/home-delivery-requests` | 驿站库存（支持 `waybillNo`/`phone`/`status`）、备货签发 6 位取件码、核销释放授权、改上门诉求登记。 |
| 消息与演练 | `GET /staff/retention-alerts`、`GET /staff/notifications`、`GET /staff/mq/outbox`、`POST /staff/mq/outbox/relay`、`POST /staff/mq/relay/pause`、`POST /staff/mq/relay/resume`、`POST /staff/mq/outbox/{outboxId}/redeliver`、`GET /staff/mq/dlq`、`POST /staff/mq/dlq/{dedupId}/replay` | 滞留预警、模拟通知、Outbox 演练（暂停/恢复/重投受 `demo-showcase` 保护）与死信重放。 |
| 派费与对账 | `POST /staff/settlement/accrue`、`POST /staff/settlement/penalties`、`POST /staff/settlement/appeals/{penaltyLedgerId}/approve`、`GET /staff/settlement/ledger`、`GET /staff/settlement/summary`、`POST /staff/settlement/reconcile/run`、`GET /staff/settlement/reconcile/diffs` | 只追加派费入账/扣款/红冲/T+1 对账与差异查询（配送员仅查本人）。 |
| 治理与一致性 | `GET /staff/governance/metrics`、`GET /staff/governance/observability`、`GET /staff/consistency/audit` | 线程池/Sentinel 指标、可观测演练面板、6 维业务一致性巡检。 |
| 收件人查件 | `GET /me/parcels`、`GET /me/parcels/{parcelId}`、`GET /me/parcels/{parcelId}/proof`、`GET /me/parcels/{parcelId}/pickup-code` | 本人列表、详情（含 `businessContact` 与只读 `homeOnly`）、凭证下载、取件码（含真实 `expiresAt`）。越权与不存在返回同构 `404`。 |

> 电商回调签名原文：`幂等键头原值（缺省空）+ "\n" + 原始请求体字节`，以 UTF-8 密钥做 HMAC-SHA256 十六进制放 `X-Webhook-Signature`；请求体 ≤ 8 KiB，非法签名 `401 INVALID_WEBHOOK_SIGNATURE`，未绑定/停用网点 `403 FORBIDDEN`。

## 用户认证和权限设计

- **员工会话**：BCrypt 密码；首登或重置后仅允许查会话、改密与注销。Cookie `HttpOnly`、`SameSite=Lax`（HTTPS 显式启用 `Secure`），空闲超时 `delivery.employee.session-timeout` 默认 `30m`。
- **收件人会话**：手机号验证码 + SHA-256 主键限流（`.anonymous()` 隔离）；与员工会话互斥，每次读取重新核验手机号归属。
- **CSRF**：修改请求带服务端返回的头名与令牌；登录、改密、注销后刷新。

| 角色 | 允许范围 |
| --- | --- |
| 网点操作员 | 本网点入站实收、补分、分拨出库与拒收收回、问题件核实。 |
| 网点调度 | 本网点规则、请假替班、改派、分拨批次、入站作废、问题件核实、派费/对账/DLQ 与演练（配置受限）。 |
| 网点配送员 | 本人待领与实持件领取、签收、受阻、一次回库、批量/离线同步、拦截提醒与本人派费查询。 |
| 驿站站长 | 本站分拨验收、差异登记、库存、备货、自取核销与改上门诉求登记。 |
| 驿站分拣员 | 仅本站已实收且本站保管件的上架与备货。 |
| 收件人 | 仅查本人运单、取件码、签收凭证与当前保管方业务联系。 |

## 异常处理和日志规范

统一返回 `application/problem+json`（`type`、`title`、`status`、`detail`、`code`、`requestId`），禁暴露堆栈与 SQL。

| HTTP | 常见错误码 | 处理原则 |
| --- | --- | --- |
| `400` | `INVALID_REQUEST`、`INVALID_AREA` | 指出可修正字段。 |
| `401` | `SESSION_REQUIRED`、`SESSION_EXPIRED`、`INVALID_CREDENTIALS`、`INVALID_OTP`、`INVALID_WEBHOOK_SIGNATURE` | 登录页统一提示；会话失效后重登。 |
| `403` | `FORBIDDEN`、`CSRF_INVALID`、`PASSWORD_CHANGE_REQUIRED`、`FAULT_DEMO_DISABLED` | 按提示重获 CSRF 或改密，演练关闭直接拦截。 |
| `404` | `RESOURCE_NOT_FOUND`、`WAYBILL_NOT_FOUND`、`WAYBILL_NOT_EXPECTED`、`PARCEL_NOT_FOUND`、`OPERATION_NOT_FOUND` | 收件人查件对不存在与越权返回**完全同构 `404 RESOURCE_NOT_FOUND`**（`requestId` 仅放响应头）。 |
| `409` | `VERSION_CONFLICT`、`PARCEL_STATE_CONFLICT`、`IDEMPOTENCY_KEY_REUSED`、`INBOUND_BATCH_MISMATCH`、`WAYBILL_QUARANTINED`、`PREFERENCE_HOME_ONLY`、`PICKUP_CODE_MISMATCH`、`TRANSFER_PARCEL_CONFLICT` | 展示冲突票件并保留用户输入，由人工核对后再提交。 |
| `429` / `503` | `RATE_LIMITED`、`SERVICE_DEGRADED`、`DEPENDENCY_UNAVAILABLE` | 限流退避；熔断仅计非业务 5xx 系统故障。写结果未知先查回执再原键重试。 |

- 结构化日志记录 `traceId`/`requestId`、路由模板、耗时与错误码；严禁打印密码、验证码、Cookie、令牌、完整手机号、详细地址、取件码与原始凭证。

## 测试策略

| 层级 | 覆盖重点 | 工具 |
| --- | --- | --- |
| 单元测试 | FSM 跃迁、地址/三段码匹配、失败原因、脱敏与时间边界 | JUnit / `node --test` |
| HTTP 与 MySQL 集成 | 权限、CSRF、幂等重放、行锁并发、回滚、空库与升级迁移 | Spring Boot Test + Testcontainers `mysql:8.4.13`（JVM 单例容器，集成测试必须命名 `*Tests.java`） |
| 依赖与压测 | Redis 围栏/缓存/Lua/锁、Outbox/MQ 去重与 DLQ、派费红冲与 T+1 对账、Sentinel 限流 | 真实 MySQL/Redis + `perf/` 脚本 |
| 端到端回归 | 现场新预报→分拣补分→领件签收/凭证→收件人核验→异常回库→对账 | `web/tests/*.e2e.mjs`（Playwright） |

### 开发验证与自检

- 先用定向测试复现/锁红灯，再做最小实现与回归；涉及 DB/事务/并发改动必须跑真实 MySQL 测试。
- 重要 HTTP 写入同时核对响应与落库；大输出命令重定向到 `logs/`。
- 查阅 `ENGINEERING.md` / `DATABASE.md` / `ARCHITECTURE.md` 先看顶部目录再按行号切片；改动后运行 `node scripts/sync-doc-toc.mjs` 同步目录行号（CI 自动 `--check`）。
- 独立审查遵循[交付审查规则](../.agents/skills/review-delivery/SKILL.md)，派工与批次流程见[主协调者操作手册](ORCHESTRATION.md#主协调者专用)。
