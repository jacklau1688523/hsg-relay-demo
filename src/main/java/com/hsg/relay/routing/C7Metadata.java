package com.hsg.relay.routing;

import java.util.List;
import java.util.Map;

/**
 * C7 综合成本评分的全部对外可读结果都是元数据字段（只用 CANDIDATE / CONTEXT 两种执行域，由字段解析器计算，不经函数库）。
 * 这里集中登记字段编码、作用域、类型、解析器和计算依赖，供元数据登记（C7CostMetadataSeed）、解析器校验和页面展示共用。
 * <pre>
 *   CANDIDATE.providerFeeHkd / telegraphFeeHkd / intermediaryFeeHkd / fxCostHkd
 *        → CANDIDATE.estimatedTotalCostHkd
 *        → CONTEXT.eligibleCandidateCostsHkd → CONTEXT.minEligibleCostHkd
 *        → CANDIDATE.c7CostScore
 * </pre>
 * 评分模式 RELATIVE_COST：100 × 合格候选最低成本 ÷ 当前候选成本。元数据中心只保存定义，不保存实时金额。
 */
public final class C7Metadata {
    /** 评分模式（页面展示用）。 */
    public static final String SCORE_MODE = "RELATIVE_COST";
    public static final String RULE = "C7";

    public static final String PROVIDER_FEE = "providerFeeHkd";
    public static final String TELEGRAPH_FEE = "telegraphFeeHkd";
    public static final String INTERMEDIARY_FEE = "intermediaryFeeHkd";
    public static final String FX_COST = "fxCostHkd";
    public static final String TOTAL_COST = "estimatedTotalCostHkd";
    public static final String COST_SCORE = "c7CostScore";
    public static final String ELIGIBLE_COSTS = "eligibleCandidateCostsHkd";
    public static final String MIN_COST = "minEligibleCostHkd";

    public static final String SCOPE_CANDIDATE = "CANDIDATE";
    public static final String SCOPE_CONTEXT = "CONTEXT";
    public static final String DATA_RESOLVER = "DATA_RESOLVER";
    /** 成本集合字段：元数据中心已有的数值集合类型（元素 DECIMAL），即需求里的 DECIMAL_LIST。 */
    public static final String DECIMAL_LIST = "NUMBER_LIST";

    /** 一个元数据字段的定义（登记到元数据中心，也用于页面展示来源与依赖）。 */
    public record Field(String code, String name, String dataType, String operators, String scope, String resolver, String description,
                        List<String> dependencies) {
        public boolean collection() {
            return DECIMAL_LIST.equals(dataType);
        }
    }

    private static final String DECIMAL_OPS = "EQ,NE,GT,GTE,LT,LTE";
    private static final String COST_SOURCE = "来源：合作方手续费配置（合作方＋交易币种＋扣费方式）、外汇窗口配置、HSG 中间汇率快照，取本次决策的配置版本；";
    private static final String FEE_RULE = "手续费＝固定手续费＋费率×计费金额（费币种），再应用最低 / 最高手续费；电报费、中间行费用取自同一配置行；";

    public static final List<Field> FIELDS = List.of(
            new Field(PROVIDER_FEE, "合作方手续费 HKD", "DECIMAL", DECIMAL_OPS, SCOPE_CANDIDATE, C7CostMetadataResolver.RESOLVER_CODE,
                    "CANDIDATE，只读。" + COST_SOURCE + FEE_RULE + "按 HSG 中间汇率折算港币，保留 2 位小数。",
                    List.of("candidate.providerCode", "transaction.paymentCurrency", "transaction.chargeOption", "transaction.amount", "context.decisionTime")),
            new Field(TELEGRAPH_FEE, "电报费 HKD", "DECIMAL", DECIMAL_OPS, SCOPE_CANDIDATE, C7CostMetadataResolver.RESOLVER_CODE,
                    "CANDIDATE，只读。" + COST_SOURCE + "电报费取自手续费配置行的 cable，按 HSG 中间汇率折算港币，保留 2 位小数。",
                    List.of("candidate.providerCode", "transaction.paymentCurrency", "transaction.chargeOption", "context.decisionTime")),
            new Field(INTERMEDIARY_FEE, "中间行费用 HKD", "DECIMAL", DECIMAL_OPS, SCOPE_CANDIDATE, C7CostMetadataResolver.RESOLVER_CODE,
                    "CANDIDATE，只读。" + COST_SOURCE + "中间行费用取自手续费配置行的 intermediary，按 HSG 中间汇率折算港币，保留 2 位小数。",
                    List.of("candidate.providerCode", "transaction.paymentCurrency", "transaction.chargeOption", "context.decisionTime")),
            new Field(FX_COST, "换汇成本 HKD", "DECIMAL", DECIMAL_OPS, SCOPE_CANDIDATE, C7CostMetadataResolver.RESOLVER_CODE,
                    "CANDIDATE，只读。" + COST_SOURCE + "换汇成本＝交易金额（港币）× 点差 bps ÷ 10000；点差取本次决策中该候选实际可用的外汇窗口"
                            + "（窗口点差＋非工作时段加点），由 C10 窗口判定给出；无需换汇时为 0。需要换汇而没有开放窗口时报错，不按 0 处理。",
                    List.of("candidate.providerCode", "transaction.debitCurrency", "transaction.paymentCurrency", "transaction.amount", "context.decisionTime")),
            new Field(TOTAL_COST, "当前候选总成本 HKD", "DECIMAL", DECIMAL_OPS, SCOPE_CANDIDATE, C7CostMetadataResolver.RESOLVER_CODE,
                    "CANDIDATE，只读。estimatedTotalCostHkd＝providerFeeHkd＋telegraphFeeHkd＋intermediaryFeeHkd＋fxCostHkd（同一候选用同一份计算结果），保留 2 位小数。",
                    List.of(PROVIDER_FEE, TELEGRAPH_FEE, INTERMEDIARY_FEE, FX_COST)),
            new Field(COST_SCORE, "最终 C7 得分", "DECIMAL", DECIMAL_OPS, SCOPE_CANDIDATE, C7ScoreResolver.RESOLVER_CODE,
                    "CANDIDATE，只读。c7CostScore＝100 × minEligibleCostHkd ÷ estimatedTotalCostHkd；当前成本为 0 得 100，最低成本为 0 而当前成本大于 0 得 0；"
                            + "保留 2 位小数（HALF_UP），范围 0–100。只对合格候选计算，前端不能提交。",
                    List.of(TOTAL_COST, MIN_COST)),
            new Field(ELIGIBLE_COSTS, "合格候选成本集合 HKD", DECIMAL_LIST, "", SCOPE_CONTEXT, C7MinimumCostResolver.RESOLVER_CODE,
                    "CONTEXT，只读。全部硬过滤（C1 / C2 / C3 / C4 / C6 / C10）通过且成本已全部计算完成的合格候选的 estimatedTotalCostHkd，按候选顺序；每次决策聚合一次。",
                    List.of(TOTAL_COST)),
            new Field(MIN_COST, "合格候选最低成本 HKD", "DECIMAL", DECIMAL_OPS, SCOPE_CONTEXT, C7MinimumCostResolver.RESOLVER_CODE,
                    "CONTEXT，只读。eligibleCandidateCostsHkd 的最小值（BigDecimal compareTo），成本未全部算完之前不可读取；没有合格候选时没有取值。",
                    List.of(ELIGIBLE_COSTS)));

    private C7Metadata() {
    }

    /** 字段编码 → 定义（按登记顺序）。 */
    public static Map<String, Field> byCode() {
        Map<String, Field> out = new java.util.LinkedHashMap<>();
        for (Field f : FIELDS) out.put(f.code(), f);
        return out;
    }

    /** 某个解析器负责的字段编码（按登记顺序）。 */
    public static List<String> fieldsOf(String resolverCode) {
        return FIELDS.stream().filter(f -> f.resolver().equals(resolverCode)).map(Field::code).toList();
    }
}
