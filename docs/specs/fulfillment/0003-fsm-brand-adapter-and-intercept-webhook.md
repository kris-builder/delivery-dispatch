# 0003 显式状态机、多品牌来源、外部拦截接入与入站收口

Status: delivered（历史 Stage 4 #01–#04 已合入主干，基线 V22；ADR-051 范围收口为当前集成契约。真实承运商和现场扫码枪仍未验证。）

## 历史问题陈述（Stage 4）

当时 `CourierPickups`、`InboundReceipts`、`TransferHandovers` 等服务内的包裹流转判断仍以分散的条件分支为主，缺少显式的有限状态机约束；共配场景下缺少多品牌运单字段（`brand_code`、`grid_code`）与可扩展适配器；网点仅能内部登记异常，尚未打通外部电商“仅退款在途拦截/改址”幂等 Webhook；此外，原工程契约预留的入站实收作废与直派计划撤销入口尚未交付。

## 解决方案

1. **显式有限状态机（FSM）**：在 `fulfillment` 抽出统一、显式的状态转移矩阵（如 `EnumMap` / 状态机组件），集中声明 `parcel.stage`（及关键履约动作）的合法前置状态与目标状态；所有写入口流转前先过状态机校验，非法跃迁（如已签收件回退为派送中、未收回件直接强行再领）统一拒绝并留审计痕迹。
2. **多品牌来源身份（ADR-051）**：`parcel.brand_code` 保留来源身份识别与冲突核对，段码分区和通用模拟适配器退役。历史 `parcel.grid_code` 列保留；V43 仅在退役 `area_grid_rule` 等三表全空时清理（ADR-052），有旧记录则停止升级；旧报文格式仅用于核对已经提交的旧请求指纹，新请求不以段码决定归属。分区统一按街道+小区/楼栋，无法确认人工补分。
3. **外部拦截 Webhook**：新增电商拦截/改址 Webhook 入口，验证共享签名/令牌并经 `operation_receipt` 做幂等占位；在 `READ_COMMITTED` 事务内校验当前状态机位置与实物保管，未终态包裹创建或更新 `parcel_exception` / `exception_action` 并发出跟进待办（同步失效未领出的 `parcel_authorization`），已交付或已退回终态则返回明确业务状态冲突且不产生伪拦截。
4. **入站作废收口**：交付 `POST /api/v1/staff/inbound-receipts/{receiptId}/voids`，复用生成列 `active_parcel_id` 与 `inbound_receipt.credit_void_event_id` 闭环原路回滚与审计留痕。（原 `POST /api/v1/staff/delivery-plans/{planId}/revocations` 已随 V41 取消草案机制移除。）

5. **逐票收货偏好（只读拦截保留，编辑接口已退役）**：不再面向收件人查询或编辑；历史 `preference_home_only` 为真时，`GET /api/v1/staff/transfer-batches/candidates` 驿站候选扫码和 `POST /api/v1/staff/transfer-batches` 发布均返回 `409 PREFERENCE_HOME_ONLY`。主动修改接口 `PUT /api/v1/recipient/preferences` 已随 ADR-049 退役。
6. **配送员离线扫码与批量投递**：使用员工会话与 CSRF，每批接收 1–100 条。业务冲突逐条返回，已有提交以 `clientEventId` 幂等。
   - `POST /api/v1/staff/scan-events/batch-sync` 接收 `{events: [{clientEventId, waybillNo, action, occurredAt, payload}]}`。`action` 支持 `PICKUP`、`SIGNOFF`、`FAILURE`，领件可传 `payload.expectedAuthorizationVersion`，问题件须传 `payload.reasonCode`，`occurredAt` 使用带 `+08:00` 的 ISO 8601 时间。按入队顺序提交，返回 `200 {accepted, rejected: [{clientEventId, code, message}]}`。
   - `POST /api/v1/staff/delivery-signoffs/batch` 与 `POST /api/v1/staff/delivery-failures/batch` 接收 `{items: [{clientEventId, parcelId, reasonCode?}]}`，按 `parcelId` 数值升序提交，返回 `200 {succeeded, failed: [{clientEventId, code, message}]}`。问题件须传 `reasonCode`（`RECIPIENT_UNREACHABLE` 联系不上、`ACCESS_BLOCKED` 门禁受阻、`RECIPIENT_REFUSED` 拒收、`WRONG_PHONE` 电话错误、`WRONG_ADDRESS` 地址错误、`RECIPIENT_REQUESTED_STATION` 收件人口头要求驿站自取），离线问题件同样适用。
   - `accepted` 与 `succeeded` 是成功的 ID 数组。超时、断网或 500 后沿用原 `clientEventId` 和原请求内容重试。已提交项按原结果重放。浏览器按账号隔离离线队列，跨标签页更新时保留已保存记录，同步回包只更新本次提交的 ID。

## 实现决定

- **严格兼容现有强一致底座**：保留 `JdbcClient + Flyway`、既有锁序（见 [STATE.md](../../../tickets/STATE.md#已生效的长期硬约束)）与 `operation_receipt` 占位校验；禁止破坏现有生成列唯一约束。
- **状态机单一真相**：状态迁移定义保持纯 Java 无副作用，可独立单测覆盖全量合法与非法组合；业务 Service 只通过状态机校验并推进状态。
- **Webhook 安全与幂等**：外部 Webhook 与内部员工会话路径隔离（不混用员工 Cookie/CSRF），请求体或头部携带 `Idempotency-Key` 与签名头（或配置化测试密钥），并发重放返回首次处理结果。
- **配送员在途拦截提醒**：`GET /api/v1/staff/me/intercept-events` 返回 `text/event-stream`。当前有效配送员会话建立流，Webhook 事务提交后向本网点当前实物保管人发送无业务字段的 `refresh`（`data: reload`）。工作台初连、重连与收信后调用 `GET /api/v1/staff/me/intercept-tasks`，按当前岗位、本网点及本人实物保管范围读取 MySQL 中开放待办。响应为数组，元素含 `exceptionId`、`waybillNo`、`kind`（`INTERCEPT_REFUND` 或 `REROUTE_REQUEST`）。单应用实例提供实时通知，断线或丢信号后按当前待办恢复。确认弹层不改变履约、待办或保管状态。

### 员工运单与调度概览

- `GET /api/v1/staff/parcels` 和 `GET /api/v1/staff/dashboard/overview` 由本网点调度员或操作员查询。运单的入站 `status`、旧 `status` 筛选和精确查件响应形状保持兼容。旧 `status=IN_STATION` 仍包含 `STATION_RETURNED`，新增 `displayState` 精确筛选以下履约状态。

  | 状态 | 定义 |
  | --- | --- |
  | `EXPECTED`、`IN_STATION`、`OUT_FOR_DELIVERY`、`IN_TRANSFER`、`STATION_RETURNED`、`QUARANTINED`、`DELIVERED`、`RETURNED_UPSTREAM` | 对应当前 `parcel.stage`。原 `PENDING_STATION_RETURN` 已于 V42 收敛为 `OUT_FOR_DELIVERY` + 开放 `DELIVERY_PROBLEM` 异常（实物仍由配送员手持，问题回库后转在站待处理）。 |
  | `AT_PICKUP_STATION`、`AWAITING_PICKUP` | 当前阶段与保管方确认本站驿站已接收。备好沿用同驿站有效分拨授权和本轮接收事件之后的确认可取记录判定（兼容历史 READY 结果）。 |
  | `UNKNOWN` | 无法识别的阶段，或驿站阶段缺少相符的当前保管方。 |

- 列表与精确查件增补 `displayState` 和 `holder`。后者返回 `{kind, name}` 或 `null`，网点、员工和驿站名称在登录网点范围内解析。运单轨迹保留既有事件权限、脱敏操作人及排序，以提交的历史事实呈现。
- 新增 `activity=RECEIVED|DELIVERED` 和 `businessDate=YYYY-MM-DD`，两项须成对使用，无效值返回 `400 INVALID_REQUEST`。日期按北京时间从当日零点起，到次日零点前。入站按本网点当前有效实收，作废记录不计。签收按已提交、未被更正覆盖的实际上门妥投或驿站自取结果。同一网点同一运单、同一指标每天最多计一票。筛选可以与状态、片区、关键词和分页组合。
- 概览返回 `{asOf, businessDate, current, today, workQueue}`。指标元素为 `{count, filter}`，将 `filter` 用于运单分页查询，静止数据下 `total` 等于概览指标。当前指标覆盖在网点、派送中、待返站、已收回、转运中、驿站已接收、驿站可取及隔离。今日指标为有效入站、实际签收。返站与隔离待办取最近一条在岗位范围内可见的履约事件，按距该事件的时间从长到短列前 8 票，同时间按运单 ID 排序，无事件沉底。概览的统计和待办在同一只读 MySQL 快照读取。

### 员工逐票保管与异常追溯

- `GET /api/v1/staff/parcels/{parcelId}/trace` 按运单列表返回的字符串 ID 按需查询。沿用调度员、操作员的岗位校验及 `parcel.network_id` 范围。无会话返回 `401`，岗位不符返回 `403`，越权与不存在均返回 `404 PARCEL_NOT_FOUND`。成功响应带 `Cache-Control: no-store`，所有数据来自同一个 MySQL 只读 `REPEATABLE_READ` 快照。
- 成功返回 `{parcelId, currentHolder, authorization, handovers, failedAttempts, exceptions}`。保管方 `{kind, unitId, workerId, workerKind, pointId}` 来自当前运单记录，交接 `{eventId, eventType, occurredAt, from, to}` 来自 `custody_handover` 与所属履约事件。`from`、`to` 使用相同的保管方字段。`failedAttempts` 的每项为 `{id, attemptNo, attemptedAt, reasonCode}`，只取失败尝试，原因公开 `RECIPIENT_UNREACHABLE`、`ACCESS_BLOCKED`、`RECIPIENT_REFUSED`、`WRONG_PHONE`、`WRONG_ADDRESS`、`RECIPIENT_REQUESTED_STATION` 六个结构化码。投递失败可与实物仍在配送员手中同时成立。
- `exceptions` 的每项为 `{id, kind, status, discoveredAt, responsibleUnitId, responsibleWorkerId, responsibleWorkerKind, handlingUnitId, actions}`。查询归属本网点的异常。责任与处理对象分别取异常记录字段，缺失或超出本网点对象范围时为 `null`。`actions` 的每项为 `{id, actionType, actedAt}`。数组按各自时间正序、同时间按记录 ID 正序，无记录返回 `[]`。
- `authorization` 为 `null` 或 `{kind, status, workerId, workerKind, targetUnitId, pointId}`。待领件时仅展示与网点保管相符且在有效期内的上门或分拨记录。分拨已实发时展示目标驿站（转运授权不指向员工），驿站接收后仅在本轮分拨收件交接与当前取件点相符时展示驿站及取件点。这些字段用于查看授权记录，实际操作依写入入口实时校验。
- 业务 ID 用字符串，时间带北京时间偏移 `+08:00`。响应只含上述字段。保管和责任主体使用岗位与机构、员工或点位 ID。收件人只展示角色，姓名、手机号、地址、取件码、凭证、自由文本、原始 JSON 和账号标识均不返回。

## 测试决定

- **单元测试**：显式状态机全量合法/非法跃迁单测、`WaybillBrandTests` 品牌识别、严格运单身份+冲突及旧指纹兼容；`ExactAddressRuleTests` 保守地址选择。
- **MySQL + HTTP 集成测试**：Testcontainers MySQL 8.4 验证 Flyway `V20+` 空库与存量数据升级；并发 10 次重复拦截 Webhook 只落一条异常；已交付包裹拒绝拦截；入站作废同步扣回 `inbound_receipt` 中的计件事实 且允许重新入站；旧计划撤销测试属 V41 前历史；现行以领取事件、改派/回库并发及原旧指纹重放为准。

- **#04 验收（历史）**：本人偏好更新及同构 404 属已退役收件人入口；现行只保留必须上门阻止驿站候选和发布。验证 5 条离线事件的重复和部分拒绝、10 件投递结果的并发重放与写入故障恢复，以及同账号在两个离线标签页扫码并重载后保留队列。

## 相关链接

- [项目路线图 · Stage 4](../../ROADMAP.md#mvp-过关后怎么补)
- [架构决策 · ADR-047](../../ARCHITECTURE.md#决策记录)
- [全局活记忆 · 锁序与硬约束](../../../tickets/STATE.md)
