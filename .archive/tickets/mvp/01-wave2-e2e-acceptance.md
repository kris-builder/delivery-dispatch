# 01 Wave 2 双链路端到端验收

**所属 Spec** `MVP Wave 2 端到端验收`（涉及 `fulfillment/0001`、`planning/0002`、`courier/0001`、`fulfillment/0002`、`tracking/0001`）

**状态** `merged`（PR #22 · Merge Commit `7b689aaad9dd9f701022c21fdad254965f144634`）

**前置依赖 / Worktree** 基线 `main` (`810c361`)；当前工作树 `E:/delivery-dispatch`，分支 `codex/wave2-e2e-acceptance`

## 必读范围（精准指针）

- **协作规则**：`AGENTS.md`（严禁读取 `.archive/` 和 `tickets/backlog/`）
- **工程规范**：`docs/ENGINEERING.md`（按顶部目录仅读时间约定 L36–L41、测试策略与自检 L166–L202）
- **相关 Spec（按需查阅）**：
  - `docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md`
  - `docs/specs/planning/0002-release-home-pickup-authorizations.md`
  - `docs/specs/courier/0001-trip-delivery-workbench.md`
  - `docs/specs/fulfillment/0002-exception-ownership-and-recovery.md`
  - `docs/specs/tracking/0001-recipient-parcel-tracking.md`

## 业务结果

在真实 MySQL 8.4（`innodb_use_native_aio=OFF`）+ 真实 Spring Boot 后端 + 真实前端浏览器中，使用合成演示账号与合成运单完整跑通网点直派 MVP 的两条端到端业务闭环，并核对 MySQL 持久化状态、保管人转移、履约/交接事件及 `+08:00` 北京时间显示与落库一致。

## 验收场景

- [x] **场景 1（正常送达闭环）**：同一运单依次完成「网点操作员入站实收 → 网点调度生成并发布直派草案 → 配送员扫码领件 → 配送员登记投递成功 → 收件人验证码登录并在个人查件页（`/recipient.html`）看到完整履约时间线（+08:00 北京时间）」，同时核对 MySQL 运单状态、保管人、交接/履约事件与时间戳一致。
- [x] **场景 2（失败返站闭环）**：另一运单依次完成「配送员领件 → 登记投递失败（状态进入待返站、保管人仍为配送员、尝试关趟被 HTTP 409 阻断）→ 网点操作员扫码实际收回（保管人转回网点）→ 配送员再次关趟成功」，同时核对 MySQL 状态、保管人转移、交接事件及趟次关闭状态。

## 验收记录

- **Source Branch / Source Commit**：`codex/wave2-e2e-acceptance` / `810c361`。
- **Changed Files**：本票验收记录。服务日志保存在 `logs/`，临时 Playwright 脚本保存在 `%TEMP%`。
- **环境与夹具**：Compose 项目 `wave2-e2e-01`，MySQL `8.4.13`（库 `wave2_e2e_01`、端口 `43382`、`innodb_use_native_aio=OFF`、会话时区 `+08:00`）；Spring Boot（Java 21、端口 `48082`、`local,identity-demo,recipient-demo`、JVM `Asia/Shanghai`）；Vite（端口 `45182`）；Playwright 驱动无头 Edge `158.0.4370.45`（独立角色会话、`Asia/Shanghai`）。启用 `recipient-demo` 生成模拟验证码，收件箱设在 `%TEMP%`。地址规则与合成应到清单 `WAVE2-01` 经 API 准备，当日班次、绑定配送员档案的演示账号和上门约定经隔离库准备。
- **Tests / Test Results**：真实页面 E2E 2/2 通过。`docker compose -p wave2-e2e-01 up -d --wait mysql`、`python -u "$env:TEMP/wave2-01.py"`（最后一轮）、`python -u "$env:TEMP/wave2-01-verify.py"` 均退出 0。后端以 `.\mvnw.cmd '-Dspring-boot.run.profiles=local,identity-demo,recipient-demo' spring-boot:run` 启动，前端以 `npm.cmd run dev -- --port 45182` 启动。两票首次扫码实收均返回 201，重跑时重复扫码返回 200 `ALREADY_RECEIVED`，保留原事件。前置运行中的登录、断言和定位失败来自夹具与脚本，调整后复跑通过。
- **Flow 1 通过（000W20101）**：网点操作员实收 201，调度生成草案 201、发布单 `1` 发布两票 200，陈立扫码领件 201、登记投递成功 200。收件人在 `/recipient.html` 获取验证码 202、登录 200，打开本票详情 200，依序看到「网点已入站 → 配送员已领件 → 已送达」。
- **Flow 2 通过（000W20102）**：刘洋扫码领件 201，登记投递失败 200（`RECIPIENT_UNREACHABLE`）。首次关趟 409 `TRIP_UNSETTLED_PARCELS`，页面显示阻断且趟次 `2` 仍为 `OPEN`。操作员扫码实物收回 200，刘洋再次关趟 200。
- **MySQL Verification**：两票入站均为 `IN_STATION / NETWORK`，发布单 `1` 分别授权陈立、刘洋。发布记录和 `HOME_PICKUP_AUTHORIZED` 事件时间均为 `2026-12-02 13:22:19.768712`。Flow 1 保管人为网点 → 陈立 → 收件人，终态 `DELIVERED / RECIPIENT`，投递结果 `DELIVERED_TO_RECIPIENT`。三条公开事件的 DATETIME 与 HTTP `+08:00` 精确到微秒一致，页面显示北京时间 `13:21:30`、`13:22:20`、`13:22:20`。Flow 2 从 `OUT_FOR_DELIVERY / WORKER` 变为 `PENDING_STATION_RETURN / WORKER`，刘洋持续保管，失败事件无交接行。实际收回后为 `STATION_RETURNED / NETWORK`，交接记录为刘洋 → 江岸网点，趟次 `2` 为 `CLOSED`，趟件结果 `STATION_RETURN_RECEIVED`。入站、领件、失败、返站及趟次开闭时间与 HTTP `+08:00` 逐项一致，其中失败 `13:22:22.543880`、返站 `13:22:23.359807`、关趟 `13:22:23.657053`。
- **Logs**：`logs/wave2-01-compose.log`、`logs/wave2-01-mysql-server.log`、`logs/wave2-01-mysql.log`、`logs/wave2-01-backend.log`、`logs/wave2-01-frontend.log`、`logs/wave2-01-e2e.log`、`logs/wave2-01-browser-setup.log`、`logs/wave2-01-cleanup.log`。
- **清理**：前后端进程树已停止，`docker compose -p wave2-e2e-01 down --volumes` 退出 0。复查三个端口均未监听，Compose 项目剩余容器与卷均为 0。
- **Unverified Items / Blockers**：本票无阻塞。扫码通过浏览器模拟扫码枪的 Enter 后缀，实体扫码枪和真实短信投递未测试。
## Review 发现

- **审查者与基线**：
- **有效发现**：双链路验收未发现业务缺陷。
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：基于 `main` (`810c361`) 在独立 MySQL + 前后端真实浏览器环境跑通 Wave 2 双链路端到端验收。
- **本轮约束**：所有 MySQL、后端、前端及 E2E 输出必须重定向至 `logs/*.log`；严禁读取 `.archive/` 和 `tickets/backlog/`；验收结论以 UTF-8 写回本票。
- **结果**：双链路浏览器验收、MySQL 持久化比对及环境清理均已完成。
