# 03 Redis GEO 电子围栏、热点只读缓存与 Redisson 分布式锁

**所属 Spec** `presence/0001`（链接：`../../../docs/specs/presence/0001-trip-location-and-remaining-route.md`）与 `docs/ROADMAP.md` Stage 5

**状态** `ready-for-agent`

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

## 验收场景

- [ ] **V24 迁移验证**：Testcontainers MySQL 8.4 上通过空库迁移与从 V23 存量升级验证，断言 `version = '24' AND success = 1`；非法经纬度或非正围栏半径触发数据库 `CHECK` 约束拒绝。
- [ ] **真实 Redis GEO 围栏与最近驿站**：写入 2 个以上带坐标驿站，校验最近驿站按距离升序返回、围栏内返回 `inside=true`、围栏外返回 `inside=false`；跨网点查询被拒绝（403/404）；模拟 Redis 不可用时自动回源 MySQL 仍返回一致结果。
- [ ] **真实 Redis 热点只读缓存**：验证首次查源回填、二次命中 Redis、空值防穿透（不重复打穿数据库）、片区规则或包裹更新提交后缓存立即失效、以及收件人越权仍返回同构 `404 RESOURCE_NOT_FOUND`、Redis 故障自动降级回源。
- [ ] **真实 Redis Redisson 分布式锁**：多线程并发争用同一业务键时仅 1 线程成功持有互斥，其他线程在等待超时内拒绝或串行执行；锁释放仅释放本人持有锁；事务边界核对确认锁在事务外获取/释放、不破坏现有锁序。
- [ ] **定向测试与构建**：仅运行本切片新增与直接受影响的定向测试（禁止跑全量 `verify`），输出重定向至 `logs/`，确保退出码 0。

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

- **目标与基线**：从 `main`（V23）交付 Stage 5 Redis GEO 电子围栏、热点只读缓存与 Redisson 分布式锁。
- **本轮约束**：严守 `tickets/STATE.md` 锁序、防枚举 404 与北京时间约定；分布式锁必须在事务外层；开发仅跑定向测试并将日志重定向到 `logs/`；不修改 `eta/` 模块文件（并行切片独占）。
- **下一步**：开发完成后更新本票 `## 验收记录` 与 `## 偏差登记与知识晋升` 并提交分支。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：
