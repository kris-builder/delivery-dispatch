# 04 投递结果登记与网点返站收回

**所属 Spec** `courier/0001`（链接：`../../../docs/specs/courier/0001-trip-delivery-workbench.md`）

**状态** `merged`（PR #21 · Merge Commit `9d3ee7d`）

**前置依赖 / Worktree** 前置已合入 PR #18（Courier 0001 候领、领件、装车回库、关趟）；基线 `a16e147`；分支 `codex/courier-04-delivery-results`；工作树由 T3 `--worktree` 自动创建（`C:/Users/L/.t3/worktrees/delivery-dispatch/...`），以 `git rev-parse --show-toplevel` 实际输出为准；独占 Flyway `V16`（如需第二个迁移文件用 `V16_1`）；独立端口与库：`DELIVERY_API_PORT=8081`、Vite `npm run dev -- --port 5174`、`MYSQL_HOST_PORT=3309`、`MYSQL_DATABASE=delivery_courier04`、`docker compose -p dd-courier04`（`.env` 仅本地保留，不提交）。

## 必读范围（精准指针）

- **Spec**：`docs/specs/courier/0001-trip-delivery-workbench.md` L24-36（实现决定，重点 L31、L33、L35）、L41-55（测试决定，重点 L45、L48、L49、L55）
- **模块与工程规范**：
  - `docs/MODULES.md` L140-168（趟次与包裹交接、联系不上收件人的异常件）
  - `docs/ENGINEERING.md` L21-41（通用契约/幂等/时间）、L61-64（配送接口，含 `POST /staff/parcels/{parcelId}/delivery-attempts|delivery-results|station-returns`）、L111-126（岗位与资源授权）、L129-156（错误返回）、L188（失败与返站必验场景）、L193-201（开发验证与自检）、L240-243（日志重定向）
- **数据库 / 架构**：
  - `docs/DATABASE.md` L138-164（`delivery_trip`、`trip_parcel`、`parcel_event`、`custody_handover`、`delivery_attempt`）、L185 起（落库与验收要点）
  - `docs/ARCHITECTURE.md` L61-82（履约写入与重试、计划发布与交接一致性）
- **现有代码入口**：`delivery/src/main/java/org/example/delivery/courier/CourierController.java`、`delivery/src/main/java/org/example/delivery/fulfillment/CourierPickups.java`、`delivery/src/test/java/org/example/delivery/CourierTripClosureHttpTests.java`、`delivery/src/test/java/org/example/delivery/CourierLoadReturnHttpTests.java`、`web/src/CourierWorkbenchPanel.vue`
- **兜底提示**：若文档行号因小改偏移，用 `rg` 搜章节标题定位。

## 业务结果

- **操作者与动作**：
  1. **网点配送员**：只能对**本人在当前 `OPEN` 趟次中实际持有**的上门件登记投递结果：
     - **投递成功（交给本人）**：记录实际收件时间，结清该件的 `trip_parcel`，保管人转为收件人。
     - **投递失败**：记录失败原因和尝试时间，同一 `Idempotency-Key` / 尝试只记一次；包裹进入「待返站」，**保管人仍保持为配送员**，原 `trip_parcel` 不结清。此路径必须与装车回库（`LOAD_RETURNED`，恢复未出库）严格区分，不得混用状态或接口路径。
  2. **网点操作员**：扫码实际收回失败待返站件：校验包裹属于本网点且处于「待返站」状态，追加 `custody_handover` 将保管人从配送员转回网点，并结清原 `trip_parcel`，使原趟可结清关趟。
- **跨轨事件契约（固定枚举）**：新增 `parcel_event.event_type` 固定为 `DELIVERED_TO_RECIPIENT`、`DELIVERY_FAILED`、`STATION_RETURN_RECEIVED`（Track B 收件人时间线按这三个事件码展示）。
- **幂等与时间**：超时重试复用原 `Idempotency-Key` 返回已提交结果；所有业务时间统一北京时间（`Asia/Shanghai` / `+08:00`）。
- **本票范围之外**：外部自取点/快递柜交付、两次未妥投后改投、破损/当面验收、途中转交、停靠顺序与 ETA。
- **共享文件边界**：仅修改 `delivery/src/main/java/org/example/delivery/courier/`、`delivery/src/main/java/org/example/delivery/fulfillment/`、`web/src/CourierWorkbenchPanel.vue`；前端新建 `web/src/courierDeliveryApi.ts`、`web/src/StationReturnPanel.vue`；`web/src/App.vue` 仅允许增加不超过 5 行的挂载代码。**严禁修改** `EmployeeSecurity.java`（`/api/v1/staff/**` 已受保护）、`web/vite.config.ts`、`web/src/api.ts`、`web/*.html` 及 `identity/` 包。

## 验收场景

- [x] 本人持有件登记投递成功：配送员提交成功结果，返回 HTTP `200`，`trip_parcel` 结清，`parcel_event`（`DELIVERED_TO_RECIPIENT`）与 `custody_handover`（转收件人）各落库 1 笔。
- [x] 登记失败待返站并阻止关趟：配送员登记投递失败后包裹处于待返站且保管人仍为配送员；此时尝试关趟返回拒绝并列出该未结清运单。
- [x] 同键幂等重试：同一 `Idempotency-Key` 重试失败/成功登记只记录一次，尝试次数与交接记录不重复增加。
- [x] 越权隔离：同网点同事或外网点账号尝试为他人持有件登记结果，返回权限/归属拒绝，原有保管、趟次与尝试状态保持不变。
- [x] 路径隔离：对已登记失败待返站的包裹执行装车回库被拒绝；对普通在途件执行网点返站收回被拒绝。
- [x] 网点扫码收回与关趟：网点操作员扫码收回待返站包裹后，保管人转为网点，`parcel_event`（`STATION_RETURN_RECEIVED`）与 `custody_handover` 落库，原趟可成功关趟；重复收回只产生 1 笔交接。
- [x] 并发写入安全：网点返站收回与配送员重复登记结果并发执行（真实 MySQL Testcontainers 分别验证两种先提交顺序），仅符合当前状态的结果提交成功。
- [x] 迁移兼容：Flyway `V16` 在空库及已有 `V15` 数据的库上均可正常执行并通过校验。
- [x] 工作台前端验证：失败待返站件在工作台「待返站」分组可见，且扫码输入框在操作后保持就绪。

## 验收记录

- **Source Branch / Source Commit**：`codex/courier-04-delivery-results` / `49438c4412c92ec54ea95d60bf80e1c0271d868a`。
- **Changed Files**：配送入口 `CourierController.java`、履约 `CourierDelivery.java` 和 `CourierPickups.java`、迁移 `V16__record_delivery_attempts_and_results.sql`、前端 `CourierWorkbenchPanel.vue`、`StationReturnPanel.vue`、`courierDeliveryApi.ts`、`App.vue`，以及既有 HTTP、迁移和前端测试各一处。
- **Tests / Test Results**：
  - Maven 定向红绿验证均用真实 MySQL 8.4.13。基线 HTTP 用例退出码 1，投递入口尚未接通并返回 403。实现后同一用例退出码 0，1 项通过。日志 `logs/courier04-red.log`、`logs/courier04-green.log`。
  - `.\mvnw.cmd -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=1 verify` 退出码 0，114 项通过并完成后端打包。覆盖空库和 V15 有数据升级至 V16、两种并发提交顺序及回执写入故障回滚。共享 Docker 环境第一次验证出现 InnoDB 原生 AIO 资源不足，停止后用基于 MySQL 8.4.13、设置 `innodb_use_native_aio=OFF` 的本地测试镜像复跑。测试使用 JDK 25.0.3，编译目标为 Java 21。日志 `logs/courier04-maven-verify.log`、`logs/courier04-maven-verify-aio-off.log`。
  - `node --test tests/*.test.*` 退出码 0，18 项通过。`npm run build` 退出码 0，Vue 类型检查及两个 Vite 入口构建通过。日志 `logs/courier04-web-tests.log`、`logs/courier04-web-build.log`。
  - Edge 浏览器经 Vite 5174、Java 8081 和独立 MySQL 实例 `dd-courier04` 联调，退出码 0。用合成在途件 `00041601`、`00041602` 验证签收、失败响应丢失后原键重试、待返站分组、阻止关趟、网点扫码输入清空并恢复焦点、刷新显示已收回后关趟。落库复核成功件保管人为收件人、失败件为网点，后者只有 1 次失败尝试和 1 笔返站交接。日志 `logs/courier04-browser.log`、`logs/courier04-browser-db.log`。
  - **开发自检**：核对 HTTP 权限入口、包裹 → 配送员 → 趟次 → 趟内明细的加锁顺序、重放前的网点/配送员归属及三条状态路径。确认 `App.vue` 共增加 3 行，暂存范围符合原票且 `git diff --cached --check` 通过。
- **Unverified Items / Blockers**：独立审查、批次集成、真实扫码枪及用户验收待协调者；浏览器用键盘回车模拟扫码枪输入。

## Review 发现

- **审查者与基线**：`antigravity` / `gemini-4-neon`（Thread `mcp:ea0e823c-366e-4363-8d8c-205c0ba544ac`），审查范围 `67bacde..71aad9e`（实现 `49438c4`）。
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
  - `F-1` | **Medium（必修）** | `delivery/src/test/java/org/example/delivery/CourierTripClosureHttpTests.java:195-267` | 当前 `stationReturnAndResultReplayCommitInBothOrders` 并发重放已提交的 `failureKey`，命中 `operation_receipt` 缓存后未触碰 `parcel FOR UPDATE` 行锁，未真实验证 AC-7 并发竞争写入。要求：补充真实 MySQL Testcontainers 新 `Idempotency-Key` 并发用例，覆盖两种先提交顺序：① `PENDING_STATION_RETURN` 包裹上并发操作员 `station-returns` 与配送员新键 `delivery-results`（或新键 `delivery-attempts`）；② `OUT_FOR_DELIVERY` 包裹上并发新键 `delivery-results` 与 `delivery-attempts`（或双新键 `station-returns`），断言恰好 1 笔 `200`、另 1 笔 `409`/`404`，且 `custody_handover` / `delivery_attempt` / `delivery_result` 记录无重复。
  - `F-2` | **Low（顺带收敛）** | `delivery/src/test/java/org/example/delivery/CourierTripClosureHttpTests.java:104-192` | 补齐跨角色 `403`（操作员/调度调投递接口、配送员/调度调返站接口）、`delivery_result` 表字段落库断言（`kind`、`destination_snapshot`、`completed_at`）、非法 `reasonCode` / 缺失 `Idempotency-Key` 返回 `400` 及 `ACCESS_BLOCKED` 原因码覆盖。
  - `F-3` | **Low（顺带收敛）** | `web/src/StationReturnPanel.vue:13`、`web/src/CourierWorkbenchPanel.vue:232-235`、`web/tests/courierWorkbench.test.mjs` | `StationReturnPanel` 去掉 `onMounted` 初始抢焦（仅在提交扫码后保持焦点）；`CourierWorkbenchPanel` 遇 `409` 时静默刷新当前趟次并收起 `failureDraft`；在 `web/tests/courierWorkbench.test.mjs` 补充新增投递结果/失败待返站/返站收回组件的单测用例。
- **本轮返修测试范围（分层纪律）**：仅运行受影响的定向后端测试（`CourierTripClosureHttpTests`，真 MySQL 8.4.13）、`node --test tests/*.test.*` 与 `npm run build`，所有日志重定向至 `logs/`，**不重跑全链路浏览器 E2E**。严禁触碰禁改文件（`EmployeeSecurity.java`、`vite.config.ts`、`api.ts`、`identity/`）且 `App.vue` 保持现有 3 行不变。
- **复审结论**：PASS（antigravity / gemini-4-neon，Thread mcp:9700a273-87f7-40c3-bdb9-4c9974795980，复审范围 dc33dbe..8598084；F-1/F-2/F-3 均已验证闭环，0 回归）

## 交接摘要 (UTF-8)

- **目标与基线**：以票头基线 `a16e147` 开发，工作树起点 `67bacde` 包含波次派发记录。网点实际收回前保管人为配送员，返站转交后原趟次明细结清。提供 Track B 所需的 `DELIVERED_TO_RECIPIENT`、`DELIVERY_FAILED`、`STATION_RETURN_RECEIVED` 三种已提交事件。
- **入口与契约**：投递成功走无请求体的 `POST /staff/parcels/{parcelId}/delivery-results`。失败走 `delivery-attempts`，请求为 `{reasonCode}`，支持 `RECIPIENT_UNREACHABLE` 与 `ACCESS_BLOCKED` 两种实际到场失败原因。网点可按包裹 ID 调 `station-returns`，或从工作台以 `{waybillNo}` 调 `POST /staff/station-returns`，两个入口使用相同的返站回执。三项操作成功均返回 HTTP 200，业务时间取服务器记录操作时的北京时间，响应以 `+08:00` 回显。
- **交付状态**：源码提交仅在本地。请主协调者安排独立审查并与 Track B 集成验收。

## 集中返修验证

- **Source Branch / 返修基线**：`codex/courier-04-delivery-results-fix` / `dc33dbe3136d0b4090ec6f55078fe5c0cd8437d2`。返修与本记录同提交。
- **F-1**：保留原键并发重放回归，另用不同新键发起真实 HTTP 写入。MySQL 测试事务暂持配送员行锁，确认首请求已锁住包裹并等待配送员行、次请求正等待同一包裹行后释放。覆盖待返站件「返站先提交」以及在途件「签收先提交」「失败登记先提交」。每组断言一笔 `200`、另一笔 `404` 或 `409`，并核对交接、失败尝试和投递结果的准确笔数。
- **F-2**：补齐跨岗位 `403`、非法原因和无幂等键 `400`，校验 `ACCESS_BLOCKED` 及投递结果类型、地址快照、北京时间完成时间落库。
- **F-3**：返站面板仅在提交扫码后恢复焦点。投递登记遇 `409` 时收起失败表单，刷新当前趟次并保留冲突提示。组件单测覆盖签收、失败待返站、冲突刷新、返站超时原键重试及焦点恢复。
- **Tests / Test Results**：
  - 在 `delivery/` 执行 `.\mvnw.cmd -o -Duser.timezone=Asia/Shanghai -Dtest=CourierTripClosureHttpTests test`，退出码 0，10 项通过。使用 JDK 25.0.3 和 Testcontainers 真实 MySQL 8.4.13，复用关闭原生 AIO 的本地镜像。完整日志 `logs/fix-courier-http-mysql.log`。保留原重放回归后，首次同类验证发现两组夹具运单号重叠，已改为独立运单号并复跑通过。
  - 在 `web/` 执行 `node --test 'tests/*.test.*'`，退出码 0，22 项通过。完整日志 `logs/fix-web-tests.log`。
  - 在 `web/` 执行 `npm run build`，退出码 0，Vue 类型检查与两个 Vite 入口构建通过。完整日志 `logs/fix-web-build.log`。
- **开发自检**：核对差异仅涉及原票指定的两个组件、两处回归测试和原票，`git diff --cached --check` 通过。
- **Unverified Items / Blockers**：本轮按分层要求沿用原票浏览器验收证据，独立复审和批次验收待协调者。返修验证无阻塞。

## Batch 04 集成验证

- **Integration Branch** `codex/batch-04-wave1-delivery-and-tracking`
- **Integration Commit** `e585a62717fdf2370b8c3515d2e004afd8c49b35`（含两轨合并及跨轨测试）。
- **Integration Tests**（JDK 21、Testcontainers MySQL 8.4.13、Asia/Shanghai）
  - `delivery/` 执行 `.\mvnw.cmd -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=2 -Dtest=CourierMigrationTests,RecipientMigrationTests,Wave1CrossTrackIntegrationTests test`，退出码 0，3 项通过，0 跳过，日志 `logs/wave1-targeted.log`。验证 V15 存量数据按顺序升级至 V16、V17、V17_1（Flyway 记作 17.1），通过 `Flyway.validate()`。真实 HTTP 验证签收后查件、投递失败后查件、扫码收回后查件及关趟，核对 `+08:00`、`agreedMethod=HOME` 和越权与不存在运单的相同 404 响应体。
  - `delivery/` 执行 `.\mvnw.cmd -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=2 verify`，退出码 0，127 项通过，0 失败、0 错误、0 跳过。日志 `logs/backend-verify.log`，产物 `delivery/target/delivery-0.0.1-SNAPSHOT.jar`。
  - `web/` 执行 `npm ci`、`node --test tests/*.test.*`、`npm run build`，退出码均为 0。前端 22 项通过，0 跳过，Vue 类型检查通过，构建生成 `index.html`、`planning-draft.html` 和 `recipient.html`。日志 `logs/frontend-install.log`、`logs/frontend-tests.log`、`logs/frontend-build.log`。已核对 `App.vue` 保留返站面板及收件人会话和入口。
- **Unverified Items / Blockers**：浏览器实测沿用票内单轨证据，本批次新增跨轨真实 HTTP 验证。真实扫码枪及用户实测待验收。无批次验证阻塞。
