# 项目手册

## 项目解决什么问题

本项目是**快递末端派件网点运营管理系统**。网点负责包裹实收、分拣、调度、直派、分拨和异常跟进。下属驿站是拥有独立实物保管责任的协作单位，负责本站验收、保管、备货和收件人自取核销。智能快递柜与商铺仍可作为经确认的外部自取点。当前范围限于派件，不包含寄件。 [分流与交接](MODULES.md#上门派送与到点自取)

系统使用 Java 21、Spring Boot、MySQL、Vue 3 和 TypeScript。模块化单体使用统一后端、数据库和 Web 前端，按岗位和资源归属隔离操作。 [架构设计](ARCHITECTURE.md)

## 谁在用

| 参与方 | 需要解决的问题 |
| --- | --- |
| 网点操作员 | 扫码实收、按去向备货、确认实际分拨出库，核对网点库存和发往驿站的差异。 |
| 网点调度 | 维护网点片区与运力，发布网点直派清单，按批次把合适的件分拨给下属驿站。 |
| 网点配送员 | 从本网点扫码领取直派件，办理上门投递、交约定的快递柜或商铺，以及装车回库和异常返站。 |
| 网点转运司机 | 按调拨单从网点接手整批货，送到指定驿站，当场共同核对正常接收件和异常件。 |
| 驿站站长 | 查本站分拨清单，扫码验收和登记差异，确认本站备货与领取。收件人提出改上门时记录诉求，由网点跟进。 |
| 驿站分拣员 | 仅对本站已验收且仍由本站保管的包裹办理上架和备货。 |
| 收件人 | 验证手机号后查看本人快件，也可通过运单号添加关注。能查当前进度、预计时段和实际投递去向，并在该票件下向智能客服提问。需要核实未收到或希望重新安排时，可联系网点员工。 |

## 业务流程

1. **核对上游应到与实收。** 上游提供入站批次和应到明细，网点扫码确认实到实物。收货时发现破损或无可辨认面单，登记异常并隔离；无单号用临时异常编号。完成当次核对后，同批应到、实见、异常暂存及未收到的件都可查。
2. **确认分流。** 约定上门、投柜或交普通商铺代收点的件，进入网点配送员的直派安排。约定下属驿站自取的件走分拨。地址、去向或收件约定无法确定时先保留实收，由人员核对。
3. **网点交件、驿站当场验收。** 网点与转运司机确认实际发出，驿站站长按实发清单签收正常件，逐票登记缺件、破损和错件。实物拒收后记录司机实际接回，网点扫码验收后才转回保管。缺件保留最后可信交接，由网点待查。
4. **驿站备货与自取。** 站长为本站实际保管且符合自取约定的包裹标记备好，实际交给取件人后核销。改上门诉求仅交网点跟进，原自取约定及保管责任继续有效。
5. **网点登记投递和异常。** 记录每次实际投递及失败原因。两次有效投递未妥投后，按已有同意处理改投；缺少适用同意时由网点实际收回并跟进。 [投递异常规则](MODULES.md#联系不上收件人的异常件)

## 核心业务规则

- **片区与人员。** 配送片区表示地址的地理归属，交接区表示备货位置。网点调度安排本网点配送员和转运司机，站长只操作本站包裹及分拨。
- **入站与查件。** 运单号在派件网点内唯一，分拨到驿站沿用原运单和包裹标识。重复扫码仍是同一件。总部或承运商发往网点的应到差异以可信上游清单为前提。网点向驿站分拨的差异按本项目内的分拨单和实际发出核对。
- **异常来源与跟进。** 网点首次收货发现的问题先记在上游交接环节，由网点提交上游核查。网点完好交出后在驿站验收发现的问题先记在网点至驿站转运交接环节，由网点跟进。实际保管人与异常归口分别记录。
- **异常件放行。** 缺单号由网点调度联系上游核对后补齐并放行。网点发现外包装破损时，由操作员拍照并联系收件人，按其选择退回理赔或带着异常标记继续送，交付时当面验收。已确认内件破损的，通知收件人并办理退回理赔。 [异常处置](MODULES.md#入站及转运验收异常)
- **缺失件处理。** 网点、驿站、司机和配送员按职责查看异常。下落不明到期进入遗失待核，确认后由责任方发起赔付申请。期限内找回的实物按原运单扫码恢复库存。 [异常归属、遗失与找回](MODULES.md#异常归属遗失与找回)
- **计划与实物。** 草案记录候领清单，发布后同一包裹最多出现在一份生效清单。首笔领件成功时建立本趟，配送员扫完可直接发车。装不下的件由配送员放回交接区并复扫，恢复「未出库」，从本趟实领扣除，留给后续趟次正常领件。现场清点与台账有差异时进入人工复核。
- **调整与交接。** 尚未扫码领件时，网点调度可直接变更现行授权。已扫码领走的件先按状态核对，再由调度确认转交方案并记录实际交接。记录改派人、原因、前后人员和时间。实际保管随扫码交接改变。
- **上门与自取。** 已约定在本站自取的件，由员工确认已备好后进入待领取。需要送到收件地址或外部自取点的件，按趟扫码领取并交接。到点可取、实际领取和上门收件分别记录。投柜或交外部代收点按已确认的约定办理，改点要核对收件人同意的范围。 [《快递市场管理办法》第二十八条](https://sc.spb.gov.cn/scsyzglj/c100065/c100066/202401/89f3fa88e3b44702b108e1e20cae974c.shtml)

## 产品能力与交付顺序

| 能力 | 业务结果 |
| --- | --- |
| 核心业务 | 网点运营、入站分拣、直派、异常处理和实际履约追踪。驿站补齐分拨验收、拒收回交、本站保管、备货与核销。 |
| 智能预测 | 基础动态 ETA 根据计划、配送进度、剩余停靠、片区及历史耗时估算送达时段。增强阶段接入 Redis 最近位置，评估地图路程与耗时的预测收益。 |
| AI 应用 | 收件人用自然语言查本人包裹，客服通过只读工具查询实际履约、有效 ETA 和取件信息，并评估回答质量。 |

依次完成网点直派 MVP、驿站轻量协作、基础 ETA、状态机与多品牌拦截收口、Redis 在途/围栏治理、RocketMQ 异步与派费红冲对账、工程压测治理，最后在 Stage 8 交付独立 Python AI 客服。各阶段验收和当前进度见[路线图](ROADMAP.md)。

端到端演示先走直派送达和失败实际返站。驿站阶段再演示同一分拨批次的正常实收、拒收回交、缺件待查及备货自取。逐票核对保管、实际去向和收件人可见时间线。 [履约设计](MODULES.md#履约状态与计划发布)

## 参考依据

- 从 Fleet-Ops 借鉴任务、司机、配送清单、执行结果和送达凭证的工作流。 [Fleet-Ops 核心概念](https://fleetbase.io/docs/fleet-ops/getting-started/core-concepts)
- 从 Onfleet 借鉴班次、预约时段、趟次限制和批次调度规则。 [Onfleet 批次调度](https://docs.onfleet.com/reference/team-auto-dispatch)
- 路线优化可参考 jsprit 的容量和时间窗约束示例，用合成运单、班次和可复放的耗时数据做对比。 [jsprit 约束](https://github.com/graphhopper/jsprit/blob/master/docs/Walkthrough%20%20%20Constraints.md)
- ETA 使用公开历史数据做留出评估，仓库保留数据来源、处理方式和可公开样例。出站估时和途中更新各按对应的预测时点核对可用输入。 [菜鸟 LaDe-D](https://huggingface.co/datasets/Cainiao-AI/LaDe-D)

### 实现时回查的源码

本机检出位于 `E:\reference`，链接固定到本次阅读的提交。实现对应模块时打开相关入口。

- **配送进度与在途查件。** Fleet-Ops 保存配送员位置，把部分实时更新交给后台并限制算路频率。本网点按运单查件时，先从交接记录找实际配送员，筛掉已处理的停靠点，距离累加到目标站。只在请求剩余路程或预计时段时算路。 [配送状态入口](https://github.com/fleetbase/fleetops/blob/f91a197586b9e41c179f3cf7f730d0fa7f1c256a/server/src/Http/Controllers/Api/v1/OrderController.php#L1361) · [定位上报](https://github.com/fleetbase/fleetops/blob/f91a197586b9e41c179f3cf7f730d0fa7f1c256a/server/src/Http/Controllers/Api/v1/DriverController.php#L321) · [剩余站点](https://github.com/fleetbase/fleetops/blob/f91a197586b9e41c179f3cf7f730d0fa7f1c256a/server/src/Tracking/TrackingContextBuilder.php#L59) · [后台更新](https://github.com/fleetbase/fleetops/blob/f91a197586b9e41c179f3cf7f730d0fa7f1c256a/server/src/Jobs/PublishTrackingUpdate.php#L33)
- **批量排线。** jsprit 用停靠点间的耗时和距离矩阵求解，容量和时间窗有可复用的测试样例。若后续做路线优化，可用同一矩阵对照规则基线，核对预约时窗和每趟容量。求解结果能列出未安排任务，未安排的业务原因由本网点规则给出。 [容量测试](https://github.com/graphhopper/jsprit/blob/da13281b178f0c3c128763a718d87674db53fd6a/jsprit-core/src/test/java/com/graphhopper/jsprit/core/algorithm/CapacityConstraint_IT.java#L39) · [时间窗与矩阵测试](https://github.com/graphhopper/jsprit/blob/da13281b178f0c3c128763a718d87674db53fd6a/jsprit-core/src/test/java/com/graphhopper/jsprit/core/algorithm/MeetTimeWindowConstraint_IT.java#L268) · [未安排任务](https://github.com/graphhopper/jsprit/blob/da13281b178f0c3c128763a718d87674db53fd6a/jsprit-core/src/main/java/com/graphhopper/jsprit/core/problem/solution/VehicleRoutingProblemSolution.java#L118)
- **任务接口与运营事件。** `pyonfleet` 封装路线计划、批量任务和班次 API。`onfleet-developer` 演示导入预约起止时间，以及接收任务完成和失败的回调。两份源码用于参考请求和事件的边界。 [SDK](https://github.com/onfleet/pyonfleet/blob/c8ad6733c89b3940c22690b2a32d0232b042a3f7/onfleet/onfleet.py#L49) · [导入示例](https://github.com/onfleet/developer/blob/924a3ba3320c326bb5e4c60934518e1086e73ddb/api-tools/import-tasks/task-import.py#L69) · [完成与失败事件](https://github.com/onfleet/developer/blob/924a3ba3320c326bb5e4c60934518e1086e73ddb/api-tools/webhooks/python/testwebhooks.py#L44)
- **估时离线验证。** LaDe 用历史配送事件构造剩余任务和实际耗时标签，其速度基线读取实际投递顺序。本项目用预测时已知的配送顺序和已完成进度。增强阶段再测试当时可用的位置特征，按时间切分后在同一留出集比较误差及覆盖率。 [派件样本构造](https://github.com/wenhaomin/LaDe/blob/4d64660aa0c49c7dc9cf627411743faac7753e6f/time_prediction/data/dataset_delivery.py#L159) · [速度基线](https://github.com/wenhaomin/LaDe/blob/4d64660aa0c49c7dc9cf627411743faac7753e6f/time_prediction/algorithm/speed/speed.py#L79)
