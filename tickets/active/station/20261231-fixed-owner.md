# 20261231 修改固定片区负责人（最小运营入口）

**状态** `dev-complete`；真实 MySQL/Redis 与合并后 CI 待验。

**所属 Spec** [station/0001](../../../docs/specs/station/0001-station-areas-and-capacity.md)；用户明确批准此窄功能，不纳入人事管理或其它新增入口。

**前置依赖 / Worktree** `6b737e9` / `E:/delivery-fixed-owner-20261231` / `scope-20261231/fixed-owner`。

## 业务结果及边界

- 网点调度在现有「片区负责人与请假 → 启用片区」点击修改固定负责人；选择有同网点启用配送员身份且 ACTIVE 关联账号的配送员。操作员只读，不增删人员、片区或驿站。
- 新的调度专用 `GET/POST /api/v1/staff/areas/{areaId}/fixed-owner`；服务端权限、网点归属、启用片区、worker_profile 和 employee_account 角色/状态、CSRF 校验。不替换既有地址匹配或已分配运单。固定负责人当天可以请假；实际新件分配仍按「在岗替班 → 在岗固定 → 待分配」。
- 不新建数据库迁移：复用 V2 `area_duty`、`updated_at`（+08:00 更新时间的透明版本令牌，单调推进）及 `operation_receipt`；同键重试返回原结果，不覆盖后续变更。新键提交过期版本 409，同键异参 409，错误目标不写入。未配置的现有启用片区允许首次设置；不新增片区。
- 锁序：先按当前员工核权限/范围，再占位 `operation_receipt` → 目标 `delivery_area FOR UPDATE` → 目标 worker_profile 和 linked account 共享锁 → 写 area_duty；既有入库自动分配持片区共享锁，固定变更不锁或改任何运单行。为避免与替班插入外键的 worker→area 反序，现有替班/清除的 requireArea 改为 FOR SHARE，除此不改请假/替班行为；登记请假只锁 worker、取消只锁 leave，不持片区锁。提交后轮换 `areas:{networkId}` Redis 命名空间，重放不再次更新/轮换。
- 候选列表复用现有 shift-couriers 数据，严格 same-network active courier + ACTIVE role NETWORK_COURIER account；现有无账号/停用人员不再出现在操作候选，历史映射保留。demo 中陈立有关联帐号，未联帐号的刘洋不伪造为可选；不添人事、示例账号或用户数据。

## 验收记录

- **Source Branch / Source Commit**：`scope-20261231/fixed-owner`；实现 `d29377863ccdf50ab6d99b20ff07a86d9999b398`；独立 Review 两条补充回归 `35fdbf464ae0116bc44bdab82ed21c782f3bc19d`。
- **Changed Files**：`AreaFixedOwnerController.java, AreaFixedOwners.java, CourierAttendance.java, StationQueries.java`；`StationQueryPanel.vue, batch1-refinement.test.mjs`；`AreaFixedOwnerHttpTests.java, AreaFixedOwnerContractTests.java`；station/0001 Spec。无 migration、外部接口或其他权威文档更改。
- **Tests / Test Results**：
  - Corretto 21 / Maven 3.10.1 本地缓存：`mvn -B -o -f delivery/pom.xml -Dtest=AreaFixedOwnerContractTests,ExactAddressRuleTests,RecipientRetirementSecurityTests test` 退出 0，101 个生产源/64 个测试源编译，6/6 通过。新 MVC 2 例验证可信员工、ID、版本及 key 传递和非法 ID；非真实库。Review 追加后的 `mvn -B -o -f delivery/pom.xml -DskipTests test-compile` 退出 0，64 测试源再次编译。
  - `npm run build` 退出 0；`node --test tests/batch1-refinement.test.mjs tests/workbenchEntries.test.mjs` 退出 0，9/9；固定负责人前端回归覆盖员工权限分支、分页候选、版本请求、500 后同键重试、成功刷新。
  - Edge 无头打开已打包的真实调度入口，依次点「基础管理 → 片区负责人与请假 → 修改 → 选择 → 保存」， synthetic API 校验版本、Idempotency-Key、CSRF 头，实际列表从小陈刷新到小刘并显示只影响未来新件的提示；退出 0。使用测试替身，非真实账号/库。
  - `git diff --check` 通过；历史 Flyway 文件无差异。
- **Unverified Items / Blockers**：遵循本轮不启动 Docker 的限制，新增 `AreaFixedOwnerHttpTests` 真实库与 Redis 验证未运行。CI 须验证角色/跨网点/停用/错角色/未绑定/缺 CSRF、缓存轮换、实际旧未领与手持快照不变、新入库新负责人、替班/请假优先级、三并发同键与同片区替班、两键同版本竞争、首次设置、后续写入后旧键重放且不回滚。未宣称真实 MySQL 锁行为或持续集成已通过。

## Review / Integration

- 独立静态 Review 对实现 SHA PASS；补充两键同非空旧版本并发仅 1 次 200 + 1 次 409（另有首次 null 版本争抢），以及后续新键生效后旧键返回其原结果、当前 DB/Redis 版本保持新值的测试，见上述 Review SHA（真实库待跑）。
- 集成协调者补 `Integration Branch / Integration Commit / Integration Tests / PR / Merge Commit`；主文档 README/PROJECT/STATE/ENGINEERING 的范围和入口列表由协调者更新，若改含行号目录文档需 `node scripts/sync-doc-toc.mjs`。无需扩展人事、地址或履约状态。

## 2026-12-31 集成验收

- Integration Branch: `scope-20261231/integration`；应用、测试及源票据的验证提交 `03f37de81f3f66b6b362d821f7cdfad0699fae43`。独立复查通过，整合保留 `cherry-pick -x` 来源。
- 集成离线：Node 66/66（14 个测试文件），`npm ci --offline`、`npm run build`（Vue 类型检查与 Vite）、6 个改动 MJS 的 `node --check`、文档 TOC 校验、`git diff --check` 均通过。Corretto 21 / Maven 3.9.16 离线 11 个非容器测试类、28/28，101 个生产源码和 64 个测试源码编译通过。
- 使用独立合成 API 的当前实际前端浏览器渲染验收，已确认调度概览、运单、派费、固定负责人编辑入口、操作员、配送员与驿站显示；非真实数据库 E2E。
- `AreaFixedOwnerHttpTests` 仅编译；全量真实 MySQL/Redis、Compose 与浏览器闭环未运行。本机 Docker 未启动。用户尚未批准本轮远程 CI，PR/合并均待确认，不标记 batch-verified。
