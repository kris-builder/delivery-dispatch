# 末端配送项目协作规则

## 项目规则与资料入口

- `E:/delivery-dispatch/AGENTS.md` 是公共协作规则的唯一入口。各工作树的 `AGENTS.md` 指向这里。开工核对仓库、分支、工作树、基线和文件访问权限，保护已有改动。路径或权限成为阻塞时报告具体位置。
- 从 [README](README.md) 找任务入口。[PROJECT](docs/PROJECT.md) 定范围，[ROADMAP](docs/ROADMAP.md) 定阶段，[MODULES](docs/MODULES.md) 定模块职责和业务流，[ARCHITECTURE](docs/ARCHITECTURE.md) 定技术与事务，[DATABASE](docs/DATABASE.md) 定数据模型，[ENGINEERING](docs/ENGINEERING.md) 定接口、权限、时间和验证（读取 `ENGINEERING.md` / `DATABASE.md` / `ARCHITECTURE.md` 时先切前 30 行顶部目录再按行号切片，禁止无故全文加载；修改上述三份文档后必须运行 `node scripts/sync-doc-toc.mjs` 同步顶部目录行号，CI 自动校验）。
- 项目级 Spec 在 `docs/`，模块 Spec 在 `docs/specs/<模块>/`，活跃执行子票在 `tickets/active/<模块>/`，子票模板在 `tickets/templates/slice-ticket.md`，已合入票与实验归档在 `.archive/`。[命名及引用](docs/specs/README.md#spec-和-ticket-命名)。业务规则查当前 Spec，活跃状态查对应子票，代码及提交查 Git，PR 与 CI 查 GitHub。
- 只更新受影响的权威文档。设计变更更新相关 Spec，跨模块契约、数据归属或架构变更追加决策记录。活跃切片进度、Review 发现与返修交接写入 `tickets/active/<模块>/`，禁止往 `docs/specs/` 末尾追加交接或实验日志，禁止另建重复进度文档。

## 仓库目录职责与 Agent 读写权限

| 目录 | 定位与内容 | Agent 默认读写权限 |
| --- | --- | --- |
| `docs/`、`docs/specs/` | 静态真相源（项目规则、架构契约、模块 Spec 与验收标准） | **默认只读**（仅设计/规则变更经协调者更新，禁止追加开发流水） |
| `tickets/STATE.md` | 全局活记忆（当前里程碑、长期隐性约束、待决技术债，严格 ≤ 100 行） | **全员启动必读**（随变更同步回写长期规则，合入前由 Reviewer 复核） |
| `tickets/active/`、`tickets/templates/` | 活跃执行态（未完成/进行中切片子票、Review 发现与 UTF-8 交接摘要） | **按职责读写**（协调者建票与汇总，Developer/Reviewer 读写对应切片） |
| `tickets/backlog/` | 延后需求区（MVP 后二期/非阻塞切片） | **开发 Thread 默认禁读**（仅主协调者排期与拆票时查阅） |
| `.archive/` | 历史归档区（`.archive/tickets/` 已合入归档、`.archive/experiments/` 实验数据、`.archive/toolchain/` 离线工具链） | **新开发 Thread 默认禁读**（防止旧上下文污染；`toolchain/` 严禁修改） |
| `.scratch/` | 个人临时草稿区 | **禁止 Agent 存放或写入正式任务状态** |

## 角色与上下文加载

职责由所任角色决定。主协调者按任务选择执行者和模型，同一模型可以承担不同任务的不同角色。各角色按分工在授权范围内行动，记录实际证据并复用仍适用的结果。

| 角色 | 职责 | 任务交接时读 | 按需读 |
| --- | --- | --- | --- |
| 主协调者 Orchestrator | 定目标、依赖和验收，分配角色与并行范围，等待结果、裁决分歧、集成和交付 | 当前路线图、原票、依赖、基线及已有证据 | [主协调者专用操作](docs/ORCHESTRATION.md#主协调者专用)、跨模块契约、集成差异及阻塞证据 |
| 开发者 Developer | 定方案、实现与自测，提交并维护获授权的模块 Spec 和原票 | 原票、工作树、基线、适用 Spec、关键约束及验收 | 实际源码、夹具、迁移、接口、调用方及相关决策 |
| 独立审查者 Reviewer | 只读审指定变更，对照 Spec 提供有依据的发现、严重度与位置 | 基线和提交 SHA、实际差异、适用约束、验收条件及测试证据 | 受影响的调用方、数据库约束和测试 |
| 专项专家 Specialist | 回答限定的研究问题，说明依据、风险、建议和适用条件 | 专项问题、必要资料及当前决策背景 | 直接相关的实现、约束及证据 |

- 各角色启动先读根规则与[全局活记忆](tickets/STATE.md)（所有新开 Thread 必须与 `AGENTS.md` 一起先读 `tickets/STATE.md`）。独立审查者另读[交付审查规则](.agents/skills/review-delivery/SKILL.md)。默认不加载整目录、无关 Spec、旧票或完整对话。普通任务无需加载别的角色的操作细则或模块试点。
- 交接优先给具体版本和章节链接，关键约束简述。区分路径引用、消息中传入的正文、运行时自动加载和主动查阅。收到路径后核对实际访问权限和基线；自动读取以运行证据为准。开发和返修按[开发对话接续规则](docs/ORCHESTRATION.md#开发对话接续与集中返修)交接。
- 主协调者在完成、阻塞或需要决策时介入。开发者无需逐步汇报，按实际需要由主协调者安排其他角色。专项建议需经决策或确认才可改变任务范围。
- **强制派工通道（T3 CLI）**：主协调者派发开发、审查、返修或验收 Thread 时，一律通过 `t3` CLI（`t3 thread start` / `t3 thread send`）执行，禁止静默降级为 IDE 内置子代理。
- **T3 连通性判定**：以 `t3 thread list --json` 能否返回为准，禁止仅凭 `t3 status` 的 Service 状态判定未启动；确未连通时先启动 T3 或报告阻塞。
- **异构模型默认参数**：开发/验收默认 Codex（`gpt-6.2-sol`，`reasoningEffort=medium`），独立审查默认跨模型异构。

## 自主决策与实现验证

- 开发者自主决定票内实现、现有架构内的技术选择、测试与夹具、不改业务规则的重构和可恢复的修复。记录影响结果的假设，以已有证据决定定向验证范围。
- 遇到无法自行解决的 Spec 与业务冲突、关键测试失败、合并冲突或工作树所有权冲突，以及业务规则或核心权限变更、破坏性迁移、重大重构或架构调整、重要依赖、高严重性安全问题或超授权操作，暂停受影响工作并报告主协调者。需要用户决策或授权时由主协调者确认。
- 遵循[工程规范](docs/ENGINEERING.md)：服务端校验会话、岗位和资源归属；履约事实以已提交的 MySQL 状态为准；业务与常规验收统一北京时间。采用合成演示账号及独立测试库，并行工作树隔离端口和库；配置示例用占位符，仅提交可公开样例、数据获取说明及可复验加工脚本。
- 使用 [TDD 与开发自检](docs/ENGINEERING.md#开发验证与自检)。保留真实 MySQL 对并发、回滚、空库及已有数据升级的验证。重要 HTTP 写入核对响应及落库，扫码与核心 E2E 依规范验收。记录实际命令、退出码、结果和未验证项。

## Ticket 与独立审查

- 试点 Ticket 沿用 `ready-for-agent`、`in-progress`、`dev-complete`、`batch-verified`、`merged`、`blocked`。状态和阻塞写回原票。开发者使用 `Source Branch`、`Source Commit`、`Changed Files`、`Tests`、`Test Results`、`Unverified Items`、`Blockers`；主协调者补 `Integration Branch`、`Integration Commit`、`Integration Tests`、`PR`、`Merge Commit`。同义字段复用，待执行验证只记为计划。
- 开发者必须自检，自检单列且不计独立审查。普通任务一次独立 Review；认证授权、保管转移、并发写状态或迁移等高风险任务按需增加第二位，最多两位。现有流程产生且仍适用的独立审查计入次数，复用其证据。同根因只算一个有效问题。修复由开发者完成，审查者仅复核受影响差异和回归。CI 与独立审查分别取证。

## 批次交付

- 主协调者核对集成新增风险和证据缺口，不复做完整代码审查。批次查实际测试、类型检查、核心 E2E 和前后端构建证据，通过后由主协调者交付；合并后归档与工作树/分支清理统一调用 `scripts/archive-batch.ps1`。禁止强推、跳过失败 CI 或绕过仓库保护。高严重性或阻塞问题解决后才可合并。
