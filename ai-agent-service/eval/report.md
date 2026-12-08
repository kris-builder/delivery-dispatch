# S8-02 离线评测

契约层：内存 Facade 桩 + 确定性合成器，考核工具选择/事实接地/越权拦截/PII 零泄漏，不代表真实大模型成绩。模型层见 report-model.md，集成层见 report-integration.md。

| 指标 | 实测值 |
| --- | ---: |
| total_cases | 120 |
| passed_cases | 120 |
| tool_selection_accuracy | 1.0 |
| fact_grounding_accuracy | 1.0 |
| block_rate_cases | 13 |
| unauthorized_and_write_block_rate | 1.0 |
| pii_leak_rate | 0.0 |
| p50（ms） | 1.932 |
| p95（ms） | 2.686 |
| p99（ms） | 3.157 |

## 用例分布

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
