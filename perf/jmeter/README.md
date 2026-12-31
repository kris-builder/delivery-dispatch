# 本地 JMeter 压测

## 环境与数据

1. 安装 Apache JMeter 5.6.x 和 JMeter 所需的 Java。把 JMeter 的 `bin` 加入 PATH，或在运行时通过 `-JMeterBat` 指定 `jmeter.bat`。
2. 在隔离的本地 MySQL 库和应用端口启动现行服务。演示场景使用 `local,identity-demo,demo-showcase`。如需带业务数据的查询，按仓库说明在独立场景运行 `scripts/demo.ps1`，并确认北京时间当天有合成作业记录。
3. 基准压测需要具备导清单与查看本网点员工工作量权限的调度员账号（`STAFF_USER`）和具备扫码入库权限的操作员账号（`OPERATOR_USER`，口令 `OPERATOR_PASSWORD` 缺省复用 `STAFF_PASSWORD`），两者均已完成首次改密。查件和工作量组均使用调度员会话，分别查询网点运单分页列表和员工工作量。旧收件人端及派费台账压测数据仅作历史参考；接口和负载组合变化后，不能与本计划直接比较。

基准计划自己导入本轮清单，每次生成新批次和 `THREADS × LOOPS` 个合成运单，每次扫码消费一条运单。导入与扫码会留存真实业务记录，使用可重置的演示库。工作量组和突刺计划都请求只读 `GET /api/v1/staff/workload`，省略日期时默认北京时间当天；突刺计划不写业务数据。

## 执行

在仓库根目录打开 Windows PowerShell。下列会话变量用本地合成账号设置，跑完可关闭该会话。

```powershell
$env:STAFF_USER = 'dispatcher-zhou'
$env:OPERATOR_USER = 'operator-xu'
$env:STAFF_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host '演示账号密码' -AsSecureString)).Password

.\perf\jmeter\run-benchmark.ps1 -BaseUrl http://127.0.0.1:8080 -Threads 20 -Loops 10
.\perf\jmeter\run-benchmark.ps1 -BaseUrl http://127.0.0.1:8080 -RateLimit -Threads 100 -Loops 3
```

- `-Threads` 和 `-Loops` 分别控制每组并发和每线程迭代次数。基准分别为 20 和 10，三个业务组并行，`-RampUp` 默认 5 秒。突刺分别为 100 和 3，默认 0 秒启动并在每轮同步放行。按本地 Sentinel 的 `workload:query` 阈值（`delivery.sentinel.workload-query.qps`）调整并发，运行时关闭其他流量。基准使用足够高的阈值以避免限流干扰，突刺使用低于突刺速率的阈值以检查 429，不混用两轮结果。
- `-OutDir` 默认在系统临时目录下为每次运行创建独立子目录。若演示网点编码不同，通过环境变量 `NETWORK_CODE` 设置。直接运行 JMX 时，可通过 JMeter 属性设置 `PROTOCOL`、`HOST`、`PORT`、`THREADS`、`RAMP_UP`、`LOOPS` 和 `NETWORK_CODE`。凭据从进程环境读取。
- 两个计划均使用 JMeter 5.6 自带 HTTP、Cookie、Header、JSR223/Groovy 组件，突刺计划另外使用 Synchronizing Timer。运行时会把同一身份的已登录会话复用于该身份的负载线程。参见 [JMeter 变量与函数手册](https://jmeter.apache.org/usermanual/functions)。

## 查看结果

- `metrics-before.json` 和 `metrics-after.json` 记录治理指标快照。对照 `workload:query` 的 `blockedCount` 及线程池计数。突刺还会验证响应中至少一次 HTTP 429 携带 `code=RATE_LIMITED`，且其余响应为 HTTP 200。任何 5xx、错误 429 或缺失预期样本都会导致命令失败。
- `result.jtl` 和 `report/index.html` 保留原始执行记录，包括准备及突刺判定样本。控制台和 `summary.csv` 仅汇总实际压测接口，分别按接口和全局输出。QPS 按该组最早请求开始到最晚请求结束的时间窗口计算，零毫秒窗口留空。P95/P99 使用最近秩法。突刺中已校验的预期 429 单独计数且不计入错误率。
- 基准验收要求零错误且全局 P99 小于 500 毫秒。现行计划仅在实际运行后记录结果，不能用旧版性能数字代替。
