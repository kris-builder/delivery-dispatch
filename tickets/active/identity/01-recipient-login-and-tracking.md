# 01 收件人登录集成、本人运单与履约时间线

**所属 Spec** `identity/0002` + `tracking/0001`（链接：`../../../docs/specs/identity/0002-recipient-accounts-and-access.md`、`../../../docs/specs/tracking/0001-recipient-parcel-tracking.md`）

**状态** `in-progress`

**前置依赖 / Worktree** 基线 `a16e147`，且必须合并 `codex/identity-0001`（`f7fcf3a`）；分支 `codex/identity-01-recipient-tracking`；工作树由 T3 `--worktree` 自动创建（`C:/Users/L/.t3/worktrees/delivery-dispatch/...`），以 `git rev-parse --show-toplevel` 实际输出为准；**开发第一步**先在新建分支执行 `git merge --no-ff codex/identity-0001`，并用 `git mv` 将 `V14__create_recipient_login.sql` 重命名为 `V17__create_recipient_login.sql`，运行 `RecipientAuthTests` 及既有员工权限测试确认 `EmployeeSecurity` 合并后语义正确；独占 Flyway `V17`（如需第二个迁移文件用 `V17_1`）；独立端口与库：`DELIVERY_API_PORT=8082`、Vite `npm run dev -- --port 5175`、`MYSQL_HOST_PORT=3310`、`MYSQL_DATABASE=delivery_identity01`、`docker compose -p dd-identity01`（`.env` 仅本地保留，不提交）。

## 必读范围（精准指针）

- **Spec**：
  - `docs/specs/identity/0002-recipient-accounts-and-access.md` L19-35（实现决定与测试决定）
  - `docs/specs/tracking/0001-recipient-parcel-tracking.md` L21-27、L34-36（本票仅覆盖本人列表、详情与履约时间线；不做关注、通知与 ETA）
- **模块与工程规范**：
  - `docs/MODULES.md` L177-190（收件人服务）
  - `docs/ENGINEERING.md` L21-41（通用契约/时间）、L50（身份接口）、L71（收件人接口：`GET /me/parcels`、`GET /me/parcels/{parcelId}`，他人运单与不存在运单返回同一结果）、L98-126（登录、会话、CSRF、岗位与资源授权）、L129-156（错误返回）、L164（日志排除验证码与完整手机号）、L182 & L189（必验场景）、L193-201（开发验证与自检）、L240-243（日志重定向）
- **数据库 / 架构**：
  - `docs/DATABASE.md` L81-101（收件人查询 ER）、L123（`recipient_account`）、L129（`parcel.recipient_phone`）、L151（`parcel_event`）
  - `docs/ARCHITECTURE.md` L99-104（收件人授权与客服调用）
- **兜底提示**：若文档行号因小改偏移，用 `rg` 搜章节标题定位。

## 业务结果

- **收件人登录集成**：复用 `codex/identity-0001` 的模拟验证码登录实现，在服务端会话中维护已验证的收件人标识及规范化手机号，与员工会话彻底隔离。
- **本人运单列表与严格归属详情**：
  - `GET /api/v1/me/parcels` 仅依据服务端会话的已验证手机号匹配 `parcel.recipient_phone`，只返回本站已有履约记录的本人运单；客户端传入的任何手机号或身份字段一律忽略。
  - `GET /api/v1/me/parcels/{parcelId}` 对他人运单与不存在的运单返回**完全相同**的 `404` Problem Details（状态码、响应体及可观测耗时路径均不得泄露归属）。
- **真实履约时间线（白名单映射）**：
  - 仅从已提交的 `parcel_event` 生成对收件人公开的履约阶段，按白名单映射展示（入站、网点配送领件、`DELIVERED_TO_RECIPIENT`、`DELIVERY_FAILED` 映射为「未妥投/返站中」、`STATION_RETURN_RECEIVED`）。不在白名单内的事件类型不展示。
  - 不向收件人暴露员工姓名、内部账号 ID 或完整敏感地址；时间统一按北京时间展示。
  - 在 Track A 合入前，使用测试夹具直接写入对应 `parcel_event` 记录完成时间线验证。
- **本票范围之外**：关注包裹（`POST /me/parcel-follows`）、站内消息与通知投递、ETA 预计时段、AI 智能客服、驿站备货/取件码。
- **共享文件边界**：独占 `delivery/src/main/java/org/example/delivery/identity/`、新建 `delivery/src/main/java/org/example/delivery/tracking/`、`EmployeeSecurity.java`（仅配置 `/api/v1/recipient-auth/**` 与 `/api/v1/me/**` 解析收件人会话）、`web/vite.config.ts`（`recipient` 多页入口）、`web/recipient.html`、`web/src/RecipientPage.vue`、`web/src/recipient.ts`、新建 `web/src/recipientApi.ts`；`web/src/App.vue` 不做 `codex/identity-0001` 已有内容以外的额外改动。**严禁修改** `courier/`、`fulfillment/` 写路径、`web/src/api.ts`。

## 验收场景

- [ ] 收件人本人列表：收件人甲使用有效验证码登录成功，调用 `GET /api/v1/me/parcels` 仅返回登记为甲手机号且已有履约记录的运单，不含乙的运单。
- [ ] 防归属泄露：甲分别请求乙的 `parcelId` 与不存在的 `parcelId`，两者的 HTTP `404` 状态码与 Problem Details 响应体逐字节一致（除 `X-Request-Id`）。
- [ ] 双向会话隔离：员工会话访问 `/api/v1/me/**` 被拒绝；收件人会话访问 `/api/v1/staff/**` 被拒绝。
- [ ] 退出失效：收件人调用退出登录后，旧会话访问 `GET /api/v1/me/parcels` 返回 `401`。
- [ ] 时间线与北京时间：详情时间线与已提交 `parcel_event` 一致，白名单外事件类型不展示，返回时间为北京时间（`+08:00`）。
- [ ] 验证码风控校验：验证码错误、过期、重复使用或发送/校验频次超限时均拒绝请求，且不建立收件人会话；应用日志不含验证码或完整手机号。
- [ ] 迁移兼容：重命名后的 Flyway `V17` 在空库及已有 `V16` 之前数据的库上均可正常执行并通过校验。
- [ ] 收件人前端页面：在独立收件人页面完成模拟验证码登录并查看本人运单列表与详情时间线。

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

- **目标与基线**：完成收件人模拟验证码登录集成、本人运单列表、严格防泄露详情及白名单履约时间线；基线为 `65183e8`。
- **本轮约束**：合并 `codex/identity-0001` 后第一时间将 `V14` `git mv` 为 `V17` 并验证 `EmployeeSecurity`；严禁修改 `courier/`、`fulfillment/` 写路径与 `web/src/api.ts`；所有高输出日志重定向至 `logs/`；禁止读取 `.archive/` 与 `tickets/backlog/`。
- **下一步**：等主协调者完成 Worktree 准备并派发 Fresh Developer。
