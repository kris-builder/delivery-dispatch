# B 客服契约与可信评测

**所属 Spec** [tracking/0002-recipient-ai-support.md](../../../docs/specs/tracking/0002-recipient-ai-support.md)

**状态** `ready-for-agent`

**前置依赖 / Worktree** 最新 main。与 A 可并行；B 负责 Python 模型配置，只改收件端客服组件，A 负责登录和 Compose。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 B 节为完整验收条件。

## 业务结果

Python 用 Java 真实只读契约回答实际交接、保管方、失败原因及下一步。按交接单修复模型统计和评测隔离。

## 验收场景

- [ ] Java HTTP 集成响应生成可版本化脱敏工具样例并由 Python 消费；保留 12 条真实交接回归及既有断言；覆盖交接、驿站、返站、ETA 和空字段。
- [ ] 对照所有快捷问题补测试。依据显示事件和时间，未接入人工时提供联系或复制摘要，保留现有安全边界。
- [ ] 模型只在多句时尝试并受独立子预算约束；验证全超时、无效排序、跳过、工具拒绝和成功；默认离线报告不覆盖实测，补未见题。记录至少一次真实跨服务问答；不调用外部付费模型。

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
