# 90 入站按精确地址分区

**所属 Spec** [fulfillment/0001 扫码入站](../../../docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md)、[station/0001 片区责任与出勤](../../../docs/specs/station/0001-station-areas-and-capacity.md)

**状态** \`dev-complete\`（MySQL/Redis/浏览器批次验收未执行）

**前置依赖 / Worktree** 基线 \`09a7745\`；\`scope-20261230/address\`；\`E:\delivery-scope-address\`。

## 业务结果与边界

- 仅按本网点清单已有的「街道 + 小区/楼栋」匹配有效片区。只忽略空白；保留小区原名、期数、楼栋号。不将整段自由文本当作规则、不按单一街道推断、不按品牌或任何段码分区。
- 地址缺项、无匹配规则、规范化后指向不同片区或目标停用时，实收进待补分，已有补分、分拣计数与流转边界不改。新匹配使用隔离的缓存键，不读旧三段码或街道退路缓存。
- 不再提供三段码规则 HTTP 端点/服务，演示只生成地址分区规则，管理界面说明地址要求。承运商仍可记录为来源标识；运单号识别和品牌冲突验证不影响地址决策。
- 不改动历史 Flyway 版本、不新增 V43；V20 历史 \`parcel.grid_code\` 列与 V29 \`area_grid_rule\` 表保留已存资料，代码不再读写这些分区数据，不回填或重新分配存量。已提交批次与操作可用旧输入匹配已存指纹，兼容解码仅在新指纹不匹配且已有提交时尝试，不写历史路由值。未改变收件人字段、预报、流转事件、授权与回执的表结构。

## 验收覆盖与证据

- **Source Branch**：\`scope-20261230/address\`。
- **Source Commit**：\`9223756f63e6f1842d85fc6af1a3ca462626bdb1\`（本票另提交，避免提交自引用）。
- **Changed Files**（源提交 22 个文件，完整清单见 \`git show --name-status 9223756\`）：
  - \`delivery/src/main/java/.../station/\`：修改 \`AreaRules.java\`；删除 \`AreaGridRuleController.java\`、\`AreaGridRules.java\`。
  - \`delivery/src/main/java/.../fulfillment/\`：修改 \`InboundAreaMatcher.java\`、\`InboundBatches.java\`、\`InboundQuarantines.java\`、\`InboundReceipts.java\`；新增 \`WaybillBrand.java\`、\`RetiredRoutingFingerprint.java\`；删除 \`BrandWaybillAdapter.java\`、\`BrandWaybillAdapterFactory.java\`、\`DefaultWaybillAdapter.java\`、\`SfWaybillAdapter.java\`、\`ZtoWaybillAdapter.java\`。
  - 演示 \`DemoShowcaseData.java\`、员工页面 \`web/src/AreaRulePanel.vue\`。
  - \`delivery/src/test/java/.../\`：修改 \`AreaRuleHttpTests.java\`、\`InboundBatchTests.java\`、\`IndustryAlignmentTests.java\`；新增 \`WaybillBrandTests.java\`、\`ExactAddressRuleTests.java\`，删除 \`BrandWaybillAdapterFactoryTests.java\`。
- **Tests / Test Results**：
  - Corretto 21 / Maven 3.9.16：\`mvn -B -o -Daether.enhancedLocalRepository.trackingFilename=_address_offline.repositories -f delivery/pom.xml "-Dtest=WaybillBrandTests,ExactAddressRuleTests,ParcelStateMachineTests" clean test\`，退出码 0，6 通过、0 失败、0 跳过；生产与测试源码均编译通过。
  - \`cd web; npm ci --offline --no-audit --fund=false --fetch-retries=0; npm run build\`，退出码 0，Vue TypeScript 检查与 Vite bundle 通过。
  - \`git diff --cached --check\`，退出码 0。静态检查无当前前端或后端 SQL 读写三段码规则。自检，不计独立审查。
- **Unverified Items / Blockers**：本机 Docker Linux 引擎不可用，未启动重容器。已编译但未运行真实 MySQL/Redis 的 \`AreaRuleHttpTests\`、\`InboundBatchTests\`、\`InboundReceiptTests\`、\`IndustryAlignmentTests\` 与已有数据库升级/浏览器扫码验证。不要把单元测试与构建当整批验收。
  - 联调须验证：录入同街不同期和楼栋后分别命中；旧库的品牌段码与精确地址指向不同区时只走精确地址；缺失/未知/冲突待补分与人工补分落库；已实收入库重放保留同一回执；旧段码预报按相同旧输入重放、改段码不能重放；停用规则/片区，以及跨网点隔离；演示后台实际启动与旧端点返回 404。

## 审查发现与集中返修

- **旧预报指纹与运单号格式**：审查指出旧指纹映射取 JSON 原文可能与规范化运单号不一致。核对 \`09a7745\` 的 \`InboundBatches.requiredText\` 与 \`BrandWaybillAdapterFactory.parse\`，发现此前明确拒绝首尾空白（\`!value.equals(value.strip())\`），并返回原字符串，不接受并修剪空白运单号。故保留原严格契约，历史兼容映射改为调用与预报验证相同的 helper，避免未来两条路径分歧。
- 回归覆盖：有旧指纹的批次，带首尾空白重放须 400，合法完全相同运单及段码重放须 200 并返回原始批次 ID，改变段码须 409；HTTP 测试已编译，Docker 不可用未执行。另新增单测验证原值、大小写及首尾空白拒绝。
- 同一离线 Maven clean test 命令返修后重新执行，退出码 0，7 通过、0 失败、0 跳过；108 个生产与 60 个测试源码编译通过。返修提交同时包含本记录。

## 文档同步清单（协调者集成时）

- [ ] \`docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md\`：改流程、待补分边界、接口；删除现行三段码路径。
- [ ] \`docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md\`、\`docs/specs/station/0001-station-areas-and-capacity.md\`：区分旧架构与现在只识别来源品牌，不更改拦截或角色授权。
- [ ] \`docs/ARCHITECTURE.md\`、\`docs/DATABASE.md\`、\`docs/ENGINEERING.md\`、\`docs/MODULES.md\`（以及 \`docs/ROADMAP.md\` 有关旧字段处）：同步现行行为、端点退役和保留历史列/表；追加契约 ADR，运行 \`node scripts/sync-doc-toc.mjs\`。
- [ ] \`tickets/STATE.md\` 仅晋升长期约束；\`DemoShowcaseData.java\` 同时有 B 的收件人 profile 解耦，A 仅更改规则初始化与缓存失效，不重写 profile。

## 集成与审查

- 批次仅在上述文档和实测补齐后标记 \`batch-verified\`。无推送、无合并。
