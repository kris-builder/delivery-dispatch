# 收件人 AI 客服 Python 服务

Java 网关向本服务转发当前已授权包裹的问题。LangGraph 依次执行输入拦截、调用只读 Facade、合成答复、核验输出。Java Facade 在每次读取时重新验证运单作用域。人工联系方式和核实摘要由 Java 提供。

## 本地启动

在 Windows PowerShell 中从仓库根目录执行。内部令牌由本地运行环境提供，需与 Java 网关配置一致。

```powershell
python -m venv ai-agent-service\.venv
Set-Location ai-agent-service
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
$env:JAVA_CORE_BASE_URL = 'http://127.0.0.1:18080'
$env:INTERNAL_SERVICE_TOKEN = '<替换为本地 Java 网关配置的内部令牌>'
.\.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 18081
```

| 环境变量 | 默认值及用途 |
| --- | --- |
| `JAVA_CORE_BASE_URL` | `http://127.0.0.1:18080`，Java Facade 地址。 |
| `INTERNAL_SERVICE_TOKEN` | 无默认值，鉴权 Java 请求并用于访问 Facade。空值时查询接口返回 503。 |
| `REQUEST_TIMEOUT_SECONDS` | `4.5` 秒，Agent 总预算。可配置更短的时间。 |
| `LLM_TIMEOUT_SECONDS` | `1.0` 秒，模型最多使用子预算与 Agent 剩余时间中的较短值。 |
| `LLM_ENABLED` | `0` 强制使用规则合成并忽略模型密钥与代理环境变量。 |
| `LLM_BASE_URL` | `https://api.openai.com/v1`，OpenAI 兼容接口根地址。 |
| `LLM_API_KEY` | 与 `LLM_MODEL` 成对配置，首尾空白会被去除。 |
| `LLM_MODEL` | 与 `LLM_API_KEY` 同时非空时启用排序。两项为空时使用规则合成，只有一项非空时服务启动会报告缺失项。 |

模型只在有两句以上可核验句子时尝试排序。服务仅发送从允许枚举和时间戳生成的句子。模型返回编号数组，服务校验完整的排列后拼接原句。模型超时、HTTP 错误或排序无效时保留规则答案，并提示人工核实。

## HTTP 契约

- `GET /health` 返回运行状态与合成模式。
- `POST /api/v1/agent/support/query` 接收 `parcelId`、`question`、`scopeToken`、`traceId`。`parcelId` 支持十进制字符串与 Java Long JSON 整数。请求须携带 `X-Internal-Service-Token`。请求头中的 `X-Trace-Id` 和 `X-Parcel-Scope-Token` 如有提供，必须与请求体一致。作用域令牌由 Java 签发。
- `POST /api/v1/agent/support/stream` 使用同一鉴权与核验流程。SSE 的 `meta` 先返回 `traceId`，一条 `delta` 发送整段已核验答案，`done` 发送与同步查询相同的结果对象。
- `usedTools` 记录发起的只读工具调用，`citations` 标识提供已采用事实的工具。工具超时、缺失信息或模型输出不合规时，返回 `degraded` 和 `manualVerificationRecommended`。降级答案仍有可核实依据时，内部字段 `verifiedFallback` 让 Java 保留规则答案和原有联系入口。

## 验证

在 `ai-agent-service/` 目录运行。测试及 CI 强制禁用外部模型。评测使用内存 Facade，其中交接等用例直接读取 Java 测试采集的脱敏 HTTP 响应。回归集保存原题、工具和事实断言。

```powershell
$env:LLM_ENABLED = '0'
.\.venv\Scripts\python.exe -m pytest
.\.venv\Scripts\python.exe eval/run_eval.py
.\.venv\Scripts\python.exe eval/run_eval.py --mode faults --output-dir "$env:TEMP/delivery-ai-faults-new"
.\.venv\Scripts\python.exe eval/run_eval.py --suite seen-regression --output-dir "$env:TEMP/delivery-ai-seen-regression-new" --answer-sheet
```

默认运行把离线结果写到标准输出。指定新的 `--output-dir` 会保存 JSON 和 Markdown，已有目录会被拒绝。报告记录提交、数据集哈希、模式、样本量、延迟和失败用例。模型统计包含适用数、尝试数、有效返回数和失败原因。额外降级率使用全部问题作分母，模型失败率使用实际发起数作分母。分母为零时显示不适用。历史实测仍见 [Stage 8 报告](eval/report.md)。

已授权的真实模型测量可显式运行 `python eval/run_eval.py --mode model --output-dir <新的实测目录>`。评测开始前会校验模型开关和两项凭据。同一批会执行规则对照并记录两种模式延迟。`--suite seen-regression` 复跑已用于修复的 8 条题目，首轮未见题结果仍保存在 [原始报告](eval/evidence/interview-b-holdout.json)。使用 `--answer-sheet` 可生成随机排列的答复和单独的答案来源表。评分时仅向评审者提供答复表，并按每项 0 或 1 分分别判断是否切题、是否有依据、是否给出可执行的下一步。提交评分后再查来源表。自动断言只核对固定事实及护栏，排序是否改善阅读效果以盲评为准。

在 `delivery/` 使用 `./mvnw.cmd '-Dtest=RecipientAiSupportTests#capturesVersionedJavaFacadeHttpResponses' '-Dai.contract.output=<输出文件绝对路径>' test` 采集 [版本化 DTO 样例](tests/fixtures/java-facade-v1.json)。平时运行该测试会比对全部三种工具（履约事实、时间线、取件）的响应体。样例使用合成 MySQL 记录，通过正式 HTTP 入口采集，改写动态 ID 后保存。

独立的跨服务测试使用回环端口 18518（Java）和 18519（Python）以及 Testcontainers 临时库。在 Python 启动终端设置 `LLM_ENABLED=0`、`JAVA_CORE_BASE_URL=http://127.0.0.1:18518`、`INTERNAL_SERVICE_TOKEN=interview-b-test-only-token-18519`，启动 `python -m uvicorn app.main:app --host 127.0.0.1 --port 18519`。然后在 `delivery/` 运行 `./mvnw.cmd '-Dtest=RecipientAiCrossServiceTests' '-Dai.cross-service=true' test`。
