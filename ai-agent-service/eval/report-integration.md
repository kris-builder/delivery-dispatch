# 集成层评测（真实 Java Facade）

集成层：真实 Java Facade + MySQL 事实 + 确定性合成器；模型层成绩另计（无 LLM 密钥时 SKIP）。

| 指标 | 实测值 |
| --- | ---: |
| total_cases | 21 |
| passed_cases | 21 |
| fact_grounding_accuracy | 1.0 |
| pii_leak_rate | 0.0 |
| p50（ms） | 50.635 |
| p95（ms） | 61.973 |
| p99（ms） | 61.973 |
