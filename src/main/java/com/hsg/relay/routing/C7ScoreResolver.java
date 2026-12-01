package com.hsg.relay.routing;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * C7 得分元数据解析器：CANDIDATE.c7CostScore＝100 × CONTEXT.minEligibleCostHkd ÷ CANDIDATE.estimatedTotalCostHkd。
 * <p>依赖的两项都只从执行器已发布的状态里读取：当前候选成本来自 CANDIDATE_COST 阶段的 {@link C7CostMetadataResolver#COST_KEY}，
 * 最低成本来自 CONTEXT_AGGREGATE 阶段的 {@link C7CostState}——单个候选不能自己算最低成本，最低成本没聚合就报错。
 * 公式在 Java 里用 BigDecimal 实现（{@link C7Calculator#score}），不经函数库；结果保留 2 位小数（HALF_UP），范围 0–100。
 */
@Component
public class C7ScoreResolver implements FieldValueResolver {
    public static final String RESOLVER_CODE = "c7ScoreResolver";

    @Override
    public String resolverCode() {
        return RESOLVER_CODE;
    }

    @Override
    public Object resolve(String fieldCode, RuleExecutionContext context) {
        if (!C7Metadata.COST_SCORE.equals(fieldCode))
            throw new IllegalArgumentException("字段解析器 " + RESOLVER_CODE + " 不支持字段 " + fieldCode);
        if (!C7Metadata.RULE.equals(context.ruleCode()))
            throw new IllegalStateException("字段 " + fieldCode + " 只能用于 C7，当前规则为 " + context.ruleCode());
        Object provider = context.value("candidate.providerCode");
        if (provider == null || provider.toString().isBlank())
            throw new C7ExecutionException("字段 " + fieldCode + " 需要当前候选合作方，本次求值上下文没有");
        Object costValue = context.data(C7CostMetadataResolver.COST_KEY);
        if (!(costValue instanceof C7CostMetadataResolver.Cost cost))
            throw new C7ExecutionException("候选 " + provider + " 的成本尚未在 CANDIDATE_COST 阶段计算，不能计算 C7 得分");
        Object stateValue = context.data(C7MinimumCostResolver.STATE_KEY);
        if (!(stateValue instanceof C7CostState state))
            throw new C7ExecutionException("字段 " + fieldCode + " 需要本次决策的 C7 聚合状态，执行器尚未提供");
        BigDecimal min = state.requireAggregated().minEligibleCostHkd();
        BigDecimal score = C7Calculator.score(min, cost.estimatedTotalCostHkd()).setScale(2, RoundingMode.HALF_UP);
        if (score.signum() < 0 || score.compareTo(BigDecimal.valueOf(100)) > 0)
            throw new C7ExecutionException("候选 " + provider + " 的 C7 得分 " + score + " 超出 0–100");
        return score;
    }
}
