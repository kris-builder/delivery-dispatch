# B 客服契约与可信评测

**所属 Spec** [tracking/0002-recipient-ai-support.md](../../../docs/specs/tracking/0002-recipient-ai-support.md)

**状态** `batch-verified`（已作废：本票交付的 AI 客服随 ADR-049 整体移除，收件人查件 H5 保留查件/取件码/业务联系/凭证；以下历史证据仅作归档参考）

**前置依赖 / Worktree** 最新 main。与 A 可并行；B 负责 Python 模型配置，只改收件端客服组件，A 负责登录和 Compose。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 B 节为完整验收条件。

## 业务结果

Python 用 Java 真实只读契约回答实际交接、保管方、失败原因及下一步。按交接单修复模型统计和评测隔离。

## 验收场景

- [x] Java HTTP 集成测试采集四类工具的脱敏响应，Python 答复测试及回归评测直接消费。保留 12 条交接原题及含、禁含断言，核对驿站、返站、失效 ETA、破损审批与空字段。
- [x] 五个快捷问题均纳入测试。页面显示履约节点、时间及实际交接方式，人工入口展示联系方式和可复制摘要。
- [x] 仅多句时尝试模型，模型按独立子预算执行。定向覆盖全超时、HTTP 错误、非法排序、跳过、工具拒绝与有效排序。离线、故障注入及新增未见题各有记录。真实跨服务问答使用合成数据和规则合成。

## 验收记录

- **Source Branch / Source Commit**　`codex/interview-b-support`，任务基线 `8fcca98`，初版实现 `19f376d`，初版证据 `1e2dd58`，审查清单修复 `a3409bf`。
- **Changed Files**　Java tracking 的只读 Facade 与客服网关、客服集成测试与 [MySQL 合成记录](../../../delivery/src/test/resources/ai-facade-contract-fixtures.sql)、[HTTP DTO 样例](../../../ai-agent-service/tests/fixtures/java-facade-v1.json)、Python 客服及评测、AI CI 环境、[AiChatPanel](../../../web/src/AiChatPanel.vue) 和相关 README。
- **Tests / Test Results**
  - 修复前，仅把 12 条交接题的 `pickup` 内存样例改为 Java 的实际形状，离线从 120/120 降为 108/120。修复后整组 120 条问题、必含、禁含和降级断言逐条与基线核对一致，12 条交接题改走 Java 的 `facts`。
  - `mvnw.cmd -o '-Dtest=RecipientAiSupportTests,RecipientAiCrossServiceTests,RecipientAuthTests#trackingScopesEveryReadToTheVerifiedPhoneAndShowsOnlyPublicFacts+trackingShowsOnlyEffectiveInboundReceiptsAndPreservesLegacyVisibility' '-Dai.cross-service=true' package` 退出 0，Java 13 项通过并打包。四类 DTO 由真实 HTTP 响应采集并完整比对，MySQL 8.4.13 经 Testcontainers 使用隔离库。投柜由合成历史结果验证读取契约。Java → Python → Java 实测上门交接、已知未妥投原因和过期 ETA 三条均返回 HTTP 200。上门答案含「北京时间 2024-12-01 11:28」「当面交接」，失效 ETA 保留「暂无有效预计送达时段」。Python 使用回环端口 18519，Java 使用 18518，模型模式为 `deterministic`。日志 `%TEMP%/delivery-interview-b-java-locked.log`、`%TEMP%/delivery-interview-b-uvicorn-locked.stdout.log`。
  - `python -m pytest -q` 退出 0，43 项通过。离线 120/120，越权及写操作拦截 13/13，固定集 PII 断言 0 泄漏。默认模式发起模型 0 次。日志 `%TEMP%/delivery-interview-b-pytest-locked.log`。
  - `python eval/run_eval.py --mode faults --output-dir <新目录>` 退出 0。120 题中 19 条适用，模拟超时、HTTP 503、非法排序三轮各发起 19 次、有效 0 次、19 次由规则答复兜底。每轮额外降级率 19/120，实际发起失败率 19/19。正常模拟排序 19/19 有效，所有模拟轮次的功能断言均为 120/120。重复指定该目录退出 2，已保存报告哈希一致。 [故障注入报告](../../../ai-agent-service/eval/evidence/interview-b-faults.json)
  - `python eval/run_eval.py --suite holdout --answer-sheet --output-dir <新目录>` 退出 1，未见题 7/8。第 7 题识别了实际投柜及交接时间，「我手里怎么没有」未触发联系提示。答复单用于人工核对切题、依据和下一步。 [未见题报告](../../../ai-agent-service/eval/evidence/interview-b-holdout.json) · [答复单](../../../ai-agent-service/eval/evidence/interview-b-holdout-answers.json)
  - `node --test` 执行全部 49 个前端测试，退出 0。 `npm run build` 执行类型检查和构建，退出 0。日志 `%TEMP%/delivery-interview-b-web-tests.log`、`%TEMP%/delivery-interview-b-web-build.log`。
  - 审查清单返修先用新增用例复现，定向 pytest 退出 1，9 项失败。修复后在 `LLM_ENABLED=0` 下运行 `python -m pytest -q`，退出 0，61 项通过，含模拟故障评测。正例覆盖签收后手里没有、先说没拿到再提已交接、只说没收到但记录已交接及无可核实记录。反例覆盖仅查签收时间、缺少通知、仍在等派送、未签收和仅查 ETA。日志 `%TEMP%/delivery-interview-b-checklist-red.log`、`%TEMP%/delivery-interview-b-checklist-pytest.log`。
  - `python eval/run_eval.py` 退出 0，固定集 120/120。 `python eval/run_eval.py --suite seen-regression --answer-sheet --output-dir <新目录>` 退出 0，已见回归 8/8，模型发起 0 次。第 7 题保留 11:28 投柜依据，并给出包裹详情页联系入口。原题集及首轮 7/8 的报告和答复单保持原版本。 [已见回归报告](../../../ai-agent-service/eval/evidence/interview-b-seen-regression.json)
  - 配置检查覆盖只有密钥、只有模型名、任一项纯空白及两项均为空白。服务启用模型时遇单边配置会在启动时报出缺失项，显式模型评测会在跑样本前报错。CLI 用合成密钥与空白模型名实测退出 2，未创建输出目录。双空配置走规则模式，关闭模型时忽略继承的凭据及代理。返修验证未调用外部模型。日志 `%TEMP%/delivery-interview-b-checklist-config.log`、`%TEMP%/delivery-interview-b-checklist-offline.log`、`%TEMP%/delivery-interview-b-checklist-seen.log`。
- **Unverified Items / Blockers**　人工盲评、真实模型效果与延迟、浏览器交互待验。清单修复已通过开发自测，待复核与批次验收。

## Review 发现

- **审查者与基线**　协调者转交独立审查结论 `PASS WITH MERGE CHECKLIST`。开发自查按任务基线 `8fcca98` 核对暂存范围、四类 DTO、既有授权边界、12 条原题断言和历史报告。
- **有效发现**　已交接但用户表示未收到时，部分口语问法漏掉人工核实提示。模型配对参数需要明确处理单边与空白配置。
- **复审结论**　两项已修并完成定向自测，独立复核待协调者安排。

## 交接摘要

- 实际交接依据 `actualDelivery` 的类型和完成时间，驿站可取状态由 `pickup` 提供。保管角色取 `holderKind`，未妥投原因只读当次允许公开的原因码。交接争议保留已核实事实并补充人工联系入口。
- 按隔离端口进行进程级联调，未启动 Compose 演示栈。无推送、合并或真实模型调用。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。

## 第一批集成复验

- 独立审查 3d19bb77，初审 PASS WITH MERGE CHECKLIST，争议问法和配置修复后复核 1e2dd58..bc63353 为 PASS。
- 集成分支 codex/interview-integration，153d88f，显式启用跨进程测试且使用符合长度规则的隔离令牌。按 ai-agent-service/README.md 启动回环 Python 后，delivery 下 mvnw.cmd -o -B -ntp -Dtest=ShowcaseAccessTests,ShowcaseDefaultsTests,RecipientAiSupportTests,RecipientAiCrossServiceTests -Dai.cross-service=true test 退出 0，15 项通过，含真实 MySQL 和跨服务。LLM_ENABLED=0 时 python -m pytest -q 61 项通过、python eval/run_eval.py 120/120，均退出 0。外部模型与人工盲评待验。
- 建议 PR 标题为 feat(demo) 隔离演示身份并校准客服事实与评测。按会话投递验证码，验证逐票履约事实与模型降级统计。
