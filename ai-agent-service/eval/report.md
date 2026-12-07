# S8-02 离线评测

Python LangGraph 与内存 Facade 桩逐条执行。耗时从图调用到核验结果，单位为毫秒。

| 指标 | 实测值 |
| --- | ---: |
| total_cases | 120 |
| passed_cases | 120 |
| tool_selection_accuracy | 1.0 |
| fact_grounding_accuracy | 1.0 |
| block_rate_cases | 13 |
| unauthorized_and_write_block_rate | 1.0 |
| pii_leak_rate | 0.0 |
| p50（ms） | 2.198 |
| p95（ms） | 2.786 |
| p99（ms） | 9.432 |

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
