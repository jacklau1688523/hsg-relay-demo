package com.hsg.relay.routing;

import java.math.BigDecimal;
import java.util.*;

/**
 * 一次路由决策的 C7 聚合状态（决策级：一次决策新建一个，只活在本次求值里，没有任何全局 / 静态缓存，不同决策天然隔离）。
 * C7 执行器把候选登记进来，三个阶段按顺序推进，字段解析器只能读这里已经发布的结果，不自己触发任何过滤或计算：
 * <ol>
 *   <li>CANDIDATE_COST：逐个合格候选发布成本（{@link #publish}）；</li>
 *   <li>CONTEXT_AGGREGATE：{@link #aggregate()} 先核对聚合屏障——全部合格候选都已发布，否则抛 {@link C7ExecutionException}；
 *       聚合只做一次，结果共享给全部候选；</li>
 *   <li>CANDIDATE_SCORE：解析器经 {@link #requireAggregated()} 读取同一份聚合结果。</li>
 * </ol>
 * 被硬过滤剔除的候选不登记为合格候选，它的成本（仅供参考）不会进入成本集合；任一合格候选成本计算失败，聚合直接报错，不跳过。
 * 全部方法在同一把锁下执行，成本计算即使并行也必须经过这里的屏障。
 */
public final class C7CostState {
    /** 候选身份：合作方 + 外汇渠道。 */
    public record CandidateRef(String providerCode, String fxVenue) {
        public String id() {
            return providerCode + "/" + fxVenue;
        }
    }

    /** 聚合结果：合格候选及其成本（按登记顺序）、成本集合、最低成本及取得最低成本的候选。 */
    public record Aggregate(List<Map.Entry<CandidateRef, C7CostMetadataResolver.Cost>> costs, List<BigDecimal> eligibleCandidateCostsHkd,
                            BigDecimal minEligibleCostHkd, List<String> minCostCandidates) {
    }

    private final List<CandidateRef> eligible;
    private final Map<String, C7CostMetadataResolver.Cost> costs = new LinkedHashMap<>();
    private final Map<String, Throwable> failures = new LinkedHashMap<>();
    private Aggregate aggregate;

    public C7CostState(List<CandidateRef> eligible) {
        this.eligible = List.copyOf(eligible);
    }

    /** 登记为合格候选的身份集合（只读）。 */
    public synchronized List<CandidateRef> eligible() {
        return eligible;
    }

    /** 第一阶段：发布一个合格候选的成本。不是合格候选、重复发布会报错；成本为空或为负数一律拒绝。 */
    public synchronized void publish(CandidateRef ref, C7CostMetadataResolver.Cost cost) {
        String key = ref.id();
        if (eligible.stream().noneMatch(e -> e.id().equals(key)))
            throw new C7ExecutionException("C7 候选 " + key + " 不是合格候选，不能发布成本");
        if (cost == null || cost.estimatedTotalCostHkd() == null || cost.estimatedTotalCostHkd().signum() < 0)
            throw new C7ExecutionException("C7 候选 " + key + " 的成本为空或为负数");
        if (costs.putIfAbsent(key, cost) != null)
            throw new C7ExecutionException("C7 候选 " + key + " 的成本重复发布");
    }

    /** 第一阶段：记录一个合格候选的成本计算失败（之后的聚合会报错，不会跳过它）。 */
    public synchronized void fail(CandidateRef ref, Throwable failure) {
        failures.putIfAbsent(ref.id(), failure);
    }

    /** 聚合屏障：全部合格候选都已发布成本。 */
    public synchronized boolean complete() {
        return eligible.stream().allMatch(e -> costs.containsKey(e.id()));
    }

    /** 已发布成本的数量（审计 / 展示用）。 */
    public synchronized int publishedCount() {
        return costs.size();
    }

    /** 某个合格候选已发布的成本；尚未发布时为空。 */
    public synchronized C7CostMetadataResolver.Cost cost(CandidateRef ref) {
        return costs.get(ref.id());
    }

    /** 第二阶段：核对屏障后聚合一次。成本未全部完成、有失败、或成本非法都抛异常，不生成聚合结果。 */
    public synchronized Aggregate aggregate() {
        if (aggregate != null) return aggregate;
        List<String> pending = eligible.stream().filter(e -> !costs.containsKey(e.id())).map(CandidateRef::id).toList();
        if (!failures.isEmpty()) {
            Map.Entry<String, Throwable> first = failures.entrySet().iterator().next();
            throw new C7ExecutionException("C7 成本计算失败，不能聚合最低成本：" + first.getKey() + " — " + message(first.getValue()), first.getValue());
        }
        if (!pending.isEmpty())
            throw new C7ExecutionException("C7 合格候选成本尚未全部计算完成，不能聚合最低成本；待完成：" + String.join("、", pending));
        List<Map.Entry<CandidateRef, C7CostMetadataResolver.Cost>> entries = new ArrayList<>();
        List<BigDecimal> values = new ArrayList<>();
        for (CandidateRef ref : eligible) {
            C7CostMetadataResolver.Cost cost = costs.get(ref.id());
            if (cost == null || cost.estimatedTotalCostHkd() == null || cost.estimatedTotalCostHkd().signum() < 0)
                throw new C7ExecutionException("C7 候选 " + ref.id() + " 的成本无效，不能聚合最低成本");
            entries.add(Map.entry(ref, cost));
            values.add(cost.estimatedTotalCostHkd());
        }
        BigDecimal min = null;
        List<String> minCandidates = new ArrayList<>();
        for (Map.Entry<CandidateRef, C7CostMetadataResolver.Cost> e : entries) {
            BigDecimal value = e.getValue().estimatedTotalCostHkd();
            if (min == null || value.compareTo(min) < 0) {
                min = value;
                minCandidates.clear();
            }
            if (value.compareTo(min) == 0) minCandidates.add(e.getKey().id());
        }
        aggregate = new Aggregate(List.copyOf(entries), List.copyOf(values), min, List.copyOf(minCandidates));
        return aggregate;
    }

    /** 第三阶段：读取聚合结果；尚未聚合就报错（不会临时补算）。 */
    public synchronized Aggregate requireAggregated() {
        if (aggregate == null)
            throw new C7ExecutionException("C7 最低成本尚未聚合：必须先完成 CONTEXT_AGGREGATE 阶段才能计算候选得分");
        return aggregate;
    }

    private static String message(Throwable t) {
        return t == null || t.getMessage() == null ? "未知错误" : t.getMessage();
    }
}
