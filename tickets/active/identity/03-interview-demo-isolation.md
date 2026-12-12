# A 演示环境隔离与复现

**所属 Spec** [identity/0002-recipient-accounts-and-access.md](../../../docs/specs/identity/0002-recipient-accounts-and-access.md)

**状态** `ready-for-agent`

**前置依赖 / Worktree** 最新 main。与 B 并行。A 负责 Compose、Java 演示身份及前端登录，B 负责 Python 模型配置和客服。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 A 节为完整验收条件。

## 业务结果

独立演示栈能从空库启动、检查和恢复。标准收件人 challenge 按浏览器和白名单合成账号隔离。Swagger 与演示快捷入口按明确开关启用，运维接口及 AI 凭据保留严格边界。

## 验收场景

- [ ] 移除全局最新 OTP；两独立会话及错误挑战、过期、重用、普通环境、匿名和员工运维访问均需 HTTP 取证。
- [ ] 本机随机配置初次生成、复用及校验；Compose 健康等待，允许显式代理传入 AI，常规环境无演示凭证与入口。
- [ ] 验证空库、重跑、部分装载恢复、改端口、跨北京时间自然日；保护用户继续操作，区分合成约定与直接走业务 API 的履约。点击凭证并校验返回。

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
