# 业务监控与 Prometheus / Grafana 接入说明

本项目已内置两层可观测能力：

1. **轻量零依赖内置面板（默认启用）**：网点调度员登录 PC 控制台后，切换左侧 **「监控演练」** 页即可查看业务指标、Sentinel 与线程池治理状态、Outbox 积压和 DLQ；启用隔离演示配置后可暂停/恢复消息投递、模拟重复投递并执行履约一致性巡检。
2. **标准 Prometheus / Grafana 外挂（可选）**：
   - 后端已在 `/api/v1/system/prometheus` 暴露全部 Micrometer 与业务指标（`delivery_inbound_scans_total`、`delivery_courier_outcomes_total`、`delivery_pending_area_parcels`、`delivery_pending_return_parcels`、`delivery_outbox_pending_messages`、`delivery_outbox_dlq_messages`、`delivery_outbox_consume_lag_seconds`、`delivery_pickup_guard_fallbacks`、`http_server_requests_seconds_bucket`）。
   - 该端点受 `NETWORK_DISPATCHER` 会话鉴权保护；如需外接独立 Prometheus/Grafana，可导入本目录下的 `grafana-dashboard.json`，并按内网安全策略通过受控代理提供抓取凭据。
