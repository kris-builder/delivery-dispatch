# 模块 Ticket 索引

项目级 Spec 在上一级 `docs/`，包括[项目手册](../PROJECT.md)、[模块设计](../MODULES.md)、[架构设计](../ARCHITECTURE.md)、[数据模型](../DATABASE.md)和[工程规范](../ENGINEERING.md)。本目录按模块存放 Ticket，每个编号文件描述一项业务交付。

## Spec 和 Ticket 命名

| 对象 | 文件与标题 | 引用方式 |
| --- | --- | --- |
| 项目级 Spec | `docs/` 下现有的项目设计文档，按主题维护。 | 用文档名和章节链接。 |
| 模块 Ticket | `docs/specs/<模块>/<四位编号>-<英文短名>.md`。一级标题用「四位编号 中文业务结果」。编号在模块内递增。 | 用 `模块/编号` 加中文标题，链接到 Ticket 文件。 |
| 活跃执行子票 | `tickets/active/<模块>/<两位票号>-<英文短名>.md`（模板见 `tickets/templates/slice-ticket.md`，已合入票归档至 `.archive/tickets/`）。 | 用 `模块/编号#子票号` 加中文标题，并给出实际文件路径。 |

文件名的英文短名用小写单词，以连字符分隔。标题和索引使用一致的业务术语，例如「生成领件草案」「发布直派清单」「扫码领件」。模块 Ticket 链接适用的项目级 Spec 章节。新开或进行中的切片统一在 `tickets/active/<模块>/` 维护，禁止在 `.scratch/` 存放正式任务状态。

例如，[fulfillment/0001 扫码入站、自动分区与查件](fulfillment/0001-inbound-scan-and-area-matching.md) 是现行模块 Spec；后续切片按 `tickets/active/<模块>/<两位票号>-<英文短名>.md` 建票，合入 `main` 后归档至 `.archive/tickets/`。

## 现行模块索引

| 模块或操作入口 | 当前入口 | 接续条件 |
| --- | --- | --- |
| 网点与运力 `station` | [0001 片区责任与当班人员](station/0001-station-areas-and-capacity.md) | 按业务日验证请假、替班与当前在岗人员。 |
| 包裹履约 `fulfillment` | [0001 扫码入站、自动分区与查件](fulfillment/0001-inbound-scan-and-area-matching.md) · [0002 异常跟进、遗失与找回](fulfillment/0002-exception-ownership-and-recovery.md) · [0003 显式状态机、多品牌与在途拦截](fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md) | `0003` 已按 Stage 4 落地显式 FSM、`BrandWaybillAdapter`、电商拦截 Webhook 及入站作废。 |
| 账号与身份 `identity` | [0001 网点与驿站员工权限](identity/0001-station-accounts-and-access.md) · [0002 收件人账号与登录](identity/0002-recipient-accounts-and-access.md) | 验网点岗位、站长与收件人各自的单位或运单权限。 |
| 下属驿站 `pickup-station` | [0001 分拨交接、对账与自取](pickup-station/0001-transfer-and-receiving.md) | 网点直送驿站单交接（ADR-050），验实际发出、批签、拒收回交、备货与取件码核销。 |
| 配送员工作台 `courier` | [0001 配送员领件、派送与扫码回库](courier/0001-trip-delivery-workbench.md) | 由在岗负责人扫码领取，按实际交接处理签收、受阻与本人扫码一次回库。 |
| 收件人服务 `tracking` | [0001 收件人查件与通知演示](tracking/0001-recipient-parcel-tracking.md) | 保留收件人查件、取件码、当前保管方业务联系与签收凭证。 |

## 已归档与已移除 Spec

- **配送计划 `planning`（V41 已移除）**：历史 Spec 已归档至 [.archive/specs/planning/0001-area-pickup-plan.md](../../.archive/specs/planning/0001-area-pickup-plan.md) 与 [.archive/specs/planning/0002-release-home-pickup-authorizations.md](../../.archive/specs/planning/0002-release-home-pickup-authorizations.md)。现行上门件按片区负责人、请假和替班分配，调度可逐票改派。
- **收件人 AI 客服 `tracking/0002`（ADR-049 已移除）**：已归档至 [.archive/specs/tracking/0002-recipient-ai-support.md](../../.archive/specs/tracking/0002-recipient-ai-support.md)。
- **在途查件 `presence`、预计送达 `eta`（V36 已移除）与转运司机（ADR-050 已移除）**：历史实现查 Git 与 `.archive/`。

按[路线图](../ROADMAP.md#当前阶段与开工入口)先完成网点直派，再进入驿站分拨验收与自取。共用履约契约见[履约状态与计划发布](../MODULES.md#履约状态与计划发布)。

并行工作时，先对齐共享输入和输出。独立模块可用固定数据过自己的业务测试，联调再换成实际模块接口。有基线提交后，各任务按协作规则使用独立 worktree、端口和测试库。
