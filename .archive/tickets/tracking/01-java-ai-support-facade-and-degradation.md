# S8-01 Java AI 客服逐票鉴权只读 Facade、超时降级与 SSE 入口

**所属 Spec** `tracking/0002`（链接：`../../../docs/specs/tracking/0002-recipient-ai-support.md`）

**状态** `merged`（PR #33 · Merge Commit `41f6e6f`）

**前置依赖 / Worktree** Stage 7 已合入，工作树实际基线为 `b1818ea`。Worktree：`.worktrees/s8-01-java-ai-support`，分支：`codex/s8-01-java-ai-support`

## 必读范围（精准指针）

- **Spec**：`docs/specs/tracking/0002-recipient-ai-support.md`
- **工程与架构**：`docs/ARCHITECTURE.md#收件人授权与客服调用`、`tickets/STATE.md`
- **现有受影响源码**：
  - `delivery/src/main/java/org/example/delivery/tracking/RecipientTrackingController.java`
  - `delivery/src/main/java/org/example/delivery/tracking/RecipientParcels.java`
  - `delivery/src/main/java/org/example/delivery/eta/RouteEstimates.java`
  - `delivery/src/main/java/org/example/delivery/identity/EmployeeSecurity.java`
  - `delivery/src/main/java/org/example/delivery/governance/ExecutorConfig.java`
  - `delivery/src/main/java/org/example/delivery/governance/SentinelConfig.java`
  - `delivery/src/main/java/org/example/delivery/governance/TraceContext.java`
  - `delivery/src/main/resources/application.yaml`

## 业务结果

仅改动 `delivery/`，在 Java 核心侧交付 Stage 8 AI 客服的 80% 工程底座：
1. **配置与只读作用域令牌（`org.example.delivery.tracking`）**：
   - `AiSupportProperties`（`@ConfigurationProperties("delivery.ai-support")`，在主启动类或配置类启用）：`enabled`（默认 `true`）、`baseUrl`（默认 `http://127.0.0.1:18081`）、`internalToken`（默认本地占位值且支持环境变量覆盖）、`scopeSecret`（默认本地占位值且支持环境变量覆盖）、`timeoutMs`（默认 `5000`）、`scopeTtlSeconds`（默认 `30`）、`serviceHotline`（默认 `400-800-0101`）。
   - `ParcelScopeTokenService`：使用 HMAC-SHA256 签发短时只读作用域令牌，绑定 `parcelId`、`normalizedPhone`、`traceId` 与 `expEpochSeconds`；提供常量时间验签，拒绝过期、篡改、或与目标 `parcelId` 不一致的令牌。
2. **逐票鉴权只读 Facade 与脱敏（`AiSupportFacadeService` + `AiSupportInternalFacadeController`）**：
   - `AiSupportFacadeService` 使用 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`，复用 `RecipientParcels.detail(phone, parcelId)` 校验归属，并只读查询 `parcel` 当前保管类型/阶段（`stage`, `holder_kind`, `holder_unit_id`, `holder_worker_id`, `holder_point_id`）、当前开放 `parcel_exception`（含 `REROUTE_REQUEST`）及脱敏后的负责联系信息（网点 `org_unit.name`/`business_phone`、当前在途配送员姓名脱敏+`business_phone` 或驿站 `pickup_point.name`/`business_phone`）。
   - **严格 PII 脱敏**：AI Facade 返回 DTO（`AiParcelFacts`、`AiTimelineView`、`AiEtaView`、`AiPickupView`）**严禁包含**收件人完整地址、收件人原始手机号、取件码/凭证（`pickup_reference`）或对象存储凭证 URL。
   - **状态语义准确区分**：显式标记并区分预计 ETA 与实际送达（`actualDelivery`）、驿站接收（`STATION_ARRIVED`）/备好待取（`STATION_PICKUP_READY`）/已领取（`STATION_PICKED_UP`）、未妥投待返站（`DELIVERY_FAILED`）/网点已实际收回（`STATION_RETURN_RECEIVED`）/已退回（`RETURNED`）、改上门诉求（`REROUTE_REQUEST` 保留原自取约定与保管）。
   - **服务端确定性生成人工兜底信息**：`ManualSupportInfo(contactName, contactPhone, verificationSummary)` 由 Java 服务端确定性生成（含运单号与最新可核验交接事实摘要），绝不交由大模型生成。
   - `AiSupportInternalFacadeController` 暴露 4 个内部只读 `GET` 接口：
     - `GET /api/v1/internal/ai-support/parcels/{parcelId}/facts`
     - `GET /api/v1/internal/ai-support/parcels/{parcelId}/timeline`
     - `GET /api/v1/internal/ai-support/parcels/{parcelId}/eta`
     - `GET /api/v1/internal/ai-support/parcels/{parcelId}/pickup`
     每次请求均先常量时间校验 `X-Internal-Service-Token`（缺失或错误返回 `401 UNAUTHORIZED`），再校验 `X-Parcel-Scope-Token`（过期/篡改/`parcelId` 与路径不一致或查无该件，统一返回与 `RecipientTrackingController` 完全同构的 `404 RESOURCE_NOT_FOUND`，`X-Request-Id` 仅放响应头）。
3. **跨语言网关、隔离线程池与 Sentinel 5s 超时熔断降级（`AiSupportGateway` + `RecipientAiSupportController`）**：
   - `AiSupportGateway` 通过 Java 21 `java.net.http.HttpClient` 在 Stage 7 已注册的 `@Qualifier("crossLanguageExecutor") Executor` 上调用 `{baseUrl}/api/v1/agent/support/query`（携带 `X-Internal-Service-Token`、`X-Parcel-Scope-Token`、`X-Trace-Id`），使用 `CompletableFuture.orTimeout(timeoutMs, MILLISECONDS)` 强制 `5s` 超时控制，并用 Sentinel `SphU.entry("ai:support")` + `Tracer.traceEntry` 仅对下游超时/IO/5xx/拒绝计数熔断。
   - 任何超时、连接失败、下游 5xx、线程池拒绝或 Sentinel 限流/熔断均**平滑降级**返回 `HTTP 200` 结构化 `SupportReply`（`degraded=true`、`fallbackReason`、确定性状态摘要、脱敏 `facts` 及服务端生成的 `manualSupport`），绝不返回 500；同时将通过/拦截/降级计数同步到 `SentinelConfig`。
   - `RecipientAiSupportController` 提供收件人入口：
     - `POST /api/v1/me/parcels/{parcelId}/support-messages`（请求 `{ "question": "..." }`，非空且 `<= 500` 字，非法返回 `400 INVALID_REQUEST`）
     - `POST /api/v1/me/parcels/{parcelId}/support-messages/stream`（`text/event-stream` via `SseEmitter`，设 `request.setAttribute("recipientAiSupportStreamAdmitted", Boolean.TRUE)`，依次推送 `meta`、`delta`、`done` 事件；若下游不可用同样通过 SSE 推送降级答复与 `manualSupport` 并正常完成）。
     - 若包裹不存在或非本人所有，必须直接返回与 `RecipientTrackingController` 完全同构的 `404 RESOURCE_NOT_FOUND` Problem JSON 响应体（不含 `requestId` 字段）。
4. **最小化现有文件调整**：
   - `EmployeeSecurity.java`：放行 `POST /api/v1/me/parcels/*/support-messages` 与 `/support-messages/stream` 给 `RECIPIENT` 权限；放行 `ASYNC` 分发当 `recipientAiSupportStreamAdmitted == Boolean.TRUE`；放行 `GET /api/v1/internal/ai-support/**`（由 Controller 严格校验内部令牌与作用域令牌）。
   - `SentinelConfig.java`：将 `SentinelConfig` 设为 `public`，在 `rules()` 中注册 `"ai:support"` 资源，并新增 `public` 计数更新方法供 `AiSupportGateway` 统计 `passed`/`blocked`/`degraded`。
   - `application.yaml`：补充 `delivery.ai-support.*` 与 `delivery.sentinel.ai-support.*` 默认配置。

### 负边界与禁止改动清单
- 严禁新增 Flyway 迁移（保持 V27 基线）。
- 严禁新增 Maven 依赖（复用 Java 21 `HttpClient`、`sentinel-core` 与已有 `crossLanguageExecutor`）。
- 严禁修改 `RecipientTrackingController` 原有 `GET /api/v1/me/parcels` 与 404 同构体或 `X-Request-Id` 行为。
- 严禁修改 `delivery/` 之外的任何目录（不得改动 `web/`、`ai-agent-service/`、`docs/`）。

## 验收场景

- [x] 正常回环工具调用：内嵌 `com.sun.net.httpserver.HttpServer` 模拟 Python 服务收到 `parcelId`、`scopeToken` 与 `X-Trace-Id`，反调 Java `GET /api/v1/internal/ai-support/parcels/{parcelId}/facts` 成功拿回脱敏事实并返回 `degraded=false` 回答及 `manualSupport`。
- [x] 越权与防枚举隔离：收件人 A 请求收件人 B 的 `parcelId` 或不存在的 `parcelId`，返回与 `GET /api/v1/me/parcels/{id}` 完全同构的 `404 RESOURCE_NOT_FOUND`；内部 Facade 遇到错误 `X-Internal-Service-Token` 返回 `401`，遇到跨运单/篡改/过期 `X-Parcel-Scope-Token` 返回 `404`。
- [x] PII 脱敏核验：内部 Facade 四个端点 JSON 响应中绝不出现收件人详细门牌地址、收件人手机号或取件码凭证。
- [x] 5s 超时与 Sentinel 熔断平滑降级：模拟延迟超过 `timeoutMs`（单测可覆盖为短超时加速验证）或连续 5xx 触发 `ai:support` 熔断时，收件人入口仍返回 `HTTP 200` 且 `degraded=true`、含可核验状态摘要与 `manualSupport`，且 `/api/v1/staff/governance/metrics` 可见 `ai:support` 计数。
- [x] SSE 流式验证：`POST /api/v1/me/parcels/{parcelId}/support-messages/stream` 返回 `text/event-stream`，包含 `meta`/`delta`/`done` 事件且不被 Spring Security `ASYNC` 拦截。
- [x] 本地命令（开发必须实跑）：在 worktree `delivery/` 下加载 `scripts/use-local-tools.ps1` 后执行定向测试 `./mvnw.cmd -B -ntp -Duser.timezone=Asia/Shanghai -Dtest=RecipientAiSupportIT,GovernanceTests test` 与 `./mvnw.cmd -B -ntp -DskipTests package`，全部通过。

## 验收记录

- **Source Branch / Source Commit** `codex/s8-01-java-ai-support` / `530ae90ddec7581012ccf798ea2688086456bad9`。
- **Changed Files**
  - `delivery/src/main/java/org/example/delivery/tracking/` 下新增 `AiSupportProperties.java`、`ParcelScopeTokenService.java`、`AiSupportFacadeService.java`、`AiSupportInternalFacadeController.java`、`AiSupportGateway.java`、`RecipientAiSupportController.java`。
  - `delivery/src/main/java/org/example/delivery/` 下更新 `DeliveryApplication.java`、`identity/EmployeeSecurity.java`、`governance/SentinelConfig.java`，更新 `delivery/src/main/resources/application.yaml`。
  - `delivery/src/test/java/org/example/delivery/` 下新增 `RecipientAiSupportIT.java`，更新 `GovernanceTests.java` 的治理资源数量断言。本票在独立交接提交更新。
- **Tests / Test Results** 2026-12-07 北京时间，在工作树 `delivery/` 下 dot-source `. ..\scripts\use-local-tools.ps1`。脚本在该工作树未找到 JDK 21，实际使用 `delivery/target/s8-toolchain/` 内的 Corretto 21。
  - `./mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=RecipientAiSupportIT,GovernanceTests' test` 退出码 0。真实 `mysql:8.4.13` Testcontainers 跑过 11 项，客服 8 项、治理 3 项，失败、错误、跳过均为 0。日志 `delivery/target/s8-targeted.log`。
  - `./mvnw.cmd -B -ntp '-DskipTests' package` 退出码 0，生成 `delivery/target/delivery-0.0.1-SNAPSHOT.jar`，跳过测试。日志 `delivery/target/s8-package.log`。
  - 红测 `./mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=RecipientAiSupportIT' test` 退出码 1，1 项如预期在新入口接通前收到 403。日志 `delivery/target/s8-red.log`。随后首轮定向运行退出码 1，9 项中数字型 `question` 的错误处理失败，修复后按上面的 11 项回归结果验收。日志 `delivery/target/s8-targeted-attempt.log`。最初一次未给含点参数加单引号，PowerShell 拆分参数导致 Maven 退出码 1，未执行测试。
  - 开发者自检 `git diff --cached --check` 通过。提交范围使用 `git diff --name-status b1818ea HEAD` 核对，原查件 Controller、POM 和迁移未改。
- **Unverified Items / Blockers** 待独立审查，以及 S8-02 真实 Python 进程、真实大模型、反向代理后的 SSE、有效在途 ETA 窗口和合批全量 `verify`。无开发阻塞。

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：基于 `b1818ea` 交付 Stage 8 Java 侧逐票鉴权、脱敏 Facade、隔离线程池与 Sentinel 超时熔断，以及 SSE 入口。
- **本轮约束**：严守 `delivery/` 单目录边界，零新依赖、零新迁移、零 PII 泄漏、保持 404 同构体。
- **下一步**：提交分支后交独立只读审查，并与 S8-02 合批跑单容器全量 `verify` 及真实跨进程联调。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：按票使用 Java 21 `HttpClient`。Sentinel 使用 `SphU.asyncEntry`，使异步响应、超时或拒绝可以在完成线程上记录并退出同一次调用。Java 统一调用 Python `/query`，SSE 先发送 `meta`，再发送完整答复的 `delta` 和 `done`。现有表无配送员业务号码，派送中提供脱敏姓名及所属网点业务电话。默认作用域占位值触发进程内随机签名密钥，跨 Java 实例回环需配置相同的 `AI_SUPPORT_SCOPE_SECRET`，Java 与 Python 需共享 `INTERNAL_SERVICE_TOKEN`。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：
