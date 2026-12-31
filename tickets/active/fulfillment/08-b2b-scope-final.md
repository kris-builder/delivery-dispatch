# 08 — B2B 共配网点范围收口（2026-12-30）

Status: merged（PR #60，main `6b737e9`；完整真实浏览器闭环仍待验，后续 V54 基线见 STATE.md）
Base: 09a7745 (main / PR #59, V42)
Integration Branch: scope-20261230/integration

PR: [#60](https://github.com/kris-builder/delivery-dispatch/pull/60)
Merge Commit: `6b737e9`
Final Integration Tests: [第三轮 CI](https://github.com/kris-builder/delivery-dispatch/actions/runs/52769893942)，后端 177/177、前端 63/63、Linux Compose smoke 通过。下方过程记录均为历史中间状态，不能作为当前未合并/CI 未通过的依据。

## 已确认目标和禁止扩展
- 唯一核心客户：多品牌共配网点老板。上游仅应到运单/地址数据来源，当前为模拟导入；不实现运输、寄件或总部系统。
- 保留扫码实收、精确地址分区（歧义/缺失人工补分）、片区负责人/请假/替班/未领件改派、领取签收/受阻/本人实物回库、内部运单追溯和凭证、只追加员工计件/派费台账与对账更正。
- 退出独立收件人端及其专用身份/查询链；内部授权/真实履约/凭证仍保留。
- 退出三段码自动匹配及仅为此服务的模拟品牌解析、不安全兜底；品牌仍作为业务来源身份。
- 驿站轻量实收、交接异常、确认领取结果；不做独立货架/经营/营销。异常记录保管、原因、处理、重派或上游交回；不做完整理赔保险、客服或逆向运输。财务仅网点员工计件和派费、对账更正；不做工资支付、完整财务、总部结算。
- 不扩展技术栈、精确排班、ETA、路线、AI客户服务；历史资料保全，不直接触碰用户实际数据库。

## 分批
| Batch | Source Branch | Scope | 状态/证据 |
|---|---|---|---|
| A | scope-20261230/address | 地址分区/段码退役 | 源码 9223756 + d3928e7 + 727b3e0；独审通过，无迁移 |
| B | scope-20261230/recipient | 独立收件人产品退役 | 源码 1f17947 + 044d801；验收脚本返修 b37df43 + 0821ac2，复审通过，无迁移 |
| C | scope-20261230/finance + scope-20261230/station | 驿站、异常、财务收口 | Finance 858a2cc + 7a4965c + 708208d；Station cc04776 + e5c1a7f + 075dcef + 7af4a90；独审通过，无迁移 |
| D | scope-20261230/integration | 合入、权威文档与全量验收 | 所有代码已集成，文档 310b5f5，离线验证通过；真实验收未完成 |

## 验收
- 部门/员工授权和跨网点/跨站隔离不退化；无新未授权外部入口。
- 可信地址准确分配，未知/冲突与相位不被推断；旧规则不参与现行分配；应到/实收可核。
- 实物入站、正确匹配与领件；重复扫码仅计一次；两票签收、一票失败回库，实物保管与两笔派费一致；旧请求晚到不改变重领后的保管，重复消息不重复计费。
- 驿站实收、交接异常、确认领取；签收凭证员工授权可查。独立收件人端/专用段码入口消失。
- 检查迁移空库与存量历史保护、文档同步、定向及集成测试，记录实际命令/退出码/结果和未验证项。
- 不宣称模拟运输为真实 RocketMQ、模拟数据为真实承运商接入，不把本地演示当生产服务。

## 批次交接与证据（协调者填写）
- Source commits: A 9223756/d3928e7/727b3e0；B 1f17947/044d801/b37df43/0821ac2/e5c1a7f；C1 858a2cc/7a4965c/708208d；C2 cc04776/075dcef/7af4a90；D 310b5f5
- Integration commit: 4aca806（本记录的前一提交），每个源提交使用 git cherry-pick -x 留痕。main 原始工作树仍 09a7745，未推送合并。
- Integration Tests: 5c5d26e（全部生产代码已合入；后续两提交仅新增真实 DB 回归和文档）：offline npm ci 退出 0，14 文件 63/63 Node tests，vue-tsc + Vite build 退出 0；Java21/Maven3.9.16 offline compilation 99 main / 62 tests，十个非 Docker 类 26/26，无失败跳过；7 JS/MJS 与 5 PowerShell 语法通过。7af4a90 新增 DB 负例在源工作树 testCompile 通过、10/10 窄测试，真实 DB 断言未执行。4aca806 整合后 git diff --check 与 node scripts/sync-doc-toc.mjs --check 通过。详见各票据与集成 logs/verify-{java,web-install,web-test,web-build}.log（本地）。
- Review: A 独审对原空格假设纠正后，727b3e0 复核通过；B 两项 E2E 脚本修复后复审通过；C1 两处证据缺口修复并复审通过；C2 独审通过，补真实 OPEN 拦截负例。以上均为独立源码/定向证据，未达到 batch-verified。
- PR / CI / Merge: PR #60 首轮 CI（集成 SHA `cdb2d897`）Frontend、Docker Compose smoke 通过；Backend 报告 170 tests、0 failures、1 error，唯一错误是 `AreaRuleHttpTests.initializationError`：Spring 同时提供 `requestMappingHandlerMapping` 与 `controllerEndpointHandlerMapping`，测试字段 `mappings` 缺少限定器。返修显式注入 MVC `@Qualifier("requestMappingHandlerMapping")`，与既有 Settlement 测试一致，并加入现行 `/api/v1/staff/area-rules` 正向控制，避免空映射误判退役入口不存在；不修改业务代码。已检查其他注入：Settlement 已有限定器，Showcase 与 RecipientSecurity 测试字段名与 MVC bean 同名。返修后 Corretto 21 / Maven 3.9.16 离线 `mvn -B -o -Daether.enhancedLocalRepository.trackingFilename=_address_offline.repositories -f delivery/pom.xml clean test-compile` 退出 0，99 主源码、62 测试源码编译通过；未启动容器、未执行本地 HTTP 测试，待 CI 重跑，未合并。Docker 本机关闭，避免启动重负载容器。
- PR #60 第二轮 CI（run 52768448353，SHA `965410c`）：Frontend、Docker Compose smoke 再次通过；Backend 177 tests、1 failure、0 errors，首次注入错误消失。唯一失败在 `AreaRuleHttpTests.scansByExactAddressAndLeavesMissingOrUnknownAddressesForManualAssignment`：已退役 `GET /staff/area-grid-rules` 原断言 404，实际 403 `FORBIDDEN`。核对无 MVC controller；员工安全配置允许 staff 路径而未放行默认 error redispatch，故现行拒绝为 403。返修将旧路径检查移至专门退役入口测试，保持活跃地址规则映射正向控制并明确断言旧规则前缀无映射及 HTTP 403/FORBIDDEN，不开放生产权限。后续地址分区与人工补分的现行 HTTP 断言保持 201/200；相关网点调度导入/建规则及操作员收件/补分岗位、历史表约束及 ID 字段已逐项核对；返修以同一 Corretto 21 / Maven 3.9.16 离线 clean test-compile 命令重新编译（99 主源码、62 测试源码），退出 0；未运行容器或真实 HTTP 测试，真库实际断言仍等 CI。
- Unverified Items / Blockers（最终）：第三轮 CI 已通过，前两轮失败已解决；仍待浏览器真实后端闭环（合成 API 页面单独验证不等于真实 E2E）；外部承运商、真实扫码枪、外部 MQ/调度器、生产部署仍未联调。禁止跳过这些门禁后宣称完成。
