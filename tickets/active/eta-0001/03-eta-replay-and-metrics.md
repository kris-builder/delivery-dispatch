# 03 ETA 历史回放评估与校准指标

**所属 Spec** `eta/0001`（链接：`../../docs/specs/eta/0001-in-transit-delivery-estimate.md`）

**状态** `merged`

**前置依赖 / Worktree** 从已合入 ETA-02 的 `f1009e4` 切出 `codex/eta-03-replay`。

## 必读范围（精准指针）

- **Spec**：`docs/specs/eta/0001-in-transit-delivery-estimate.md`（回放设计、校准集与评估指标）
- **数据库 / 架构**：`docs/DATABASE.md`（L182–L187 估时评估记录）、`docs/ARCHITECTURE.md`（L83–L88）

## 业务结果

1. 实现确定性时间点回放评估器：按日期/趟次严格隔离校准集与评估集，预测时点仅可见当时已发生的输入（禁止未来信息泄漏），标签取 MySQL 已提交有效交付事件的实际时间。
2. 同一批预测时点上对比「固定单站耗时基线」与「基础动态 ETA 引擎」，输出并可复算：点预测 MAE、区间覆盖率、区间平均宽度、可出预测比例（availability ratio）与样本量。
3. 未完成、返站及数据缺失样本与正常评估桶单列统计，提供可复跑合成回放测试与评估报告入口/命令。

## 验收场景

- [x] 使用留出合成历史趟次回放，校准集与评估集按趟次/日期无重叠，且同一组测试输入可重复复算完全一致的 MAE、覆盖率与宽度。
- [x] 未交付、返站及缺样本记录被单列统计，不污染有效交付 MAE 与覆盖率指标。

## 验收记录

- **Source Branch / Source Commit**：`codex/eta-03-replay` / `9252eef`。
- **Changed Files**：`EtaReplay.java` 增加内部只读报告；`TripEta.java` 封存当时可见的校准样本及提交后的回放时点；`TripEtaMySqlTests.java` 增加合成历史和数值断言；本票回填验证记录。
- **Tests / Test Results**：
  - Windows PowerShell、Corretto 21、Testcontainers MySQL 8.4.13，容器参数 `--default-time-zone=+08:00 --innodb-use-native-aio=OFF`。从 `delivery/` 点载 `. ..\scripts\use-local-tools.ps1`；此工作树未自带便携工具，点载 `. E:/delivery-dispatch/scripts/use-local-tools.ps1` 取得 Java 21。
  - 定向执行 `.\mvnw.cmd '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' '-Dtest=*Eta*Tests' test`，退出码 0，9 项通过，见 `logs/eta-targeted-final.log`。先行验收测试的编译阶段按预期报缺少 `EtaReplay`，见 `logs/eta-replay-red.log`。
  - 全量执行 `.\mvnw.cmd '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' verify`，退出码 0，138 项通过，0 失败、0 跳过，并完成后端打包，见 `logs/eta-replay-verify-final.log`。其中 `ETA_REPLAY` 报告的指标与定向日志一致。
  - `git diff --check f1009e4` 退出码 0。
  - 演示只跑合成回放可将测试选择改为 `'-Dtest=TripEtaMySqlTests#replaysCommittedHistoryAcrossDisjointBeijingTripDates'`。定向日志中的 `ETA_REPLAY` 行记录实际数据库查询结果。
  - 开发者自检核对同日不同趟的排除、跨午夜开趟日归组、追加未来及回填旧历史后旧时点预测保持、同一数据库状态重复回放、无校准样本动态不可用以及旧记录缺少快照；核对变更仅涉及 ETA 模块与本票。Flyway V18/V19 内容保持基线版本。
  - ETA-03-REV 返修使用 `pickups.loadReturn` 写入真实装车回库。旧分类在独立 MySQL 8.4.13 上复现 `expected: RETURNED but was: MISSING_DATA`，退出码 1，见 `logs/eta-replay-fix-native-red.log`。核对 `DELIVERY_FAILED` 仅写投递尝试及事件，回站实收前趟次成员保持未闭环。
  - 本轮以 `.\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' '-Dtest=EtaDistributionTests,TripEtaMySqlTests' test` 复测。Docker Desktop 的 WSL 网络锁导致 Testcontainers 的 MySQL 启动挂起，终止该轮，见 `logs/eta-replay-fix-docker.log`。临时副本改用独立 Windows MySQL 8.4.13、会话时区 `+08:00`，保留相同生产源码、迁移、测试和 Maven 参数，仅替换测试数据源连接。替代复测退出码 0，9 项通过，见 `logs/eta-replay-fix-test.log`。工作树的 Testcontainers 配置沿用原样。

  | 方案 | MAE | 区间覆盖率 | 平均宽度 | 可出预测比例 |
  | --- | ---: | ---: | ---: | ---: |
  | 固定单站 | 60 秒 | 100% | 120 秒 | 100%（5/5） |
  | 基础动态 ETA | 30 秒 | 100% | 180 秒 | 100%（5/5） |

  留出趟次共 5 个预测点，有效交付 1、未交付 2、返站 1、缺失 1。两个方案均在同一有效交付点评分。无校准样本用例的动态可用率为 0%，有效交付评分数为 0。
- **Unverified Items / Blockers**：尚无生产历史精度、样本量分布或快照开销测量。合成样本验证流程及数值可复算。等待 ETA-03-REV 定向复审和协调者同步长期规则。

## Review 发现

- **审查者与基线**：ETA-03-REV（Gemini 4 Hydrogen），开发交付基线 `fbc3af6`。
- **有效发现**：
  - Medium · `EtaReplay.classify`：真实装车回库的 `LOAD_RETURNED` / `COURIER_LOAD_RETURNED` 配对被判为缺失。按履约写入值校验合法配对，补真实服务回归。
  - Medium · 本票知识晋升：补齐回放时点的锁序和对外隔离、快照存储与阶段状态的合入同步项。
- **复审结论**：`PASS`（Gemini 4 Hydrogen 对返修提交 `d87da50` 完成定向复审：两项 Medium 阻塞已闭合，真实 MySQL 8.4 定向 9/9 通过，准予合入 `main`）。

## 交接摘要 (UTF-8)

- **目标与基线**：在 ETA-02 合入后的 `f1009e4` 上，用按北京时间开趟日期划分的一日留出组对比固定基线和基础 ETA。跨午夜预测仍归原趟日期。
- **只读入口**：`EtaReplay.evaluate(networkId, holdoutDate)` 读取 MySQL 已提交记录，输出按预测时点排序的明细、校准趟次及日期、站序版本、两种预测、标签、异常桶和指标。示例 Maven 命令见验收记录，日志的 `ETA_REPLAY` 行为 JSON 报告。
- **校准与预测**：同网点最近 30 天、最多 1,000 个可见停靠片段。片段的开趟和完成时间都须早于留出日零点。每次计算只封存一份样本，同批运单共享。待站序及估时事务提交后确认回放时点，随后回放直接读取封存数据。
- **指标口径**：固定基线每段中心值 180 秒，区间 120–240 秒，按到目标为止的段数缩放；动态 ETA 使用 `EtaDistribution`。点预测取区间中点。MAE、闭区间覆盖率、平均宽度按各模型在有效交付桶中可出预测的点计算。可出预测比例以所有评估点为分母。报告同时提供每种方案的可预测数与参与评分数。
- **标签与分桶**：从预测时所属的同趟保管记录关联有效交付事件，取对应交付结果的实际完成时间。最新提交的同趟结果只用于标签和分桶。仍在途、返站和缺少输入或有效交付事实分别计数。
- **下一步**：独立审查及批次集成可复用本票日志与命令。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无。既有估时记录没有封存的样本与提交后时点，归数据缺失；若估时在提交后确认回放时点前已失效，同样归数据缺失。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：
  1. 合入时同步 `tickets/STATE.md`。回放时点由 `AFTER_COMMIT` 触发，`EtaRecalculation.markReplayPoint` 在 `REQUIRES_NEW`、`READ_COMMITTED` 事务内按 `delivery_trip FOR UPDATE → eta_estimate` 加锁，向仍有效的估时回写 `$.replayAt`。`TripEta.findCurrent` 在查询时用 `JSON_REMOVE` 剥离 `replayHistory`、`replaySnapshotId`、`replayAt`，隔离内部快照与对外估时依据。
  2. 合入时同步 `docs/DATABASE.md` L179、L187。复用 `eta_estimate.basis_json` 封存历史评估输入和提交后回放时点，同次估时共享一份快照，沿用 V18 表结构。
  3. 阶段 3 的三张子票全部收尾后，由协调者在合入时同步更新 `docs/specs/eta/0001-in-transit-delivery-estimate.md` 与 `docs/ROADMAP.md` 的阶段状态。
