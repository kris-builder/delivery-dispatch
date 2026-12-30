# 0002 收件人 AI 智能客服（已移除）

Status: removed（ADR-049，2026-12-28：AI 客服整体移除，收件人查件 H5 保留查件、取件码、当前保管方业务联系与签收凭证）

## 移除说明

原 Stage 8 收件人 AI 智能客服（Java 逐票鉴权只读 Facade + 独立 Python `FastAPI + LangGraph` 服务 + SSE 流式入口 + 服务端人工摘要兜底 + 120 用例离线 Eval）已整体移除：

- 删除 Java 客服控制器、内部 Facade、模型网关、HMAC 作用域令牌、`AiSupportProperties` 专属配置与 `ai:support` 熔断资源。
- 删除前端聊天面板与流式请求、`ai-agent-service/` 全目录及部署/CI/评测链路。
- 业务联系查询提取为独立查件服务 `RecipientBusinessContacts`（热线由 `delivery.recipient-contact.service-hotline` 配置），随收件人详情 `businessContact` 返回，不再经客服会话。
- 收件人偏好主动修改表单退役（`PUT /recipient/preferences` 仅本页使用故退役），`homeOnly` 只读回显，保留 `preference_home_only` 列与驿站分拨拦截规则。

保留员工拦截通知 SSE、共享线程池与通用鉴权。收件人查件与业务联系能力见 [0001 收件人查件](0001-recipient-parcel-tracking.md)；移除决策见 [ADR-049](../../ARCHITECTURE.md#决策记录)。原客服规格内容已由本移除说明取代，历史实现以 Git 归档为准。