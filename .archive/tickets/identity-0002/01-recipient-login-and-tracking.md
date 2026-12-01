# 01 收件人登录集成、本人运单与履约时间线

**所属 Spec** `identity/0002` + `tracking/0001`（链接：`../../../docs/specs/identity/0002-recipient-accounts-and-access.md`、`../../../docs/specs/tracking/0001-recipient-parcel-tracking.md`）

**状态** `merged`（PR #21 · Merge Commit `9d3ee7d`）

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

- [x] 收件人本人列表：收件人甲使用有效验证码登录成功，调用 `GET /api/v1/me/parcels` 仅返回登记为甲手机号且已有履约记录的运单，不含乙的运单。
- [x] 防归属泄露：甲分别请求乙的 `parcelId` 与不存在的 `parcelId`，两者的 HTTP `404` 状态码与 Problem Details 响应体逐字节一致（除 `X-Request-Id`）。
- [x] 双向会话隔离：员工会话访问 `/api/v1/me/**` 被拒绝；收件人会话访问 `/api/v1/staff/**` 被拒绝。
- [x] 退出失效：收件人调用退出登录后，旧会话访问 `GET /api/v1/me/parcels` 返回 `401`。
- [x] 时间线与北京时间：详情时间线与已提交 `parcel_event` 一致，白名单外事件类型不展示，返回时间为北京时间（`+08:00`）。
- [x] 验证码风控校验：验证码错误、过期、重复使用或发送/校验频次超限时均拒绝请求，且不建立收件人会话；应用日志不含验证码或完整手机号。
- [x] 迁移兼容：重命名后的 Flyway `V17` 在空库及已有 `V16` 之前数据的库上均可正常执行并通过校验。
- [x] 收件人前端页面：在独立收件人页面完成模拟验证码登录并查看本人运单列表与详情时间线。

## 验收记录

- **Source Branch / Source Commit**：`codex/identity-01-recipient-tracking`，`ae5141b0556ee8054c47a028a73fe5d0c9304f97`。开工 HEAD 为 `67bacde`，包含票面基线 `a16e147`；依赖 `f7fcf3a` 由 `212841d` 合入。
- **Changed Files**：`EmployeeSecurity.java`、`tracking/RecipientTrackingController.java`、`tracking/RecipientParcels.java`、`V17__create_recipient_login.sql`（原 V14，内容相同）、`V17_1__index_recipient_parcels.sql`、`RecipientPage.vue`、`recipientApi.ts`、`RecipientAuthTests.java`、`RecipientMigrationTests.java`、`recipient-tracking-fixtures.sql`。
- **Tests / Test Results**（JDK 21、MySQL 8.4.13、北京时间）：
  - 依赖回归 `mvnw.cmd '-Dtest=RecipientAuthTests,EmployeeSessionTests,StationAuthorizationTests' test`，退出 0，19 项通过。日志 `logs/identity-dependency.log`。
  - 查件 HTTP 回归先用 `mvnw.cmd '-Dtest=RecipientAuthTests#trackingScopesEveryReadToTheVerifiedPhoneAndShowsOnlyPublicFacts' test` 得到预期红灯（退出 1，收件人列表原为 403）；随后在提交的源码副本执行 `mvnw.cmd '-Dtest=RecipientAuthTests,RecipientMigrationTests' test`，其中 `RecipientAuthTests` 10 项全部通过，含完成改密的员工与收件人双向隔离、旧会话 401、本人分页、跨午夜时间线和 404 响应体逐字节比较。该次命令退出 1，迁移测试初版配置了尚不存在的目标 V16。日志 `logs/identity-tracking-red.log`、`logs/identity-final-targeted.log`。
  - 迁移测试改用 V15 作为现有库基线，执行 `mvnw.cmd '-Dtest=RecipientMigrationTests' test`，退出 0，1 项通过。V15 已有 4 票、7 条事件，升级后原有记录保留，应用 V17 和 V17.1 后 `Flyway.validate()` 通过。空库迁移由收件人 HTTP 测试和浏览器环境覆盖。日志 `logs/identity-migration-final.log`。
  - 其余后端回归共 112 项通过。第一次 `mvnw.cmd verify` 前 9 类共 63 项通过，随后 InnoDB 启动报 `io_setup() EAGAIN`，结束该轮（退出 1）。设 `-Dspring.test.context.cache.maxSize=2` 后，以 `mvnw.cmd '-Dtest=InboundBatchTests,InboundMigrationTests,InboundReceiptTests,StationAuthorizationTests,StationQueryTests,StationSchedulingHttpTests,StationSchedulingTests,DraftGeneratorTests,MixedDestinationDraftTests' verify` 跑完剩余 9 类，退出 0，49 项通过并生成 JAR。全套分批合计 123 项，无重复统计。日志 `logs/identity-maven-verify-final.log`、`logs/identity-maven-verify-remaining.log`。
  - `npm ci` 与 `npm run build` 退出 0，含 Vue 类型检查与收件人多页构建。Compose `dd-identity01`、MySQL 3310、后端 8082、前端 5175 的独立浏览器实测通过。模拟验证码发码 202、登录 200、本人列表和详情 200、注销 204，注销后查件 401。该轮后端应用日志中签发的验证码与完整合成手机号匹配数量均为 0。日志 `logs/identity-npm-ci.log`、`logs/identity-web-build.log`、`logs/identity-browser-e2e-final.log`、`logs/identity-browser-api-final.log`。
- **开发自检**：同一个 404 响应结构，关联号仅通过 `X-Request-Id` 返回。查询执行计划的初版会提前物化事件，已将详情拆成先查归属、命中后再读履约事实。对乙运单和不存在运单的最终 `EXPLAIN ANALYZE` 均只做 `ix_parcel_recipient_phone` 范围扫描、返回零行。核对提交范围，`courier/`、`fulfillment/` 和 `web/src/api.ts` 无差异。日志 `logs/identity-detail-query-plan-final.log`。
- **Unverified Items / Blockers**：本切片开发验证无阻塞。Track A 的 V16 及真实投递写入待批次集成验证，当前后续履约事件使用已提交的 MySQL 夹具。独立审查待主协调者接续。

## Review 发现

- **审查者与基线**：`antigravity` / `gemini-4-neon`（Thread `mcp:8f63a2ec-e48c-4715-94e9-6c4438a40f08`），审查范围 `67bacde..4a52b96`（实现 `ae5141b`，合并 `212841d`）。
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：无 Critical / High / Medium 阻塞问题；2 项 Low 非阻塞记录（`RecipientTrackingController.java:37-41` 404 JSON 体省略 `requestId` 维持现状以保逐字节一致；`RecipientAuthTests.java:58-108` / `recipient-tracking-fixtures.sql:1-33` 中 `agreedMethod` 非空夹具、非法分页 `400` 及日志脱敏单测留待批次集成/后续切片）。
- **复审结论**：**PASS**，免返修，直接进入批次集成验收。

## 交接摘要 (UTF-8)

- 收件人用模拟验证码登录后，可以在独立页面查看本人运单和北京时间履约进度。查件只取会话中的已验证手机号。为兼容旧清单，服务端同时精确匹配该号码的 `+86` 和 11 位国内格式。
- 已有履约记录才对本人开放。时间线按事件时间和 ID 排序，公开入站、领件、送达、未妥投返站中及网点收回，可显示已确认的约定方式。详情仅投影公开字段。
- 开发工作在当前分支本地提交。主协调者接续独立审查，并在合入 Track A 后用真实投递、未妥投与返站写入复验时间线和跨轨迁移。

## Batch 04 集成验证

- **Integration Branch** `codex/batch-04-wave1-delivery-and-tracking`
- **Integration Commit** `e585a62717fdf2370b8c3515d2e004afd8c49b35`（含两轨合并及跨轨测试）。
- **Integration Tests**（JDK 21、Testcontainers MySQL 8.4.13、Asia/Shanghai）
  - `delivery/` 执行 `.\mvnw.cmd -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=2 -Dtest=CourierMigrationTests,RecipientMigrationTests,Wave1CrossTrackIntegrationTests test`，退出码 0，3 项通过，0 跳过，日志 `logs/wave1-targeted.log`。验证 V15 存量数据按顺序升级至 V16、V17、V17_1（Flyway 记作 17.1），通过 `Flyway.validate()`。真实 HTTP 验证签收后查件、投递失败后查件、扫码收回后查件及关趟，核对 `+08:00`、`agreedMethod=HOME` 和越权与不存在运单的相同 404 响应体。
  - `delivery/` 执行 `.\mvnw.cmd -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=2 verify`，退出码 0，127 项通过，0 失败、0 错误、0 跳过。日志 `logs/backend-verify.log`，产物 `delivery/target/delivery-0.0.1-SNAPSHOT.jar`。
  - `web/` 执行 `npm ci`、`node --test tests/*.test.*`、`npm run build`，退出码均为 0。前端 22 项通过，0 跳过，Vue 类型检查通过，构建生成 `index.html`、`planning-draft.html` 和 `recipient.html`。日志 `logs/frontend-install.log`、`logs/frontend-tests.log`、`logs/frontend-build.log`。已核对 `App.vue` 保留返站面板及收件人会话和入口。
- **Unverified Items / Blockers**：浏览器实测沿用票内单轨证据，本批次新增跨轨真实 HTTP 验证。真实扫码枪及用户实测待验收。无批次验证阻塞。
