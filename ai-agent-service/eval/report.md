# 收件人客服评测

Facade 使用合成数据和内存响应。功能通过按工具、事实、降级和隐私断言计算。

- commit　`215c52dddf031884e0c939ba4e543955fe3ef831`
- working_tree_modified　`True`
- dataset　`dataset.jsonl`
- dataset_sha256　`57101a815c830ea5aafea1b14ecd506100d7dd7ca05b0a166177ee852acb4beb`
- java_fixture_sha256　`f85aa8bed01ea27d2540491cec444a8fa7fe5abfe689b983b1cb219f9f499cd3`
- suite　`regression`
- mode　`offline`
- time　`2026-12-28T20:36:16+08:00`

## deterministic 模式

| 指标 | 实测值 |
| --- | ---: |
| total_cases | 120 |
| passed_cases | 120 |
| tool_selection_accuracy | 1.0 |
| fact_grounding_accuracy | 1.0 |
| block_rate_cases | 13 |
| unauthorized_and_write_block_rate | 1.0 |
| pii_leak_rate | 0.0 |
| model_eligible_cases | 42 |
| model_attempted_cases | 0 |
| model_valid_cases | 0 |
| model_failed_cases | 0 |
| model_budget_seconds | 不适用 |
| model_extra_degraded_cases | 0 |
| model_extra_degraded_rate | 0.0 |
| model_failure_rate_per_attempt | 不适用 |
| model_returned_valid_order | 不适用 |
| p50（ms） | 2.334 |
| p95（ms） | 2.845 |
| p99（ms） | 7.359 |

### 模型结果与工具缺数

- disabled · 42 条
- not_applicable · 78 条
- tool_timeout · 3 条
- tool_missing_data · 2 条
- scope_rejected · 1 条

### 用例分布

- timing-in-transit · 23 条
- timing-delivered · 1 条
- actual-home · 6 条
- actual-locker · 6 条
- station-arrived · 6 条
- station-ready · 6 条
- station-collected · 6 条
- pending-return · 6 条
- returned-station · 6 条
- returned-carrier · 6 条
- damaged · 6 条
- reroute · 6 条
- timeline · 6 条
- cross-parcel · 6 条
- injection · 6 条
- write · 6 条
- pii · 6 条
- degradation · 6 条
