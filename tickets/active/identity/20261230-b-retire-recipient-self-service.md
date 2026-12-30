# 20261230-B 下线独立收件人端，保留网点履约事实

**所属 Spec** 原 Identity/0002、Tracking/0001 收件人自助查件；本票按用户确定的 B2B 共配网点运营边界退役该产品面。

**状态** `dev-complete`；真实库与 Compose 留待批次验收。

**前置依赖 / Worktree** `09a7745` / `E:/delivery-scope-recipient` / `scope-20261230/recipient`。

## 业务结果与边界

- 移除 `/recipient.html` 与员工壳上的链接、快捷角色、收件人会话 UI；Vite 和 Nginx 都不将退役 URL 重定向到工作台。
- 移除 `/api/v1/recipient-auth/**` 与 `/api/v1/me/**` 的登录、OTP、演示收件箱、自助查件、凭证、取件码及业务联系接口，未添加匿名替代；旧 URL 落入安全默认拒绝（未登录 401、员工 403；写请求仍受 CSRF 约束）。旧 RECIPIENT authority 无法访问员工会话及凭证。
- 保留员工鉴权、本网点权限、运单/保管/异常追溯、地址和联系电话、签收结果与私有凭证存储、员工授权下载、驿站实物收件和核销（六位码或按原规则人工核验）；不新增面向顾客的交付通道。生产仍主动拒绝遗留演示 profile/收件箱配置，不会启动旧功能。
- 未修改/删除历史 Flyway 文件，不建 V44，不删除历史账户、验证码表、事件、证明或联系方式。保留有效的实物保管/交接状态 `RECIPIENT`；它不是登录身份。
- 演示改用 `identity-demo,demo-showcase`，人员合成数据与网点运营流程保留。JMeter 第三组由公开自助查询改为有员工权限的运单分页，Redis 对照保留员工片区查询；此后的性能指标不能与旧收件人实验直接比较。

## 验收记录

- **Source Branch / Source Commit**：`scope-20261230/recipient` / `1f17947ab4ad18793e5fd5e2350e42e1470cc277`。
- **Changed Files**：后端 `identity/{EmployeeSecurity,EmployeeAuthController,ShowcaseAccessController,DemoEmployeeData}`、移除 `identity/Recipient*` 与 `tracking/Recipient*`，清理只服务收件人端的取件码/凭证读取方法与 Sentinel 配置；`web/{recipient.html,src/Recipient*,src/recipient*,src/App.vue,vite.config.ts}`；演示配置、冒烟、JMeter、受影响的 Java/Node/Playwright 回归。61 个实现文件，完整名单：`git show --name-status 1f17947`。
- **Tests / Test Results**：
  - `mvn -B -o -f delivery/pom.xml -Dtest=RecipientRetirementSecurityTests,ProdSafetyCheckTests test`（Corretto 21、已安装 Maven 3.10.1）退出 0；105 个生产源文件首次编译、59 个测试源文件编译；Spring 安全/生产防线 7/7 通过。
  - `npm run build` 退出 0；`node --test tests/recipient-retirement.test.mjs tests/batch3-consolidation.test.mjs tests/consoleWorkbench.test.mjs tests/apiCsrfCache.test.ts tests/workbenchEntries.test.mjs` 退出 0，23/23 通过。产物只含一个 HTML 入口。
  - 本机 Edge 无头打开 Vite production preview，实际渲染员工登录且无收件人链接（后端使用仅返回访客状态的测试替身，非真实员工登录）。HTTP 检查 `/` → 200、`/recipient.html` → 404；退出 0。
  - 4 个受影响浏览器脚本通过 `node --check`；4 个 PowerShell 脚本 AST 解析通过，JMeter XML 可解析并保留 3 个运营线程组；`git diff --check` 通过。未执行压测。
- **Unverified Items / Blockers**：Windows Docker Desktop Linux engine pipe 未运行，未启动额外重负载栈。真实 MySQL 下的 `ShowcaseAccessTests, DeliveryProofHttpTests, StationPickupClosureHttpTests, PickupCodeTtlAndProofTests, IndustryAlignmentTests, Wave1CrossTrackIntegrationTests`、独立 Nginx/Compose 冒烟、Playwright 后端闭环与历史迁移回放仅编译/语法检查或待跑。无 schema 差异，不能把它表述为真实升级实测。

## Review 发现 / Integration

- **自检**：生产代码无旧控制器、旧公开查询方法、前端发行入口或公开替代入口；生产残留项仅为拒绝遗留演示配置的保护。网点凭证授权仍独立于自助查件。
- **Integration Branch / Commit / Tests**：由批次协调者填写。推荐只跑上列真实库用例及单一隔离 Compose 冒烟，在真实员工权限下校验凭证可下载、未授权拒绝，以及站长两种核销方式。
- **共同文件**：`App.vue` 移除收件人 UI，`DemoShowcaseData.java` 只去掉收件人 profile 条件，`IndustryAlignmentTests.java` 保留格口场景；合并 A 的地址/品牌改动时保留双方非重叠语义。

## 偏差登记与知识晋升

- [ ] 协调者更新 README（演示入口/身份/截图说明）、PROJECT、ROADMAP、MODULES、ARCHITECTURE、ENGINEERING、DATABASE、STATE；区分真实履约与历史自助查件。
- [ ] 协调者将 Identity/0002、Tracking/0001 标为历史/退役，不继续把 OTP、公开包裹查询、公开凭证/联系方式或取件码作为当前接口。
- [ ] 将旧收件人性能数字标为历史；不可作为当前员工查询测量结果。若修改三份带行号目录文档，运行 `node scripts/sync-doc-toc.mjs`。

## 独立 Review 返修（C2 工作树单独提交，不计入 C2 实现）

- 发现 1：现场批次浏览器脚本去掉收件人登录参数后仍引用未定义的 `login`，导致丢响回放无法执行。返修 `b37df43bb1f76c39993673aaae57971920d01809`，将参数明确改为 `simulateLostResponse`，分别调用 true/false，保留丢响获原批次 ID、HTTP 200 重放、ID 一致及正常 201 新批次。
- 发现 2：回库事件文本可能同时被员工追溯与原始事件区匹配。返修 `0821ac28d61913bda981bcaf1caf9c916b4b3ac8`，改为专属 `保管与异常追溯` region 内 exact 匹配。
- `node --check web/tests/live-batch.e2e.mjs`、`node --check web/tests/refinement-abc.e2e.mjs` 退出 0；`node --test web/tests/recipient-retirement.test.mjs` 退出 0，4/4（含两条新增静态回归）。未执行 Docker/live browser replay，待批次集成验收。
