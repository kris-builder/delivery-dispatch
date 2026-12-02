# 01 趟次停靠顺序与基础动态 ETA 引擎

**所属 Spec** `eta/0001`（链接：`../../docs/specs/eta/0001-in-transit-delivery-estimate.md`）

**状态** `merged`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 基线 `main`；工作树分支 `codex/eta-01-engine`（**预占 Flyway `V18`，绝不使用 `V19+`**）

## 必读范围（精准指针）

- **Spec**：`docs/specs/eta/0001-in-transit-delivery-estimate.md`（全文仅 48 行，重点看实现决定与测试决定）
- **工程规范**：`docs/ENGINEERING.md`（仅读通用契约与时间约定 L23–L45、测试策略与自检 L172–L208）
- **数据库 / 架构**：`docs/DATABASE.md`（仅读 L141–L187 趟次/停靠/估时表结构与落库要点）、`docs/ARCHITECTURE.md`（仅读 L61–L88 履约写入与估时故障边界）

## 业务结果

1. **Flyway `V18__trip_stops_and_eta.sql`**：
   - 新增 `trip_stop`（`PK(trip_id, route_version, stop_no)`，记录 `display_name`、`state`、`confirmed_at` 等）与 `trip_stop_item`（`PK(trip_id, route_version, parcel_id)`，复合 FK 指向 `trip_stop`，支持同站多票停靠）。
   - 新增 `eta_estimate`（记录 `trip_id`、`route_version`、`parcel_id`、`calculated_at`、`remaining_stops`、`eta_from`、`eta_until`、`availability_status`、`fallback_level`、`basis_json`、`superseded_at` 及生成列 `active_parcel_id` 保证同票仅一条现行有效估时）。
2. **`org.example.delivery.eta` 核心引擎**：
   - 仅允许为「已实际领件、仍在 `OPEN` 趟次、处于已确认停靠顺序且尚未交付/回库/跳过/待返站」的运单生成或保留活跃 ETA；同站多票按 **1 次停靠**计算剩余站数。
   - 支持停靠顺序确认、改序（单调递增 `delivery_trip.route_version`）、完成站、跳站及包裹交付/待返站触发旧估时失效与基于新版本的重算/撤下。
   - Spring Boot 内置基础动态 ETA 算法：结合片区、北京时间（`+08:00`）时段桶、剩余停靠站数、历史站间耗时与任务特征计算预计到达区间 `[eta_from, eta_until]`；严格执行分布回退（窄样本 → 更宽历史范围 → 样本仍不足时显式标记 `UNAVAILABLE`），跨午夜保留正确 `+08:00` 日期与时间。
3. **跨线隔离要求**：只读/挂载现有直派趟次与履约表，**严禁创建或修改 `pickup-station` / `transfer-driver` 相关表或 `V19+` 迁移**。

## 验收场景

- [x] **3 站前估时与同站多票合并**：本趟已领件且目标前有 3 个不同停靠站（其中某一站含 2 票）时，生成与实际 `route_version` 一致的 `[eta_from, eta_until]`、非空 `calculated_at`、`remaining_stops = 3` 及可核对 `basis_json`。
- [x] **动态重算与失效边界**：任一前序站完成、路线改序（`route_version` 递增）、跳站，或目标包裹已交付/进入待返站后，旧版本 `eta_estimate` 被作废；仍待送则按新版本重算，否则不再保留活跃估时。
- [x] **回退与 `UNAVAILABLE` 及跨午夜**：历史样本不足时按级回退，仍不足时显式返回 `UNAVAILABLE`；预测窗口跨越北京时间 00:00 时日期与 `+08:00` 时间正确。
- [x] **真实 MySQL 并发与锁序**：在独立 MySQL 8.4（`--innodb-use-native-aio=OFF`）验证多站重算、交付并发不违反锁序且不阻塞主履约事务。

## 验收记录

- **Source Branch / Source Commit**：`codex/eta-01-engine` / `5617a8bd71de2e96e541a61c135c63587355df0e`。
- **Changed Files**：`V18__trip_stops_and_eta.sql`，`eta/TripRoutes.java`、`eta/TripEta.java`、`eta/EtaDistribution.java`，直派履约入口 `CourierDelivery.java`、`CourierPickups.java`，测试 `TripEtaMySqlTests.java`、`EtaDistributionTests.java`。
- **Tests / Test Results**：在 `delivery/` 使用 JBR 25.0.3（编译目标 Java 21），JVM 为 `Asia/Shanghai`。Testcontainers 使用隔离的 `mysql:8.4.13` 容器，参数为 `--default-time-zone=+08:00 --innodb-use-native-aio=OFF`。
  - `.\mvnw.cmd '-Dtest=EtaDistributionTests' test` 首轮退出码 1，测试编译缺少待实现的估时分布类。日志 `logs/eta-tdd-red.log`。
  - `.\mvnw.cmd '-Dtest=EtaDistributionTests,TripEtaMySqlTests,CourierMigrationTests,RecipientMigrationTests,DeliveryApplicationTests,CourierPickupHttpTests,CourierLoadReturnHttpTests,CourierTripClosureHttpTests,Wave1CrossTrackIntegrationTests' verify` 退出码 0，32 项通过，后端打包成功。覆盖空库升级、历史数据迁移和领件、回库、关趟、交付、实际返站及收件人查件的既有回归。日志 `logs/eta-final-verify.log`。此前无筛选的 verify 因改以最终代码做定向回归而主动中止，日志 `logs/eta-backend-verify.log`，不计入通过项。
  - `.\mvnw.cmd '-Dtest=EtaDistributionTests,TripEtaMySqlTests' test` 在交付提交上复跑，退出码 0，5 项通过。验证保留 V17.1 在途数据并升级至 V18、三站前估时、同站多票、唯一现行估时槽位、改序与跳站、站点完成采样、回滚、待返站与实际返站、回退与跨北京时间午夜。并发测试验证另一票包裹锁阻塞改序时，前序站交付和重算仍完成，锁释放后改序发布新版。日志 `logs/eta-final-focused.log`。
  - 开发者自检：`git diff --check` 与暂存区差异检查通过，唯一新增迁移为 V18，独立审查待完成。
- **Unverified Items / Blockers**：阻塞无。真实历史样本的误差、覆盖率及门槛校准待回放。人工验收和 ETA 页面联调待接口与页面切片。提交后重算使用进程内调度，若服务在重算前终止，现行估时暂缺，后续路线或相关履约变更可再次触发。进程重启补偿未验证。

## Review 发现

- **审查者与基线**：Gemini 4 Hydrogen（只读独立审查 `codex/eta-01-engine` 提交 `5617a8bd` / `ad047681`，基线 `cd2b533`）
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
  - **Medium（已于合入同步闭合）** | `01-trip-stops-and-eta-engine.md:58-61`、`V18__trip_stops_and_eta.sql` | 原票漏填跨阶段新表 `eta_estimate` 与 `trip_stop` 新列归属向 `docs/DATABASE.md` 晋升、以及 ETA 锁序与 `AFTER_COMMIT` 失效约定向 `tickets/STATE.md` 晋升；合入 `main` 时由协调者随评审清单一次性补齐并校验 TOC。
  - **Low（非阻塞，延后至 `eta-0001/02`）** | `CourierPickups.java`、`TripEtaMySqlTests.java` | 建议在后续 `eta-0001/02` 或回归中补充 `loadReturn` / `closeTrip` 对 `eta_estimate` 失效的直接断言。
- **复审结论**：代码实现、并发锁序与 32 项真实 MySQL 验证全部达标；文档与活记忆晋升清单随合入同步闭合，予以放行合入。

## 交接摘要 (UTF-8)

- **目标与基线**：代码从 `cd2b533` 开始，当前分支快进至只包含派工单和 `STATE.md` 的 `04c42cd` 后交付，沿用同一应用及迁移基线。本次数据库变更仅为 `V18__trip_stops_and_eta.sql`。
- **内部入口**：`TripRoutes.confirm` 用幂等键和预期站序版本确认或改序。每个请求站点可含多票，每票一版只属于一个站点。`TripRoutes.skip` 跳过当前版本指定站点。交付事实推进站点状态，站内仍有待送件时该站仍计为一次停靠。`TripEta.current` 供已核对资源权限的服务读取，同时校验当前站序与待送状态。
- **失效与重算**：送达、待返站、实际返站和装车回库在履约事务内更新站点并作废旧 ETA。提交后由应用执行器开启 `READ_COMMITTED` 事务，按最新站序重算。确认、改序、跳站在站序写事务中替换估时，关趟撤下。确认先按包裹 ID 升序锁包裹，再锁配送员和趟次。重算持趟次锁并以普通一致性读核对履约事实。
- **估时参数**：取本单位近 30 天最近最多 1000 条站间样本，站间耗时以同趟相邻有效完成时间计算，仅收录 1 秒至 1 小时的样本并排除目标趟次。窄样本按共同片区、北京时间两小时桶和停靠类型（单票或多票）筛选，少于 5 条时回退至本网点样本，仍少于 5 条存 `UNAVAILABLE`。区间用站间 P20/P80 乘以到目标的剩余路段数，`remaining_stops` 计目标之前的待送站点。
- **下一步**：等待独立审查。接口、收件人查件与前端接入归子票 02，留出数据回放和门槛校准归子票 03。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：
  - 同步 `docs/DATABASE.md`：`V18` 新增 `eta_estimate` 表及 `TRIP_STOP_ITEM ||--o{ ETA_ESTIMATE` 关系；`trip_stop` / `trip_stop_item` 写入归属更新为 `eta` 并补充 `completed_at?`、`area_id?`、`multi_parcel`、`segment_seconds?` 列。
  - 同步 `tickets/STATE.md`：记录 `TripRoutes` 锁序（`operation_receipt → parcel (id 升序) → worker_profile → delivery_trip → trip_stop/trip_stop_item/eta_estimate`）及 `EtaRecalculation`（`AFTER_COMMIT` + `REQUIRES_NEW` + `READ_COMMITTED` 仅锁 `delivery_trip FOR UPDATE → eta_estimate`），履约写事务提交前必须调用 `eta.invalidate`。
