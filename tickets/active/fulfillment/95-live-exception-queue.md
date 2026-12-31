# 历史待返站展示收口：当前异常工作队列

**状态**：`dev-complete`，等待真实 MySQL 8.4 CI 与独立审查。
**基线 / Worktree**：`3ee6c07349da874122bc00438981e2f81a58adc9` / `scope-20261231/db-queue`。
**契约**：[调度与统一追溯](../../../docs/ENGINEERING.md#核心接口目录)。

## 业务结果

- 总览待办按当前 OPEN DELIVERY_PROBLEM 与入站隔离查询；实际履约 `displayState` 与 `queueKind` 分离，保持实际保管者。
- 手持受阻提示联系配送员及本人回库；仅已回本网点问题件提供处理入口；保留隔离核对入口。数据库读侧使用 EXISTS 防重复，严格网络归属，无新增写入或权限变更。
- 旧 PENDING_STATION_RETURN 可历史追溯，非零历史指标可下钻；普通状态筛选、零历史徽标不再出现。监控已存在的 OPEN 指标改成正确名称并链接总览，不再指向旧状态。

## 验收

- [x] 新增真实库查询夹具覆盖手持/回站、已解决排除、重复问题只出一票、跨网点隔离与现行隔离；保留历史状态读取断言与 EXPLAIN ANALYZE。
- [x] 前端 66/66、生产构建和 E2E 脚本语法检查通过；初次失败是新测试误写旧按钮文案，修正测试后全绿。
- [x] 离线 Java 28/28，最终 101 主源码和 64 测试源码编译通过；文档 TOC、diff whitespace 检查通过。
- [ ] 本机数据库/Docker 未启动；真实 MySQL 8.4 查询和完整浏览器闭环未实际运行，须远程 CI。

## 审计留痕

- 旧性能套件 `perf/run-experiments.ps1` 仍直接调用历史 Runner，其中 V41 已删除表的 SQL 无法在当前库执行。旧实测应保留在对应历史版本，不声称当前可复现。当前 JMeter 员工查询与片区专项实验需另验，避免混用历史数字。
- `scripts/seed-planning-draft-demo.ps1` 及 `scripts/seed-home-delivery-agreements.sql` 为一对旧规划演示，现行文档未引用；可归档，不重写历史演示。
- 现有旧角色、旧 URL 的拒绝覆盖/历史迁移夹具应保留。以上脚本审计不在 E 的修改范围。
