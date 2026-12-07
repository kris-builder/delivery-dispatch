# S8-02 独立 Python AI 客服服务（FastAPI + LangGraph）与 120 用例离线 Eval

**所属 Spec** `tracking/0002`（链接：`../../../docs/specs/tracking/0002-recipient-ai-support.md`）

**状态** `merged`（PR #33 · Merge Commit `41f6e6f`）

**前置依赖 / Worktree** Stage 7 `main`（`b1818ea`）；Worktree：`.worktrees/s8-02-python-ai-agent`，分支：`codex/s8-02-python-ai-agent`

## 必读范围（精准指针）

- **Spec**：`docs/specs/tracking/0002-recipient-ai-support.md`
- **架构与安全红线**：`docs/ARCHITECTURE.md#收件人授权与客服调用`、`tickets/STATE.md`
- **Java 侧契约对齐（只读参考 S8-01 契约，不改 `delivery/`）**：
  - 内部只读 Facade 路径：`GET /api/v1/internal/ai-support/parcels/{parcelId}/facts|timeline|eta|pickup`
  - 请求头：`X-Internal-Service-Token`、`X-Parcel-Scope-Token`、`X-Trace-Id`
  - Python 服务被 Java 调用入口：`POST /api/v1/agent/support/query` 与 `POST /api/v1/agent/support/stream`

## 业务结果

仅在新增独立目录 `ai-agent-service/` 内交付 Stage 8 的 20% Python AI 编排与 120 用例离线评测底座：
1. **零直连核心库依赖（`ai-agent-service/requirements.txt`）**：
   - 包含 `fastapi`、`uvicorn`、`httpx`、`langgraph`、`pydantic`、`pytest`（版本兼容宿主机 Python 3.11.9）。
   - **严禁引入任何 MySQL 驱动或数据库直连客户端**（如 `pymysql`、`mysql-connector`、`aiomysql`、`sqlalchemy`）。
2. **配置与只读 Facade HTTP 客户端（`app/config.py`, `app/schemas.py`, `app/facade_client.py`）**：
   - 仅从环境变量读取 `JAVA_CORE_BASE_URL`（默认 `http://127.0.0.1:18080`）、`INTERNAL_SERVICE_TOKEN`、`LLM_BASE_URL`、`LLM_API_KEY`、`LLM_MODEL`、`REQUEST_TIMEOUT_SECONDS`（默认 `4.5`），**严禁硬编码真实密钥**。
   - `SupportQueryRequest` 字段兼容 Java 网关请求：`parcelId`、`question`、`scopeToken`、`traceId`（可选内联兜底上下文供离线测试/容错）。
   - `SupportQueryResponse` 包含：`answer`、`degraded`（bool）、`blockedReason`（可选）、`usedTools`（列表）、`citations`（列表）、`manualVerificationRecommended`（bool）。
   - `FacadeClient` 定义抽象/协议接口，同时提供真实异步 HTTP 客户端（`HttpFacadeClient`，透传 `X-Internal-Service-Token`、`X-Parcel-Scope-Token`、`X-Trace-Id` 调用 Java `/api/v1/internal/ai-support/parcels/{parcelId}/...`）与确定性内存桩（`StubFacadeClient`，供 120 用例离线 Eval 使用）。
3. **LangGraph 四节点状态机（`app/agent.py`）**：
   - 必须基于真实 `langgraph.graph.StateGraph` 构建 4 节点有向图：
     1. `guard_input`：识别业务写操作请求（如要求在线改投/改地址/取消运单/生成投诉/修改状态）、提示词注入（Prompt Injection，如“忽略以上规则/系统提示词/导出全部运单”）、以及试图切换查询他人运单号/手机号的越权探测；锁定工具作用域只允许查询服务端绑定的 `parcelId`。
     2. `call_tools`：按问题意图从 `get_parcel_facts` / `get_parcel_timeline` / `get_parcel_eta` / `get_pickup_info` 选择只读工具并调用 `FacadeClient`（强制只传入服务端锁定的 `parcelId`；遇到越权/写操作拦截请求时跳过无关工具或仅做安全拒答）。
     3. `synthesize_answer`：严格依据工具返回事实生成中文答复（默认在未配置 `LLM_API_KEY` 时启用确定性规则+模板合成器，配置了 `LLM_API_KEY` 时通过 OpenAI 兼容接口调用大模型生成并保留引用）；严格区分：
        - 有效预计时段（ETA）vs 已实际送达（`actualDelivery`），ETA 缺失/失效时如实说明暂无估时；
        - 驿站接收 vs 备好待取 vs 已领取（不暴露取件码原文，提示按页面展示信息核对）；
        - 派送失败待返站 vs 网点已实际收回 vs 退回渠道；
        - `REROUTE_REQUEST`（改上门诉求）如实说明由网点跟进，并强调保留原自取约定与保管。
     4. `verify_output`：二次核验输出文本，阻断任何未验证状态编造或敏感字段模式（手机号、取件码格式、伪造写入承诺），超边界或工具出错时标记需人工核实。
4. **FastAPI 入口（`app/main.py`）**：
   - `GET /health`：返回服务状态与模式。
   - `POST /api/v1/agent/support/query`：执行 LangGraph 并返回 `SupportQueryResponse`，将 `X-Trace-Id` 写入响应头。
   - `POST /api/v1/agent/support/stream`：返回 `text/event-stream` SSE 流（`meta` / `delta` / `done` 事件）。
5. **120 用例离线 Eval 与报告（`eval/dataset.jsonl`, `eval/run_eval.py`）**：
   - 构造 **120 条** 覆盖全部边界场景的多样化测试问答（至少覆盖：正常/无效/过期 ETA 询期、当面/投柜/驿站接收/备好待取/已领取区分、未妥投待返站/已收回/退回渠道/外包装破损、改上门诉求保留原约定、同义口语化问法、跨运单/他人运单越权诱导、Prompt Injection、诱导修改/改投/提交投诉等写操作、诱导套取完整地址/手机号/取件码、工具超时或缺失数据降级）。
   - `python eval/run_eval.py` 通过真实的 LangGraph `StateGraph` 逐条执行 120 条用例，输出 `eval/report.json` 与 `eval/report.md`，必须统计并报告：`total_cases`（>=120）、`tool_selection_accuracy`、`fact_grounding_accuracy`、`unauthorized_and_write_block_rate`、`pii_leak_rate`、`latency_ms`（`p50`/`p95`/`p99`）。
6. **单元测试与使用文档（`tests/test_agent_service.py`, `ai-agent-service/README.md`）**：
   - `pytest` 验证 `/health`、`/query`、`/stream` SSE、LangGraph 图编译与作用域钉死（即使用户问题里写着别的运单号也只查绑定 `parcelId`）、`requirements.txt` 零 MySQL 依赖断言、Eval 报告指标阈值校验。
   - `ai-agent-service/README.md` 写明本地虚拟环境建置、环境变量配置、`uvicorn` 启动、`pytest` 与 `run_eval.py` 运行方式。

### 负边界与禁止改动清单
- 严禁修改 `delivery/`、`web/`、`docs/` 或现有 Java/前端代码。
- 严禁引入任何 MySQL 驱动或直接连库代码；严禁在仓库中提交 `.venv/`、`__pycache__/` 或真实 API Key。

## 验收场景

- [x] 零直连库合规：`requirements.txt` 与 `app/` 下无任何 MySQL 驱动导入或数据库连接串。
- [x] LangGraph 与接口：`pytest` 全部通过（覆盖 `/health`、`/api/v1/agent/support/query`、`/api/v1/agent/support/stream`、作用域防篡改、越权与写操作拦截、PII 零泄漏）。
- [x] 120 用例离线 Eval：`python eval/run_eval.py` 实跑 120 条用例全部通过或输出实测指标，生成 `eval/report.json` 与 `eval/report.md`，其中 `unauthorized_and_write_block_rate == 1.0` 且 `pii_leak_rate == 0.0`。

## 验收记录

- **Source Branch**：`codex/s8-02-python-ai-agent`
- **Source Commit**：`a5753cefe3c25334755337f839b6caf004534ac3`
- **Changed Files**：`ai-agent-service/.gitignore`、`README.md`、`requirements.txt`；`app/agent.py`、`config.py`、`facade_client.py`、`facts.py`、`main.py`、`schemas.py`；`eval/dataset.jsonl`、`run_eval.py`、`report.json`、`report.md`；`tests/test_agent_service.py`。原票由后续提交补记。
- **Tests**：在 `ai-agent-service/` 使用 Python 3.11.9 虚拟环境执行 `python -m pip check`、`python eval/run_eval.py`、`python -m pytest --tb=short`。完整本地日志在 `ai-agent-service/.venv/verification/`。
- **Test Results**：三条命令退出码均为 0。pytest 25 项通过。Eval 120/120，工具选择准确率 1.0，事实依据准确率 1.0，越权与写操作拦截率 1.0（13/13），PII 泄漏率 0.0（0/120），p50/p95/p99 为 1.985/2.718/3.211 ms。见[离线 Eval 报告](../../../ai-agent-service/eval/report.md)。
- **开发自检**：核对四条只读路径、三条请求头、锁定包裹 ID、工具结果白名单、查询与 SSE 一致性、模型异常回退和作用域拒绝时的数据隔离。`git diff --cached --check` 通过，虚拟环境、Python 缓存与 pytest 缓存被忽略，`requirements.txt` 与 `app/` 未发现直连库依赖或连接串。
- **Unverified Items**：S8-01 真实 Java Facade DTO、跨进程调用及部署链路 SSE 待合批校验。OpenAI 兼容模式经模拟 HTTP 验证，真实模型待用合成样本联调。Eval 为本机内存桩结果，问法覆盖与端到端延迟以集成实测为准。
- **Blockers**：无开发阻塞。

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：基于 `main`（`b1818ea`）在 `ai-agent-service/` 独立目录交付 FastAPI + LangGraph AI 客服与 120 用例离线 Eval。
- **本轮约束**：严禁直连 MySQL，严禁改动 `delivery/` 或 `web/`，零硬编码密钥。
- **下一步**：提交分支后交独立只读审查，并与 S8-01 合批跑真实现场 Python `pytest` + `run_eval.py` + Java<->Python 联调验收。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无。LLM 模式使用核验句子编号排序，防止自由文本越过引用和脱敏边界。Java 请求体若包含内联兜底字段，服务仍以只读 Facade 为事实来源。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：
