package com.hsg.relay.routing;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueResolver;
import com.hsg.relay.function.field.RuleList;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * C7 最低成本元数据解析器：CONTEXT.eligibleCandidateCostsHkd（NUMBER_LIST，即 DECIMAL_LIST）与 CONTEXT.minEligibleCostHkd。
 * <p>不查库、不过滤、不计算成本：只读取 C7 执行器放进求值上下文的决策级状态 {@link C7CostState}。
 * 解析时先经过聚合屏障（全部合格候选成本已发布），然后在 Java 里用 BigDecimal.compareTo 取最小值（不用函数库的 collectionMin）；
 * 聚合每次决策只做一次，结果共享给全部候选；成本未全部完成就读取会直接报错，不会懒加载补算。
 */
@Component
public class C7MinimumCostResolver implements FieldValueResolver {
    public static final String RESOLVER_CODE = "c7MinimumCostResolver";
    /** 执行器提供的决策级 C7 状态（{@link C7CostState}）。 */
    public static final String STATE_KEY = "c7.costState";

    @Override
    public String resolverCode() {
        return RESOLVER_CODE;
    }

    @Override
    public Object resolve(String fieldCode, RuleExecutionContext context) {
        if (!C7Metadata.ELIGIBLE_COSTS.equals(fieldCode) && !C7Metadata.MIN_COST.equals(fieldCode))
            throw new IllegalArgumentException("字段解析器 " + RESOLVER_CODE + " 不支持字段 " + fieldCode);
        if (!C7Metadata.RULE.equals(context.ruleCode()))
            throw new IllegalStateException("字段 " + fieldCode + " 只能用于 C7，当前规则为 " + context.ruleCode());
        Object value = context.data(STATE_KEY);
        if (!(value instanceof C7CostState state))
            throw new C7ExecutionException("字段 " + fieldCode + " 需要本次决策的 C7 聚合状态，执行器尚未提供");
        C7CostState.Aggregate aggregate = state.aggregate();
        if (C7Metadata.ELIGIBLE_COSTS.equals(fieldCode))
            return RuleList.of("C7_ELIGIBLE_COSTS", C7Metadata.DECIMAL_LIST, aggregate.eligibleCandidateCostsHkd());
        return aggregate.minEligibleCostHkd();
    }

    /** 解析器支持的字段（登记元数据时核对）。 */
    static List<String> fields() {
        return List.of(C7Metadata.ELIGIBLE_COSTS, C7Metadata.MIN_COST);
    }
}
