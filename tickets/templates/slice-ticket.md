# <编号> <切片标题>

**所属 Spec** `<模块>/<编号>`（链接：`../../docs/specs/<模块>/<文件名>.md`）

**状态** `ready-for-agent`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** <前置票或基线分支/SHA；工作树路径与分支>

## 必读范围（精准指针）

- **Spec**：`docs/specs/<模块>/<文件名>.md`（仅读与本切片相关章节）
- **工程规范**：`docs/ENGINEERING.md`（按顶部目录仅读相关行段，如接口/时间/幂等/自检）
- **数据库 / 架构**：`docs/DATABASE.md`、`docs/ARCHITECTURE.md`（按顶部目录仅读受影响表与事务边界）

## 业务结果

<写明谁在什么岗位操作、预期业务结果、关键契约与边界约束。>

## 验收场景

- [ ] <场景 1：操作者、输入、预期 HTTP 响应与持久化结果>
- [ ] <场景 2：权限隔离 / 并发 / 幂等 / 北京时间边界>

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：
- **本轮约束**：
- **下一步**：

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
