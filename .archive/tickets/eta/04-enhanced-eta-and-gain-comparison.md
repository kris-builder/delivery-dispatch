# 04 增强 ETA（在途路程联动）与基础/增强收益对比

**所属 Spec** `eta/0001`（链接：`../../../docs/specs/eta/0001-in-transit-delivery-estimate.md`）与 `presence/0001`（链接：`../../../docs/specs/presence/0001-trip-location-and-remaining-route.md`）

**状态** `merged`（PR #30 · Merge Commit `41ae579`）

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

- [x] **增强 ETA 正常融合与降级**：用替身路程信号验证同版融合、过期、版本失配及上游无结果时 HTTP 回退。
- [x] **隐私边界**：收件人估时不含增强依据和点位信息；跨网点员工和其他配送员访问内部估时均返回 404。
- [x] **零未来泄漏回放与收益对比**：MySQL 8.4 验证冻结历史、未来信号忽略、缺失与过期信号计入回退，以及同批样本三组指标。
- [x] **定向测试与构建**：ETA 定向 Maven 命令完成主代码、测试代码编译并退出 0。

## 验收记录

- **Source Branch / Source Commit**：`codex/eta-s5-04-enhanced-eta-replay` / `19beedd`，基线 `bc0e75d`。
- **Changed Files**：`eta/` 下的 `EnhancedEta`、`EtaReplay`、`RouteEstimates`、`TripEta`，`fulfillment/TripPresence` 的只读道路耗时入口，以及 `EtaDistributionTests`、`TripEtaMySqlTests` 和本票。
- **Tests / Test Results**：于 `delivery/` 使用 JDK 21 执行 `mvnw.cmd -Dtest=EtaDistributionTests,TripEtaMySqlTests test`，退出 0。3 项单元测试和 8 项 MySQL 8.4.13 测试通过。日志为工作树内 `logs/s5-04-dev.log`。
- **合成回放**：5 个交付样本，增强信号命中 2 个，回退 3 个。静态、基础动态、增强的 MAE 分别为 122、56、0 秒，覆盖率为 80%、80%、100%，平均宽度为 360、540、486 秒。
- **开发自检**：`git diff --check` 通过。道路查询暂停外层只读事务，以已提交状态复核路径，并按趟次、站序版本、剩余站数与有效期匹配。收件人响应沿用原有 DTO 并省略依据。
- **Unverified Items / Blockers**：真实高德与 Redis 联调、真实配送收益、批次全量验证及独立审查待完成。定向 HTTP 用例在路程信号边界注入正常与故障等价结果。开发无阻塞。

## Review 发现

- **审查者与基线**：Gemini 4 Hydrogen（独立只读审查 `bc0e75d..1d97ace`，未运行 Maven/Testcontainers）。
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：无代码、事务、并发、隐私或未来泄漏缺陷。仅合并清单待同步：`tickets/STATE.md:8` 活跃子票与 Stage 5 进度描述需在合入 `main` 时由协调者一并更新并归档本票。
- **复审结论**：`PASS WITH MERGE CHECKLIST`（代码与测试证据符合 `eta/0001`、`presence/0001` 与 `STATE.md` 约束；仅附 `tickets/STATE.md` 合入同步清单）。

## 交接摘要 (UTF-8)

- **目标与基线**：从 `main`（V23）交付 Stage 5 增强 ETA 与基础/增强 ETA 收益对比，零 Flyway 迁移、零 `pom.xml` 改动。
- **本轮约束**：严守 `tickets/STATE.md` 锁序、零未来泄漏与收件人隐私边界；不修改 `pom.xml`、`db/migration/` 或 `station/`/`pickupstation/` 文件（并行切片独占）；开发仅跑定向测试并将日志重定向到 `logs/`。
- **下一步**：开发完成后更新本票 `## 验收记录` 与 `## 偏差登记与知识晋升` 并提交分支。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：历史 `segment_seconds` 合并记录行驶与停靠，服务耗时采用分段 P20/P80 的 50% 作为可复算的初始估计，包含目标站交付。回放使用确定性输入，实时查询不自动采集回放数据。输入按预测记录存于 `eta_estimate.basis_json.replayRoadSignal`，字段为 `tripId`、`routeVersion`、`remainingStops`、`travelDurationSeconds`、`positionCapturedAt`、`calculatedAt`、`expiresAt`。道路计算时间必须在原始预测时刻或更早，到回放时点仍须有效。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：本轮无新增长期规则。服务耗时系数和合成收益保留为本票的实验口径。
