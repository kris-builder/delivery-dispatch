# 工程规范

本页按接口、身份权限、异常日志、测试四部分查阅。业务规则以[模块 Spec](specs/README.md)为准，持久化约束见[数据库设计](DATABASE.md)，部署和事务边界见[架构设计](ARCHITECTURE.md)。

## 快速定位目录

- RESTful API 接口规范：L23–L108
- 通用契约：L25–L39
- 时间约定：L40–L45
- 核心接口目录：L46–L84
- 用户认证和权限设计：L109–L137
- 异常处理和日志规范：L138–L176
- 测试策略：L177–L213
- 开发验证与自检：L204–L213
- 主协调者专用：L214–末尾
- 协调者接任与交接：L230–L234
- 开发对话接续与集中返修：L235–L241
- 上下文与交接硬规则：L242–L256
- 模型分级与思考强度选型标准：L257–L270
- 汇报分流与人话简报硬规则：L271–L275
- 成本优化与脚本化收尾硬规则：L276–末尾

## RESTful API 接口规范

### 通用契约

| 项目 | 约定 |
| --- | --- |
| 基础路径 | 浏览器同源访问 `/api/v1`。下表路径省略此前缀。跨进程接口仅由 Java 服务端调用，按对应 Spec 定义请求、响应和超时。 |
| 资源与动作 | `GET` 查资源，`POST` 创建资源或提交独立业务动作，`PATCH` 修改草案及允许部分更新的资料。实际领件、签收、更正和返站各有写入入口。 [HTTP 语义](https://www.rfc-editor.org/rfc/rfc9110.html) |
| 请求与响应 | 正常响应使用 JSON。详情返回对象，列表返回 `{items, page, pageSize, total}`。`page` 从 1 起，默认 20 条，上限 100 条，按业务时间及 ID 稳定排序。`total` 限当前权限和筛选条件。二进制凭证按专用上传入口提交。 |
| 字段类型 | JSON 字段用 `lowerCamelCase`。运单号和 `BIGINT` 业务标识用字符串，版本号同样用十进制字符串。时间用带 `+08:00` 的 ISO 8601 时间，班次日期用 `YYYY-MM-DD`。金额用带小数的字符串和币种。 |
| 成功状态 | 查询及产生结果的动作返回 `200`。创建可独立查询的资源返回 `201` 并给出 `Location`。注销和无响应体的更新返回 `204`。模拟验证码投递受理返回 `202`。各 Spec 锁定自己接口的状态码和响应字段。 |
| 幂等与追踪 | 扫码、发布、批签、投递、返站和计件等可重试写入带 `Idempotency-Key`。超时后复用原键及请求内容。服务端为每次 HTTP 请求返回 `X-Request-Id`，用作日志关联。 |
| 版本与竞争 | 调整草案、发布、批签、改派和状态更正提交 `expectedVersion` 或已观察的逐票版本。事务内重新核对当前版本、权限、持有人和授权。选中的多票作为一次原子提交，变更冲突返回 `409`。 |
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
| 入站 | `POST /staff/inbound-batches/{batchId}/receipts`、`GET /staff/inbound-receipts/{receiptId}` | 提交 `waybillNo`。返回 `RECEIVED`、`PENDING_AREA` 或 `ALREADY_RECEIVED`、片区与实收时间，能在同一页继续扫码。详情可核对该次实收及作废状态。 |
| 入站 | `POST /staff/inbound-batches/{batchId}/quarantines`、`POST /staff/inbound-batches/{batchId}/quarantines/{quarantineId}/reviews` | 无单号/异常入站隔离登记与上游复核放行。 |
| 入站 | `GET /staff/parcels/pending-area`、`POST /staff/parcels/{parcelId}/area-assignments` | 操作员读取本站仍在站且待分区的实收件。补分提交 `areaId` 和 `Idempotency-Key`，首次补分同事务记录分区和计件。 |
| 入站 | `GET /staff/me/sort-credits` | 操作员查询本人有效分拣件数和逐票明细。可选 `date=YYYY-MM-DD`，默认北京时间当天。 |
| 入站 | `POST /staff/inbound-receipts/{receiptId}/voids` | 作废提交理由和版本（规划中，待交付）。 |
| 内部查件 | `GET /staff/parcels?waybillNo=…`、`GET /staff/parcels/{parcelId}` | 在授权单位内按完整运单号查件，列表式入口返回字符串 parcelId，可继续查该票估时。明细展示状态、当前保管和有权看到的履约时间线。 |
| 计划 | `GET /staff/delivery-plans/eligible-shifts`、`POST /staff/delivery-plans`、`GET /staff/delivery-plans/{planId}`、`PATCH /staff/delivery-plans/{planId}`、`GET /staff/delivery-plans/{id}/support-workers` | 查可用班次、生成草案、查草案分组、显式调整条目及查支援配送员列表。 |
| 计划 | `POST /staff/delivery-plans/{planId}/releases`、`POST /staff/delivery-plans/{planId}/revocations` | 发布接口已交付（原子建授权并刷新版本）；`revocations` 撤销入口待后续交付。 |
| 配送 | `GET /staff/me/pickup-items`、`GET /staff/me/delivery-trips/current` | 网点配送员查本人有效候领与当前实际趟次。 |
| 配送 | `POST /staff/me/pickups`、`POST /staff/delivery-trips/{tripId}/load-returns` | 连续领件提交运单号与已见授权版本，首件成功时返回新趟次。复扫回库返回实领数和实物状态。 |
| 配送 | `POST /staff/parcels/{parcelId}/delivery-attempts`、`POST /staff/parcels/{parcelId}/delivery-results`、`POST /staff/parcels/{parcelId}/station-returns`、`POST /staff/station-returns` | 登记实际尝试、交付结果及网点返站收回（支持按 `parcelId` 与按 `waybillNo` 扫码两种入口）。失败待返站保留原持有人。 |
| 配送 | `POST /staff/courier-transfers`、`POST /staff/courier-transfers/{id}/handoffs`、`POST /staff/courier-transfers/{id}/receipts`、`POST /staff/delivery-trips/{tripId}/closures` | 调度确认转交方案，原配送员确认交出，接手人扫码接收。关趟返回未结清运单或已结清结果。 |
| 分拨 | `GET /staff/transfer-batches`、`GET /staff/transfer-batches/candidates`、`POST /staff/transfer-batches`、`GET /staff/transfer-batches/{batchId}`、`GET /staff/transfer-batches/{id}/handover`、`POST /staff/transfer-batches/{id}/loads` | 调度查合格自取候选、按岗位/单位查交接中批次、发布分拨与网点操作员装车实发（均已交付）；详情分别展示应收、实发、实收及差异。 |
| 分拨 | `GET /staff/transfer-driver/batches`、`GET /staff/transfer-driver/batches/{id}`、`POST /staff/transfer-driver/batches/{id}/load-confirmations`、`POST /staff/transfer-driver/batches/{id}/arrival-confirmations`、`POST /staff/transfer-driver/batches/{id}/return-confirmations`、`POST /staff/transfer-batches/{id}/receipts`、`POST /staff/transfer-batches/{id}/return-receipts` | 司机本人批次与装车/到站/带回确认、站长批签与逐票差异、原网点操作员扫码收回实退件（均已交付；`MISSING` 绝不伪造回交，所有写请求须 `Idempotency-Key`）。 |
| 驿站 | `GET /staff/pickup-stations/{stationId}/inventory`、`POST /staff/pickup-stations/{stationId}/shelvings`、`POST /staff/pickup-stations/{stationId}/pickup-confirmations`、`POST /staff/pickup-stations/{stationId}/home-delivery-requests` | 站长/分拣员查本站实收库存并上架备货；仅站长核销自取（写 `delivery_result` 并释放授权）与登记改上门诉求（保持原自取约定与保管；均已交付，写请求须 `Idempotency-Key`）。 |
| 异常 | `GET /staff/parcel-exceptions`、`POST /staff/parcel-exceptions`、`GET /staff/parcel-exceptions/{id}`、`POST /staff/parcel-exceptions/{id}/actions` | 按角色及异常阶段查询。登记时可用临时编号，跟进提交操作类型、当前版本和所需证明。找回和赔付分别按履约权限与异常状态校验。 |
| 停靠与估时 | `GET/POST /staff/delivery-trips/{tripId}/stop-orders`、`POST /staff/delivery-trips/{tripId}/stop-orders/skips` | 配送员读取本人开放趟次的站序，按 `expectedRouteVersion` 确认、改序或跳站。写入返回 `routeVersion`。 |
| 停靠与估时 | `GET /staff/parcels/{parcelId}/route-estimate` | 调度和操作员查本网点票件，配送员仅查本人开放趟次中实际持有的件。返回估时、依据或实际交付。 |
| 在途位置 | `POST /staff/delivery-trips/{tripId}/positions` | 增强阶段上报本人趟次的采集时间、坐标系、精度和点位。 |
| 收件人 | `GET /me/parcels`、`GET /me/parcels/{parcelId}`、`POST /me/parcel-follows`、`GET /me/notices` | 本人列表、授权详情、按运单号关注和站内消息。展示实际履约及可用预计时段。其他收件人的运单与不存在的运单对调用方返回同一结果。 |
| AI 客服 | `POST /me/parcels/{parcelId}/support-messages` | 咨询绑定已授权运单。后端只读工具再次核对归属，返回可核实事实、有效 ETA 或取件信息。模型不可用时仍可查件及联系人工。 |

站序查询返回 `routeVersion`、`stops[{stopNo, displayName, state, parcels: [{parcelId, waybillNo}]}]` 和 `unassigned[{parcelId, waybillNo}]`，只列本趟仍待送且由配送员持有的运单。确认与改序提交 `{expectedRouteVersion, stops: [{displayName, parcelIds}]}`，跳站提交 `{expectedRouteVersion, stopNo}`。运单 ID 与版本为十进制字符串，站号为正整数。写请求带 `Idempotency-Key`，过期版本返回 `409 ROUTE_VERSION_CONFLICT`，已无法跳过的站点返回 `409 STOP_STATE_CONFLICT`，不可访问趟次返回 `404 RESOURCE_NOT_FOUND`。

网点估时响应含 `parcelStage`、`remainingStops`、`calculatedAt`、`routeVersion`、`etaFrom`、`etaUntil`、`availabilityStatus`、`fallbackLevel`，有估算记录时附 `basis`。样本不足保留本次计算依据及 `UNAVAILABLE`，无有效记录时版本、时段、站数和计算时间为空。收件人详情在完成本人归属校验后以 `eta` 返回相同估时（内部计算依据仅员工可见）。已交付详情返回 `actualDelivery{deliveredAt, kind, destination}`，收件人的 `eta` 为空，员工估时时段为空。两个查询均只读，收件人越权与不存在维持同构 404。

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
| `409` | `VERSION_CONFLICT`、`PARCEL_STATE_CONFLICT`、`IDEMPOTENCY_KEY_REUSED`、`TRIP_UNSETTLED_PARCELS`、`TRIP_ALREADY_CLOSED`、`TRIP_NOT_OPEN`、`AUTHORIZATION_VERSION_CONFLICT`、`PICKUP_AUTHORIZATION_EXPIRED`、`TRIP_LOAD_RETURNED_PARCEL_CONFLICT`、`HOME_PICKUP_UNAVAILABLE`、`DRAFT_VERSION_CONFLICT`、`DRAFT_PARCEL_CONFLICT`、`WAYBILL_QUARANTINED`、`INBOUND_BATCH_MISMATCH`、`TRANSFER_PARCEL_CONFLICT`、`TRANSFER_ROSTER_CONFLICT`、`PASSWORD_ALREADY_CHANGED` | 显示冲突票件和可重核范围。系统保留输入，等人工重新确认再发起新操作。 |
| `429` | `RATE_LIMITED` | 等待限流窗口，适用时读取 `Retry-After`。 |
| `500` / `503` | `INTERNAL_ERROR`、`DEPENDENCY_UNAVAILABLE` | 显示可提供给运维的请求号。写结果未知时先查回执，无法确认再用原键重试。 |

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
| HTTP 和应用日志 | 结构化记录 `timestamp`、`level`、`requestId`、`module`、`route`（路径模板）、`method`、`status`、`durationMs`、`errorCode`。适用时附内部账号 ID、单位 ID 和业务 ID。异常可按请求号关联。 |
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
| 阶段依赖 | 增强定位、通知与客服各自验证正常和失败路径。 | 位置过期、乱序和原子更新用真实 Redis。地图、短信和模型故障用可控替身。交付 RabbitMQ 时用真实 MySQL 与 RabbitMQ 验回滚、补发、重复、乱序和重放。 |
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

任务单记录环境、合成数据、测试命令、执行数和实际结果，并分别填自动验证、本人实测和待验证项。空库、迁移、并发及真实依赖测试的通过状态以执行记录为准。独立审查使用[交付审查规则](../.agents/skills/review-delivery/SKILL.md)，批次验收见下方主协调者操作。

### 开发验证与自检

- 每张 Ticket 使用现有 Matt `implement` 开发流程。由 Spec 写测试，观察预期失败，再做最小实现和回归。缺陷用固定输入复现。后台任务同时核对执行结果和持久化记录。开发者自查实际差异与暂存范围。
- 按验证目标和依赖组织编译、定向测试、前端检查与浏览器验收。可连续执行的检查合并运行，避免短间隔查询同一进程，保留 TDD 红绿及要求的验证覆盖。记录实际命令、退出码、结果和日志位置，失败先读相关错误段。规则、代码与测试矛盾时，在原票记触发条件、预期与实际、修正和回归入口。再改同一规则前先查相关决策与旧票，运行适用回归。
- 查阅先定位再读取。已有明确的日志或文件路径时，直接查该路径。小文件或需要核对完整性时可全文读取。大文件优先定位相关章节、代码符号和必要行段，检索限定在受影响的模块或路径。同一问题从交接指定的有效版本和章节查起，复用已读片段。发现版本差异或证据缺口时，再补查另一工作树或文档的相关段落。搜索无匹配时先核对路径、过滤条件和退出码，扩大到全文或跨目录搜索前说明还缺什么证据。
- 保留完整测试日志在本地，验证范围和用例照常执行。成功时返回原退出码、测试数量、关键断言结果和日志路径。失败时返回相关错误、失败用例、必要上下文和完整日志路径，摘要或截断不得丢失排查所需的证据。浏览器验收先提取断言所需的页面状态，需要排查布局或交互时再取相关快照或截图。
- 改计划或交接时，按变更覆盖在岗资格、调度确认的调整、重复扫码、按趟实领数、留站差异及发布与出站竞争。核实本人授权和持有、真实扫码推动交接，以及重试与并发使用一致的状态写入口；细则见[履约与计划](MODULES.md#履约状态与计划发布)及[发布与交接事务](ARCHITECTURE.md#计划发布与交接一致性)。
- 计划发布和重排使用短事务，重新核对计划版本及受影响包裹状态。草案编制、地图、模型和消息投递在业务写事务之外；技术阶段与事务边界见[架构决策](ARCHITECTURE.md#当前有效决策)。
- 试点票按实际状态更新。`ready-for-agent` 可开工，`in-progress` 正在开发，`dev-complete` 表示实现、提交和测试证据齐全，`batch-verified` 表示已集成且批次验收通过，`merged` 表示已合入主线，`blocked` 表示依赖或问题阻塞。

## 主协调者专用

开发者、独立审查者和专项专家执行普通任务无需读取本节。协调者按角色接任，可使用任意满足当前任务要求的模型和运行环境。交付状态以原 Ticket、Git、PR、CI 和实际验证证据为准。**派工通道强制使用 `t3` CLI**（`t3 thread start` / `t3 thread send`），禁止静默降级为 IDE 内置子代理；服务连通性以 `t3 thread list --json` 能否正常返回为准（禁止仅凭 `t3 status` 的 Service 状态判定未启动）。默认异构参数示例：开发/验收用 `--provider codex --model gpt-6.2-sol --option reasoningEffort=medium`，独立审查用 `--provider antigravity --model gemini-4-hydrogen`（不传 `--option`）。

1. 从当前阶段定位原票，核对状态、范围、依赖和基线。先明确网点业务结果、操作者、涉及模块及接口、输入和验收；业务假设变化时对齐项目手册、模块和 Spec。交接写明本票目标、范围、验收、原票和已有子票、工作树及分支、基线 SHA、依赖和待决事项。通用规则给现有入口，相关资料注明有效版本和章节，简述直接影响本票的业务约束。涉及时效时明确北京时间，并附一个可验证的录入、查询或回显场景。上下文实验按同一开发阶段记录同一问题的跨副本或跨文档重复查阅，以及可观测的请求数、平均和峰值 Input；缺失数据标记为不可观测。
2. 批次记录一个业务目标、纳入范围、完成标准和集成测试。相关票默认在各自模块分支顺序实施；仅接口和文件不冲突的任务并行。并行工作树使用独立端口和测试库，Compose 使用独立项目名。协调者维护基线、Flyway 编号和合入顺序，明确共享构建、配置、依赖锁文件、路由以及账号、库存写入口和迁移文件的所有者。
3. T3 每个任务只派发一次，使用 `thread start` 或 `thread send`，带 `--wait --json`。在同一工具调用内用 [T3 等待脚本](../scripts/t3-wait.js) 续等原终端会话。单次 `write_stdin` 最多 300 秒，短超时由脚本内部消化。当前检查周期剩余不足 5 秒时，脚本等到截止并保留会话。各并行任务保留独立会话和检查点。
   - 每个健康检查周期为 45 分钟，任务执行时间无固定上限。任务提前完成、失败或明确阻塞时立即返回。周期到期只读查询原 Run，确认仍在运行才返回 `checkpoint`。主协调者查看实际进展，正常时用 `nextCycle: true` 开启下一周期，长期无进展、持续失败或阻塞时介入诊断。检查点不会取消或终止任务。
   - 派工前在消息首行放唯一标记，新建 Thread 使用唯一标题。以唯一 `checkpointKey` 保存任务状态，并在初始 `checkpoint` 提供 `project`、`marker`、`title` 或 `threadId` 和已知 `runId`。脚本进入等待前及每次读入后保存原 `session_id`、Thread ID、Run ID、最终结果及 `deadlineAt`。外层调用意外中断时，使用同一个键或最近保存的检查点恢复，省略 `terminal` 和 `nextCycle`，继续使用原截止时间。外层能连续等待 45 分钟尚未验证。若提前返回或中断，下一次续等仍使用相同检查周期。
   - 终端丢失、读取异常或工具输出截断时，先核对原 Thread 与 Run 的状态。已完成则从同一 Run 取回结果，向模型返回状态、关键结论和证据位置。查询不能确认时返回 `unknown` 并保留恢复信息。返回状态为 `completed`、`checkpoint`、`blocked`、`error` 或 `unknown`，最终结果单独保存在 `checkpoint.result`。普通日志只保留尾部、最后错误、日志路径或终端输出块 ID（可获得时）及截断信息。恢复只处理原任务，禁止重派。
4. 审查交接附基线与提交 SHA、实际 Diff、相关 Spec 和验收条件、直接受影响契约、已有测试证据及范围。审查者按[交付审查规则](../.agents/skills/review-delivery/SKILL.md)报告范围、逻辑重复与过度设计、权限、事务、并发、迁移或异常路径的发现、严重度、位置和证据缺口，**只读审计禁止重跑 Maven/Testcontainers 重测试**（全量 `mvnw verify` 仅由主协调者在主干合入后统一执行 1 次；开发者单票只跑定向测试 + 构建）。**文档/活记忆晋升两级门禁**：知识晋升仅收三类事项——（1）变更外部契约（DB 表结构/公开接口/跨模块数据编码）、（2）单文件看不出的跨线程隐性避坑（锁序/防枚举/环境约束）、（3）里程碑与基线推进（归协调者管，不算开发缺陷）。Reviewer 对照 `git diff` 核查：代码有实质缺陷或遗漏重大安全/事务边界时判 `CHANGES_REQUESTED`；若代码零缺陷、仅缺文档或 `tickets/STATE.md` 同步清单，判 **`PASS WITH MERGE CHECKLIST`** 附清单放行，由协调者合入时一并落盘，不为纯文档条目打回开发者浪费返修；**冷热分流原则**：常规避坑优先写轻量的 `tickets/STATE.md`（保护大文档缓存命中），仅跨阶段表结构、公开接口或架构契约变更才同步修改 `docs/`。没有发现可直接记录结论。主协调者汇总并裁决分歧。下次真实任务的成本观测记录独立 Review 次数、可观测的审查请求数、去重后的有效问题数和重复发现率。重复发现率为同根因重复报告数除以已确认问题报告总数，无有效报告时记为不适用。
5. 从已提交主线准备一个批次集成分支及工作树，核对历史、差异和依赖，按基线与共享契约、数据提供方、调用方的依赖顺序集成明确的来源提交。所有票完成后核对实际验证输出和核心跨模块 E2E，补测集成新增风险、缺失证据及受代码、基线或环境变化影响的验证。空库和已有数据升级按集成变化核验证据，仍适用的结果直接复用。发现问题先修复并定向验证。
6. 批次通过后核对工作树和分支，在已有授权范围内推送集成分支并创建一个最终 PR，写明批次、Ticket、Spec、主要改动及实测。检查 CI、审查结论和仓库门槛，满足条件且已有合并授权时自动合并。仓库策略阻止合并时报告原因。根 `main` 先检查并保护本地改动，再安全快进并核对远程。只清理已合并、确认退役且干净的工作树和分支。
7. 批次报告记录目标、完成票、功能、实测命令及结果、审查结论、PR 和合并、主线同步、剩余风险和下一批。附两至三个技术学习点及代码位置，用户亲测按需安排。
8. **阶段自动复盘门禁**：每完成一个阶段并合入 `main` 后，Orchestrator **必须自动执行一次流程复盘**——拉取本批线程步数/耗时、审查发现与基础设施瓶颈，指出当前流程的浪费或卡点并落地至少一项实质优化（写入 `STATE.md` 或 `ENGINEERING.md`），同时核对 `README.md` 顶部进度、`ROADMAP.md` 底部接续任务、下一阶段 Spec `Status` 并清理废弃术语/模型名残留，无需用户每次手动催问。

### 协调者接任与交接

- 用户更换协调者时，原协调者给出一份简短交接。包含当前批次和原票链接、已确认的范围与决策依据、工作树及分支与基线或集成 SHA、已验证结果和证据位置、未验证项与阻塞、下一项行动及其前置条件。只补原票尚缺的交付证据，交接引用原记录，不复制旧聊天或完整日志。
- 有在途任务时，交接任务标记、执行环境、可查询的运行标识及恢复入口，以及最后一次已确认的状态。接任者先核对实际 Git 状态、原票和相关 PR 或 CI，并确认原任务及工作树写入者。读取原运行记录受限时，保留待确认状态及原任务标识，暂停受影响的派工和写入，避免重复执行。用户授予的操作权限和接任环境的工具权限分别核对。

### 开发对话接续与集中返修

- 一个连续的开发阶段使用一个 Developer Thread，阶段内继续处理同一票的实现和测试。进入独立 Review 后，主协调者先等本轮所有审查者交齐结论，再对发现去重、裁决分歧并汇总应修范围，一次性派发返修。没有应修事项时直接进入后续验收。
- 进入返修阶段时优先新建 Developer Thread，同一返修阶段用一个对话。交接只带原 Ticket、工作树、分支、作为返修基线的受审提交 SHA、汇总后的审查发现、验收条件、已通过测试及待验证项。用链接定位证据，避免复制旧对话、完整工具日志或无关文件。
- 新对话写入前核对仓库、工作树、分支、实际 HEAD 和未提交改动，确认原执行者已结束写入。基线或工作树状态不符时，保护已有改动并报告差异。读取优先定位 Spec 章节、代码符号和必要日志片段，只有局部材料无法回答具体问题时才扩大范围。
- Reviewer 与原实现及返修的 Developer 保持独立。返修后由独立 Reviewer 定向核对受影响差异和回归证据，沿用适用的既有验收结果。

### 上下文与交接硬规则

1. **文档分层与单一真相源**：`docs/specs/` 仅存静态需求与验收标准；所有活跃切片、审查清单、返修交接必须写入 `tickets/active/<模块>/`；切片合入 `main` 后立即移入 `.archive/tickets/`。
2. **按角色的最小上下文投喂协议（传指针、不传正文）**：
   - **Fresh Developer**：仅注入简短英文指令 + `AGENTS.md` + `tickets/STATE.md` + 对应 1 份 Spec + 当前活跃子票（按子票「必读范围」的精准行号按需切片读取 `ENGINEERING.md` / `DATABASE.md` / `ARCHITECTURE.md`），禁读 `.archive/` 与旧开发历史。
   - **Fresh Reviewer**：仅注入 `AGENTS.md` + `tickets/STATE.md` + 当前活跃子票 + 对应 Spec 验收标准 + `git diff <base>..<head>`；核查文档/STATE 同步门禁并将审查发现按 `file:line` 以 UTF-8 写入子票 `## Review 发现`，仅向总调度返回 3 行以内结论。
   - **Fix Developer**：仅注入同一份活跃子票（直接读 `## Review 发现`）+ Worktree 路径，按分层测试规则回归并把结果写回子票。
   - **Orchestrator（总调度）**：只维护批次目标、子票状态和分支/Worktree 映射；严禁在主会话直接阅读全量 CI/Maven/E2E 日志，排错一律委派给一次性子 Thread 并只接收 5 行以内根因结论。
3. **UTF-8 文件化交接（防命令行乱码）**：禁止通过 CLI/PowerShell 管道直接传递大段中文审查或返修指令；统一以 UTF-8 写入对应 Ticket 文件的指定章节，派工指令仅传简短英文动作与文件路径。
4. **按自然阶段切换与总调度重置**：初轮开发、独立 Review、集中返修分别使用独立的新 Thread，不靠长对话硬撑；每合并 1 个 PR 或完成 1 批切片，主调度器必须执行 `/compact` 或开启新会话。
5. **命令输出与返修测试分层纪律**：
   - Maven 编译/测试、前端测试、浏览器 E2E 等高输出命令必须将完整输出重定向到当前 Worktree 的 `logs/` 目录（如 `> logs/xxx.log 2>&1`），禁止把全量控制台日志直接打印进对话；失败时仅用 `rg`/关键字检索或切片读取报错前后 50 行。
   - 全链路浏览器 E2E 仅在首轮开发或整批集成前执行；局部集中返修若未改动核心跨端链路，仅运行受影响的单元测试与真实 MySQL 集成测试。
6. **目录行号索引同步与兜底**：修改 `ENGINEERING.md`、`ARCHITECTURE.md`、`DATABASE.md` 后，提交前必须运行 `node scripts/sync-doc-toc.mjs` 自动同步顶部目录行号（CI 通过 `--check` 强制校验）；读取方若仍遇临时偏移，直接用 `rg` 搜章节标题定位。

### 模型分级与思考强度选型标准

1. **选型总原则**：在保证质量与验收口径的前提下优先省 Token 与缩短响应时延；不默认开启高思考强度，避免过度发散或画蛇添足。具体 `--provider`、`--model` 与 `--option` 键名以当前执行环境实测支持的值为准；开发者与独立审查者保持跨模型异构交叉验证（避免同模型自审盲区）。
2. **四级能力分层**：

| 档位 | 适用模型系列 | 默认思考强度 | 适用任务范围 | 升档触发条件 |
| --- | --- | --- | --- | --- |
| **L1 轻量档** | Hydrogen 系列 | 低 / 默认 | 规则锁死的机械任务：从 `logs/` 提取 5 行以内报错根因、简单票据或文档整理、按明确要求补单测断言或夹具、只读状态核对。 | 涉及跨文件状态机/并发/权限，或单轮未定位根因时升档。 |
| **L2 主力开发档** | Sol 系列 | `medium` | 常规及高严谨后端业务开发、MySQL 事务/行锁/Flyway 迁移、跨模块集成测试编写与验证、基于明确审查清单的集中返修。 | 遇疑难并发/多表死锁，或集中返修一轮仍未闭环时升 `high` 或转 L4。 |
| **L3 交叉审查与前端档** | Hydrogen / Gemini 审查系列 | 默认 / `medium` | 常规只读独立审查与定向复审（与 L2 形成跨模型异构交叉）、Vue 前端组件与交互调整、跨端联调核对（以本机 T3 实际支持列表为准，不传不支持的 `--option`）。 | 涉及高危认证授权/保管转移边界时，按需升档或增派第二位独立审查者。 |
| **L4 重型兜底档** | Astra / Carbon 系列 | 按需启用 | 仅限极复杂高风险场景：跨多模块架构重构、多轮未决的数据一致性或死锁根因诊断、核心权限/保管边界的深度裁决或二次复核。 | 常规切片开发、普通返修与普通独立审查严禁默认启用。 |

3. **动态升降档纪律**：默认按「最低可胜任档位 + `medium`」起步，不无故上探高强度或重型模型；只有遇到 Spec 歧义、复杂并发争用或连续两轮未收敛时，才显式升一档并在任务交接中写明原因；每批交付后结合有效审查发现率与返修轮次校准各档位默认配置。

### 汇报分流与人话简报硬规则

1. **人机汇报分流**：Commit SHA、Thread UUID、Worktree 路径、日志文件链接、完整命令行与代码行号，只准写入归档 Ticket 或 PR 正文，**严禁出现在给用户的聊天框汇报中**。
2. **聊天框说人话**：向用户汇报一律控制在 15 行以内，只保留 4 块——① 完成了什么业务（说业务结果，不堆类名）、② 验证结论（通过数 / 有无返修）、③ 剩余风险、④ 需要用户拍板的选项。技术学习点也用通俗白话讲清“防了什么坑”。

### 成本优化与脚本化收尾硬规则

1. **复审优先复用一审 Thread**：定向复审未改动核心架构时，优先使用 `t3 thread send <一审ThreadId>` 仅投喂返修 Diff 与回归清单，避免冷启动重新加载 Spec 与基线上下文（仅当原 Thread 不可用或已超过 80 轮时新开）。
2. **确定性收尾脚本化**：PR 合并后的 `main` 同步、票据归档、Worktree 与分支清理统一调用 [archive-batch.ps1](../scripts/archive-batch.ps1)，主调度不手敲多轮 Git/文件迁移命令。
3. **阶段切换必压缩**：每合并 1 个 PR 或主调度上下文接近 40 轮（峰值 > 80K）时立即执行 `/compact` 或新开会话，防止未命中缓存 Input 滚雪球膨胀。
