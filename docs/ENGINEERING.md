# 工程规范

本页按接口、身份权限、异常日志、测试四部分查阅。业务规则以[模块 Spec](specs/README.md)为准，持久化约束见[数据库设计](DATABASE.md)，部署和事务边界见[架构设计](ARCHITECTURE.md)。

## 快速定位目录

- RESTful API 接口规范：L16–L116
- 通用契约：L18–L32
- 时间约定：L33–L38
- 核心接口目录：L39–L92
- 用户认证和权限设计：L117–L145
- 异常处理和日志规范：L146–L184
- 测试策略：L185–L221
- 开发验证与自检：L212–L221

## RESTful API 接口规范

### 通用契约

| 项目 | 约定 |
| --- | --- |
| 基础路径 | 浏览器同源访问 `/api/v1`。下表路径省略此前缀。跨进程接口仅由 Java 服务端调用，按对应 Spec 定义请求、响应和超时。 |
| 资源与动作 | `GET` 查资源，`POST` 创建资源或提交独立业务动作，`PATCH` 修改草案及允许部分更新的资料。`PUT` 更新指定运单的收货偏好。实际领件、签收、更正和返站各有写入入口。 [HTTP 语义](https://www.rfc-editor.org/rfc/rfc9110.html) |
| 请求与响应 | 正常响应使用 JSON。详情返回对象，列表返回 `{items, page, pageSize, total}`。`page` 从 1 起，默认 20 条，上限 100 条，按业务时间及 ID 稳定排序。`total` 限当前权限和筛选条件。二进制凭证按专用上传入口提交。 |
| 字段类型 | JSON 字段用 `lowerCamelCase`。运单号和 `BIGINT` 业务标识用字符串，版本号同样用十进制字符串。时间用带 `+08:00` 的 ISO 8601 时间，班次日期用 `YYYY-MM-DD`。金额用带小数的字符串和币种。 |
| 成功状态 | 查询及产生结果的动作返回 `200`。创建可独立查询的资源返回 `201` 并给出 `Location`。注销和无响应体的更新返回 `204`。模拟验证码投递受理返回 `202`。各 Spec 锁定自己接口的状态码和响应字段。 |
| 幂等与追踪 | 扫码、发布、批签、投递、返站和计件等可重试写入带 `Idempotency-Key`。配送员离线同步、批量签收和批量问题件用逐条 `clientEventId`。超时后复用原键或原 ID 及请求内容。服务端为每次 HTTP 请求返回 `X-Request-Id` 与 `X-Trace-Id`（支持透传合法 `[A-Za-z0-9_-]{1,64}`），用于日志 MDC 及 `parcel_event`/`outbox_event` 全链路追踪。 |
| 版本与竞争 | 调整草案、发布、批签、改派和状态更正提交 `expectedVersion` 或已观察的逐票版本。事务内重新核对当前版本、权限、持有人和授权。计划发布等整批原子提交遇变更冲突返回 `409`。配送员离线同步、批量签收和批量问题件逐票提交，业务冲突写入该票失败明细。 |
| 演进 | 已有请求字段及响应的业务含义保持兼容。会破坏现有调用的变更通过版本演进。每份 Spec 实现前锁定 DTO、字段必填条件、枚举、样例及错误码。 |

重试时，先校验当前身份及访问该操作回执的权限，再按操作者、动作和幂等键读取已提交回执。相同请求重放原业务结果和状态码；改变语义的请求使用新键。键相同、内容不同时返回 `IDEMPOTENCY_KEY_REUSED`。同一请求的校验结果未知时可查回执或重试，回执尚未找到时页面继续显示「结果待确认」。 [操作回执表](DATABASE.md#计划现行授权趟次与交接)

### 时间约定

页面输入、显示、筛选和业务日期统一使用北京时间（`Asia/Shanghai`）。例如排班录入 08:00，接口传 `2026-11-25T08:00:00+08:00`，MySQL 保存 `2026-11-25 08:00:00`，查询和回显仍为 08:00。常规验收在北京时间环境核对业务时间，按场景覆盖班次起止或跨午夜日期边界。

后端、跨服务接口和持久化操作回执沿用同一口径。「今日」和日期筛选按北京时间的日期边界计算；时长和超时继续按实际经过的时间计算。系统升级通过迁移保留旧记录所代表的时刻。

### 核心接口目录

操作账号、执行单位和角色由服务端会话解析。表内出现的 `*Id` 用于指定目标资源。以 `GET /operations/{command}/{operationKey}` 查询本人的操作回执（已落地命令：`INBOUND_RECEIPT`、`COURIER_PICKUP`、`COURIER_LOAD_RETURN`、`COURIER_TRIP_CLOSURE`），敏感的登录、验证码和客服请求使用各自的校验与重试策略。

| 模块 | 方法与路径 | 主要输入与可核对结果 |
| --- | --- | --- |
| 身份 | `GET /auth/csrf`、`GET /auth/session` | 前者返回 CSRF 头名与令牌。后者返回当前身份类型、岗位、所属单位及改密状态。 |
| 身份 | `POST /employee-auth/login`、`POST /employee-auth/password-changes` | 登录名、密码；首登或重置后提交临时密码和新密码。成功后建立或更新员工会话。 |
| 身份 | `POST /recipient-auth/otp-challenges`、`POST /recipient-auth/login`、`GET /recipient-auth/session`、`POST /auth/logout` | 挑战、手机号与验证码校验、收件人会话查询、注销。验证码投递结果使用统一提示。 |
| 身份 | `GET /staff/accounts`、`POST /staff/accounts`、`POST /staff/accounts/{id}/password-resets`、`PATCH /staff/accounts/{id}` | 网点调度按授权岗位查本网点账号、开户、重置、停用。停用或重置使旧会话失效。 |
| 网点与运力 | `GET /staff/areas`、`GET /staff/workers`、`GET/POST /staff/area-rules`、`GET/PATCH /staff/area-rules/{id}`、`GET/POST /staff/pickup-stations`、`GET/POST /staff/transfer-drivers` | 读取片区、在岗配送员，维护本网点街道/小区地址匹配规则，以及本网点下属驿站与转运司机候选名册。 |
| 网点与运力 | `GET /staff/shifts`、`POST /staff/shifts`、`GET /staff/shift-couriers`、`POST /staff/shifts/{shiftId}/members/{workerId}/duty-status` | 网点排班、可排班配送员查询与在岗/请假状态变更（`worker_profile` 行锁序列化）。 |
| 入站 | `POST /staff/inbound-batches`、`GET /staff/inbound-batches`、`GET /staff/inbound-batches/{batchId}`、`GET /staff/inbound-batches/{batchId}/home-staging` | 导入及列表查询可信演示清单；详情分列应到、有效实收、异常及核对后未收；`home-staging` 查真实在站上门候选。 |
| 入站 | `POST /staff/inbound-batches/{batchId}/receipts`、`GET /staff/inbound-receipts/{receiptId}` | 提交 `waybillNo`（可选 `brandCode`/`brandPayload` 做共配适配与三段码解析）。返回 `RECEIVED`、`PENDING_AREA` 或 `ALREADY_RECEIVED`、片区与实收时间，能在同一页继续扫码。详情可核对该次实收及作废状态。 |
| 入站 | `POST /staff/inbound-batches/{batchId}/quarantines`、`POST /staff/inbound-batches/{batchId}/quarantines/{quarantineId}/reviews` | 无单号/异常入站隔离登记与上游复核放行。 |
| 入站 | `GET /staff/parcels/pending-area`、`POST /staff/parcels/{parcelId}/area-assignments` | 操作员读取本站仍在站且待分区的实收件。补分提交 `areaId` 和 `Idempotency-Key`，首次补分同事务记录分区和计件。 |
| 入站 | `GET /staff/me/sort-credits` | 按会话所属网点和员工查询本人有效计件数 `effectiveCount`、有效明细 `items` 及作废明细 `voidedItems`。作废明细包含实收编号、运单号、原因和作废时间。可选 `date=YYYY-MM-DD`，默认北京时间当天，均按原计件日筛选。 |
| 入站 | `POST /staff/inbound-receipts/{receiptId}/voids` | 本网点调度提交 `Idempotency-Key`、1–256 字符的 `reason` 和字符串 `expectedVersion`（从实收详情获取 `parcelVersion`）。校验当前有效实收尚无实物交接及现行授权，作废并同步扣回已有计件。成功 `200` 返回 `receiptId`、`parcelId`、`parcelVersion`、`voidEventId`、`reason`、`voidedAt`。 |
| 内部查件 | `GET /staff/parcels?waybillNo=…`、`GET /staff/parcels/{parcelId}` | 在授权单位内按完整运单号查件，列表式入口返回字符串 parcelId，可继续查该票估时。明细展示状态、当前保管和有权看到的履约时间线。 |
| 计划 | `GET /staff/delivery-plans/eligible-shifts`、`POST /staff/delivery-plans`、`GET /staff/delivery-plans/{planId}`、`PATCH /staff/delivery-plans/{planId}`、`GET /staff/delivery-plans/{id}/support-workers` | 查可用班次、生成草案、查草案分组、显式调整条目及查支援配送员列表。 |
| 计划 | `POST /staff/delivery-plans/{planId}/releases`、`POST /staff/delivery-plans/{planId}/revocations` | 本网点调度发布时原子建立授权并推进版本。撤销提交 `Idempotency-Key` 与字符串 `expectedVersion`，整批撤销归属该计划的现行直派授权，有件处于出站占用或版本冲突时整批拒绝。成功 `200` 返回 `planId`、`planVersion`、`status`、`revokedCount`、`revokedAt`。 |
| 配送 | `GET /staff/me/pickup-items`、`GET /staff/me/delivery-trips/current` | 网点配送员查本人有效候领与当前实际趟次。 |
| 配送 | `POST /staff/me/pickups`、`POST /staff/delivery-trips/{tripId}/load-returns` | 连续领件提交运单号与已见授权版本，首件成功时返回新趟次。复扫回库返回实领数和实物状态。 |
| 配送 | `POST /staff/parcels/{parcelId}/delivery-attempts`、`POST /staff/parcels/{parcelId}/delivery-results`、`POST /staff/parcels/{parcelId}/station-returns`、`POST /staff/station-returns` | 登记实际尝试、交付结果及网点返站收回（支持按 `parcelId` 与按 `waybillNo` 扫码两种入口）。失败待返站保留原持有人。 |
| 配送 | `POST /staff/scan-events/batch-sync` | 网点配送员提交 `{events: [{clientEventId, waybillNo, action, occurredAt, payload}]}`，按输入顺序逐条提交。返回 `200 {accepted, rejected: [{clientEventId, code, message}]}`，`accepted` 为成功的 ID 数组。 |
| 配送 | `POST /staff/delivery-signoffs/batch`、`POST /staff/delivery-failures/batch` | 网点配送员提交 `{items: [{clientEventId, parcelId, reasonCode?}]}`。问题件必填 `reasonCode`。按 `parcelId` 数值升序逐票提交。返回 `200 {succeeded, failed: [{clientEventId, code, message}]}`，`succeeded` 为成功的 ID 数组。 |
| 配送 | `POST /staff/courier-transfers`、`POST /staff/courier-transfers/{id}/handoffs`、`POST /staff/courier-transfers/{id}/receipts`、`POST /staff/delivery-trips/{tripId}/closures` | 调度确认转交方案，原配送员确认交出，接手人扫码接收。关趟返回未结清运单或已结清结果。 |
| 分拨 | `GET /staff/transfer-batches`、`GET /staff/transfer-batches/candidates`、`POST /staff/transfer-batches`、`GET /staff/transfer-batches/{batchId}`、`GET /staff/transfer-batches/{id}/handover`、`POST /staff/transfer-batches/{id}/loads` | 调度查合格自取候选、按岗位/单位查交接中批次、发布分拨与网点操作员装车实发（均已交付）；驿站候选扫码或发布选中「必须上门」的件时返回 `409 PREFERENCE_HOME_ONLY`；详情分别展示应收、实发、实收及差异。 |
| 分拨 | `GET /staff/transfer-driver/batches`、`GET /staff/transfer-driver/batches/{id}`、`POST /staff/transfer-driver/batches/{id}/load-confirmations`、`POST /staff/transfer-driver/batches/{id}/arrival-confirmations`、`POST /staff/transfer-driver/batches/{id}/return-confirmations`、`POST /staff/transfer-batches/{id}/receipts`、`POST /staff/transfer-batches/{id}/return-receipts` | 司机本人批次与装车/到站/带回确认、站长批签与逐票差异、原网点操作员扫码收回实退件（均已交付；`MISSING` 绝不伪造回交，所有写请求须 `Idempotency-Key`）。 |
| 驿站 | `GET /staff/pickup-stations/{stationId}/inventory`、`POST /staff/pickup-stations/{stationId}/shelvings`、`POST /staff/pickup-stations/{stationId}/pickup-confirmations`、`POST /staff/pickup-stations/{stationId}/home-delivery-requests` | 站长/分拣员查本站实收库存并上架备货；仅站长核销自取（写 `delivery_result` 并释放授权）与登记改上门诉求（保持原自取约定与保管；均已交付，写请求须 `Idempotency-Key`）。 |
| 异常 | `GET /staff/parcel-exceptions`、`POST /staff/parcel-exceptions`、`GET /staff/parcel-exceptions/{id}`、`POST /staff/parcel-exceptions/{id}/actions` | 按角色及异常阶段查询。登记时可用临时编号，跟进提交操作类型、当前版本和所需证明。找回和赔付分别按履约权限与异常状态校验。 |
| 电商回调 | `POST /integrations/ecommerce/intercepts` | 对绑定网点的运单登记退款拦截或改址待办。返回 `exceptionId`、`eventId`、`kind` 和 `status`，并撤销未实领件的有效授权。 |
| 配送员拦截提醒 | `GET /staff/me/intercept-events`、`GET /staff/me/intercept-tasks` | 本人实持包裹的上游待办。前者返回 SSE 刷新信号，后者返回当前开放待办裸数组。订阅权限、事件与字段见[履约拦截 Spec](specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md#实现决定)。 |
| 停靠与估时 | `GET/POST /staff/delivery-trips/{tripId}/stop-orders`、`POST /staff/delivery-trips/{tripId}/stop-orders/skips` | 配送员读取本人开放趟次的站序，按 `expectedRouteVersion` 确认、改序或跳站。确认站序时每站可选填 WGS84 `coordinates: {longitude, latitude}`。写入返回 `routeVersion`。 |
| 停靠与估时 | `GET /staff/parcels/{parcelId}/route-estimate` | 调度和操作员查本网点票件，配送员仅查本人开放趟次中实际持有的件。返回估时、依据或实际交付。 |
| 在途位置 | `POST /staff/delivery-trips/{tripId}/positions` | 网点配送员为本人开放趟次上报 WGS84 坐标、精度和采集时间。Redis 不可用返回 `503 POSITION_UNAVAILABLE`。 |
| 在途位置 | `GET /staff/parcels/{parcelId}/trip-position` | 网点调度与操作员查本单位票件。返回待送的前置站数和有效点位，`details=true` 按需查询附近地址。响应带 `Cache-Control: no-store`。点位过期或 Redis 不可用时返回 `UNAVAILABLE` 且保留可用进度。 |
| 在途位置 | `GET /staff/parcels/{parcelId}/remaining-route` | 同一网点角色按需查询，响应禁缓存。`AVAILABLE` 返回计算时刻、点位采集时刻、站序版本、距离和道路耗时。`NO_CONFIRMED_STOP`、`NO_POSITION`、`MAP_UNAVAILABLE` 或 `STALE` 时保留可用进度与点位，基础 ETA 独立。 |
| 驿站围栏 | `GET /staff/pickup-points/nearest`、`GET /staff/pickup-points/{pickupPointId}/fence-check` | 启用网点调度与操作员按 WGS84 坐标查本网点最近启用驿站列表及指定驿站电子围栏命中状态（默认半径 300m，Redis 不可用回源 Haversine 复算；跨网点或未配坐标返回 `404`）。 |
| 消息与预警 | `GET /staff/retention-alerts`、`GET /staff/notifications`、`GET /staff/mq/dlq`、`POST /staff/mq/dlq/{dedupId}/replay` | 本网点员工分页查 6h/24h「有派无签」分级滞留待办与脱敏模拟通知；`NETWORK_DISPATCHER` 查本网点死信并触发重放（跨网点 `404`，非法角色 `403`，非 `DLQ` 返回 `409`）。配置 `delivery.rocketmq.*`。 |
| 派费与对账 | `POST /staff/settlement/accrue`、`POST /staff/settlement/penalties`、`POST /staff/settlement/appeals/{penaltyLedgerId}/approve`、`GET /staff/settlement/ledger`、`GET /staff/settlement/summary`、`POST /staff/settlement/reconcile/run`、`GET /staff/settlement/reconcile/diffs` | `NETWORK_DISPATCHER` 按 `Idempotency-Key` 触发单票派费入账、负数扣款、申诉红冲及手工 T+1 漏账对账补偿（跨网点 `404`）；`NETWORK_COURIER` 仅查本人流水与按北京时间统计的汇总余额（两位小数字符串 + `CNY`）。配置 `delivery.settlement.default-delivery-fee`、`delivery.settlement.reconcile-schedule.*`（当前由 Spring `@Scheduled` 进程内执行，默认关闭，兼容旧键 `delivery.xxl-job.*`，目标架构接入 XXL-JOB 执行器）。 |
| 治理与压测 | `GET /staff/governance/metrics` | 已登录员工读取三类隔离有界线程池实时快照（核心/最大/活跃/队列容量/拒绝数）及 Sentinel 四条热点链路（`inbound:scan`、`tracking:recipient`、`webhook:intercept`、`settlement:query`）的通过/限流/熔断计数。阈值配置 `delivery.sentinel.*`。 |
| 收件人 | `GET /me/parcels`、`GET /me/parcels/{parcelId}`、`POST /me/parcel-follows`、`GET /me/notices` | 本人列表、授权详情、按运单号关注和站内消息。展示实际履约及可用预计时段。其他收件人的运单与不存在的运单对调用方返回同一结果。 |
| 收件人 | `PUT /recipient/preferences` | 收件人提交 `{parcelId, homeOnly}`，`parcelId` 为十进制字符串，`homeOnly` 为布尔值。成功 `200` 返回同形对象，`GET /me/parcels/{parcelId}` 同步返回 `homeOnly`。不存在或越权均返回同构 `404 RESOURCE_NOT_FOUND`。 |
| AI 客服 | `POST /me/parcels/{parcelId}/support-messages` | 咨询绑定已授权运单。后端只读工具再次核对归属，返回可核实事实、有效 ETA 或取件信息。模型不可用时仍可查件及联系人工。 |

配送员的三个批量写入口使用员工会话与 CSRF，每次 1–100 条。离线 `action` 支持 `PICKUP`、`SIGNOFF`、`FAILURE`，`occurredAt` 使用带 `+08:00` 的 ISO 8601 时间。领件可在 `payload` 中传 `expectedAuthorizationVersion`，问题件须传 `reasonCode`（`RECIPIENT_UNREACHABLE` 或 `ACCESS_BLOCKED`）。在线批量问题件使用相同原因。逐票业务拒绝不影响其余条目。网络中断、超时或服务端返回 500 时，提交结果可能部分已落库，重试须沿用原 `clientEventId` 和该条原始内容。已提交的同 ID 同内容重放只返回原结果，同 ID 换参按条返回 `IDEMPOTENCY_KEY_REUSED`。

站序查询返回 `routeVersion`、`stops[{stopNo, displayName, state, parcels: [{parcelId, waybillNo}]}]` 和 `unassigned[{parcelId, waybillNo}]`，只列本趟仍待送且由配送员持有的运单。确认与改序提交 `{expectedRouteVersion, stops: [{displayName, parcelIds}]}`，跳站提交 `{expectedRouteVersion, stopNo}`。运单 ID 与版本为十进制字符串，站号为正整数。写请求带 `Idempotency-Key`，过期版本返回 `409 ROUTE_VERSION_CONFLICT`，已无法跳过的站点返回 `409 STOP_STATE_CONFLICT`，不可访问趟次返回 `404 RESOURCE_NOT_FOUND`。

网点估时响应含 `parcelStage`、`remainingStops`、`calculatedAt`、`routeVersion`、`etaFrom`、`etaUntil`、`availabilityStatus`、`fallbackLevel`，有估算记录时附 `basis`。样本不足保留本次计算依据及 `UNAVAILABLE`，无有效记录时版本、时段、站数和计算时间为空。收件人详情在完成本人归属校验后以 `eta` 返回相同估时（内部计算依据仅员工可见）。已交付详情返回 `actualDelivery{deliveredAt, kind, destination}`，收件人的 `eta` 为空，员工估时时段为空。两个查询均只读，收件人越权与不存在维持同构 404。

电商回调使用独立配置 `delivery.ecommerce-webhook.network-code` 和 `delivery.ecommerce-webhook.secret`。发送 `application/json`，正文不超过 8 KiB，字段为 `waybillNo`、`kind`（`INTERCEPT_REFUND` 或 `REROUTE_REQUEST`）及改址必填的 `newAddress`。将幂等键放在 `Idempotency-Key` 头或 `idempotencyKey` 字段，两处同时提供时须相同。用 UTF-8 编码的密钥对「幂等键头原值（缺省为空）+ LF + 原始请求体字节」做 HMAC-SHA256，将十六进制签名放在 `X-Webhook-Signature` 头。不合法的签名返回 `401 INVALID_WEBHOOK_SIGNATURE`，未绑定或已停用网点返回 `403 FORBIDDEN`。本次回调接入同一异常待办，保留实际保管人及原地址。同键同请求返回首次结果，同键换参返回 `409 IDEMPOTENCY_KEY_REUSED`，新拦截命中终态返回 `409 PARCEL_STATE_CONFLICT`。

### 接口样例

网点操作员连续扫码时，先提交 `POST /api/v1/staff/inbound-batches/18/receipts`。授权身份从会话取得，请求头带 CSRF 令牌及本次扫码的 `Idempotency-Key`。

```json
{
  "waybillNo": "000726050018"
}
```

第一次实收返回 `201`，`Location` 是 `/api/v1/staff/inbound-receipts/391`。重复提交同一键返回原业务结果。换键再扫已到站的件返回 `200` 和 `ALREADY_RECEIVED`，扫码页面接着收下一票。

```json
{
  "receiptId": "391",
  "parcelId": "218",
  "waybillNo": "000726050018",
  "outcome": "RECEIVED",
  "area": { "id": "2", "name": "东片区" },
  "receivedAt": "2026-11-25T09:24:00+08:00",
  "version": "1"
}
```

## 用户认证和权限设计

### 登录、会话和 CSRF

- 员工使用登录名与密码验证，数据库保存 BCrypt 哈希。首登或重置后，受限会话仅允许查询自身会话、改密及注销，改密成功重新建立完整会话。账号停用或重置更新 `sessionVersion`，旧会话在后续受保护请求中失效。 [员工账号 Spec](specs/identity/0001-station-accounts-and-access.md)
- 收件人通过已验证的手机号登录。验证码绑定规范化手机号、用途和挑战，设置有效期、发送频率及尝试上限。成功原子消费并建立会话。模拟发送只用于合成账号验收，验证码及登录凭证从业务响应和日志中排除。 [收件人账号 Spec](specs/identity/0002-recipient-accounts-and-access.md)
- 使用 Spring Security 服务端会话。会话识别为员工或收件人之一；登录或改密轮换会话 ID，注销即作废。Cookie 使用 `HttpOnly`、`SameSite=Lax`，HTTPS 部署启用 `Secure`。身份切换重新登录。并发角色测试使用独立浏览器会话。 [Spring Security 会话管理](https://docs.spring.io/spring-security/reference/servlet/authentication/session-management.html)
- 同源浏览器先读取 CSRF 令牌，修改请求带服务端返回的头名和值。登录、注销和改密后重新获取令牌。API 认证失败返回 JSON 错误，由前端决定是否回到自己的登录页。 [Spring Security CSRF](https://docs.spring.io/spring-security/reference/servlet/exploits/csrf.html)

员工登录提交 `loginName`、`password`，首登改密提交 `temporaryPassword`、`newPassword`。登录、改密及员工会话查询使用相同响应，包含 `type=EMPLOYEE`、`employeeId`、`role`、`unitId`、`unitName`、`timeZone`、`networkId`、可空的 `workerId` 和 `mustChangePassword`。员工空闲超时配置 `delivery.employee.session-timeout`，默认 `30m`。同源 HTTPS 部署可通过 `server.servlet.session.cookie.secure=true` 显式启用安全 Cookie。

第一批员工查询开放 `GET /staff/areas` 和 `GET /staff/workers`。后者要求 ISO 8601 时点 `at`，两者均接受 `page`、`pageSize`。单位和岗位取自员工会话；操作员可查片区，在岗配送员查询仅向网点调度开放。

### 岗位与资源授权

先判断登录身份类型和岗位，再核对资源归属，写入前在业务事务里重查授权和实际状态。隐藏前端按钮只负责交互显示。用户填写的角色、网点、人员 ID 或运单号均由服务端校验。

| 身份 | 允许的业务操作与范围 |
| --- | --- |
| 网点操作员 | 本网点实收、分堆、补分、实际分拨出库与实际返站收回。可查本人分拣记录及本网点经手异常。 |
| 网点调度 | 管理本网点规则、运力、授权岗位账号、直派与分拨计划。跟进发往下属驿站的批次和差异，本站实收由对应站长确认。 |
| 网点配送员 | 只查看与扫码接手本人在所属网点的直派授权，登记实际持有件的交付、失败、回库或转交。 |
| 网点转运司机 | 本人获指派的分拨批次。确认实际接手、现场差异及实际接回，查看驿站签收与网点验收回交。 |
| 驿站站长 | 本站分拨验收、差异、保管查询、备货、实际领取和改上门诉求登记。 |
| 驿站分拣员 | 本站实际签收且仍由本站保管件的上架和备货。验收、拒收和领取核销由站长确认。 |
| 收件人 | 每次列表、详情、关注、提醒和客服均从有效会话读取已验证手机号，核对可信运单资料。客服只读取绑定运单的授权事实，业务变更走已有的运营入口。 |

所属单位和业务权限由服务端决定。 [岗位与组织实体](DATABASE.md#网点运力账号)

## 异常处理和日志规范

### 错误返回与前端动作

错误统一以 `application/problem+json` 返回。`type`、`title`、`status`、`detail` 按 Problem Details 定义。项目定义稳定的 `code` 和 `requestId`，参数异常可带 `errors`，批量并发冲突可带当前调用者有权查看的 `conflicts`。响应提供现场可执行的下一步，避免出现内部异常文本、堆栈和数据库语句。 [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html)

| HTTP | 项目错误码示例 | 页面处理 |
| --- | --- | --- |
| `400` | `INVALID_REQUEST`、`INVALID_AREA` | 高亮可修正字段；处理字段格式、缺失及违反请求约束。 |
| `401` | `SESSION_REQUIRED`、`SESSION_EXPIRED`、`INVALID_CREDENTIALS`、`INVALID_OTP` | 登录入口给统一验证失败提示。已登录页面的会话失效时，重新登录后读取业务数据。 |
| `403` | `FORBIDDEN`、`CSRF_INVALID`、`PASSWORD_CHANGE_REQUIRED`、`PICKUP_NOT_AUTHORIZED`、`LOAD_RETURN_NOT_AUTHORIZED` | 按类型提示无权执行、会话校验或改密。CSRF 更新后由用户确认原动作，幂等写入沿用原键。 |
| `404` | `RESOURCE_NOT_FOUND`、`WAYBILL_NOT_FOUND`、`OPERATION_NOT_FOUND`、`INBOUND_BATCH_NOT_FOUND`、`DELIVERY_PLAN_NOT_FOUND`、`AREA_RULE_NOT_FOUND` | 资源不存在和资源超出访问范围使用统一提示；**收件人查件防枚举**：不存在与越权访问返回完全同构的 `404 RESOURCE_NOT_FOUND` 响应体（`requestId` 仅放响应头 `X-Request-Id`）。 |
| `409` | `VERSION_CONFLICT`、`PARCEL_STATE_CONFLICT`、`WAYBILL_BRAND_CONFLICT`、`IDEMPOTENCY_KEY_REUSED`、`TRIP_UNSETTLED_PARCELS`、`TRIP_ALREADY_CLOSED`、`TRIP_NOT_OPEN`、`AUTHORIZATION_VERSION_CONFLICT`、`PICKUP_AUTHORIZATION_EXPIRED`、`TRIP_LOAD_RETURNED_PARCEL_CONFLICT`、`HOME_PICKUP_UNAVAILABLE`、`DRAFT_VERSION_CONFLICT`、`DRAFT_PARCEL_CONFLICT`、`WAYBILL_QUARANTINED`、`INBOUND_BATCH_MISMATCH`、`TRANSFER_PARCEL_CONFLICT`、`TRANSFER_ROSTER_CONFLICT`、`PREFERENCE_HOME_ONLY`、`PASSWORD_ALREADY_CHANGED` | 显示冲突票件和可重核范围。系统保留输入，等人工重新确认再发起新操作。 |
| `429` | `RATE_LIMITED` | 等待限流窗口，适用时读取 `Retry-After`。 |
| `500` / `503` | `INTERNAL_ERROR`、`DEPENDENCY_UNAVAILABLE`、`SERVICE_DEGRADED` | 显示可提供给运维的请求号与追踪号；`SERVICE_DEGRADED` 表示 Sentinel 熔断保护中（仅由非业务 5xx 系统故障触发）。写结果未知时先查回执，无法确认再用原键重试。 |

核心数据读取成功时保留页面可用性。最近位置过期、地图算路失败或估时服务超时时，查件保留已提交的进度，受影响的指标返回空值及原因。已提交的投递事实与外部消息或客服调用分别处理。重复入站、找不到片区、装不下回库及联系不上等场景使用各自业务结果或状态。只有事务成功提交后，页面才显示实际出库、交接、签收或计件成功。

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "本趟仍有未结清包裹，请先完成投递、转交、返站或装车回库后再关趟。",
  "code": "TRIP_UNSETTLED_PARCELS",
  "requestId": "01JDD09QV8Y9STXG4BP8CG41DZ",
  "conflicts": [{ "parcelId": "218", "waybillNo": "000726050018", "reason": "UNSETTLED_IN_TRIP" }]
}
```

### 日志与审计

| 层级 | 记录内容 |
| --- | --- |
| HTTP 和应用日志 | 结构化记录 `timestamp`、`level`、`traceId` / `requestId`（MDC 全链路透传 HTTP → 独立线程池 → RocketMQ → Python AI Facade）、`module`、`route`（路径模板）、`method`、`status`、`durationMs`、`errorCode`。适用时附内部账号 ID、单位 ID 和业务 ID。 |
| Java 到外部服务 | 传递请求号，记录依赖名、耗时、失败类型及降级结果。地图、模型、短信等调用的请求或响应正文默认排除。 |
| 业务审计 | 包裹的入站、授权变更、转交、返站、投递、更正及计件走同事务的持久化事件。记录操作人、时间、受影响对象及必要前后状态。账号重置和停用记录操作者与目标。使用数据库审计追溯实际责任，应用日志用于排障。 |
| 分级与数据范围 | 正常完成及预期业务冲突用 `INFO`，依赖降级和需关注的失败用 `WARN`，未处理异常或数据一致性故障用 `ERROR`。异常只在统一边界记录一次。密码、验证码、Cookie、令牌、完整手机号、详细地址、取件码、原始凭证和客服正文从应用日志中排除。 |

## 测试策略

每个 Spec 的测试围绕「谁执行什么，预期看见什么，落库后还剩什么」设计。先运行会失败的固定场景，再实现并跑回归。对外接口测试同时验证 HTTP 响应和持久化结果。验收证据随 Spec 或 Ticket 记录。 [协作规则](../AGENTS.md)

| 层级 | 验什么 | 工具及方法 |
| --- | --- | --- |
| 单元测试 | 自动分区、状态流转、网点有效投递次数、估时输入和响应映射。 | JUnit，时间和外部接口使用可控输入。覆盖正常、边界和拒绝路径。 |
| HTTP 契约 | 会话类型、资源归属、CSRF、请求字段、状态码、幂等重试和 Problem Details。 | Spring Boot 测试及 MockMvc，从实际入口发请求。定点故障用可控替身验证返回与状态。 |
| MySQL 集成 | 唯一键、行锁、库存与计件事务、Flyway 空库和有数据升级。 | MySQL 8.4 Testcontainers，固定镜像版本。并发使用独立事务和可控同步点，核对授权、保管、事件、计件和回执。 [MySQL Testcontainers](https://java.testcontainers.org/modules/databases/mysql/) |
| 阶段依赖 | Redis、RocketMQ、XXL-JOB、治理与 AI 各自验证正常、并发与故障降级路径。 | GEO 围栏、分布式锁、位置过期与乱序用真实 Redis；RocketMQ 用真实/容器代理验 Outbox 回滚、分区顺序、延时预警、10 次并发幂等与 DLQ 重放；百并发派费结算验红冲账平与 T+1 漏账检出；Stage 7 输出 JMeter 压测报告；Stage 8 用模拟与真实模型（100+ Eval）验越权拦截与降级。 |
| 前端端到端 | 角色入口、跨角色结果一致、扫码枪回车后缀、焦点、前导零、连扫与弱网重试。 | 先用模拟数据跑页面，再用合成账号和独立测试库跑实际 HTTP。浏览器验证操作反馈，数据库核对事件数量和实际状态。 |

### 必验业务场景

| 场景 | 验收证据 |
| --- | --- |
| 甲乙账号及两类员工会话 | 用两个单位、两名配送员及两名收件人交叉查件和扫码。核对权限拒绝及状态保持；停用、重置或注销后的旧会话失败。 |
| 10 次连续输入，包含重复运单和待分区 | 始终保持扫码就绪。正常件正确分堆，重复件只产生一笔有效实收及计件，待分区保留实收。 |
| 改派确认与原配送员扫码并发 | 分别运行两种先提交顺序，核对选中范围的原子性、当前授权和实际保管人。 |
| 领件超时重试与复扫回库 | 同键只确认一次，换键重扫按现状响应；装车回库一次后实领减一，并保留交接历史。 |
| 转运实发 20 件、驿站正常批签 18 件 | 破损与缺件可逐票追溯，破损回交后才更新实际保管。两票差异不入驿站正常库存。 |
| 站长备货、实际自取和诉求登记 | 仅本站实际保管及符合约定的件可备货和核销。重复核销只有一次领取交接。诉求登记后原约定、保管和授权维持。 |
| 投递失败、实际返站及找回 | 失败待返站由配送员保管，实际收回才转移。遗失超时和找回并发只提交符合当前状态的结果。 |
| 收件人查件、定位过期或客服超时 | 本人能查看真实进度，同一票与内部履约一致。失效估时不展示数值，未知事实用人工联系入口承接。 |

任务单记录环境、合成数据、测试命令、执行数和实际结果，并分别填自动验证、本人实测和待验证项。空库、迁移、并发及真实依赖测试的通过状态以执行记录为准。独立审查使用[交付审查规则](../.agents/skills/review-delivery/SKILL.md)，批次验收与 T3 派工见[主协调者操作手册](ORCHESTRATION.md#主协调者专用)。

### 开发验证与自检

- 每张 Ticket 使用现有 Matt `implement` 开发流程。由 Spec 写测试，观察预期失败，再做最小实现和回归。缺陷用固定输入复现。后台任务同时核对执行结果和持久化记录。开发者自查实际差异与暂存范围。
- 按验证目标和依赖组织编译、定向测试、前端检查与浏览器验收。可连续执行的检查合并运行，避免短间隔查询同一进程，保留 TDD 红绿及要求的验证覆盖。记录实际命令、退出码、结果和日志位置，失败先读相关错误段。规则、代码与测试矛盾时，在原票记触发条件、预期与实际、修正和回归入口。再改同一规则前先查相关决策与旧票，运行适用回归。
- 查阅先定位再读取。已有明确的日志或文件路径时，直接查该路径。小文件或需要核对完整性时可全文读取。大文件优先定位相关章节、代码符号和必要行段，检索限定在受影响的模块或路径。同一问题从交接指定的有效版本和章节查起，复用已读片段。发现版本差异或证据缺口时，再补查另一工作树或文档的相关段落。搜索无匹配时先核对路径、过滤条件和退出码，扩大到全文或跨目录搜索前说明还缺什么证据。
- 保留完整测试日志在本地，验证范围和用例照常执行。成功时返回原退出码、测试数量、关键断言结果和日志路径。失败时返回相关错误、失败用例、必要上下文和完整日志路径，摘要或截断不得丢失排查所需的证据。浏览器验收先提取断言所需的页面状态，需要排查布局或交互时再取相关快照或截图。
- 改计划或交接时，按变更覆盖在岗资格、调度确认的调整、重复扫码、按趟实领数、留站差异及发布与出站竞争。核实本人授权和持有、真实扫码推动交接，以及重试与并发使用一致的状态写入口；细则见[履约与计划](MODULES.md#履约状态与计划发布)及[发布与交接事务](ARCHITECTURE.md#计划发布与交接一致性)。
- 计划发布和重排使用短事务，重新核对计划版本及受影响包裹状态。草案编制、地图、模型和消息投递在业务写事务之外；技术阶段与事务边界见[架构决策](ARCHITECTURE.md#当前有效决策)。
- 试点票按实际状态更新。`ready-for-agent` 可开工，`in-progress` 正在开发，`dev-complete` 表示实现、提交和测试证据齐全，`batch-verified` 表示已集成且批次验收通过，`merged` 表示已合入主线，`blocked` 表示依赖或问题阻塞。
