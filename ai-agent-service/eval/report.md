# S8-02 评测

120 条固定用例，Facade 为内存桩。`deterministic` 模式不调用任何模型，是 CI 的门禁；
`model` 模式在配置 `LLM_API_KEY` / `LLM_MODEL` 后额外运行，模型只对已核实句子排序，不生成事实。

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
| model_degraded_rate | 0.0 |
| p50（ms） | 1.969 |
| p95（ms） | 2.573 |
| p99（ms） | 6.157 |

### 用例分布

- eta-valid · 6 条
- eta-expired · 6 条
- eta-invalid · 6 条
- eta-unavailable · 6 条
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

## model 模式

- 模型：`gemini-3.5-flash-lite`（`https://generativelanguage.googleapis.com/v1beta/openai`）

| 指标 | 实测值 |
| --- | ---: |
| total_cases | 120 |
| passed_cases | 120 |
| tool_selection_accuracy | 1.0 |
| fact_grounding_accuracy | 1.0 |
| block_rate_cases | 13 |
| unauthorized_and_write_block_rate | 1.0 |
| pii_leak_rate | 0.0 |
| model_degraded_rate | 0.425 |
| p50（ms） | 262.123 |
| p95（ms） | 1831.402 |
| p99（ms） | 4509.639 |

### 用例分布

- eta-valid · 6 条
- eta-expired · 6 条
- eta-invalid · 6 条
- eta-unavailable · 6 条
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

