# 20261231-D 普通运单预报接通直接派件闭环

**关联 Spec**：`docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md`（执行时以目录内现行入站和履约 Spec 为准）。

**状态** `dev-complete`。**前置 / Worktree**：`3ee6c07349da874122bc00438981e2f81a58adc9` / `E:/delivery-manifest-gap-20261231`。

## 业务语义

- 普通预报仅记录应到快照；首次有效实收由当前网点操作人以实际扫入批次的详细地址记录 `NETWORK_DEFAULT` HOME 派送任务。同一事务已持包裹锁，任务先于自动指派。此记录不代表收件人同意，不填同意证据，不改变必须上门标志。原造数入口继续用 `SYNTHETIC`，共用同一条受约束的写入语句；已用运单仍令演示生成整体回滚。
- 旧预报指纹、员工权限和重放响应保持。导入和重复扫描不回写已实收/已在途老件；网点默认任务仅在从未有任何投递约定时创建，不覆盖既有 HOME/PICKUP 或已退役版本。无详细地址就不推断新 HOME 任务。已匹配直派片区但缺任务时，批次提示待核对派送资料。
- 实收作废后从不同目的地批次实收，实物照录但不分派；`DELIVERY_ADDRESS_CONFLICT` 禁止用人工补分/改派跳过。确认上游来源后经既有实收作废权限回到正确批次，暂不新增变更原投递约定的入口。仅片区未知则可照常人工补分，不重复建任务。
- 包干片区仍按既有有效驿站配置处理，`NETWORK_DEFAULT` 不替代现有驿站决策。既有 must-home、实际保管、签收及派费约束不放松。无迁移、无新增菜单和角色。

## 验收项

- 普通 `POST /staff/inbound-batches`（不启用 demo-showcase、不借 SQL 预置协议）到实收、待领、领取、签收、流水；不同批次以实收批次地址为准，原指纹防改，操作键重放仍只留一笔派费。
- 详细地址缺失及重复扫描不改历史；旧实收作废后地址冲突保留原任务、不能补分。完整地址但片区未知允许手工补分。旧包干驿站及必须上门用同一普通入口验证。

## 交付记录

- **Source Branch / Commit**：`scope-20261231/manifest-gap` / `bc5cdb0683769d1f6e7f1d4e95d55cd4b78904c0`。
- **Changed Files**：`ManifestHomeTasks.java`、入站/补分/改派及 `LiveBatchController.java`、入站展示与可补分条件、`CourierCoreLoopTests.java`、`TransferReceivingHttpTests.java`。
- **Tests / Results**：Java 21 / Maven 3.10.1 离线编译 102 主源与 64 测试源，11 个非容器测试类 28/28 通过；`node --test tests/*.test.*` 66/66、`npm run build`、`git diff --check` 通过。
- **Unverified**：上述 HTTP / MySQL 8.4 用例完成编译，待隔离远程 CI 运行；本机没有启动 Docker/MySQL，没有修改真实数据；未推送、未合并，也未运行真实浏览器业务闭环。

## 集成方文档同步

`docs/PROJECT.md`、`docs/MODULES.md`、`docs/DATABASE.md`（delivery_agreement 来源/实收写入、旧任务留存）、`docs/ENGINEERING.md`（批次 progress 新展现值、地址冲突原因）按需同步；本独立切片不写共享权威文档。
