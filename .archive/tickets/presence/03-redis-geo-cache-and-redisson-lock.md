# 03 Redis GEO 电子围栏、热点只读缓存与 Redisson 分布式锁

**所属 Spec** `presence/0001`（链接：`../../../docs/specs/presence/0001-trip-location-and-remaining-route.md`）与 `docs/ROADMAP.md` Stage 5

**状态** `merged`（PR #30 · Merge Commit `41ae579`）

**前置依赖 / Worktree** 基于 `main`（Flyway 已落地至 `V23__add_trip_stop_wgs84_coordinates.sql`）；独立工作树分支 `codex/presence-s5-03-redis-governance`

## 必读范围（精准指针）

- **全局规则与活记忆**：`AGENTS.md`、`tickets/STATE.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、权限 L113–L141、异常 L142–L180、自检 L208–L217）
- **数据库 / 架构**：`docs/DATABASE.md`（字段约定 L20–L29、Redis 演进 L184–L192）、`docs/ARCHITECTURE.md`（当前有效决策 L17–L29）
- **现状代码**：
  - `delivery/pom.xml`（当前已引入 `spring-boot-starter-data-redis`，注意与 Spring Boot 主版本兼容）
  - `delivery/src/main/resources/db/migration/V19__pickup_station_transfer.sql`（`pickup_point` 表结构）
  - `delivery/src/main/java/org/example/delivery/station/AreaRules.java`、`StationQueries.java`
  - `delivery/src/main/java/org/example/delivery/tracking/RecipientParcels.java`、`RecipientTrackingController.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/TripPresence.java`（参考现有 Redis 降级与 Testcontainers Redis 写法）

## 业务结果

1. **Redis GEO 电子围栏校验与最近驿站计算**：
   - 新增 Flyway 迁移 `V24__add_pickup_point_coordinates_and_fence.sql`，为 `pickup_point` 增加可空字段 `longitude DOUBLE NULL`、`latitude DOUBLE NULL`、`fence_radius_meters INT NULL` 及合法经纬度/正半径 `CHECK` 约束（向后兼容既有存量与测试数据）。
   - 落地基于真实 Redis GEO（`GEOADD` / `GEOSEARCH` / `GEODIST`）的驿站地理索引服务：按网点维度隔离键空间（如 `delivery:geo:network:{networkId}:pickup-points`），支持①按 WGS-84 坐标与半径查询本网点内由近到远的可用驿站列表（返回距离米数、是否在电子围栏内）；②校验给定坐标是否落在指定驿站的电子围栏范围内（默认围栏半径兜底如 300m，优先取 `fence_radius_meters`）。Redis 不可用时优雅降级回源 MySQL 计算（Haversine 公式），不阻断业务查询。
   - 暴露受员工会话与所属网点权限保护的只读 HTTP 接口（如 `GET /api/v1/pickup-points/nearest` 与 `GET /api/v1/pickup-points/{pickupPointId}/fence-check`，严禁跨网点越权）。
2. **片区规则与查件热点只读缓存（防穿透 / 防雪崩 / 写后失效）**：
   - 为高频只读数据（本网点片区列表/规则查询、以及受权限保护的收件人查件详情）增加 Redis 只读缓存层：
     - 读路径：先查 Redis，未命中回源 MySQL 并回填带随机抖动 TTL（防雪崩）；对不存在/空结果写入短 TTL 空值哨兵（防缓存穿透）。
     - 写路径：片区规则变更或包裹履约状态变更提交后（`AFTER_COMMIT`）主动失效对应缓存键，避免脏读。
     - 安全底线：**绝不破坏防枚举 404 契约**（收件人查件仍先校验已验证手机号归属，越权与不存在统一返回同构 `404 RESOURCE_NOT_FOUND`）；Redis 不可用时静默回源 MySQL，不抛 500。
3. **Redisson 分布式锁组件与互斥落地**：
   - 在 `delivery/pom.xml` 引入与当前 Spring Boot 兼容的 Redisson 客户端（优先 `org.redisson:redisson` 显式配置 Bean 避免与 Spring Boot 4 auto-configuration 冲突，复用现有 `spring.data.redis.*` 连接参数，未启 Redis 时条件化加载或平滑降级）。
   - 封装统一 `DistributedLockService`（基于 `RLock`，支持 `tryLock(key, waitTime, leaseTime)`、仅当前持有线程安全 `unlock`、绝不误删他人锁），并接入至少 1 个高并发可重试写入口的**事务外层**防并发抖动（如包裹入站扫码或计划发布入口外层，**严格遵守：先获锁再进 `@Transactional`，锁释放必须在事务提交之后，严禁改变任何既有 MySQL 事务内行锁顺序**）。

## 接口与运行约定

- `GET /api/v1/staff/pickup-points/nearest` 接受 WGS-84 的 `longitude`、`latitude` 和正数 `radiusMeters`。沿用服务端分页，默认 `page=1&pageSize=20`，`items` 按距离升序排列。单条返回 `pickupPointId`、`name`、`distanceMeters`、`fenceRadiusMeters` 和 `inside`。
- `GET /api/v1/staff/pickup-points/{pickupPointId}/fence-check` 接受同样的坐标，返回该驿站的距离及围栏结果。两条入口限启用网点的操作员和调度员。查询范围由会话网点决定。外网点、失效或未配置坐标的目标返回 `404 RESOURCE_NOT_FOUND`。
- 可用驿站及坐标由 MySQL 读取，Redis GEO 使用本次网点查询的快照。配置半径为空时使用 300 米。Redis 不可用或坐标超出 Redis GEO 纬度范围时，以相同数据按 Haversine 计算。Redis GEO 的坐标量化可能使距离显示与降级结果略有差异，边界附近用 MySQL 原始坐标复算。
- 片区缓存按网点隔离，收件人查件在 MySQL 核对已验证手机号后缓存时间线及配送方式，ETA 继续实时读取。普通缓存 TTL 为 45–65 秒，空结果为 8–12 秒。提交后批量轮换受影响缓存的命名空间。若 Redis 在失效时不可用，片区缓存依赖原 TTL 过期，查件键另外包含 MySQL 包裹版本。
- 计划发布通过 `POST /api/v1/staff/delivery-plans/{id}/releases` 进入。Redisson 按网点和计划编号互斥，在发布事务外获取和释放。竞争超时返回 `409 OPERATION_IN_PROGRESS`，可复用原幂等键重试。Redis 不可用时由既有 MySQL 事务和幂等校验处理。当前 Redisson 使用单节点连接，可设置 `delivery.redis.distributed-lock.enabled=false` 关闭。

## 验收场景

- [x] **V24 迁移验证**：Testcontainers MySQL 8.4 上通过空库迁移与从 V23 存量升级验证，断言 `version = '24' AND success = 1`；非法经纬度或非正围栏半径触发数据库 `CHECK` 约束拒绝。
- [x] **真实 Redis GEO 围栏与最近驿站**：写入 2 个以上带坐标驿站，校验最近驿站按距离升序返回、围栏内返回 `inside=true`、围栏外返回 `inside=false`；跨网点查询被拒绝（403/404）；模拟 Redis 不可用时自动回源 MySQL 仍返回一致结果。
- [x] **真实 Redis 热点只读缓存**：验证首次查源回填、二次命中 Redis、空值防穿透（不重复打穿数据库）、片区规则或包裹更新提交后缓存立即失效、以及收件人越权仍返回同构 `404 RESOURCE_NOT_FOUND`、Redis 故障自动降级回源。
- [x] **真实 Redis Redisson 分布式锁**：多线程并发争用同一业务键时仅 1 线程成功持有互斥，其他线程在等待超时内拒绝或串行执行；锁释放仅释放本人持有锁；事务边界核对确认锁在事务外获取/释放、不破坏现有锁序。
- [x] **定向测试与构建**：仅运行本切片新增与直接受影响的定向测试（禁止跑全量 `verify`），输出重定向至 `logs/`，确保退出码 0。

## 验收记录

- **Source Branch / Source Commit**：`codex/presence-s5-03-redis-governance` / `7c4986a0982d9b6bdc381bea322165505542d232`，基线 `bc0e75d`。
- **Changed Files**：16 个源码、迁移及测试文件，见 `git show --stat 7c4986a`。
- **Tests / Test Results**：在 `delivery/` 运行 `.mvnw.cmd -B -ntp "-Dtest=AreaRuleHttpTests,PickupPointCoordinatesMigrationTests,DraftPlanHttpTests,TripPresenceHttpTests,RecipientAuthTests,TransferBatchHttpTests,TransferReceivingHttpTests,StationPickupClosureHttpTests" "-Dsurefire.timeout=240" package`，退出码 0，49 项测试通过，Spring Boot 可执行包构建成功，完整日志见 `logs/s5-03-final.log`。
  - MySQL 8.4.13 验证空库、V23 存量升级及三项 CHECK 拒绝。Redis 7 验证 GEOSEARCH/GEODIST 命令计数、按距离排序、围栏内外、外网点 404 与断线回源。
  - 验证真实 Redis 的片区规则命中、短 TTL 空值、提交后重新读取及故障回源。收件人查件覆盖缓存填充和重读、他人包裹 404 以及配送失败后时间线立即更新，另通过既有查件防枚举回归。
  - 真实 Redis 双线程争用覆盖超时拒绝、持有者完成后再次获取。核对 HTTP 控制器的锁包裹独立的 `DraftReleases.publish` 事务代理。既有发布幂等和并发测试通过。
  - 开发自检通过 `git diff --cached --check`。首轮发现测试夹具 Redis 在 PER_CLASS 初始化时尚未启动，以及 MySQL CHECK 错误映射为 `UncategorizedSQLException`，已修正并复跑。
- **Unverified Items / Blockers**：开发验证无阻塞。独立 Review、批次全量 `verify`、多应用实例部署与现场坐标验收待后续执行。

## Review 发现

- **审查者与基线**：Reviewer（独立只读审计，基线 `bc0e75d..e04120f`，分支 `codex/presence-s5-03-redis-governance`）。
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：无代码、安全、事务或迁移缺陷。
  - V24 迁移（`V24__add_pickup_point_coordinates_and_fence.sql`）：3 个可空列与 `CHECK` 约束兼容存量与空库，迁移测试断言 `version = '24' AND success = 1` 及 MySQL 3819 约束拒绝。
  - Redis GEO 与降级（`PickupPointGeoController.java`）：`StationAccess.requireNetworkStaff(..., false)` + `TransferRoster.STATIONS` 限定本网点启用驿站，跨网点/无坐标返回 `404 RESOURCE_NOT_FOUND`；临时键 `EXPIRE 10` + `DEL` 隔离并发，边界 ±2m 及超 `85.05112878` 纬度或 Redis 异常统一按同源快照 Haversine 复算/降级。
  - 只读缓存与防枚举（`ReadCache.java`、`RecipientParcels.java`、`AreaRules.java`、`StationQueries.java`）：`RecipientParcels.detail` 先查 MySQL `FORCE INDEX (ix_parcel_recipient_phone)` 校验归属再读缓存，越权仍返回同构 404；键含 `parcel.version`，正常 TTL 45–65s、空值哨兵 8–12s；`InboundReceipts`、`TransferCustody`、`TransferBatches`、`AreaRules` 均在 `@Transactional` 内注册 `afterCommit` 轮换代际命名空间，ETA 保持实时读取。
  - Redisson 锁与 MySQL 锁序（`DistributedLockService.java`、`DraftPlanController.java`、`DraftReleases.java`）：`DraftPlanController.release` 在 `@Transactional` 代理外层获取 `plan-publish:{unitId}:{id}` 锁，Redisson `RLock` 原子校验持有者线程且降级/异常不影响既有 MySQL `operation_receipt` 幂等与行锁顺序，未改动任何事务内锁序。
- **复审结论**：**PASS WITH MERGE CHECKLIST**（代码零缺陷放行；合入 `main` 时由协调者同步以下文档清单）：
  1. 更新 `tickets/STATE.md`：基线迁移版本推进至 `V24__add_pickup_point_coordinates_and_fence.sql`，更新 Stage 5 进度（已交付 Redis GEO 围栏/最近驿站、片区与查件热点只读缓存、Redisson 发布锁），并登记“热点缓存须在 `@Transactional` 内注册 `AFTER_COMMIT` 轮换代际命名空间、Redisson 锁须在 `@Transactional` 外层获取/释放”边界。
  2. 按需在 `docs/DATABASE.md` / `docs/ENGINEERING.md` 同步 V24 `pickup_point` 坐标与围栏字段、`/api/v1/staff/pickup-points/{nearest, {id}/fence-check}` 接口及 `delivery.redis.distributed-lock.enabled` 配置说明（若改三大文档须运行 `node scripts/sync-doc-toc.mjs`）。

## 交接摘要 (UTF-8)

- **目标与基线**：从 `main`（V23）交付 Stage 5 Redis GEO 电子围栏、热点只读缓存与 Redisson 分布式锁。
- **本轮约束**：严守 `tickets/STATE.md` 锁序、防枚举 404 与北京时间约定；分布式锁必须在事务外层；开发仅跑定向测试并将日志重定向到 `logs/`；不修改 `eta/` 模块文件（并行切片独占）。
- **下一步**：主协调者可按 `bc0e75d..7c4986a` 派发独立审查，复用本票定向验证。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：使用已有 `/api/v1/staff/**` 权限路径。GEO 每次从 MySQL 构造网点范围内的快照，未引入独立索引同步任务。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：批次合入时由协调者登记 V24、驿站 GEO API、缓存提交后失效和发布事务外的锁边界。
