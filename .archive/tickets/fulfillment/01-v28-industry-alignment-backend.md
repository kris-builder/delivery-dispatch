# S9-01 V28 数据库结构升级与 7 项业界对齐后端契约

**所属 Spec** `docs/ui-v2-backend-gaps.md` + `docs/specs/tracking/0001-recipient-parcel-tracking.md` + `docs/specs/pickup-station/0001-transfer-and-receiving.md`

**状态** `merged`（PR #36 · Merge Commit `0e2acce`）

**前置依赖 / Worktree** 主线前置 `e82f874`，实际开发基线 `42533a8`。工作树 `.worktrees/s9-01-v28-backend`，分支 `codex/s9-01-v28-backend`。

## 必读范围（精准指针）

- **缺口清单**：`docs/ui-v2-backend-gaps.md`
- **全局约束**：`AGENTS.md`、`tickets/STATE.md`
- **受影响后端源码**：
  - `delivery/src/main/java/org/example/delivery/fulfillment/InboundController.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/WaybillLookup.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/InboundBatches.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/StationPickups.java`
  - `delivery/src/main/java/org/example/delivery/pickupstation/StationPickupController.java`
  - `delivery/src/main/java/org/example/delivery/tracking/RecipientParcels.java`
  - `delivery/src/main/java/org/example/delivery/tracking/RecipientTrackingController.java`
  - `delivery/src/main/java/org/example/delivery/tracking/AiSupportFacadeService.java`
  - `delivery/src/main/java/org/example/delivery/eta/RouteEstimates.java`
  - `delivery/src/main/java/org/example/delivery/eta/RouteEstimateController.java`
  - `delivery/src/main/java/org/example/delivery/demo/DemoShowcaseData.java`
  - `delivery/src/main/resources/application-demo-showcase.yaml`

## 业务结果

仅改动 `delivery/`，通过规范的 Flyway `V28` 迁移与向后兼容的接口升级，一次性补齐 `docs/ui-v2-backend-gaps.md` 中的 7 项后端能力（同时保持既有 196 项测试与 Stage 8 AI PII 零泄漏红线 100% 通过）：

1. **Flyway `V28__industry_alignment_recipient_pickup_code_and_preferences.sql`**：
   - `parcel` 新增：`recipient_name VARCHAR(64) NULL`、`preference_time_window VARCHAR(64) NULL`、`preference_leave_at_door BOOLEAN NOT NULL DEFAULT FALSE`、`preference_contact_mode VARCHAR(32) NULL`（附 `CHECK (preference_contact_mode IS NULL OR preference_contact_mode IN ('CALL_BEFORE','SMS_ONLY','DO_NOT_CALL'))`）。
   - `inbound_expected` 新增：`recipient_name VARCHAR(64) NULL`。
   - `delivery_result` 新增：`pickup_code VARCHAR(16) NULL`、`proof_url VARCHAR(255) NULL`，并建索引 `ix_delivery_result_pickup_code (actual_point_id, pickup_code)`。
   - 保持 MySQL 8.4 InnoDB + `utf8mb4` 规范，严禁破坏性改表或删列。
2. **#1 员工侧运单全量搜索与分页 + #6 批量/内嵌 ETA**：
   - `GET /api/v1/staff/parcels`（`InboundController` + `WaybillLookup`）：
     - 向后兼容：当传入非空 `waybillNo` 且未传列表筛选参数（`status`/`area`/`q`/`page`/`pageSize`）时，仍直接返回 `WaybillLookup.Result`。
     - 当未传 `waybillNo` 或传了任一列表参数时，返回 `WaybillLookup.Page(items, page, pageSize, total)`（默认 `page=1`, `pageSize=20`, 最大 `100`），严格限定 `p.network_id = employee.unitId()`，支持 `status`（兼容入站态 `EXPECTED`/`PENDING_AREA`/`RECEIVED`/`QUARANTINED`/`RETURNED_UPSTREAM` 与履约工作台桶 `IN_STATION`/`OUT_FOR_DELIVERY`/`AWAITING_PICKUP`/`AT_PICKUP_STATION`/`DELIVERED`/`PENDING_STATION_RETURN`/`EXCEPTION`）、`area`（匹配 `address_area_id` 或 `address_area_name`）、`q`（匹配 `waybill_no`、`recipient_name`、`recipient_phone` 尾号、`address`/`street`/`community`），按最近活动与 `id DESC` 排序。
     - `WaybillLookup.Result` 内嵌 `estimate`（`RouteEstimates.EstimateView`，仅在 `OUT_FOR_DELIVERY` 时非空，可通过 `RouteEstimates.batchEstimates` 避免 N+1），并在 `RouteEstimateController` 新增 `POST /api/v1/staff/route-estimates:batch`（请求 `{ "parcelIds": ["1", ...] }`，最多 100 票，按原 `staffEstimate` 同等权限返回 `{ "items": { "<parcelId>": StaffEstimate } }`）。
3. **#2 运单主体补齐收件人信息（脱敏输出）**：
   - `InboundBatches` 导入应到清单时支持可选 `recipientName` 并写入 `inbound_expected.recipient_name` 与 `parcel.recipient_name`（重放或补录不丢字段）。
   - `WaybillLookup.Result` 与 `RecipientParcels.Detail` 均追加 `recipientName`、`maskedPhone`（将 `+8610000000101` 或 `10000000101` 统一脱敏为 `100****0101`）与 `address`（优先 `parcel.address`，缺省拼接 `street` + `community`）。
4. **#3 履约时间线补齐操作人与签收凭证**：
   - `WaybillLookup.Event` 与 `RecipientParcels.Event` 追加 `actorName`（关联 `employee_account` + `worker_profile` / `org_unit` 查操作人并脱敏为如“徐\*\*”“陈\*\*”，无操作人时 `null`）与 `actorRole`（`employee_account.role_code`）。
   - `WaybillLookup.find` / 列表读本运单的公开核心履约事件时（注意：`parcel_event.actor_unit_id` 可能是本网点下属驿站单位 ID，不应因驿站操作把 `STATION_PICKUP_READY` 等本单事件过滤掉；同时保持现有内部事件过滤及现有单测通过）。
   - `RouteEstimates.ActualDelivery` 追加 `proofUrl`（读取 `delivery_result.proof_url`；注意检查现有代码中构造 `ActualDelivery` 的调用点同步编译通过）。
5. **#4 驿站取件码体系（签发 + 收件人查询 + 核销校验）**：
   - `StationPickups` 在 `Action.SHELVE` 备货落库 `delivery_result (kind='STATION_PICKUP_READY')` 时自动签发当前站点唯一 6 位短取件码（`000000`–`999999` 中避开该点位未领取占用码），写入 `delivery_result.pickup_code`，并在 `StationPickups.Result` 与 `InventoryItem` 返回 `pickupCode`。
   - `StationPickupController.pickup`（`POST /api/v1/staff/pickup-stations/{stationId}/pickup-confirmations`）兼容原 `{ waybillNo }`，同时扩展 `Pickup(JsonNode waybillNo, String pickupCode)`：传入 `pickupCode` 时校验与当前有效 `STATION_PICKUP_READY` 记录的 `pickup_code` 一致（不一致返回 `409 PICKUP_CODE_MISMATCH`）；若仅传 `pickupCode` 未传 `waybillNo`，亦可在当前站点唯一命中对应待取包裹并完成核销。
   - `RecipientTrackingController` 新增 `GET /api/v1/me/parcels/{parcelId}/pickup-code`（复核 `RecipientPrincipal` 归属；不存在或越权返回同构 `404 RESOURCE_NOT_FOUND`；非备好待取状态返回 `409 PICKUP_CODE_UNAVAILABLE`；就绪时返回 `{ parcelId, waybillNo, pickupCode, stationName, stationAddress, readyAt }`）。
   - **安全红线**：`AiSupportFacadeService` 绝不得向 AI Facade DTO 暴露 `pickup_code`、收件人原始手机号或完整门牌地址。
6. **#5 扩展结构化收件偏好**：
   - `RecipientTrackingController` 的 `PUT /api/v1/recipient/preferences` 扩展为 `{ parcelId, homeOnly, timeWindow?, leaveAtDoor?, contactPreference? }`（兼容旧请求体 `{ parcelId, homeOnly }`）；校验 `timeWindow`（最长 64 字）、`contactPreference`（为空或 `CALL_BEFORE`/`SMS_ONLY`/`DO_NOT_CALL`，否则 400 `INVALID_REQUEST`），并在 `RecipientParcels.Detail` 返回 `preferenceTimeWindow`、`preferenceLeaveAtDoor`、`preferenceContactMode`。
7. **#7 演示会话 TTL 延长（保持员工/收件人严格隔离）**：
   - `application-demo-showcase.yaml` 配置 `delivery.employee.session-timeout: 2h` 与 `delivery.recipient.session-timeout: 2h`（**严禁破坏员工与收件人会话互斥规则**）。
   - `DemoShowcaseData.java` 在启动时对演示账号的现有演示包裹做幂等补齐：若 `recipient_name` 为空则按 `+8610000000101`→`张先生`、`+8610000000102`→`李女士` 回填；若已存在 `STATION_PICKUP_READY` 记录缺少 `pickup_code` 则补发 6 位短码；若已存在 `DELIVERED_TO_RECIPIENT` 记录缺少 `proof_url` 则补齐合成凭证标识 `/demo-proof/signoff-sample`。

### 负边界与禁止改动清单
- 严禁修改 `web/`、`ai-agent-service/` 或 `docs/`。
- 严禁以 `*IT.java` 命名新测试类（必须用 `*Tests.java`，否则 Surefire 与 CI 跳过）。
- 严禁破坏 `RecipientTrackingController` / `RecipientAiSupportController` 同构 `404 RESOURCE_NOT_FOUND` 与 `AiSupportFacadeService` 的 PII 零泄漏红线。
- 严禁破坏既有锁序、北京时间 `+08:00` 与 `waybill_no` 的 `utf8mb4_0900_bin`。

## 验收场景

- [x] `V28IndustryAlignmentMigrationTests.java` 在真实 MySQL 8.4.13 Testcontainers 验证空库与 V27 升级至 V28，断言 `version = '28' AND success = 1`。
- [x] `IndustryAlignmentTests.java` 在真实 MySQL 8.4.13 Testcontainers 验证：
  1. `GET /api/v1/staff/parcels` 精确单票兼容 + 分页/状态/片区/关键字检索 + 内嵌 ETA；
  2. `POST /api/v1/staff/route-estimates:batch` 批量估时与跨网点权限拦截；
  3. `WaybillLookup.Result` 与 `RecipientParcels.Detail` 返回 `recipientName`/`maskedPhone`/`address` 及时间线 `actorName`/`actorRole`、`ActualDelivery.proofUrl`；
  4. 驿站备货签发 `pickupCode` → 收件人 `GET /me/parcels/{id}/pickup-code` 读取（越权同构 404）→ 错码 409 拦截与正码核销（及仅凭 `pickupCode` 核销）；
  5. `PUT /api/v1/recipient/preferences` 读写 `homeOnly`/`timeWindow`/`leaveAtDoor`/`contactPreference`；
  6. Stage 8 `RecipientAiSupportTests` 回归全通过（AI Facade 绝不泄漏 `pickupCode`/门牌/手机号）。
- [x] 本地命令（开发必须实跑）：在 worktree `delivery/` 下加载 `. ..\scripts\use-local-tools.ps1`，运行 `./mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=V28IndustryAlignmentMigrationTests,IndustryAlignmentTests,RecipientAiSupportTests,InboundBatchTests,StationPickupClosureHttpTests' test` 与 `./mvnw.cmd -B -ntp '-DskipTests' package`，全部退出码 0。

## 验收记录

- **Source Branch / Source Commit** `codex/s9-01-v28-backend` / `751067326f4c1cd91e1dc394c63c3385cb7348ae`。本票验收记录单独提交。
- **Changed Files**
  - `delivery/src/main/java/org/example/delivery/demo/` · `DemoShowcaseData.java`
  - `delivery/src/main/java/org/example/delivery/eta/` · `RouteEstimateController.java`、`RouteEstimates.java`、`TripEta.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/` · `InboundBatches.java`、`InboundController.java`、`InboundReceipts.java`、`ParcelReadFields.java`、`StationPickupCodes.java`、`StationPickups.java`、`WaybillLookup.java`
  - `delivery/src/main/java/org/example/delivery/pickupstation/` · `StationPickupController.java`
  - `delivery/src/main/java/org/example/delivery/tracking/` · `RecipientParcels.java`、`RecipientTrackingController.java`
  - `delivery/src/main/resources/` · `application-demo-showcase.yaml`、`db/migration/V28__industry_alignment_recipient_pickup_code_and_preferences.sql`
  - `delivery/src/test/java/org/example/delivery/` · `IndustryAlignmentTests.java`、`RecipientAiSupportTests.java`、`RecipientAuthTests.java`、`TripPresenceHttpTests.java`、`V28IndustryAlignmentMigrationTests.java`
  - `tickets/active/fulfillment/01-v28-industry-alignment-backend.md`
- **Tests / Test Results** 在工作树的 `delivery/` 执行，先加载 `. ..\scripts\use-local-tools.ps1`。脚本保留系统 Java 17，验证使用工作树 `delivery/target/s9-validation/` 内解压的 Corretto 21.0.13.1。
  - `./mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=V28IndustryAlignmentMigrationTests,IndustryAlignmentTests,RecipientAiSupportTests,InboundBatchTests,StationPickupClosureHttpTests' test` 退出码 0。MySQL 8.4.13 Testcontainers 上通过 21 项，失败、错误和跳过均为 0。迁移 2 项、行业接口 4 项、AI 客服 8 项、入站清单 6 项、驿站保管闭环 1 项。日志 `delivery/target/s9-validation/final-source.log`。
  - `./mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dtest=RecipientAuthTests,InboundReceiptTests,TripPresenceHttpTests' test` 退出码 0。收件人认证 11 项、入站收货 20 项、趟次位置与 Redis 缓存 5 项全部通过，失败、错误和跳过均为 0。日志 `delivery/target/s9-validation/compatibility-verified.log`。
  - `./mvnw.cmd -B -ntp '-DskipTests' package` 退出码 0，47 个测试源文件编译验证通过并生成可执行 JAR。日志 `delivery/target/s9-validation/package-final.log`。
  - 开发自检通过 `git diff --cached --check`，核实工作树、分支和暂存路径。缺少 V28 时迁移红测的两条用例按预期找不到成功迁移记录，见 `delivery/target/s9-validation/migration-red.log`。首轮 Stage 8 熔断时序断言曾失败，指定组合后续复跑通过。带 `waybillNo` 的分页组合红测暴露 SQL 拼接缺少换行，修复后同一 HTTP 断言通过。补充回归将旧本人地址断言更新为本人详情显示地址、时间线保持脱敏，并覆盖 V27 的 Redis 跟踪投影在 V28 下重新填充。
- **Unverified Items / Blockers** 开发无阻塞。独立 Review、合批全量 `verify`、S9-02 浏览器 E2E，以及真实凭证资源和扫码硬件待集成验收。

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：基于 `42533a8` 落地 V28 数据库结构升级与 7 项后端接口。
- **本轮约束**：严守 `delivery/` 单目录边界，测试类必须 `*Tests.java`，守住员工/收件人会话互斥与 AI PII 脱敏红线。
- **下一步**：提交分支后交独立只读审查，并与 S9-02 前端接线合批跑全量验证与真实浏览器端到端验收。

## 偏差登记与知识晋升（Deviations & Promotion）

- **实现细节** 员工批量 ETA 整批校验逐票权限，混入无权访问的运单返回与单票相同的 404。列表与批量 ETA 从 MySQL 批量读取已持久化估时，原单票估时仍支持现有道路增强。
- **实现细节** 取件码以驿站为命名空间。备货在既有包裹、授权和约定锁之后取得驿站行锁，提交前避开同站当前待取凭证。演示补码复用同一分配机制。V28 前已经备货的非演示件可继续凭运单号核销。
- **实现细节** 物理入站优先使用实收批次的姓名，批次姓名空缺时保留已补录姓名。收件偏好省略字段时保留已存值，显式 `null` 可清空时间窗和联络偏好。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则** 暂无。
