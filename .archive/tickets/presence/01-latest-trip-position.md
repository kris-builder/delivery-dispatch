# 01 趟次最近有效点位

**所属 Spec** [在途位置与剩余路程](../../../docs/specs/presence/0001-trip-location-and-remaining-route.md)

**状态** `merged`（PR #27 · Merge Commit `2fbdd4c997ba895803f33511d327315ce0c1295c`）

**前置依赖 / Worktree** Stage 4 已合入，V22 基线。分支 `codex/presence-0001-01`。复用本人有效趟次、站内按运单查询和保管状态。

## 必读范围

- `AGENTS.md`、`tickets/STATE.md`、本票及所属 Spec 的权限、点位与降级条款。
- `docs/ARCHITECTURE.md` 顶部目录和「在途查件与估时的故障处理」。工程规范中的通用契约、角色权限与开发自检。

## 业务结果

- 配送员工作台获浏览器授权后，为本人有效趟次上报坐标、坐标系、精度和采集时间。服务端拒绝非本人或无效趟次的写入。
- Redis 保存每趟次最新有效点位与服务端接收时间。原子比较采集时间再更新，TTL 按采集时间计算。迟到、重复、过期样本不更新点位或延长 TTL。
- 经授权的本网点员工按运单查看配送员的最近有效点位及采集时间。点位过期、Redis 不可用或运单退出待送路线时，保留可用履约进度，基础 ETA 独立工作。收件人查询与客服响应不返回精确点位。
- Redis 接入和本地隔离配置服务于本票。逆地理编码、站序、剩余路程与增强 ETA、GEO/缓存/Redisson、拦截 SSE 由后续票接续。

## 验收场景

- [x] 用真实 HTTP、MySQL 和 Redis 验证本人及本网点权限，收件人响应无精确位置。
- [x] 用真实 Redis 验较新点、迟到、重复、过期点和并发更新，核对 TTL。
- [x] 验证定位权限拒绝、Redis 降级与趟次或包裹退出待送后的结果，普通查件保持可用。
- [x] 用合成账号和点位联调工作台与网点查件，记录前端测试、构建和可复验的浏览器结果。

## 实现契约

- `POST /api/v1/staff/delivery-trips/{tripId}/positions` 仅本人开放趟次可写，接受 `longitude`、`latitude`、`accuracyMeters`、`coordinateSystem=WGS84`、`capturedAt`。有效期默认 5 分钟，容许采集端时钟领先 30 秒，按浏览器的毫秒精度比较。成功响应 `STORED`，旧样本返回 `NOT_NEWER` 或 `EXPIRED`；非法样本 `400 INVALID_POSITION`，他人或已关闭趟次 `404 TRIP_NOT_FOUND`，Redis 不可用 `503 POSITION_UNAVAILABLE`。
- `GET /api/v1/staff/parcels/{parcelId}/trip-position` 接续原按运单查询返回的 `parcelId`。本网点调度和操作员可查，响应禁缓存。返回 `AVAILABLE`、`UNAVAILABLE` 或 `NOT_IN_DELIVERY`，有有效点时附坐标、精度、坐标系、采集、接收及过期时间。Redis 查询完成后再读 MySQL 待送资格。工作台每次点击采集一次，查件页到期隐藏坐标。

## 验收记录

- **Source Branch / Source Commit**：`codex/presence-0001-01` / `e1a641b94762422363ba33705770a5772f27b9aa`，基线 `620a1ef3869c0e2e90696ef768597dce08da0cac`（V22）。
- **Changed Files**：后端 `fulfillment/TripPresence.java`、`TripPresenceController.java`、Redis 依赖及配置、`TripPresenceHttpTests.java`。前端新增 `TripPositionReport.vue` 和 `TripPositionPanel.vue`，接入配送员工作台与按运单查件，同步工作台测试夹具。本地 Compose、环境变量样例与 README 补 Redis 启动方式。
- **Tests / Test Results**（北京时间 2026-12-05，日志在本机 `%TEMP%`）：
  - `.\mvnw.cmd -B -ntp '-Dtest=TripPresenceHttpTests' test` 退出 0，3 项通过（`dd-presence01-http.log`）。使用 Testcontainers 隔离 MySQL 8.4.13、Redis 7.4.11 与随机 HTTP 端口。覆盖账号/跨网点/CSRF、收件人 OTP 与字段隔离、投递失败后 Redis 键仍有效但查件隐藏点位、返站关趟后拒写、12 个并发更新、`PEXPIRETIME` 与自然过期。以 Redis `CLIENT PAUSE` 触发真实命令超时，位置读降级、写返回 503，普通查件、服务健康和基础 ETA 仍返回。首轮夹具缺上门配送约定，现有投递接口返回 409，补齐后通过。
  - `.\mvnw.cmd -B -ntp '-Dtest=TripEtaMySqlTests,CourierTripClosureHttpTests' test` 退出 0，20 项通过（`dd-presence01-regression.log`）。两轮 Maven 均在 `delivery/` 运行，使用 Java 21，Docker API 设为 `1.44`。
  - `npm ci --no-audit --no-fund`、`npm run build` 退出 0，通过类型检查和 Vite 构建（`dd-presence01-frontend-build.log`）。`node --test tests/courierWorkbench.test.mjs tests/workbenchEntries.test.mjs tests/stationTime.test.ts tests/batchScanApi.test.ts` 退出 0，23 项通过（`dd-presence01-frontend-tests.log`）。
  - T3 浏览器通过 Vite `15175`、Java `18175`、独立 MySQL `58078/presence01` 与 Redis `62823` 联调。启用 `local,identity-demo,demo-showcase`，用 `courier-chen` 及其本日班次装载一条开放趟次和带领件事件的待送运单 `000PRESENCE01`，夹具结构见 `TripPresenceHttpTests.seed`。用浏览器的合成定位回调先返回拒绝（提示授权），再返回经度 114.312345、纬度 30.623456、精度 8 米（上报 HTTP 200）。退出并用 `operator-xu` 按运单查询，页面显示陈立、同一坐标、北京时间 22:25:48、已有领件流水及 ETA 区域。服务日志为 `dd-presence01-browser-api.log` 和 `dd-presence01-browser-vite.log`。
- **开发者自检**：核对暂存范围及 `git diff --check`。权限沿用内部查件角色与本人开放趟次语义。位置只写 Redis，收件人响应、ETA 入口和 MySQL 迁移沿用基线。
- **Unverified Items / Blockers**：真实手机 HTTPS/GPS 实测及 Stage 5 批次验收待办。按票范围执行定向验证。无阻塞。

## Review 发现

- **审查者与基线**：T3 Sol low 独立只读审查 `620a1ef..f97e09b`，沿用 23 项后端、23 项前端、构建及浏览器的开发证据。
- **有效发现**：无代码发现。合并清单要求登记两个公开接口、角色与资源范围、禁缓存与 Redis 降级。
- **审查结论**：PASS WITH MERGE CHECKLIST。协调者已更新工程接口目录并核对目录行号。
