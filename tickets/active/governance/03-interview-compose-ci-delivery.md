# F Linux CI、浏览器回归与面试交付

**所属 Spec** [courier/0001-trip-delivery-workbench.md](../../../docs/specs/courier/0001-trip-delivery-workbench.md)

**状态** `ready-for-agent`

**前置依赖 / Worktree** 汇总 A–E 完成后的集成版本。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 F 节为完整验收条件。

## 业务结果

Linux Compose 能无个人密钥验证登录、造数、真实查件和确定性客服；README 首屏可按真实流程演示。G 保留为交接单中的专项实验计划。

## 验收场景

- [ ] 保留后端 verify、JaCoCo、前端检查、Python 测试与确定性评测、目录校验。独立 Compose 冒烟等待五服务，经 nginx 验证，保留脱敏诊断并清理隔离项目。
- [ ] README 记录真实启动、实际截图、复验和现有限制。逐批留证，区分开发自检、独立审查、合批验证、CI、用户亲测与外部依赖。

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
