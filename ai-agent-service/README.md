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
| `REQUEST_TIMEOUT_SECONDS` | `4.5`，工具和模型共享的调用预算，秒。 |
| `LLM_BASE_URL` | `https://api.openai.com/v1`，OpenAI 兼容接口根地址。 |
| `LLM_API_KEY` | 空值启用确定性合成。配置密钥后同时设置 `LLM_MODEL`。 |
| `LLM_MODEL` | 启用模型时使用的模型名。 |

启用模型时，服务只外发从允许枚举和时间戳生成的核验句子。模型返回句子编号数组，服务校验编号后拼接原句。模型超时或返回非法结果时使用确定性答复，并提示人工核实。

## HTTP 契约

- `GET /health` 返回运行状态与合成模式。
- `POST /api/v1/agent/support/query` 接收 `parcelId`、`question`、`scopeToken`、`traceId`。`parcelId` 支持十进制字符串与 Java Long JSON 整数。请求须携带 `X-Internal-Service-Token`。请求头中的 `X-Trace-Id` 和 `X-Parcel-Scope-Token` 如有提供，必须与请求体一致。作用域令牌由 Java 签发。
- `POST /api/v1/agent/support/stream` 使用同一鉴权与核验流程。SSE 的 `meta` 先返回 `traceId`，`delta` 发送已核验的 `text`，`done` 发送与同步查询相同的结果对象。
- `usedTools` 记录发起的只读工具调用，`citations` 标识提供已采用事实的工具。工具超时、缺失信息或模型输出不合规时，返回 `degraded` 和 `manualVerificationRecommended`。

## 验证

在 `ai-agent-service/` 目录运行，测试与 Eval 使用合成数据和内存 Facade，HTTP 与模型契约测试使用模拟传输。

```powershell
.\.venv\Scripts\python.exe -m pytest
.\.venv\Scripts\python.exe eval/run_eval.py
```

Eval 逐条执行实际编译的 LangGraph，输出 [JSON 报告](eval/report.json) 和 [Markdown 报告](eval/report.md)。工具准确率核对实际调用和绑定的包裹 ID。事实正确率核对必含与禁含内容、引用及降级字段。耗时包括图执行，口径为单机离线毫秒。真实 Java 往返、部署中的 SSE 和已配置真实模型需在合批时验证。
