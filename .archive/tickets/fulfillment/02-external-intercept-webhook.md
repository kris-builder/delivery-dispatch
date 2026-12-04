# 02 外部电商在途拦截与改址 Webhook

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `merged`（PR #25 · Merge Commit `89cd06125d87c2d244d8a12ee610974dc167fc72`）

**前置依赖 / Worktree** 依赖 `fulfillment/0003#01` 合入 `main`（需先具备 `ParcelStateMachine`）；合入后从 `main` 新建 `codex/fulfillment-0003-02` 工作树开发

## 必读范围（精准指针）

- **Spec**：`docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、异常与日志 L131–L169）
- **数据库 / 架构**：`docs/DATABASE.md`（`operation_receipt` L157、`parcel_exception` L173–L174）、`tickets/STATE.md`（锁序与幂等约束 L16–L18）
- **现状代码**：`operation/OperationReceipts.java`、`fulfillment/InboundQuarantines.java`、`pickupstation/` 中写 `parcel_exception` 的用法、`identity/EmployeeSecurity.java`

## 业务结果

1. 新增外部电商拦截/改址回调入口（如 `POST /api/v1/integrations/ecommerce/intercepts`），配置独立的 Webhook HMAC/Token 鉴权拦截（绕过员工 Session/CSRF 校验但不开放无鉴权裸调用，鉴权失败返回 `401`/`403`）。
2. 请求携带外部幂等键（`Idempotency-Key` 或请求体 `idempotencyKey`），通过 `operation_receipt`（`actor_type='WEBHOOK'`）做 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` 占位与 SHA-256 `request_hash` 校验，同键不同负载返回 `409 IDEMPOTENCY_KEY_REUSED`。
3. 在 `READ_COMMITTED` 短事务内严格按 `operation_receipt → parcel → parcel_authorization → parcel_exception` 顺序加锁：
   - 对未终态且属于目标网点的运单：写入 `parcel_exception`（如 `INTERCEPT_REFUND` / `REROUTE_REQUEST`）与 `exception_action` / `parcel_event`，并在尚未领件时撤销有效 `parcel_authorization` 阻止继续出库；
   - 对已交付（`DELIVERED` 等终态）运单：按 `ParcelStateMachine` 拦截并返回 `409 PARCEL_STATE_CONFLICT`，不写伪异常或伪撤权。

## 已实现接口契约

- `POST /api/v1/integrations/ecommerce/intercepts` 接收 UTF-8 JSON（最多 8192 字节）。服务端通过 `delivery.ecommerce-webhook.secret` 和 `delivery.ecommerce-webhook.network-code` 绑定一个真实网点，配置为空时接入关闭。
- `X-Webhook-Signature` 为 HMAC-SHA256 的 64 位十六进制值。签名输入依次是 `Idempotency-Key` 头的 UTF-8 字节（无头时为空）、一个 LF 字节和未经改写的请求体字节。也可将键放在请求体 `idempotencyKey`，两处均传时必须相同。
- `waybillNo` 必须是保留大小写和前导零的字符串。`kind` 为 `INTERCEPT_REFUND` 或 `REROUTE_REQUEST`，改址必填 `newAddress`。示例 `{"waybillNo":"000726059995","kind":"REROUTE_REQUEST","newAddress":"合成改址一号"}`。
- 成功返回 `200` 和 `exceptionId`、`eventId`、`kind`、`status=OPEN`。同键同业务字段重放初次回执。不同键重复送达相同业务字段时复用开放异常内的原事件。改址内容变化且使用新键时追加跟进动作，地址只写异常动作详情。
- 网点收到开放异常待办。原包裹阶段、地址和实物保管沿用已登记事实；待办开放期间阻止新领件或分拨授权，配送员可以正常实物回库且回库不会恢复授权。Webhook 审计身份来自事件关联的 `operation_receipt`（`actor_type=WEBHOOK`、`actor_id=网点 ID`），V21 允许对应事件不填员工 ID。
- 签名无效返回 `401 INVALID_WEBHOOK_SIGNATURE`，未绑定有效网点返回 `403 FORBIDDEN`，找不到本网点运单返回 `404 WAYBILL_NOT_FOUND`。同键换参及终态分别返回 `409 IDEMPOTENCY_KEY_REUSED`、`409 PARCEL_STATE_CONFLICT`。

## 验收场景

- [x] 合法签名对未领件运单发起仅退款拦截，成功落库 `parcel_exception`、`exception_action` 并撤销 `parcel_authorization`；随后配送员扫码领件被拦截。
- [x] 并发 10 次使用同一幂等键（及同业务重复投递）发送相同 Webhook，最终仅产生一条有效拦截异常，所有请求返回一致成功结果；同键改参数返回 `409`。
- [x] 错误签名/未授权请求被 `401`/`403` 拒绝；对已送达运单发起拦截返回 `409`，数据库状态保持不变。

## 验收记录

- **Source Branch / Source Commit**：`codex/fulfillment-0003-02` / `240965c`，基线 `b090104`。
- **Changed Files**：新增 `EcommerceWebhookSecurity`、`EcommerceWebhookController`、`ExternalIntercepts`；复用 `OperationReceipts`、`InboundReceipts` 与 `ParcelStateMachine`；在 `HomePickupAuthorizations`、`TransferBatches` 和 `CourierPickups` 接入拦截待办检查；新增 V21 和存量迁移测试，扩充 `CourierPickupHttpTests`。
- **Tests / Test Results**：
  - 红灯（2026-12-04 北京时间，退出码 1） `mvn -o -B -ntp "-Dtest=CourierPickupHttpTests#webhook*" test`。实现前两项预期失败，回调分别返回原会话链的 403，未达到 401 和 200。日志 `delivery/target/dd-s4-02-red-offline.log`。
  - 回归和构建（同日，Java 21、Testcontainers MySQL 8.4.13，退出码 0） `mvn -o -B -ntp "-Dtest=CourierPickupHttpTests,ParcelStateMachineTests,CourierLoadReturnHttpTests,TransferBatchHttpTests,BrandParcelMigrationTests,StationAuthorizationTests,WebhookEventMigrationTests,RecipientAuthTests,DraftPlanHttpTests" package`。58 项通过，0 失败、0 错误、0 跳过。核对了十路并发回执、换键重投、同键换参、异常与审计落库、授权撤销、后续扫码拒绝、退款与改址签名鉴权、员工会话无法替代回调签名、跨网点和终态拒绝、实领后改址与回库、V21 空库和已有员工事件升级。日志 `delivery/target/dd-s4-02-final.log`。
- **开发者自检**：逐条对照验收，确认固定网点范围、签名链路隔离、锁序、已领件保管与退款终态冲突。检查暂存文件与 `git diff --cached --check`，通过。
- **Unverified Items / Blockers**：真实电商调用方签名联调及 Stage 4 收官验证待执行。独立审查及返修复核已完成。

- **Integration Branch / Integration Commit**：`codex/stage4-integration` / `5f2bf29`。
- **Integration Tests**：协调者核对 UI 主干与 #02 来源无重叠写入，合并差异与文档目录检查通过。复用开发的 58 项定向验证和返修的 22 项定向回归。与 #03 同批提交 PR 并由 CI 验证，Stage 4 收官验证在 #04 合入后执行。
- **PR**：[PR #25](https://github.com/kris-builder/delivery-dispatch/pull/25)，[后端全量 `verify` 和前端 CI 均通过](https://github.com/kris-builder/delivery-dispatch/actions/runs/47352640397)。

## Review 发现

- **审查者与基线**：独立审查 DD-S4-02-REVIEW-20261204-01，基线 b090104658c7d11bb7386ac6d9dc321834bb3dfb，源版本 f1b1449，实现 240965c。源版本相对实现只变更本票。
- **S4-02-R1（中，网点停用仍可写入）**：`ExternalIntercepts.java:39` 仅按 code 和 NETWORK 类型解析网点，遗漏 `org_unit.active`。本站停用后，仍在配置中的有效签名可创建异常、撤销授权或重放回执。与 `StationAccess.java:14`、`InboundBatches.java:157` 的有效网点约束不一致。应在幂等占位前拒绝停用网点，并补有效签名访问停用或未绑定网点返回 403、无业务写入的 HTTP 断言。
- **S4-02-R2（中，内部待办改变未实收件的收件人可见性）**：`ParcelStateMachine.java:27` 允许 EXPECTED，`ExternalIntercepts.java:111` 为待办写 parcel_event，而 `RecipientParcels.java:38` 用任意事件判定可查。本人应到件只有内部拦截事件时，会进入「我的包裹」，详情由 404 变为 200，但公开时间线为空。既有 `RecipientAuthTests.java:99` 只覆盖无事件的应到件。应保留内部审计及待办，并验证仅有 Webhook 事件的应到件仍保持原查件可见性，正常实收后可查。
- **验收证据**：开发工作树两个日志已读取。红灯记录 2 项预期失败，最终 package 日志 58 项通过、无跳过。验收第 1 条由 `CourierPickupHttpTests.java:115` 的异常、审计、撤权和扫码拒绝覆盖，第 2 条同测覆盖十路并发同键、顺序换键重投及同键换参，第 3 条由 :164 覆盖错误签名、员工会话不能替代签名、外网点 404、签收及退回终态 409 和失败无回执及异常，未直接断言未绑定或停用 403。实领后回库及不恢复授权由同类改址测试覆盖，V21 空库和存量升级复用既有构建与迁移证据。未重跑 Maven。
- **静态复核**：专用安全链精确匹配回调 POST，员工与收件人仍走原会话链。回调依次锁回执、包裹、待撤授权和异常，直派及分拨发布和回库在包裹锁内读取待办。跨键复用经包裹锁串行化。回调保持原实物持有人与地址，V21 的可空员工审计字段仍以回执关联 Webhook 身份。现有日志未覆盖回调与员工操作的交叉并发及真实合作方签名联调。
- **复审结论**：REQUEST CHANGES。返修 R1、R2 后复核受影响差异与回归证据。UI 分支独立。

### R1 / R2 返修记录

- **Source Branch / Source Commit**：`codex/fulfillment-0003-02-fix`，受审基线 `d4e9644ca23b35471c6b4ee10f9179db63544b50`。返修代码和本记录同一提交。
- **Changed Files**：`ExternalIntercepts` 在幂等占位和重放前校验当前绑定为有效网点。停用或未绑定均沿用 `403 FORBIDDEN`。`RecipientParcels` 的列表总数、列表数据和详情共享可见性条件，仅剔除 `INTERCEPT_REFUND`、`REROUTE_REQUEST` 两类内部事件作为可见性依据。新增回归位于 `CourierPickupHttpTests` 和 `RecipientAuthTests`。
- **Tests / Test Results**（2026-12-04 北京时间，Java 21.0.13.1 / Maven 3.10.1 / Testcontainers MySQL 8.4.13，命令在 `delivery/` 执行）：
  - 红灯执行 `mvn -o -B -ntp "-Dtest=CourierPickupHttpTests#webhookRequiresAnActiveBoundNetworkForNewRequestsAndReplays,RecipientAuthTests#trackingKeepsWebhookOnlyParcelHiddenUntilInboundReceipt" test`，退出码 1，2 项按预期失败：停用网点返回 200、仅有回调事件的应到件使列表总数由 0 变 1。完整日志 `delivery/target/dd-s4-02-fix-red.log`。
  - 初次执行 `mvn -o -B -ntp "-Dtest=CourierPickupHttpTests,RecipientAuthTests" package`，退出码 1，22 项中 1 项失败。新增用例修改共享调度账号的密码，既有收件人会话用例随后使用临时密码登录员工时收到 401。返修测试改为独立合成员工账号。完整日志 `delivery/target/dd-s4-02-fix-package.log`。
  - 以相同 `package` 命令重跑，退出码 0，22 项通过，0 失败、0 错误、0 跳过，后端 JAR 构建成功。R1 断言停用网点新请求及旧回执重放、未绑定网点新请求均返回 403，回执、异常、动作及事件行数和包裹保管、授权快照保持一致，恢复绑定后可重放原回执。R2 断言两类回调均落待办与审计，应到件仍不出现在列表且详情与原 404 同构，实收后可查且仅显示公开实收事件，历史非公开履约记录仍可查。其余未受影响用例沿用原验收记录。完整日志 `delivery/target/dd-s4-02-fix-final.log`。
- **开发者自检**：核对有效网点校验在 `reserveOperation` 之前，列表和详情复用过滤条件并保留既有公开时间线映射。员工与收件人安全链、事务隔离级别和原写入锁序沿用受审基线。
- **Unverified Items / Blockers**：真实电商签名联调及 Stage 4 收官验证待执行。返修复核已完成。

### R1 / R2 定向复审

- **结论**：PASS WITH MERGE CHECKLIST。复核 `d4e9644..5745656`。R1 已关闭，有效网点检查先于幂等占位，停用及失绑定均有 403 和无写入证据，恢复后重放原回执。R2 已关闭，共用可见性条件排除两类内部回调事件，测试覆盖应到件列表和同构 404、实收后公开时间线，以及既有其他非公开事件的兼容。
- **复用证据**：查看返修工作树红灯、首次打包和最终日志。最终 MySQL 回归 22 项通过，0 失败、0 跳过，JAR 打包成功。迁移沿用原 V21 验证证据。本次未运行 Maven。
- [x] 已同步公开 POST 的工程规范，覆盖签名原文拼接、JSON、幂等键、响应与业务错误码。真实合作方签名联调已登记为启用前验证项。
- [x] 已同步数据库契约和全局活记忆。V21 允许 `parcel_event.actor_employee_id` 为空，Webhook 通过关联回执的 `WEBHOOK` 与网点 ID 审计，既有员工事件保留员工 ID。

## 交接摘要 (UTF-8)

- **目标与基线**：在已合入 #01 的 `b090104` 上开发。V21 放宽的是 `parcel_event.actor_employee_id`，后续并行票使用 V22+。
- **本轮约束**：严格遵守全局加锁序；日志中脱敏收件人完整手机号与具体门牌号；不得让 Webhook 路径削弱现有 `/api/v1/staff/**` 或 `/api/v1/recipient/**` 的 Session 边界。
- **下一步**：与 `#03` 同批合入，接续 `#04` 后完成 Stage 4 收口验收。实际启用回调前与合作方验签。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无。
- **已晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：外部接口鉴权契约、Webhook 审计身份，以及开放拦截对授权发布及恢复的约束。
