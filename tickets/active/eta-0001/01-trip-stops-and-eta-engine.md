# 01 趟次停靠顺序与基础动态 ETA 引擎

**所属 Spec** `eta/0001`（链接：`../../docs/specs/eta/0001-in-transit-delivery-estimate.md`）

**状态** `in-progress`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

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

- [ ] **3 站前估时与同站多票合并**：本趟已领件且目标前有 3 个不同停靠站（其中某一站含 2 票）时，生成与实际 `route_version` 一致的 `[eta_from, eta_until]`、非空 `calculated_at`、`remaining_stops = 3` 及可核对 `basis_json`。
- [ ] **动态重算与失效边界**：任一前序站完成、路线改序（`route_version` 递增）、跳站，或目标包裹已交付/进入待返站后，旧版本 `eta_estimate` 被作废；仍待送则按新版本重算，否则不再保留活跃估时。
- [ ] **回退与 `UNAVAILABLE` 及跨午夜**：历史样本不足时按级回退，仍不足时显式返回 `UNAVAILABLE`；预测窗口跨越北京时间 00:00 时日期与 `+08:00` 时间正确。
- [ ] **真实 MySQL 并发与锁序**：在独立 MySQL 8.4（`--innodb-use-native-aio=OFF`）验证多站重算、交付并发不违反锁序且不阻塞主履约事务。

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

- **目标与基线**：从 `main` 起独立 worktree `codex/eta-01-engine`，落地 `V18__trip_stops_and_eta.sql`、`trip_stop`/`trip_stop_item`/`eta_estimate` 及 `org.example.delivery.eta` 核心引擎。
- **本轮约束**：全链路北京时间 `+08:00`；只占 `V18`；遵循 `tickets/STATE.md` 锁序与 `READ_COMMITTED`；测试输出重定向到 `logs/*.log`。
- **下一步**：完成编码与真实 MySQL 验证后更新本票并停留在分支等待独立 Review。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
