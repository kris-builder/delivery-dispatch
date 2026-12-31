# S1C-2: verify employee cutover without changing public IDs

**Baseline:** f3f690377c0002a097edf6f871de99153833e4c3. Merge this test/fixture
commit only with V49 and the employee runtime cutover. It is not deployable alone.

- Current MySQL, browser SQL fixtures and showcase script use unified employee
  storage and structural IDs. Historical standalone migrations still receive
  the old table/column shapes.
- Current queries after StationQueryTests' V1 → V48 → V49 upgrade use the new
  storage. It seeds a pre-V49 pickup receipt with exact old fingerprint and old
  v1 JSON, then replays it through current code without rewriting its worker alias.
- Attendance and receipt tests separate public worker aliases from internal
  employee IDs. Settlement checks physical beneficiary IDs, public fee account
  IDs, and rejection of a foreign alias or an internal ID used as a worker alias.
- For CI: run migration and MySQL/Testcontainers suites and showcase/E2E smoke
  against the integrated version. The browser fixtures and PowerShell parser
  passed syntax checks; Java compile/runtime/DB tests were not run on this
  fixture-only branch. No real data, local Docker, push, or migration execution.

## 集成验证（2026-12-31 16:06 北京）

- V48/V49 schema 源 2a3ef55c：用户授权的单个隔离 MySQL 8.4.13，EmployeeIdentityMappingMigrationTests 6/6 与 V49EmployeeReferenceMigrationTests 6/6，空库实际 30 张活动表、27 个 FK 同员工主体、历史错位 ID/原值及异常阻断覆盖。
- 完整 cutover 运行时 a6b3600：11 类真实 HTTP/历史迁移 41/41（首次识别到旧 alias 测试断言错误，4d847b5→a6b3600 改为外显 alias；StationQuery 由于非 fork 执行测试路径改为项目目录复测，未改正确生产逻辑）；原有回执跨版本重放、排班、妥投/回库、登录/权限、派费归属均有对应测试。另17类离线非容器44/44，Vue66/66、类型检查、构建通过；独立静态复核通过。
- 每组仅共享一个隔离MySQL加清理助手，全部相关事件容器已关闭，用户另有 GitHub MCP 容器保留。未访问用户业务数据，未推送或改main，完整远程 CI、Redis并发及浏览器业务验收仍待单独核对。
