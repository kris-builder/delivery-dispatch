# 01 统一国内网点业务时间为北京时间

**状态**　本地实现和自动验证通过，待合并及用户页面实测

**交付提交**　`codex/beijing-business-time` · `07e8b55`。集成基线包含 `station` 的 `e45359c` 和 `fulfillment` 的 `57ec355`。

## 业务结果

调度录入北京时间 08:00，查回和显示仍为 08:00。HTTP 时间戳使用 `+08:00`，MySQL 保存在同一北京时间下的 `DATETIME(6)`；班次日期和按日统计按北京时间划分。运单实收、轨迹与操作回执使用相同口径。

## 实际验证

- 修改前，前端时区测试 1 项因发送 `00:00Z` 失败。`StationSchedulingHttpTests` 2 项分别因接口回传 `00:00Z` 和数据库保存 `04:00` 失败。
- 修改后，在本任务工作树的 `delivery/` 执行 `./mvnw.cmd -o '-Dmaven.repo.local=E:/delivery-dispatch/.archive/toolchain/maven-repository' -B -ntp test`。MySQL 8.4.13 上 36 项通过，失败、错误与跳过均为 0。核对排班传输与入库、实收及查件、CSRF 与版本冲突、空库及 V7 带数据升级。旧 UTC 跨午夜记录升级后保留其实际时刻、有效实收、计件及重试回执。再次运行 Flyway 保持原结果。
- 最后对齐演示片区责任时间后，用同一 Maven 命令加 `'-Dtest=StationQueryTests,StationSchedulingHttpTests,InboundMigrationTests'` 重跑，12 项通过，失败、错误与跳过均为 0。
- 在 `web/` 设置进程时区为 `America/Los_Angeles` 后执行 `node --test tests/stationTime.test.ts`。3 项通过，包含北京时间的录入回显、跨午夜和无效日期。`npm.cmd run build` 通过。
- 以上由 Codex 在隔离环境执行。用户实测可在排班页面输入 `08:00–12:00`，核对保存和查询显示一致。

## 合并依赖

V8 依赖 V7 的履约表。将待交付的 V5 地址匹配按既定顺序纳入主线，核对新增业务时间字段也采用北京时间，再从集成基线回归真实扫码分区。现有演示数据库按原版本运行，V8 在对应代码和数据库同时升级时执行。
