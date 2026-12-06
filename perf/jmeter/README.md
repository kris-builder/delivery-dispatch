# 本地 JMeter 压测

## 环境与数据

1. 安装 Apache JMeter 5.6.x 和 JMeter 所需的 Java。把 JMeter 的 `bin` 加入 PATH，或在运行时通过 `-JMeterBat` 指定 `jmeter.bat`。
2. 在隔离的本地 MySQL 库和应用端口启动已集成 S7-01 的服务。演示场景使用 `local,identity-demo,recipient-demo,demo-showcase`。如需带业务数据的查询，先按仓库说明运行 `scripts/seed-showcase-demo.ps1`，并确认查询当天有需要的合成台账数据。
3. 基准压测需要具备导清单与查派费权限的调度员账号（`STAFF_USER`）和具备扫码入库权限的操作员账号（`OPERATOR_USER`，口令 `OPERATOR_PASSWORD` 缺省复用 `STAFF_PASSWORD`），两者均已完成首次改密。使用本地 `recipient-demo` 收件人。在启动服务时用 `--delivery.recipient.demo-inbox=<绝对目录>` 指定独立的验证码投递目录。通过此前一次演示验证码请求确定该收件人实际生成的 `<recipientId>.txt` 文件。压测申请新验证码时服务会覆盖同一文件，脚本在收到挑战响应后读取本次验证码。让此账号和投递目录在压测期间专用，避免其他登录请求覆盖验证码。

基准计划自己导入本轮清单，每次生成新批次和 `THREADS × LOOPS` 个合成运单，每次扫码消费一条运单。导入与扫码会留存真实业务记录，使用可重置的演示库。突刺计划只查询派费台账。

## 执行

在仓库根目录打开 Windows PowerShell。下列会话变量用本地合成账号设置，跑完可关闭该会话。

```powershell
$env:STAFF_USER = 'dispatcher-zhou'
$env:OPERATOR_USER = 'operator-xu'
$env:STAFF_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host '演示账号密码' -AsSecureString)).Password
$env:RECIPIENT_PHONE = '+8610000000101'
$env:RECIPIENT_OTP_FILE = 'D:\delivery-perf\recipient-inbox\<recipientId>.txt'

.\perf\jmeter\run-benchmark.ps1 -BaseUrl http://127.0.0.1:8080 -Threads 20 -Loops 10
.\perf\jmeter\run-benchmark.ps1 -BaseUrl http://127.0.0.1:8080 -RateLimit -Threads 100 -Loops 3
```

- `-Threads` 和 `-Loops` 分别控制每组并发和每线程迭代次数。基准分别为 20 和 10，三个业务组并行，`-RampUp` 默认 5 秒。突刺分别为 100 和 3，默认 0 秒启动并在每轮同步放行。按本地 Sentinel 的 `settlement:query` 阈值调整并发，并确认其他流量已停。
- `-OutDir` 默认在系统临时目录下为每次运行创建独立子目录。若演示网点编码不同，通过环境变量 `NETWORK_CODE` 设置。直接运行 JMX 时，可通过 JMeter 属性设置 `PROTOCOL`、`HOST`、`PORT`、`THREADS`、`RAMP_UP`、`LOOPS` 和 `NETWORK_CODE`。凭据从进程环境读取。计划也保留 `RECIPIENT_OTP` 占位参数供能提供本次挑战验证码的测试环境使用。本项目的动态验证码走文件。
- 两个计划均使用 JMeter 5.6 自带 HTTP、Cookie、Header、JSR223/Groovy 组件，突刺计划另外使用 Synchronizing Timer。运行时会把同一身份的已登录会话复用于该身份的负载线程。参见 [JMeter 变量与函数手册](https://jmeter.apache.org/usermanual/functions)。

## 查看结果

- `metrics-before.json` 和 `metrics-after.json` 记录治理指标快照。对照同名资源的 `blockedCount` 以及线程池计数。突刺还会验证响应中至少一次 HTTP 429 携带 `code=RATE_LIMITED`，且其余响应为 HTTP 200。任何 5xx、错误 429 或缺失预期样本都会导致命令失败。
- `result.jtl` 和 `report/index.html` 保留原始执行记录，包括准备及突刺判定样本。控制台和 `summary.csv` 仅汇总实际压测接口，分别按接口和全局输出。QPS 按该组最早请求开始到最晚请求结束的时间窗口计算，零毫秒窗口留空。P95/P99 使用最近秩法。突刺中已校验的预期 429 单独计数且不计入错误率。
- 基准验收要求零错误且全局 P99 小于 500 毫秒。实测数据由集成环境运行后回填到根 README。
