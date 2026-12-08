# 可观测性口径与样例

审查轮 R10 整改：把「trace 怎么透传、指标怎么看、滞留怎么报警」写成可复跑口径，而不是口头承诺。

## Trace 透传

- 入口：网关/控制器为每个请求生成或沿用 `X-Trace-Id`（32 位 hex），MDC 贯穿日志；
- 跨线程：三个有界池（batchInbound / externalWebhook / crossLanguage）均 MDC 装饰，异步日志不丢 trace；
- 跨语言：Java `AiSupportGateway` 以 `X-Trace-Id` 调 Python，Python 结构化日志回带同 trace；
- 落库：`parcel_event` / `outbox_message` 带 trace_id 列，业务事实可反查请求。

复跑：任意响应头取 `X-Trace-Id`，在 `logs/review-backend.log` grep 同值可见整链。

## 治理指标端点

`GET /api/v1/staff/governance/metrics`（调度/操作员权限）返回：

- `threadPools`：三池 core/max/queueCapacity/activeCount/queueSize/rejectedCount；
- `sentinelResources`：六资源（inbound:scan / tracking:recipient / webhook:intercept / settlement:query / ai:support / pickup:verify）passed/blocked/degraded 计数；
- 压测前后快照落 `perf` 输出目录 `metrics-before.json` / `metrics-after.json`，差值即本轮放行/限流。

样例（2026-12-08 review 栈，核心+突刺两轮压测后累计快照节选；完整 JSON 见 `perf/jmeter/runs/20261208/`）：

| 资源 | passed | blocked | degraded |
| --- | ---: | ---: | ---: |
| inbound:scan | 212 | 0 | 0 |
| tracking:recipient | 212 | 0 | 0 |
| settlement:query | 312 | 200 | 0 |
| webhook:intercept / ai:support / pickup:verify | 0 | 0 | 0 |

| 线程池 | core/max | queueCapacity | active | queueSize | rejected |
| --- | --- | ---: | ---: | ---: | ---: |
| batchInboundExecutor | 4/8 | 128 | 0 | 0 | 0 |
| externalWebhookExecutor | 2/4 | 256 | 0 | 0 | 0 |
| crossLanguageExecutor | 2/4 | 64 | 0 | 0 | 0 |

读法：settlement 的 200 blocked 即突刺轮 Sentinel 限流放行 100/拦截 200 的预期结果（HTTP 429，零 5xx）；计数为进程启动以来累计，压测前后快照差值才是单轮增量。

## 滞留与补偿报警

- Outbox relay 周期 poll，失败写 WARN 日志（`Outbox poll failed`）并保留消息待重试；
- 结算对账差异入 `settlement_reconcile_diff`，台账页可见差异行；
- 演示期不接外部 Alertmanager；生产替换点：relay 失败计数与 diff 行数暴露为 Prometheus gauge（保留项）。

## 日志口径

- 统一 `traceId=` 字段；业务异常 ERROR 带 requestId 与异常类名（Problem JSON 同 requestId）；
- 压测期间 5xx 为零是门禁项，任何 ERROR 行都可在 result.jtl 对应样本反查。