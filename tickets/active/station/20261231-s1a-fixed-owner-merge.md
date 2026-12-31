# S1A 固定负责人进入配送片区（33→32）

**所属设计**：`docs/design/20261231-23-table-domain-model.md` 第 3 表。
**状态**：`dev-complete`，待独立审查和 MySQL 8.4 CI，不是 `batch-verified`。
**前置 / Worktree**：9f23ed49c57a96d77325e12e987ad41d61abcd5d；`scope-20261231/s1a-area`。

## 本批变更

- V46 前向将每个 area_duty 的 worker_id 与原北京时间 DATETIME(6) 逐行移入 delivery_area.fixed_worker_id / fixed_owner_updated_at，保留 nullable 空配置。保留网点列与 worker ID 现阶段的真实含义；员工统一是后续 S1C 工作，不抢先更改员工身份。
- 先检查干净 V45 形态、真实同网点配送员、孤儿/重复/错误角色；允许同网点的停用或未绑定账号历史配置，不据此分配新件。复合 FK 保证新写同网点；空值配对 CHECK 保证比较令牌随负责人一起落库。
- 双向逐行核对源/目标与时间，之后才 drop 原表；备份与确认不足则不执行真实迁移。幂等键、HTTP 合同、原版本签名与缓存提交后失效不变，锁序保持回执 → area → worker/account；同片区替班仍先锁 area。新负责人只影响未来件，不回写已指派/已领件。
- 固定负责人读取、普通分派、看板与 demo 切到新字段。重复启动 demo 仅初始化未配置的示例片区。历史 V3/V13.1/V15 测试不再借最新 demo runner 注入旧表；各自显式旧版本与测试专用种子。V1–45 迁移文件未修改。

## 停写、恢复与失败处理

1. 在执行前停所有实例/后台写入并保存可恢复的 V45 完整快照（包含 Flyway 历史）；门禁变更只在隔离合成数据库运行。
2. 检出未知旧配置或已有目标列时，保留源/目标数据，不自动清空或覆盖。不能为了过 V43/V44 的前置保护改写任何历史。
3. MySQL DDL 自动提交。复制发现偏差停止且保留 area_duty；即使校验通过后 DROP 执行失败，也不盲目 repair 或重跑。出现部分迁移必须停写，核查进度及证据，在隔离库成功验证 V45 备份恢复后再回到干净 V45。若切换后已有新写，不得用旧快照覆盖新事实，要另审前向修复或可验证的回迁。
4. 通过实际 MySQL 8.4/Redis 回归及独立审查前不发布。根协调者统一更新权威数据库文档、阶段表数与后续身份迁移约束。

## 验收记录

- **Source Branch / Source Commit**：`scope-20261231/s1a-area`，`ec58b211512aa3c92a079c42229cfddb759ef3a5`。
- **Changed Files**：V46 Java 迁移；AreaFixedOwners、CourierAttendance、StationQueries、WaybillLookup、DemoEmployeeData 与对应资源；固定负责人 HTTP/合成数据库迁移、历史版本 fixtures。
- **Tests / Test Results**：JDK 21/Maven 3.10.1 离线编译 104 主源与 69 测试源；14 个非容器测试类 36/36，通过，其中新增 4 条保护/次序测试。源码 diff 检查与活跃 SQL 旧表引用审查通过。
- **Unverified Items / Blockers**：V46 MySQL 8.4 空库 32 活动表、V45 带数据原时点升级、重复 migrate、历史跨网点/非配送员、目标部分已存在且非空、FK/CHECK、真实 HTTP/Redis 并发、演示重 seed 保全，均待隔离 CI。未启动真实数据库、MySQL 或 Docker，未推送、未变更 main。

## 集成后隔离真库抽验（2026-12-31 15:56 北京）

- 集成基准 f57a8087d1e763601607050b480a802eb7f20003；用户明确允许临时使用 Docker 后，单 JVM 串行共享 MySQL 8.4.13 Testcontainers。`V46FixedOwnerMergeMigrationTests` 5/5、`V47StationConsolidationMigrationTests` 7/7，均零失败/错误/跳过。包含空库、合成历史升级、失败前隔离数据保全。未改用户数据库。
- Docker 仅单个 MySQL 和清理辅助容器；测试结束核对本次精确 ID 并关闭，未关闭其他服务。完整 Redis/固定负责人 HTTP 并发仍待后续综合验证。
