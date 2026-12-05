# 02 按确认站序查询剩余路程与地图降级

**所属 Spec** [在途位置与剩余路程](../../../docs/specs/presence/0001-trip-location-and-remaining-route.md)

**状态** `merged`（PR #28 · Merge Commit `bb6ad044f3d81b502deeb2541456ad29471ce0f1`）

**前置依赖 / Worktree** Stage 5 #01 随 PR #27 合入，Flyway V22。分支 `codex/presence-0001-02`。复用点位权限、MySQL 当前保管与停靠站序版本。

## 必读范围

- `AGENTS.md`、`tickets/STATE.md`、本票和所属 Spec 的停靠、按需算路、复核及降级条款。
- `docs/ARCHITECTURE.md` 顶部目录及「在途查件与估时的故障处理」；按需查现有站序、基础 ETA、查件面板和点位服务。

## 业务结果

- 本网点经授权的调度和操作员按运单查询配送进度。复用配送员已确认的站序，剔除已处理完的站和本次跳过站；同站多票只计一站。返回目标站前的站数。待返站、已回库、已交付件及未进入确认顺序的目标按 Spec 展示实际履约，禁止拿历史站序估算。
- 网点按需从最近有效点位算至目标站。基于同一点位和同一停靠版本逐段调用高德电动车路线，按高德坐标契约转换，累计道路距离和行驶时间。打开位置详情可按需逆地理编码。位置上报和普通查件不调用地图。复用现有确认/改序接口和页面，避免另建同义站序。
- 算路完成后复核目标待送、有效点位、站序与实际剩余站。过期或变化的结果作废。地图缺配置、失败或路段缺数据时保留可得点位、停靠进度及基础 ETA。精确点位和算路响应限本网点，禁缓存。
- 对增强 ETA 保留计算时刻、采集时刻、站序版本和道路耗时以便后续离线比较。本票不改基础 ETA 算法。开发用隔离环境、合成站点和模拟高德，不需要真实密钥。真实站点缺坐标时按不可算降级。
- GEO 围栏、最近驿站、只读缓存、Redisson 及拦截 SSE 由后续票接续。

## 验收场景

- [x] 当前点 → A → B → 目标。A 两票待送，计算两站在前。模拟路段 1、2、1 公里和 4、7、4 分钟，核对顺序、距离 4 公里、耗时 15 分钟及坐标契约。
- [x] 已送完、跳过、恢复、待返站和改序后结果符合 Spec。地图回包期间发生改序、点位过期或已完成交付时，旧结果不可用。
- [x] 按需逆地理编码成功与失败均可用点位。模拟地图超时或失败后保留实际进度；重复查询不应影响位置 TTL；上报和普通查件不访问地图。
- [x] 真实 HTTP/MySQL/Redis 验本人站序、越权查询和端到端读路径，地图用本地模拟。前端定向测试、构建并用合成点位做一次真实浏览器验证。

## 验收记录

- **Source Branch / Source Commit** `codex/presence-0001-02`，实现提交 `b069336270eee8e3b9c72bbfebf22581acd74962`，基线 `05ae2c7`。
- **Changed Files** `TripPresence`、`TripPresenceController`、高德适配器 `AmapDirections`、`TripEta`、`TripRoutes`、`RouteEstimateController`、V23 迁移、`TripPositionPanel.vue`、`TripStopOrderPanel.vue` 及两份后端回归测试。
- **接口** 原停靠确认接口的站点新增可选 `coordinates: { longitude, latitude }`，两项均为 WGS84。跳过的站重新加入时可沿用该站坐标。原位置接口默认返回待送的前置站数，显式加 `?details=true` 请求附近地址。使用 `GET /api/v1/staff/parcels/{parcelId}/remaining-route` 按需获取路线。成功的路线附计算时刻、点位采集时刻、站序版本、米数和道路耗时秒数。现阶段通过响应提供这些字段，离线比较由后续工作接入。
- **高德契约** WGS84 先按 `coordsys=gps` 转换，每批最多 40 个点，输入坐标对用竖线分隔，结果用分号分隔，经度在前且最多六位小数。相邻路段使用 `/v5/direction/electrobike` 和 `show_fields=cost`，累计方案距离和耗时。逆地理编码使用 `/v3/geocode/regeo` 和 `extensions=base`，可根据 `addressComponent` 生成地址。[坐标转换](https://lbs.amap.com/api/webservice/guide/api/convert) · [路径规划 2.0](https://lbs.amap.com/api/webservice/guide/api/newroute) · [逆地理编码](https://lbs.amap.com/api/webservice/guide/api/georegeo)
- **地图配置与降级** `delivery.presence.amap.key` 默认为空，配置密钥后启用地图查询。测试以 `delivery.presence.amap.base-url` 指向回环桩服务，使用合成坐标及占位密钥。单次地图请求超时上限 1 秒，一次查询的地图调用共用 5 秒预算。缺少点位、站点坐标、地图配置或有效路段时保留可用的实际进度和独立基础 ETA。
- **Tests / Test Results**
  - 红灯。实现前执行 `mvnw.cmd -Dtest=TripPresenceHttpTests#checksStaffAndRecipientBoundariesAndCommittedFulfillmentState test`，新增路线入口断言收到 403，预期 200，退出码 1。日志 `%TEMP%/presence-02-red.log`。
  - 后端执行 `mvnw.cmd -Dtest=TripPresenceHttpTests,TripEtaMySqlTests,TripStopCoordinatesMigrationTests package`，13 项通过，Spring Boot 打包成功，退出码 0。HTTP/MySQL/Redis 验证覆盖本人站序和跨网点及角色访问限制、同站多票、完成与跳过恢复、回包期间改序或跳站、更新点位和过期、交付前后、返站进度、逆地理失败、路段缺耗时、缺坐标、TTL 保持和普通查件零地图调用。真实 MySQL 验证 V22 旧站序升级到 V23，并保留原站状态。日志 `%TEMP%/presence-02-final-backend.log`。
  - 前端执行 `node --test tests/*.test.mjs tests/*.test.ts` 和 `npm run build`，25 项通过，类型检查和 Vite 构建通过，退出码均为 0。日志 `%TEMP%/presence-02-front-tests.log`、`%TEMP%/presence-02-front-build.log`。
  - T3 真实浏览器通过 Vite 5582 访问 Spring Boot 隔离测试实例，从网点操作员登录进入查件，查看合成点位和附近地址，核对目标站前 2 站、道路距离 4 公里、行驶时间 15 分钟。使用真实 MySQL 和 Redis 以及本地高德 HTTP 桩。临时夹具执行退出码 0。日志 `%TEMP%/presence-02-browser-fixture.log`。
- **开发自检** 核对了实现提交范围、两类地图读入口的员工会话与网点归属、无缓存响应、位置 TTL 和地图回包后的最新状态复核。暂存差异通过 `git diff --cached --check`。
- **Unverified Items / Blockers** 无开发阻塞。批次验证及正式高德 Key 的联调待完成。本票按派工范围执行定向验证，未运行全量 `verify`。

## Review 发现

- **审查者与基线**：T3 Sol low 只读审查 `05ae2c7..f1466c7`，复用后端 13 项、前端 25 项、构建和模拟高德浏览器证据。
- **有效发现**：无代码问题。合并清单包括接口契约与 V23 坐标文档，协调者已补齐。
- **审查结论**：PASS WITH MERGE CHECKLIST，接口及数据库目录校验通过。地图超时预算及 40 点分批属于静态核查，正式高德联调待做。
