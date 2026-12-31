# V43 退役空表清理

**所需 Spec**：[地址及段码边界](../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md)、[退役收件人端](../../../docs/specs/identity/0002-recipient-accounts-and-access.md)、[ADR-052](../../../docs/ARCHITECTURE.md#决策记录)
**状态**：`dev-complete`，等待真实 MySQL 8.4 CI 与独立审查。
**基线 / Worktree**：`3ee6c07349da874122bc00438981e2f81a58adc9` / `scope-20261231/db-retired`。

## 验收

- [x] `recipient_login_challenge`、`recipient_account`、`area_grid_rule` 没有现行主 Java/Vue 使用；V1–V42 没有改动。
- [x] V43 通过会话临时表的 CHECK 校验三表全空，再用一个 InnoDB DDL 清退；无数据导出或删行操作；已有库须先停历史写入方并备份。
- [x] 已新增真实 MySQL 8.4 测试：空库、V42 运单/履约事件/幂等记录原样升级、每张退役表非空时独立阻断；旧 HTTP 入口继续拒绝，旧版本迁移断言锁定其测试目标。
- [ ] MySQL 8.4 运行及独立审查尚未执行，禁止据此声称真实迁移通过。

## 记录

- **Source Branch / Source Commit**：`scope-20261231/db-retired` / `c55b955aa83e68166ebab4ef0a0a74449ea74ab9`；随后票据提交锁定 V43 测试目标，避免后续迁移干扰 V43 断言。
- **Changed Files**：V43、测试及 DATABASE/ARCHITECTURE/MODULES 与对应 Spec。业务运行代码、V1–V42、原始 main 不动。
- **Tests / Test Results**：JDK 21、Maven 离线 `test`（定向 11 个非容器测试类）退出 0，101 份生产源码、65 份测试源码编译，28/28 通过；TOC 与 Git whitespace 检查通过。
- **Unverified Items / Blockers**：MySQL 8.4 的 V43 空库及升级还未实际运行；没有启动本机 Docker、MySQL 或读取用户历史数据。部署条件、非空停止、失败记录处理与回退见 [V43 升级保护](../../../docs/DATABASE.md#v43-升级保护)。
- **范围外**：旧网格列、GEO 列、趟次/班次/发布历史列、模拟通知、表合并由后续独立批次评估，不由 V43 决定。无偏差。
