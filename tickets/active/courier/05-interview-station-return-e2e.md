# E 投递失败至实物收回演示

**所属 Spec** [courier/0001-trip-delivery-workbench.md](../../../docs/specs/courier/0001-trip-delivery-workbench.md)

**状态** `ready-for-agent`

**前置依赖 / Worktree** A、C、D；收件人查件与问答依赖 B。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 E 节为完整验收条件。

## 业务结果

两票真实领件后，一票签收，一票联系不上。以独立角色会话贯通配送员、调度员、操作员与收件人。

## 验收场景

- [ ] 失败后仍由配送员保管；关趟和跨网点收回拒绝。操作员扫码后实收转网点、加一笔事件、待返站减一，刷新各端一致。
- [ ] 模拟回包丢失，同键同请求返回原结果且无重复写入；同键改内容和新键重复按契约冲突；实收后才可关趟。
- [ ] 可重放浏览器 E2E，验证 390px 和两个桌面尺寸。保存脱敏 HTTP、写入前后 MySQL 对照、页面截图和恢复方法。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**：
- **复审结论**：

## 交接摘要

- 先用当前实现复现，再补针对性回归。以实际运行证据区分内存、真实服务和外部依赖；使用隔离端口与库，不推送、不合并、不调用付费模型。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。
