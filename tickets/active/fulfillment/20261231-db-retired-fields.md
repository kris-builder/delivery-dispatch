# DB-20261231-B 退役字段收口

Status: dev-complete (隔离分支；等待整合远程 MySQL 验证)

- Source Branch: `scope-20261231/db-fields`
- Baseline: `3ee6c07349da874122bc00438981e2f81a58adc9`
- Source Commit: 本票所在提交（Git）；主协调者填集成 commit
- Scope: `V44__Drop_retired_columns`；不修改 V1–V42；不运行用户实际数据库

## 变更 / 保全

- `parcel.grid_code`（新运行时代码已无读写）、`pickup_point.longitude/latitude/fence_radius_meters`（GEO API 已退役）、`delivery_attempt.trip_parcel_id`（V41 已删除目标表）、`parcel_authorization.shift_id/release_id/auto_operation_id`（前两者 V41 已删除目标表，后一列不再用于上门领取）。
- 保持 `RetiredRoutingFingerprint`、`InboundBatches` 和 `InboundReceipts` 旧输入指纹重放算法原样；旧路由码不再落库/参与分区。
- 保留 `parcel_authorization` 的现行驿站许可语义、剩余有效期/人员/最早自取日及历史 HOME_PICKUP USED/REVOKED；改写历史班次引用清空 SQL；替换依赖已清列的 CHECK，保留 STATION_TRANSFER 目标单位/条目非空和关联 FK。历史 HOME 新写入口并不存在。
- `delivery_result.attempt_id` 仍是合法历史业务关联（测试明确保留）；`pickup_reference` 仍用于旧货架历史重放，不动。保留所有其他审计事实与表。
- **升级 fail closed**：8 列逐项检测是否存在非空值，不读取或输出实际值；任一非空则第一条永久 DDL 之前抛异常。特别是 V40 保留的历史 HOME_PICKUP 若引用旧班次/发布/操作则明确阻止迁移。不得以修改值/禁用 CHECK/删历史行绕开；运维需先停所有旧版本写入、做可还原的迁移前备份；如发现历史值，需要人工审阅并另立无损导出和迁移流程。MySQL DDL 非事务，DDL 开始后如有其他故障须按迁移前备份和已执行步骤恢复，不自动 repair。未在用户数据库执行。
- 与 A 的 `AreaRuleHttpTests` 同文件不同位置（A 删 area_grid_rule 布置，B 删 grid_code 的直接 DML/断言），协调者需 cherry-pick 后复核。
- 共享 `docs/DATABASE.md`、`docs/ROADMAP.md`、`tickets/STATE.md` 等由协调者更新：V44 Java 迁移（默认 classpath db/migration），8 个列退役、前置维护及保全限制；37 表计数由 A/C 调整。

## 测试 / 结果

- 历史 `BrandParcelMigrationTests` 和 `PickupPointCoordinatesMigrationTests` 显式 target 20/24，保留当时增加列、约束和历史升级的原断言；新增 `RetiredColumnsMigrationTests` 验证最新空库、V42 安全数据升级与 8 项非空值同时存在时阻断和保全（仅真实 MySQL CI 待跑）。
- 当前 HTTP 测试不再写旧列，去除 grid_code 直接查询，保持精确地址、旧指纹重放、品牌及保管断言，并查列已不存在。
- 离线运行 `mvnw.cmd -o -B -ntp -Dtest=RetiredColumnsGuardTests,ParcelStateMachineTests,AreaFixedOwnerContractTests test`；JDK 21，5/5 测试通过（新增 guard 2、状态机 1、固定负责人合同 2），0 fail/error/skip，102 个 main、66 个 test 源已编译。
- Blockers / Unverified: 真实 MySQL 8.4.13 迁移、Spring Boot 打包发现 Java migration、真实 HTTP 与全部回归由已获授权的远程 CI 验证，未启动本机 Docker。
