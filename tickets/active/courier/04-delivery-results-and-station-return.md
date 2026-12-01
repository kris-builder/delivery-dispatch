# 04 投递结果登记与网点返站收回

**所属 Spec** `courier/0001`（链接：`../../../docs/specs/courier/0001-trip-delivery-workbench.md`）

**状态** `in-progress`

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

- [ ] 本人持有件登记投递成功：配送员提交成功结果，返回 HTTP `200`，`trip_parcel` 结清，`parcel_event`（`DELIVERED_TO_RECIPIENT`）与 `custody_handover`（转收件人）各落库 1 笔。
- [ ] 登记失败待返站并阻止关趟：配送员登记投递失败后包裹处于待返站且保管人仍为配送员；此时尝试关趟返回拒绝并列出该未结清运单。
- [ ] 同键幂等重试：同一 `Idempotency-Key` 重试失败/成功登记只记录一次，尝试次数与交接记录不重复增加。
- [ ] 越权隔离：同网点同事或外网点账号尝试为他人持有件登记结果，返回权限/归属拒绝，原有保管、趟次与尝试状态保持不变。
- [ ] 路径隔离：对已登记失败待返站的包裹执行装车回库被拒绝；对普通在途件执行网点返站收回被拒绝。
- [ ] 网点扫码收回与关趟：网点操作员扫码收回待返站包裹后，保管人转为网点，`parcel_event`（`STATION_RETURN_RECEIVED`）与 `custody_handover` 落库，原趟可成功关趟；重复收回只产生 1 笔交接。
- [ ] 并发写入安全：网点返站收回与配送员重复登记结果并发执行（真实 MySQL Testcontainers 分别验证两种先提交顺序），仅符合当前状态的结果提交成功。
- [ ] 迁移兼容：Flyway `V16` 在空库及已有 `V15` 数据的库上均可正常执行并通过校验。
- [ ] 工作台前端验证：失败待返站件在工作台「待返站」分组可见，且扫码输入框在操作后保持就绪。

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

- **目标与基线**：完成配送员投递成功/失败待返站登记与网点扫码实际收回闭环，并按固定事件码与 Track B 对接；基线为 `65183e8`。
- **本轮约束**：严禁改动 `EmployeeSecurity.java`、`vite.config.ts`、`api.ts`、`identity/`；所有 Maven/前端/E2E 命令输出重定向至当前 Worktree 的 `logs/`；禁止读取 `.archive/` 与 `tickets/backlog/`。
- **下一步**：等主协调者完成 Worktree 准备并派发 Fresh Developer。
