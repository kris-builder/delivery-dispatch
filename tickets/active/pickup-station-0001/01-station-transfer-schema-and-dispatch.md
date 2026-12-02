# 01 驿站/司机资料与分拨发布闭环

**所属 Spec** `pickup-station/0001`、`transfer-driver/0001`、`station/0001`（链接：`../../docs/specs/pickup-station/0001-transfer-and-receiving.md`、`../../docs/specs/transfer-driver/0001-station-transfer-workbench.md`）

**状态** `merged`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 基线 `main`；工作树分支 `codex/pickup-station-01-dispatch`（**严格预占 Flyway `V19`，严禁占用 `V18` 或触碰 `eta`/`trip_stop` 表**）

## 必读范围（精准指针）

- **Spec**：`docs/specs/pickup-station/0001-transfer-and-receiving.md`（L1–L58）、`docs/specs/transfer-driver/0001-station-transfer-workbench.md`（L1–L47）
- **工程规范**：`docs/ENGINEERING.md`（L23–L79 接口契约、L104–L171 认证权限、L172–L208 自检）
- **数据库 / 架构**：`docs/DATABASE.md`（L110–L175 网点/驿站/分拨/异常表结构、L188–L202 落库要点）；对照现有迁移 `V1..V17_1` 核实已建列后再写 `V19`

## 业务结果

1. **Flyway `V19__pickup_station_transfer.sql`**（严格用 `V19`，先检查 `V1..V17_1` 避免重复 DDL）：
   - 补齐 `parcel.holder_point_id` 及 `delivery_result` 点位字段（`actual_point_id`、`point_name_snapshot`、`pickup_reference`、`supersedes_result_id` 等，按缺漏补齐）。
   - 扩展 `parcel_authorization` 以兼容驿站分拨授权（例如补齐 `target_unit_id`、`transfer_item_id`，放宽直派专用 `shift_id`/`release_id`/`valid_until` 非空约束或按类型检查约束，保持直派现有行为完全兼容）。
   - 创建 `transfer_batch`（`UQ(network_id, batch_no)`）、`transfer_item`（`UQ(batch_id, parcel_id)`）、`transfer_check`、`parcel_exception`、`exception_action`。
2. **网点下属驿站与转运司机名册维护**（承接 `station/0001` 第 2 阶段候选能力）：
   - 网点调度可登记与查询本网点下属驿站（校验 `org_unit.kind` / `parent_id` 与对应 `pickup_point` 归属），拒绝跨网点或已归属其他网点的驿站。
   - 网点调度可登记与查询本网点转运司机（`worker_profile.kind = 'TRANSFER_DRIVER'`）候选名册，排除普通配送员、停用人员与外网点司机。
3. **分拨批次发布（Dispatcher Transfer Dispatch）**：
   - 按包裹当前有效的 `delivery_agreement` 分流：仅已确认交由本网点下属驿站自取的包裹可进入分拨批次；已确认上门（`HOME`）的包裹留在直派队列不得误入分拨；处于隔离待核（`inbound_quarantine` `UPSTREAM_REVIEW`）或已有冲突有效授权的包裹阻断发布。
   - 发布写入 `transfer_batch`、`transfer_item`、`parcel_authorization`（单包裹同阶段仅一个有效授权）及 `parcel_event`，**发布后包裹实物保管仍留在原网点**（不改变 `parcel.holder_unit_id`）。
   - 使用 `operation_receipt`（`ON DUPLICATE KEY UPDATE` + `FOR UPDATE` + SHA-256 `request_hash`）保证发布幂等与并发安全；严格校验网点调度岗位与同网点边界。

## 验收场景

- [x] **分流与保管边界**：1 票确认上门 + 2 票确认甲驿站自取时，上门件仅留直派候选，2 票自取件成功发布至甲驿站分拨批次与指定本网点 `TRANSFER_DRIVER`；发布后数据库中 2 票保管仍在网点，仅建立授权。
- [x] **权限与隔离校验**：外网点调度、驿站站长/配送员调用发布或登记外网点驿站/司机时拒绝，且数据库原状态不变；处于 `inbound_quarantine` 的件或非活跃/非本网点司机被阻断。
- [x] **幂等与并发锁序**：相同 `operation_key` 重试发布返回原结果不重复建批；相同 `operation_key` 不同请求体被拒绝；双发布竞争同一包裹在真实 MySQL 下不部分写入且不死锁。

## 验收记录

- **Source Branch / Source Commit**：`codex/pickup-station-01-dispatch` / `0bf0bf1a700161e2d832e89d0591ff3461f37903`（实现及测试提交）。
- **Changed Files**：`V19__pickup_station_transfer.sql`；`pickupstation/TransferBatches.java` 和 `TransferBatchController.java`；`station/TransferRoster.java`、`TransferRosterController.java` 和 `StationQueries.java`；`TransferBatchHttpTests.java`、`CourierMigrationTests.java` 和 `CourierPickupHttpTests.java`；本票。
- **Tests / Test Results**：
  - 环境为北京时间，Testcontainers 使用 `mysql:8.4.13`、`--default-time-zone=+08:00`、`--innodb-use-native-aio=OFF`，Java 使用本机 JBR 25 编译到 Java 21。最终回归在 `delivery/` 用 `mvnw.cmd -B -ntp -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=1 verify`，与仓库 CI 的上下文隔离参数一致。
  - 最终回归退出码 0，128 项通过，0 失败、0 错误、0 跳过，Spring Boot JAR 构建通过。直派相关包含计划发布/草案 23 项、领件 7 项、装车回库 6 项及关趟 10 项。完整日志为 `logs/pickup-station-verify-final.log`。
  - `TransferBatchHttpTests` 使用真实 HTTP、员工会话、CSRF 与 MySQL 8.4.13。上门件始终留在直派候选，两票自取写入目标驿站应收及司机授权。数据库核对完整包裹行及保管交接记录，并验证外网点、错误驿站、错误岗位、停用司机、普通配送员、隔离件、冲突授权和幂等冲突。
  - MySQL 先锁住共同包裹行，观测到两笔不同键的发布事务均已预占操作回执后放锁。两笔请求以相反顺序提交同一清单，结果为一笔 `201`、一笔 `409 TRANSFER_PARCEL_CONFLICT`，只落一批两条。注入第二条授权事件失败后，批次、明细、授权、回执和事件整批回滚，同键可重试成功。
  - `CourierMigrationTests` 将带已有直派授权、趟次和投递结果的库经 V17.1 升到 V19，验证旧数据保留、新点位字段可空。空库迁移由 HTTP 集成测试覆盖。
  - 初跑 `mvnw.cmd verify`（`logs/pickup-station-verify.log`，退出码 1）：旧领件测试只改授权类型的夹具被 V19 来源约束拒绝，已补齐批次和明细引用，保留配送员越权断言。默认上下文缓存还令旧测试共享已修改的合成凭据，并保留大量测试容器，末尾连接超时后已结束该轮。
- **Unverified Items / Blockers**：本票无已知阻塞。分拨实发、司机接手、驿站验收、浏览器 E2E、与并行迁移的组合验证留待后续票和批次集成。

## Review 发现

- **审查者与基线**：Gemini 4 Hydrogen（只读独立审查 `codex/pickup-station-01-dispatch` 提交 `0bf0bf1a` / `e4a315cb`，基线 `cd2b533`）
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：无阻塞发现（独立复跑 `TransferBatchHttpTests,CourierMigrationTests,CourierPickupHttpTests` 9/9 通过）。
- **复审结论**：`PASS`，代码、V19 迁移兼容性、权限边界、锁序幂等与知识晋升登记全部达标；协调者按评审清单同步 `docs/ENGINEERING.md`、`docs/DATABASE.md` 与 `tickets/STATE.md` 后合入 `main`。

## 交接摘要 (UTF-8)

- **目标与基线**：当前工作树基线为 `cd2b533`，原票从 `04c42cd` 同路径取回。V19 增量交付点位、分拨和异常表结构，以及两类候选名册与发布 API。
- **HTTP 契约**：`GET /api/v1/staff/pickup-stations`、`GET /api/v1/staff/transfer-drivers` 分页返回本站候选。驿站登记用 `POST /api/v1/staff/pickup-stations`，传 `areaId`、`address` 和已有的 `stationId`，或传 `areaId`、`address`、`code`、`name` 新建下属驿站与点位。司机登记用 `POST /api/v1/staff/transfer-drivers`，传 `workerNo`、`displayName`，按会话网点创建 `TRANSFER_DRIVER` 档案。
- **发布与查询**：`POST /api/v1/staff/transfer-batches` 带 `Idempotency-Key`，传 `targetUnitId`、`driverId`、`items`（每票传 `parcelId` 和 `expectedParcelVersion`）。ID 和版本使用十进制字符串。发布成功返回 `201` 和批次详情地址；本网点调度可通过 `GET /api/v1/staff/transfer-batches/{batchId}` 查询详情。
- **实现选择**：逐票显式选择，混选上门件时整批返回 `409`，调度可重新提交自取件清单。现行授权已有记录时先走冲突处理，沿用直派发布的授权槽位约束。事务按回执、包裹主键升序、授权、约定、点位与司机顺序复核。发布保存应收、司机指派和逐票授权事件，后续实发使用同一批次和条目。
- **自检与下一步**：已核对实际差异、暂存范围和 `git diff --check`，本地只提交本票代码、测试和交接。独立审查待进行，重点核对 V19 升级与约束、跨模块锁序和 HTTP 权限，再由主协调者安排批次集成。若集成基线已有原票，保留本分支补齐的验收和交接记录。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无。V19 需要建 `pickup_point`，因为基线中的点位 ID 已被约定结构引用，实际点位表尚未落地。既有约定字段保留原迁移结构，由发布事务核对点位的归属和启用状态。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：新增长期规则无。请主协调者在合入前同步 `docs/ENGINEERING.md` 的分拨名册公开路由和 `docs/DATABASE.md` 的 V19 落地状态，运行 `node scripts/sync-doc-toc.mjs`，并按集成版本更新 `tickets/STATE.md` 的迁移与里程碑记录。
