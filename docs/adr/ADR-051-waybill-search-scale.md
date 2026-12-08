# ADR-051：运单搜索的规模假设与演进路径

状态：已接受（2026-12-08，审查轮 R5 整改）

## 背景

`WaybillLookup.search` 当前实现：`LOCATE(:q, waybill_no)` 子串匹配 + 收件手机号后缀匹配 + 地址子串，配 `COUNT(*)` 双查询分页。面试官必问：这在全表上是 O(n) 扫描，规模上去怎么办？

## 决策（演示期）

1. **明示规模假设**：本系统是单网点演示/面试规模（合成数据 ≤ 1e4 票/库）。该量级下全表子串扫描的实测代价见下方 EXPLAIN 与压测跟踪链路（P99 ≤ 30ms 量级），不做过早优化。
2. **保留双查询分页**：COUNT 与列表同事务同过滤条件，保证「共 N 票」与页内容一致；pageSize 上限 100 防深翻页放大。
3. **手机号只匹配后缀**：隐私口径（不存明文全号检索面），后缀 4 位区分度在单网点量级足够。
4. **状态桶是扫描后过滤，不谎称索引命中**：`STATUS_FILTERS` 以 WHERE 谓词作用于候选集；演示量级下优化器对 parcel 选全表扫（见下方 EXPLAIN，type=ALL）。保管维度查询（配送员/驿站自己的票）走 `ix_parcel_holder_stage`、`ix_parcel_holder_worker`（holder 列前缀），与网点搜索是两条访问路径。

## 演进触发器（写进代码注释与本文）

- 单库 > 1e5 票或搜索 P99 > 100ms：waybill_no 前缀检索改 `LIKE 'q%'` 命中索引；地址/收件人子串需求迁 generated column + FULLTEXT（ngram parser）；
- 多网点聚合检索：外置搜索索引（ES/OpenSearch），MySQL 保持真相源，outbox 同步；
- 深翻页：keyset pagination（`WHERE (updated_at, id) < (:lastAt, :lastId)`）替代 OFFSET。

## 实测证据（2026-12-08 review 栈，delivery_local 库 232 票）

`EXPLAIN SELECT p.id, p.waybill_no FROM parcel p LEFT JOIN inbound_receipt r ON r.active_parcel_id=p.id LEFT JOIN inbound_batch b ON b.id=r.batch_id AND b.network_id=p.network_id WHERE p.network_id=1 AND p.stage IN ('IN_STATION','STATION_RETURNED') AND (LOCATE('0001', p.waybill_no)>0 OR …收件人/地址子串…)`：

| table | type | key | rows | filtered | Extra |
| --- | --- | --- | ---: | ---: | --- |
| p | ALL | NULL（possible: uq_parcel_network_waybill） | 232 | 20.00 | Using where |
| r | eq_ref | uq_inbound_active_parcel | 1 | 100.00 | |
| b | eq_ref | PRIMARY | 1 | 100.00 | Using where |

解读：232 票量级下优化器认为全表扫比走 network_id 前缀索引更便宜（索引区分度=1 个网点），子串谓词在扫描行上求值；两个 LEFT JOIN 均 eq_ref 单行命中，无放大。同栈跟踪链路压测 P99=24ms（perf/jmeter/runs/20261208/core-summary.csv），即该访问路径在演示规模的实际代价。数据量到 1e5 票时 ALL 的 rows 线性放大，触发下方演进触发器。

## 后果

- 不宣称「搜索已优化」，宣称「搜索的规模边界与演进路径已定义并有实测基线」；
- 代价：演示期搜索延迟随数据量线性增长，触发器给出明确换方案时点。