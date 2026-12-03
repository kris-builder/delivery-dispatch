# 模块 Ticket 索引

项目级 Spec 在上一级 `docs/`，包括[项目手册](../PROJECT.md)、[模块设计](../MODULES.md)、[架构设计](../ARCHITECTURE.md)、[数据模型](../DATABASE.md)和[工程规范](../ENGINEERING.md)。本目录按模块存放 Ticket，每个编号文件描述一项业务交付。

## Spec 和 Ticket 命名

| 对象 | 文件与标题 | 引用方式 |
| --- | --- | --- |
| 项目级 Spec | `docs/` 下现有的项目设计文档，按主题维护。 | 用文档名和章节链接。 |
| 模块 Ticket | `docs/specs/<模块>/<四位编号>-<英文短名>.md`。一级标题用「四位编号 中文业务结果」。编号在模块内递增。 | 用 `模块/编号` 加中文标题，链接到 Ticket 文件。 |
| 活跃执行子票 | `tickets/active/<模块>/<两位票号>-<英文短名>.md`（模板见 `tickets/templates/slice-ticket.md`，已合入票归档至 `.archive/tickets/`）。 | 用 `模块/编号#子票号` 加中文标题，并给出实际文件路径。 |

文件名的英文短名用小写单词，以连字符分隔。标题和索引使用一致的业务术语，例如「生成领件草案」「发布直派清单」「扫码领件」。模块 Ticket 链接适用的项目级 Spec 章节。新开或进行中的切片统一在 `tickets/active/<模块>/` 维护，禁止在 `.scratch/` 存放正式任务状态。

例如，[planning/0001 按片区生成和调整领件草案](planning/0001-area-pickup-plan.md) 是模块 Ticket，后续切片按 `tickets/active/<模块>/<两位票号>-<英文短名>.md` 建票并在合入 `main` 后归档至 `.archive/tickets/`。

## 模块索引

| 模块或操作入口 | 当前入口 | 接续条件 |
| --- | --- | --- |
| 网点与运力 `station` | [0001 片区责任与当班人员](station/0001-station-areas-and-capacity.md) | 可独立验收片区、班次和当前在岗人员。 |
| 包裹履约 `fulfillment` | [0001 扫码入站、自动分区与查件](fulfillment/0001-inbound-scan-and-area-matching.md) · [0002 异常跟进、遗失与找回](fulfillment/0002-exception-ownership-and-recovery.md) · [0003 显式状态机、多品牌与在途拦截](fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md) | `0003` 按 Stage 4 落地显式 FSM、`BrandWaybillAdapter`、电商拦截 Webhook 及入站作废/计划撤销。 |
| 配送计划 `planning` | [0001 按片区生成和调整领件草案](planning/0001-area-pickup-plan.md) · [0002 发布网点直派清单与逐票领件授权](planning/0002-release-home-pickup-authorizations.md) | 草案与直派发布均已交付并验收，沿用真实 HOME 候选与站内保管规则。 |
| 账号与身份 `identity` | [0001 网点与驿站员工权限](identity/0001-station-accounts-and-access.md) · [0002 收件人账号与登录](identity/0002-recipient-accounts-and-access.md) | 验网点岗位、站长与收件人各自的单位或运单权限。 |
| 下属驿站 `pickup-station` | [0001 分拨交接、对账与自取](pickup-station/0001-transfer-and-receiving.md) | 第 2 阶段验实际发出、驿站批签、拒收回交、备货与核销。 |
| 转运司机工作台 `transfer-driver` | [0001 网点转运司机工作台](transfer-driver/0001-station-transfer-workbench.md) | 使用驿站分拨批次和履约交接，验司机接手、现场核对和异常回交。 |
| 配送员工作台 `courier` | [0001 按趟领件与配送工作台](courier/0001-trip-delivery-workbench.md) | 先用固定数据验页面，联调依赖配送员登录、已发布清单和履约交接操作。 |
| 收件人服务 `tracking` | [0001 收件人查件与通知演示](tracking/0001-recipient-parcel-tracking.md) · [0002 收件人 AI 智能客服](tracking/0002-recipient-ai-support.md) | MVP 查件依赖收件人会话和履约记录。Stage 8 终局交付独立 Python AI 客服（只读 Java Facade 工具）。 |
| 在途查件 `presence` | [0001 在途位置与剩余路程](presence/0001-trip-location-and-remaining-route.md) | Stage 5 交付 Redis 治理（GEO 围栏/分布式锁/在途点位 TTL），用模拟高德联调路线。 |
| 预计送达 `eta` | [0001 动态预计送达](eta/0001-in-transit-delivery-estimate.md) | Stage 3 基础 ETA 已合入；Stage 5 评估 Redis 位置与路线特征，Stage 6 接入 RocketMQ 异步闭环与派费红冲对账，Stage 7 压测。 |

按[路线图](../ROADMAP.md#当前阶段与开工入口)先完成网点直派，再进入驿站分拨验收、自取、基础 ETA、AI 客服和增强阶段。共用履约契约见[履约状态与计划发布](../MODULES.md#履约状态与计划发布)。

并行工作时，先对齐共享输入和输出。独立模块可用固定数据过自己的业务测试，联调再换成实际模块接口。有基线提交后，各任务按协作规则使用独立 worktree、端口和测试库。
