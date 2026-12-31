# S1C-2 员工引用收缩 / V49

**状态** `dev-complete`（真实 MySQL 和 runtime 合并验收待协调者）

**前置** `f3f690377c0002a097edf6f871de99153833e4c3` (V46/47/48);
`scope-20261231/s1c-schema`；独立迁移分片，不是可单独部署版本。

## 范围与业务约束

- 11 个旧 worker 外键经唯一 `employee.legacy_worker_id` 显式映射；16 个旧 account 外键（含业财 operator）指向保持原值的 employee ID。12 个重命名列使用 shadow，全部核对后才切换。旧账号与旧 worker 的数值相同不代表同一员工。
- `operation_receipt.actor_id` 保持原值，按 EMPLOYEE（账号）/WEBHOOK（网点）域分别验证，不改历史 command/request_hash/result/事件 details/outbox payload/MQ biz_key。
- 校验原始业务网络、已存在的 V48 完整身份映射、所有 27 FK inventory 和索引；有直接网络/单位列的相关外键升级为 composite FK；索引重建保持顺序、唯一性和名称。固定负责人保留原更新时间及 NULL 对，账务唯一性、正负金额约束及历史状态保持。
- 不以停用、离职、没有登录账号等条件丢弃历史身份。任何无法明确映射、跨网点、未知 actor 域、未知旧 FK/索引形状均阻断。
- S1C-2 runtime 由协调者/另一分片切换；启动 runtime 前必须完成 V48、V49 和匹配应用。

## 验收与恢复

- [x] 迁移及纯测试 Java 21 离线编译，27 FK 全覆盖合成升级测试编译。
- [x] 3 项 V49 Mockito 防御测试，V46/V47/V48 guard 亦通过，共 12/12。
- [ ] 真实 MySQL 8.4：空库 V49 30 active tables；V47→48→49 有数据升级、账号/worker 数值碰撞、WEBHOOK 网点碰撞、逐列映射、历史 JSON/哈希/金额/唯一性/跨网点和脏数据 guard。待协调者集中运行。
- [ ] 与 runtime 及历史业务 HTTP/SQL fixture 集成回归；不准单独部署 V48/V49。
- 升级前完全停写并取得已经验证可恢复的 pre-V48 备份。MySQL DDL 自动提交；多步失败不能依靠事务回滚，不要直接 Flyway repair 后重跑。恢复原备份并对比历史数据、schema version 和 FK inventory 后定位故障重试。
- 此分片未启动 Docker/MySQL，未执行任何真实数据、未推送、未更改 main；不触碰 V1–48 或 authority 文档。

## 记录

- Source Branch: `scope-20261231/s1c-schema`
- Source Commit: `faee94ca043e84664ea4f4fd21e2a82db5124aac`（迁移/合成测试/旧迁移目标固定）
- Changed Files: V49__Contract_employee_references.java, V49EmployeeReferenceMigrationTests.java, EmployeeReferenceContractGuardTests.java, SettlementMigrationTests.java, V38ToV42UpgradeTests.java, WebhookEventMigrationTests.java
- Test Results: `mvn -o -B -ntp test-compile` 成功（107 main / 74 test files）；`mvn -o -B -ntp -DforkCount=0 -Dtest=EmployeeReferenceContractGuardTests,EmployeeIdentityMappingGuardTests,FixedOwnerMergeGuardTests,StationMergeGuardTests test` 成功（12 tests, 0 failures/errors/skipped）。
- Unverified Items / Blockers: 真实 MySQL 的实际 DDL 与数据迁移尚未由本分片执行，协调者集中验证；runtime 不在本分片范围内。

## Review

待独立审查。历史迁移测试保留 V48 目标，因为其验证旧表；混合 StationQueryTests 的当前 runtime 和迁移断言由 runtime 分片协同切换。

## 集成验证（2026-12-31 16:06 北京）

- V48/V49 schema 源 2a3ef55c：用户授权的单个隔离 MySQL 8.4.13，EmployeeIdentityMappingMigrationTests 6/6 与 V49EmployeeReferenceMigrationTests 6/6，空库实际 30 张活动表、27 个 FK 同员工主体、历史错位 ID/原值及异常阻断覆盖。
- 完整 cutover 运行时 a6b3600：11 类真实 HTTP/历史迁移 41/41（首次识别到旧 alias 测试断言错误，4d847b5→a6b3600 改为外显 alias；StationQuery 由于非 fork 执行测试路径改为项目目录复测，未改正确生产逻辑）；原有回执跨版本重放、排班、妥投/回库、登录/权限、派费归属均有对应测试。另17类离线非容器44/44，Vue66/66、类型检查、构建通过；独立静态复核通过。
- 每组仅共享一个隔离MySQL加清理助手，全部相关事件容器已关闭，用户另有 GitHub MCP 容器保留。未访问用户业务数据，未推送或改main，完整远程 CI、Redis并发及浏览器业务验收仍待单独核对。
