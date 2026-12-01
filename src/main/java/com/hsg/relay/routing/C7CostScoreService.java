package com.hsg.relay.routing;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueService;
import com.hsg.relay.function.field.RuleList;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDateTime;
import java.util.*;

import static com.hsg.relay.routing.C7CostMetadataResolver.*;
import static com.hsg.relay.routing.C7Metadata.*;

/**
 * C7 执行器：只负责调度三个阶段，具体数值全部由元数据字段解析器经 {@link FieldValueService} 计算（不经函数库、没有 FUNCTION 节点）。
 * <pre>
 *   第一阶段 CANDIDATE_COST     逐个候选解析 providerFeeHkd / telegraphFeeHkd / intermediaryFeeHkd / fxCostHkd / estimatedTotalCostHkd，
 *                               合格候选的成本发布到决策级状态（被剔除的候选只算参考成本，不发布）
 *   第二阶段 CONTEXT_AGGREGATE  聚合屏障：全部合格候选成本已发布 → 解析 eligibleCandidateCostsHkd、minEligibleCostHkd（每次决策只聚合一次）
 *   第三阶段 CANDIDATE_SCORE    逐个合格候选用同一个最低成本解析 c7CostScore
 * </pre>
 * 调用方（路由主执行器）保证硬过滤已经结束、候选的合格标记已经确定；这里不做任何过滤，解析器也不会反过来触发过滤。
 * 任一合格候选成本计算失败、元数据字段缺失、阶段顺序不对都抛 {@link C7ExecutionException}，不会把失败当成 0 成本 / 0 分。
 * 三个阶段顺序执行（不使用异步）；状态本身带聚合屏障，并行化时也必须经过 {@link C7CostState#aggregate()}。
 */
@Service
public class C7CostScoreService {
    /** 候选的 C7 状态：SCORED 已评分 / NOT_ELIGIBLE 被硬过滤剔除（成本仅供参考）/ COST_UNAVAILABLE 被剔除且成本无法估算。 */
    public static final String SCORED = "SCORED", NOT_ELIGIBLE = "NOT_ELIGIBLE", COST_UNAVAILABLE = "COST_UNAVAILABLE";

    /** 路由主执行器交给 C7 的一个候选：身份、是否通过全部硬过滤、该候选实际可用的换汇点差及其来源（C10 窗口判定结果）。 */
    public record CandidateInput(String providerCode, String fxVenue, boolean eligible, BigDecimal fxSpreadBps, String fxBasis) {
    }

    /** 一个候选的 C7 结果（审计 / 展示）。 */
    public record Scored(String providerCode, String fxVenue, boolean eligible, String status, String message, Cost cost, BigDecimal score) {
    }

    /** 本次决策的 C7 汇总：阶段执行记录、逐候选结果、合格候选集合、成本集合、最低成本及其来源。 */
    public record Summary(String scoreMode, List<String> phases, List<Scored> candidates, List<String> eligibleCandidates,
                          List<BigDecimal> eligibleCandidateCostsHkd, BigDecimal minEligibleCostHkd, List<String> minCostCandidates) {
    }

    private final FieldValueService fields;

    public C7CostScoreService(FieldValueService fields) {
        this.fields = fields;
    }

    /**
     * 对本次决策的全部候选执行 C7 三阶段。candidates 须是硬过滤结束后的完整候选清单（含被剔除的候选，eligible = 是否通过全部硬过滤）。
     * 没有合格候选时只做第一阶段（参考成本），不聚合、不评分。
     */
    public Summary score(Inputs inputs, List<CandidateInput> candidates) {
        Objects.requireNonNull(inputs, "C7 成本计算输入不能为空");
        List<CandidateInput> list = List.copyOf(candidates);
        Map<String, Object> transaction = new LinkedHashMap<>();
        transaction.put("transaction.paymentCurrency", inputs.paymentCurrency());
        transaction.put("transaction.debitCurrency", inputs.debitCurrency());
        transaction.put("transaction.amount", inputs.amount());
        BigDecimal usdRate = inputs.config().hkdRates().get("USD");
        transaction.put("transaction.amountHkd", inputs.amount().multiply(rate(inputs, inputs.paymentCurrency()), MathContext.DECIMAL128));
        transaction.put("transaction.amountUsd", usdRate == null ? null : inputs.amount().multiply(rate(inputs, inputs.paymentCurrency()), MathContext.DECIMAL128).divide(usdRate, MathContext.DECIMAL128));
        transaction.put("transaction.chargeOption", inputs.chargeOption());
        LocalDateTime decisionTime = inputs.decisionTime().toLocalDateTime();
        List<C7CostState.CandidateRef> eligible = list.stream().filter(CandidateInput::eligible).map(c -> new C7CostState.CandidateRef(c.providerCode(), c.fxVenue())).toList();
        C7CostState state = new C7CostState(eligible);
        RuleExecutionContext decisionContext = RuleExecutionContext.of(RULE, transaction, decisionTime);
        decisionContext.supply(C7MinimumCostResolver.STATE_KEY, state).supply(INPUTS_KEY, inputs);

        // ---------- 第一阶段 CANDIDATE_COST：逐个候选解析五项成本字段（同一候选用同一份计算结果） ----------
        Map<CandidateInput, RuleExecutionContext> contexts = new LinkedHashMap<>();
        Map<CandidateInput, Cost> costs = new LinkedHashMap<>();
        Map<CandidateInput, String> unavailable = new LinkedHashMap<>();
        for (CandidateInput c : list) {
            RuleExecutionContext ctx = RuleExecutionContext.of(RULE, transaction, decisionTime);
            ctx.set("candidate.providerCode", c.providerCode());   // 受控路径：当前候选合作方（CANDIDATE 作用域字段由 FieldValueService 校验）
            ctx.supply(C7MinimumCostResolver.STATE_KEY, state).supply(INPUTS_KEY, inputs).supply(VENUE_KEY, c.fxVenue() == null ? "NONE" : c.fxVenue());
            if (c.fxSpreadBps() != null) ctx.supply(FX_SPREAD_KEY, c.fxSpreadBps());
            if (c.fxBasis() != null) ctx.supply(FX_BASIS_KEY, c.fxBasis());
            contexts.put(c, ctx);
            try {
                for (String field : List.of(PROVIDER_FEE, TELEGRAPH_FEE, INTERMEDIARY_FEE, FX_COST, TOTAL_COST)) value(field, ctx);
                Cost cost = (Cost) ctx.data(COST_KEY);
                if (c.eligible()) state.publish(new C7CostState.CandidateRef(c.providerCode(), c.fxVenue()), cost);
                costs.put(c, cost);
            } catch (RuntimeException ex) {
                // 合格候选：记录失败，聚合屏障会报错并中止本次决策；被剔除的候选：只表示参考成本不可用
                if (c.eligible()) state.fail(new C7CostState.CandidateRef(c.providerCode(), c.fxVenue()), ex);
                else unavailable.put(c, message(ex));
            }
        }
        List<String> phases = new ArrayList<>();
        phases.add("CANDIDATE_COST：" + list.size() + " 个候选，合格 " + eligible.size() + " 个，已发布成本 " + state.publishedCount() + " 个");

        // ---------- 第二阶段 CONTEXT_AGGREGATE：聚合屏障后解析成本集合与最低成本（每次决策一次） ----------
        C7CostState.Aggregate aggregate = null;
        if (!eligible.isEmpty()) {
            aggregate = state.aggregate();
            RuleList costsList = (RuleList) value(ELIGIBLE_COSTS, decisionContext);
            BigDecimal min = (BigDecimal) value(MIN_COST, decisionContext);
            if (!costsList.dataType().equals(DECIMAL_LIST) || costsList.size() != eligible.size() || min.compareTo(aggregate.minEligibleCostHkd()) != 0)
                throw new C7ExecutionException("C7 聚合字段解析结果与聚合状态不一致");
            phases.add("CONTEXT_AGGREGATE：合格候选成本 " + costsList.size() + " 个，最低成本 " + min.toPlainString() + " HKD（" + String.join("、", aggregate.minCostCandidates()) + "）");
        } else phases.add("CONTEXT_AGGREGATE：没有合格候选，不聚合");
        if (!unavailable.isEmpty()) unavailable.forEach((c, m) -> phases.add("参考成本不可用：" + c.providerCode() + "/" + c.fxVenue() + " — " + m));

        // ---------- 第三阶段 CANDIDATE_SCORE：逐个合格候选用同一个最低成本解析 c7CostScore ----------
        List<Scored> scored = new ArrayList<>();
        for (CandidateInput c : list) {
            if (!c.eligible()) {
                Cost cost = costs.get(c);
                scored.add(new Scored(c.providerCode(), c.fxVenue(), false, cost == null ? COST_UNAVAILABLE : NOT_ELIGIBLE,
                        cost == null ? "未通过硬过滤，且成本无法估算：" + unavailable.get(c) : "未通过硬过滤（成本仅供参考，不进入合格候选成本集合）", cost, null));
                continue;
            }
            BigDecimal score = (BigDecimal) value(COST_SCORE, contexts.get(c));
            scored.add(new Scored(c.providerCode(), c.fxVenue(), true, SCORED, "c7CostScore＝100 × " + aggregate.minEligibleCostHkd().toPlainString()
                    + " ÷ " + costs.get(c).estimatedTotalCostHkd().toPlainString() + " ＝ " + score.toPlainString(), costs.get(c), score));
        }
        phases.add("CANDIDATE_SCORE：" + scored.stream().filter(s -> s.eligible()).count() + " 个合格候选已评分");
        return new Summary(SCORE_MODE, List.copyOf(phases), List.copyOf(scored),
                aggregate == null ? List.of() : aggregate.costs().stream().map(e -> e.getKey().id()).toList(),
                aggregate == null ? List.of() : aggregate.eligibleCandidateCostsHkd(),
                aggregate == null ? null : aggregate.minEligibleCostHkd(),
                aggregate == null ? List.of() : aggregate.minCostCandidates());
    }

    /** 经元数据解析字段；字段未登记、不可用或解析失败都按 C7 执行异常上报（带字段名）。 */
    private Object value(String fieldCode, RuleExecutionContext context) {
        try {
            return fields.value(fieldCode, context);
        } catch (C7ExecutionException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new C7ExecutionException("C7 元数据字段 " + fieldCode + " 解析失败：" + message(ex), ex);
        }
    }

    private static BigDecimal rate(Inputs in, String currency) {
        BigDecimal v = in.config().hkdRates().get(currency);
        if (v == null || v.signum() <= 0) throw new C7ExecutionException("C7 成本计算缺少 HSG 中间汇率：" + currency);
        return v;
    }

    private static String message(Throwable t) {
        return t == null || t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }
}
