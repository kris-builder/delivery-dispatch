# 末端配送项目协作规则

## 项目规则与资料入口

- 仓库根目录 `AGENTS.md` 是公共协作规则的唯一入口（各工作树保持同一入口）。开工先核对仓库、分支、工作树、基线和文件访问权限，保护已有改动；路径或权限成为阻塞时报告具体位置。
- 从 [README](README.md) 找启动与文档入口。[PROJECT](docs/PROJECT.md) 定范围，[ROADMAP](docs/ROADMAP.md) 定阶段，[MODULES](docs/MODULES.md) 定模块职责和业务流，[ARCHITECTURE](docs/ARCHITECTURE.md) 定技术与事务，[DATABASE](docs/DATABASE.md) 定数据模型，[ENGINEERING](docs/ENGINEERING.md) 定接口、权限、时间和验证。
- 读取 `ENGINEERING.md` / `DATABASE.md` / `ARCHITECTURE.md` 时先切前 30 行顶部目录再按行号切片，禁止无故全文加载；修改上述三份文档后必须运行 `node scripts/sync-doc-toc.mjs` 同步顶部目录行号（CI 自动校验）。
- 现行模块 Spec 在 `docs/specs/<模块>/`，活跃执行子票在 `tickets/active/<模块>/`，模板在 `tickets/templates/slice-ticket.md`，已合入票与退役资料归档在 `.archive/`。[命名及引用](docs/specs/README.md#spec-和-ticket-命名)。业务规则查现行 Spec，活跃状态查对应子票，代码及提交查 Git，PR 与 CI 查 GitHub。
- 只更新受影响的权威文档。设计变更更新相关 Spec，跨模块契约、数据归属或架构变更追加 ADR。活跃切片进度、Review 发现与返修交接写入 `tickets/active/<模块>/`，禁止往 `docs/specs/` 末尾追加交接或实验日志，禁止另建重复进度文档。

## 仓库目录职责与 Agent 读写权限

| 目录 | 定位与内容 | Agent 默认读写权限 |
| --- | --- | --- |
| `docs/`、`docs/specs/` | 静态真相源（项目规则、架构契约、现行模块 Spec） | **默认只读**（仅设计/规则变更经协调者更新，禁止追加开发流水） |
| `tickets/STATE.md` | 全局活记忆（当前基线、硬约束、待决债，严格 ≤ 100 行且保持轻量） | **全员启动必读**（仅写长期约束与当前基线，禁写批次流水） |
| `tickets/active/`、`tickets/templates/` | 活跃执行态（进行中切片子票、Review 发现与 UTF-8 交接摘要） | **按职责读写**（协调者建票与汇总，Developer/Reviewer 读写对应切片） |
| `tickets/backlog/` | 延后需求区（二期/非阻塞切片） | **开发 Thread 默认禁读**（仅主协调者排期与拆票时查阅） |
| `.archive/` | 历史归档区（`tickets/` 已合入票、`specs/` 退役 Spec、`docs/` 退役文档、`experiments/` 实验/校准记录、`toolchain/` 离线工具链） | **新开发 Thread 默认禁读**（防止旧上下文污染；`toolchain/` 严禁修改） |
| `.scratch/` | 个人临时草稿区 | **禁止 Agent 存放或写入正式任务状态** |

## 角色与上下文加载

职责由所任角色决定。各角色启动先读本文件与[全局活记忆](tickets/STATE.md)；独立审查者另读[交付审查规则](.agents/skills/review-delivery/SKILL.md)。默认不加载整目录、无关 Spec、旧票或完整对话。

| 角色 | 职责 | 任务交接时读 | 按需读 |
| --- | --- | --- | --- |
| 主协调者 Orchestrator | 定目标、依赖和验收，派工与并行编排，裁决分歧、集成和交付 | 路线图、原票、依赖、基线及已有证据 | [主协调者操作手册](docs/ORCHESTRATION.md#主协调者专用)、跨模块契约、集成差异及阻塞证据 |
| 开发者 Developer | 定方案、实现与自测，维护获授权的模块 Spec 和原票 | 原票、工作树、基线、适用 Spec、关键约束及验收 | 实际源码、夹具、迁移、接口、调用方及相关决策 |
| 独立审查者 Reviewer | 只读审指定变更，对照 Spec 输出发现、严重度与位置 | 基线和提交 SHA、实际差异、适用约束、验收条件及测试证据 | 受影响的调用方、数据库约束和测试 |
| 专项专家 Specialist | 回答限定研究问题，说明依据、风险、建议和适用条件 | 专项问题、必要资料及当前决策背景 | 直接相关的实现、约束及证据 |

- **主协调者专用规则**：T3 CLI 派工、连通性判定、模型分级、上下文投喂、批次回交、合入收尾与 `scripts/archive-batch.ps1` 归档流程一律以[主协调者操作手册](docs/ORCHESTRATION.md#主协调者专用)为准，主协调者开工必读；其他角色无需加载。
- 交接优先给具体版本和章节链接，关键约束简述。开发和返修按[开发对话接续规则](docs/ORCHESTRATION.md#开发对话接续与集中返修)交接。
- 主协调者在完成、阻塞或需要决策时介入；开发者无需逐步汇报。专项建议需经决策或确认才可改变任务范围。

## 自主决策与工程底线

- 开发者自主决定票内实现、现有架构内的技术选择、测试与夹具、不改业务规则的重构和可恢复的修复；记录影响结果的假设，以已有证据决定定向验证范围。
- 遇无法自行解决的 Spec 与业务冲突、关键测试失败、合并/工作树冲突，以及业务规则或核心权限变更、破坏性迁移、重大重构、重要依赖、高危安全问题或超授权操作，暂停受影响工作并报告主协调者。
- 遵循[工程规范](docs/ENGINEERING.md)：服务端校验会话、岗位和资源归属；履约事实以已提交的 MySQL 状态为准；业务与常规验收统一北京时间。采用合成演示账号及独立测试库，并行工作树隔离端口和库；配置示例用占位符，仅提交可公开样例。
- 使用 [TDD 与开发自检](docs/ENGINEERING.md#开发验证与自检)。保留真实 MySQL 对并发、回滚、空库及已有数据升级的验证。重要 HTTP 写入核对响应及落库，扫码与核心 E2E 依规范验收。记录实际命令、退出码、结果和未验证项。

## Ticket 状态与保护红线

- Ticket 状态沿用 `ready-for-agent`、`in-progress`、`dev-complete`、`batch-verified`、`merged`、`blocked`。开发者填写 `Source Branch`、`Source Commit`、`Changed Files`、`Tests`、`Test Results`、`Unverified Items`、`Blockers`；主协调者补 `Integration Branch`、`Integration Commit`、`Integration Tests`、`PR`、`Merge Commit`。
- 开发者必须自检，自检单列且不计独立审查。普通任务一次独立 Review；认证授权、保管转移、并发写状态或迁移等高风险任务最多两位。同根因只算一个有效问题。修复由开发者完成，审查者仅复核受影响差异和回归。CI 与独立审查分别取证。
- 禁止强推、跳过失败 CI 或绕过仓库保护。高严重性或阻塞问题解决后才可合并；批次集成、PR 与归档流程见[主协调者操作手册](docs/ORCHESTRATION.md#主协调者专用)。
