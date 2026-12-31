# C · 退役模拟短信和推送投影

**状态** `dev-complete`（无容器编译与单测已验证；MySQL 8.4/HTTP 证据待隔离 CI）
**前置依赖 / Worktree** `3ee6c07349da874122bc00438981e2f81a58adc9`；`E:/delivery-db-notify-20261231`
**Source Branch / Source Commit** `scope-20261231/db-notify` / 本票所在提交

## 业务边界

- 移除未被现行前端使用的 `GET /staff/notifications`、MOCK_SMS / MOCK_PUSH 投影及消费者读取手机号；未改变员工 SSE 电商拦截通知。
- Outbox、消息已知类型校验、消费去重、重试、死信重放、签收计费、真实 6h/24h 滞留工单/异常动作、网点和岗位权限保持。
- `V45` 先原子改名退役的 `notify_record`，旧应用应先停写。空库不留空归档；非空的 `archive_v45_mock_notifications` 保留全部行、列、索引和外键。不修改 V1–V42。归档不参与任何业务读写，也不自动删除。数据库管理员需要归档到外部时，另行备份/恢复验证，再依据明确的数据处置授权处理；不可把历史归档当应用业务表。
- MySQL 单个 DDL 原子，整次 Flyway 迁移不是事务。若在停机升级中断，先核对旧名/归档表和版本记录，再按既有 Flyway 修复流程恢复；守卫允许保留已有非空归档，不能通过清空历史修复。[MySQL 8.4 原子 DDL](https://dev.mysql.com/doc/refman/8.4/en/atomic-ddl.html)；[RENAME TABLE](https://dev.mysql.com/doc/refman/8.4/en/rename-table.html)；[预处理 SQL](https://dev.mysql.com/doc/refman/8.4/en/sql-prepared-statements.html)。

## 验收

- 本地：JDK 21 + 已缓存 Maven `-o -B -Dtest=FulfillmentEventConsumerTests,AreaFixedOwnerContractTests,StationScopeContractTests test`，全 Java 及测试源码编译；3 个非容器测试类和 `git diff --check`。
- CI 待跑：V42 非空升级逐列、外键、唯一索引及已处理消息保全；从空库新装无通知表/归档；历史 S6 测试显式验证 V25，不让历史测试依赖最新结构。
- CI 待跑：回滚不留 Outbox；普通消息成功标记；10 个消费者仅生成 1 工单/动作；失效或被替代的提醒不生成；真实异常动作受限失败 3 次，部分工单回滚、权限及成功重放；派费仅一笔及旧通知接口关闭。
- 未启动 Docker/MySQL，未连用户数据库，未推送、未改或合并 main。

## 集成文档待同步

- DATABASE：新装活动模式删除 `notify_record` 和 ER 边；明确可选的 V45 保全归档不计现行业务表。
- ENGINEERING：删除 `GET /staff/notifications` 和模拟通知描述；保留消息及滞留接口。
- MODULES：消息只列真实滞留工单、派费触发、Outbox、去重与重放；历史 tracking Spec 原样。
- 集成统一调整当前 V45 版本标注及变更票/ADR，运行 `node scripts/sync-doc-toc.mjs`。
