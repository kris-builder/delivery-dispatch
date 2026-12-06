# 04 增强 ETA（在途路程联动）与基础/增强收益对比

**所属 Spec** `eta/0001`（链接：`../../../docs/specs/eta/0001-in-transit-delivery-estimate.md`）与 `presence/0001`（链接：`../../../docs/specs/presence/0001-trip-location-and-remaining-route.md`）

**状态** `ready-for-agent`

**前置依赖 / Worktree** 基于 `main`（Flyway 已落地至 `V23`，`TripPresence` 与 `AmapDirections` 剩余路程已合入 PR #27/#28）；独立工作树分支 `codex/eta-s5-04-enhanced-eta-replay`

## 必读范围（精准指针）

- **全局规则与活记忆**：`AGENTS.md`、`tickets/STATE.md`
- **Spec**：`docs/specs/eta/0001-in-transit-delivery-estimate.md`、`docs/specs/presence/0001-trip-location-and-remaining-route.md`（实现决定第 6–7 条）
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、时间约定 L33–L38、自检 L208–L217）
- **数据库 / 架构**：`docs/DATABASE.md`（Redis 与基础 ETA L184–L187）、`docs/ARCHITECTURE.md`（在途查件与估时的故障处理 L84–L89）
- **现状代码**：
  - `delivery/src/main/java/org/example/delivery/eta/TripEta.java`
  - `delivery/src/main/java/org/example/delivery/eta/EtaReplay.java`
  - `delivery/src/main/java/org/example/delivery/eta/EtaDistribution.java`
  - `delivery/src/main/java/org/example/delivery/eta/RouteEstimates.java`
  - `delivery/src/main/java/org/example/delivery/eta/RouteEstimateController.java`
  - `delivery/src/main/java/org/example/delivery/fulfillment/TripPresence.java`（只读引用其剩余路程结果，不改 `fulfillment` 核心写事务）

## 业务结果

1. **增强 ETA 融合计算（不新增表、不改 `pom.xml`、不破坏基础 ETA 独立性）**：
   - 在 `eta` 模块实现增强 ETA 计算（如 `EnhancedEta` 或在 `RouteEstimates` / `TripEta` 侧以向后兼容方式扩展）：
     - 给定某趟次待送包裹，当在途有效点位与高德剩余路径规划返回了同一 `routeVersion`、未过期的 `roadDurationSeconds`（及 `positionCapturedAt`、`calculatedAt`）时，将实时道路行驶时间 + 剩余停靠点服务耗时（复用既有历史样本统计与区间宽度估计，且因道路耗时已知而收窄对应不确定性）融合生成增强 ETA 区间（`etaFrom` / `etaUntil`）与结构化 `basis`（记录增强信号来源、点位采集时刻、站序版本、道路耗时）。
     - 当 Redis 不可用、点位过期、高德算路失败或 `routeVersion` 不一致时，平滑退回基础 ETA（或保留原有基础 ETA 字段与可用性状态），**绝不因地图/Redis 故障导致基础 ETA 不可用**。
     - **隐私与防枚举底线**：收件人查件接口仅暴露可见履约进度与有效 ETA 时段，绝不泄露配送员精确坐标、点位采集详情或高德内部路段信息；仅本网点内部查件/估时接口可查看增强依据。
2. **统一口径回放与基础 vs 增强 ETA 收益对比**：
   - 扩展 `EtaReplay`（复用现有零未来泄漏回放口径，严格仅使用 `calculatedAt` 之前可见的样本与在途信号），在不新增数据库表的前提下（沿用 `eta_estimate.basis_json` 或确定性回放输入快照中的在途信号 `travelDurationSeconds` / `positionCapturedAt` / `routeVersion`）：
     - 同台计算三组指标：**Baseline（静态基线）**、**Basic Dynamic ETA（基础动态 ETA）**、**Enhanced ETA（增强 ETA）** 的 `MAE`（秒）、区间覆盖率（`coverage`）、平均区间宽度（`meanWidthSeconds`），并输出显式增益摘要（如 `enhancedVsBasicMaeGainSeconds`、`enhancedVsBasicWidthDeltaSeconds`、`enhancedCoverage`、`enhancedSampleCount` / `fallbackCount`）。
     - 保持现有异常桶（`RETURNED`、`UNDELIVERED`、`MISSING_DATA`）单列统计与既有回放测试 100% 兼容。

## 验收场景

- [ ] **增强 ETA 正常融合与降级**：有效点位 + 高德路段耗时（同 `routeVersion`）生成增强 ETA 且返回对应增强标记；点位过期、`routeVersion` 失配或高德/Redis 不可用时，优雅退回基础 ETA 且不抛 500。
- [ ] **隐私边界**：收件人估时视图不含配送员坐标、点位采集时间或高德路段细节；跨网点访问内部估时接口被拒绝。
- [ ] **零未来泄漏回放与收益对比**：确定性历史回放与真实 MySQL 8.4 集成测试覆盖：①仅用预测时刻前可见输入，注入未来事件不影响回放结果；②当某条记录缺失在途道路耗时或点位过期时该点平滑退回基础 ETA 并计入 `fallbackCount`；③合成带有不同道路拥堵/距离差异的多站趟次回放样本中，输出完整的 Baseline / Basic / Enhanced 三组 MAE、覆盖率与宽度对比，且 Enhanced ETA 在 MAE 上可稳定优于 Basic ETA。
- [ ] **定向测试与构建**：仅运行 `eta` 与直接关联的定向测试（禁止跑全量 `verify`），输出重定向至 `logs/`，确保退出码 0。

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

- **目标与基线**：从 `main`（V23）交付 Stage 5 增强 ETA 与基础/增强 ETA 收益对比，零 Flyway 迁移、零 `pom.xml` 改动。
- **本轮约束**：严守 `tickets/STATE.md` 锁序、零未来泄漏与收件人隐私边界；不修改 `pom.xml`、`db/migration/` 或 `station/`/`pickupstation/` 文件（并行切片独占）；开发仅跑定向测试并将日志重定向到 `logs/`。
- **下一步**：开发完成后更新本票 `## 验收记录` 与 `## 偏差登记与知识晋升` 并提交分支。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：
