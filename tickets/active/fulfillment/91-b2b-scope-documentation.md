# 91 B2B 共配网点收口权威文档同步

**所属 Spec** [项目手册](../../../docs/PROJECT.md)、[架构 ADR-051](../../../docs/ARCHITECTURE.md#决策记录)、[主批次](08-b2b-scope-final.md)

**状态** `dev-complete`（文档自检通过，整批实际验收待协调者）

**前置依赖 / Worktree** `scope-20261230/docs`，基线 `7b3d0f0aadbed8665ed206b52ac1d2a784d91996`，独立文档工作树；C2 依据源提交 `cc0477667f09efaf9af3a03d14fbddbe1ca7ac4e` 实际差异同步，不提前声称合入 main、真实库或生产验证。

## 交付结果

- 明确产品客户为多品牌共配网点老板，模拟应到数据起步；精确地址、内部人员作业、保管与异常、员工凭证、驿站确认可取/领取、妥投派费与按日漏账对账。
- 现行接口和权限目录删去段码、独立收件人、人工任意费/新扣减、新改上门诉求及无调用方 GEO 最近/围栏；历史事件、数据与旧指纹/V24 迁移兼容保留。解释旧货架 metadata 和 `shelvings` 请求兼容，不提供当前货架 UI/库存投影。
- 历史收件人 Spec 原地清晰标记退役，索引移出当前业务；旧测试、截图和性能记录标为历史，不删除档案或声称现行性能；当前 JMeter 员工查询非旧组可比结果。
- 不改生产代码、Flyway、历史试验或 `.archive/`。文档依源变更整合 C2，但真实联调验收仍待批次。

## 证据

- **Source Branch / Source Commit**：`scope-20261230/docs` / 本票随源提交，最终 SHA 从 Git 读取。
- **Changed Files**：README、PROJECT、MODULES、ARCHITECTURE（新 ADR-051）、DATABASE、ENGINEERING、ROADMAP、Spec 索引和 8 份受影响模块 Spec、STATE、本票（完整列表见 Git 差异）。
- **Tests / Test Results**：
  - `node scripts/sync-doc-toc.mjs`、`node scripts/sync-doc-toc.mjs --check`：退出 0，三份行号目录通过。
  - 已改文档相对链接与可检查标题锚点扫描（89 个引用；不打开归档历史文件）：无缺失目标；非完整 GitHub 渲染验证。
  - `git diff --check`：退出 0；STATE 36 行，低于 100 行红线；检查当前目录无已退役控制器活跃接口声明。自检不计独立审查。
- **Unverified Items / Blockers**：未执行 Java、MySQL/Redis、Compose 或浏览器测试（本票仅文档，Docker 不可用）；未重新运行历史性能实验，不能作为当前基线。C2 已有源提交，其集成与运行验收由协调者补证。

## 集成后的最后核对

- [ ] 确认 C2 源提交及后续返修全部进入集成，当前文档措辞与真实代码一致。
- [ ] 记录最终合入、测试结论及未验证项，不将阶段性单元测试替代真实 HTTP/数据库验收；归档后按主票流程更新 ROADMAP 与 STATE 的活跃路径和基线。
- [ ] 三份目录重新 `--check`，全批次 diff check；确认未删除历史 SQL、表列、财务及实物保管事实。
