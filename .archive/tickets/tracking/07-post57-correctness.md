# 07 配送精简后的履约与调度纠错

## 范围

- 状态为 `dev-complete`。Source Branch 为 `fix/delivery-post57-correctness`，基线为 `main@f3ee28e`，Source Commit 为 `8095dfa`。本次仅本地返修。
- 以现有 Java、MySQL、Redis 和 Vue 完成。不恢复趟次、发布授权、人工关趟、AI、ETA 或司机岗位。

## 实现与验收要点

| 路径 | 结果与边界 |
| --- | --- |
| 单票、批量、离线和回库 | 签收、受阻、交回均绑定当次 `receivedEventId`，进入请求指纹。先回放已完成操作，写入前锁包裹并比对实际保管人及领取事件。旧离线请求缺失该字段时不能改变新一次领取。 |
| 历史升级 | V42 从领件和失败事件还原仍由本人持有的待返站件，保留原因并恢复手持。无法核对的行触发检查失败，须核对原记录，不能默认放行。修正可对应同一票与操作的历史分配事件，清除已撤销入库的残留归属。未改 V39–V41。 |
| 问题处理 | 临时受阻可恢复签收。拒收、电话或地址错误、要求转驿站须网点核实。只将实际交回的未解决件送入两岗处理列表，保留事件与处理人，已解决历史不影响新领件分组。 |
| 候领与调度 | 出勤、账号、实收、有效片区与上门约定、隔离及开放问题共同限制待领。分配事件记录实际事件 ID。批次待补分、请假未领、待分配和个人工作量可查看明细。改派理由不预填，换筛选时清空旧选择。 |
| 演示 | 监控保留调度直达路径 `/?view=observability`。容器驿站脚本使用同版本 MySQL 客户端和独立 Redis，原生库选项保持可用。 |

## 验证

- 北京时间，JDK 21，Testcontainers MySQL 8.4 和 Redis。按受影响范围分组执行 `./mvnw.cmd -o -B -ntp -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=1 -Dtest=<类名列表> test` 或 `package`。首次 ParcelTraceHttpTests 初始化 HTTP 超时，复跑 3 项通过。请假场景发现夹具强制读取非空负责人，改为分场景断言。
- 汇总本轮 Surefire 最新报告，16 类共 72 项通过。分组覆盖 CoreConcurrencyHttpTests、CourierAttendanceTests、CourierCoreLoopTests、CourierLoadReturnHttpTests、CourierPickupHttpTests、DeliveryProofHttpTests、DispatchOverviewTests、FaultRecoveryAndConsistencyHttpTests、HomePickupReassignmentHttpTests、InboundReceiptTests、ObservabilityMetricsHttpTests、ParcelTraceHttpTests、PickupCodeTtlAndProofTests、QueryCountBenchmarkTests、V38ToV42UpgradeTests、Wave1CrossTrackIntegrationTests。最后一次仅执行 CourierLoadReturnHttpTests、DispatchOverviewTests、HomePickupReassignmentHttpTests，13 项通过，`package` 退出 0。
- 前端 `node --test --test-concurrency=1 --test-reporter=spec 'tests/*.test.*'` 65 项、`npm run build` 通过。追加的旧勾选和导航断言定向复测 `tests/consoleWorkbench.test.mjs` 18 项通过。
- `node scripts/sync-doc-toc.mjs --check` 与 `git diff --check` 通过。
- `./scripts/test-pickup-station-e2e.ps1 -MysqlPort 33483 -ApiPort 8893 -WebPort 5583` 退出 0。首次尝试的短参数 `-h127.0.0.1` 被 PowerShell 拆成两段，改用完整带引号的主机参数和真实数据库查询后通过。真实 Edge、Vite、Spring Boot、MySQL 8.4 验证了 20 票交接、破损与缺件、跨站隔离、上架、六位码核销、人工核验和改上门申请。日志在本地 `logs/ps04-5583/`，脚本已停止独立容器。
- Compose 前后端镜像构建完成。初次调用等待 Maven 过久，中止 Compose 客户端后 BuildKit 仍完成本轮后端镜像。使用同一项目 `delivery-interview-r57check` 和本次镜像 `up --no-build --wait`，四服务 healthy。真实 Edge 运行 `node web/tests/refinement-abc.e2e.mjs` 打印 A/B/C 全部通过。A 三笔 4.50 元，凭证本人 200、其他收件人 404。B 两笔 3.00 元，问题回库重复请求只交接一次。C 暂停期间零派费，恢复与重复投递后仍一笔 1.50 元。消息传输为进程内实现。
- `node web/tests/offlineQueue.e2e.mjs` 使用真实 Edge 与模拟接口，打印双标签页入队、重载、重试和账号隔离通过。两个浏览器脚本在断言完成后等待无头 Edge 退出数分钟，最终均返回退出码 0。已核对并清理本次演示栈的四个容器、网络、两个临时卷和本地配置。
- 未做全量 verify、独立审查、远程 CI、推送和合并。自测不替代独立审查。
