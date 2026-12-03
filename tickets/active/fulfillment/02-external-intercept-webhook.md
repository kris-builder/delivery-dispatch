# 02 外部电商在途拦截与改址 Webhook

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `ready-for-agent`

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

## 验收场景

- [ ] 合法签名对未领件运单发起仅退款拦截，成功落库 `parcel_exception`、`exception_action` 并撤销 `parcel_authorization`；随后配送员扫码领件被拦截。
- [ ] 并发 10 次使用同一幂等键（及同业务重复投递）发送相同 Webhook，最终仅产生一条有效拦截异常，所有请求返回一致成功结果；同键改参数返回 `409`。
- [ ] 错误签名/未授权请求被 `401`/`403` 拒绝；对已送达运单发起拦截返回 `409`，数据库状态保持不变。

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

- **目标与基线**：等待 `fulfillment/0003#01` 合入后再建工作树，严防 Flyway 版本号冲突（若需新增/放宽 `parcel_exception` 约束，迁移版本号递增至 `V21`）。
- **本轮约束**：严格遵守全局加锁序；日志中脱敏收件人完整手机号与具体门牌号；不得让 Webhook 路径削弱现有 `/api/v1/staff/**` 或 `/api/v1/recipient/**` 的 Session 边界。
- **下一步**：合入后与 `03` 共同完成 Stage 4 收口验收。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无（待开发结束后按实际核填）
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：无（待开发结束后按实际核填）
