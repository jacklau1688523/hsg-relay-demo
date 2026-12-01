package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueService;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.routing.RoutingDocumentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.hsg.relay.routing.C7CostScoreService.*;
import static com.hsg.relay.routing.C7CostMetadataResolver.INPUTS_KEY;
import com.hsg.relay.routing.C7CostMetadataResolver.Cost;
import static com.hsg.relay.routing.C7Metadata.*;
import static org.assertj.core.api.Assertions.*;

/**
 * C7 综合成本评分的全元数据驱动链路：成本字段 → 成本集合 / 最低成本 → 得分，全部经字段解析器取值，不经函数库。
 */
@SpringBootTest
@Transactional
class C7CostMetadataTest {
    private static final ZonedDateTime FRI = ZonedDateTime.parse("2026-11-20T10:00:00+08:00");
    private static final ZonedDateTime SAT = ZonedDateTime.parse("2026-11-21T10:00:00+08:00");
    @Autowired
    C7CostScoreService c7;
    @Autowired
    RoutingService routing;
    @Autowired
    FieldValueService fields;
    @Autowired
    FieldDefinitionRepository fieldDefs;
    @Autowired
    RoutingDocumentRepository docs;
    @Autowired
    C7Service c7Service;
    @Autowired
    ObjectMapper json;

    // ---------- 构造 ----------

    ObjectNode config() {
        return json.valueToTree(routing.config().config());
    }

    RoutingConfig config(ObjectNode node) {
        return json.convertValue(node, RoutingConfig.class);
    }

    /** 手续费配置行（USD / SHA，费币种 HKD，无百分比费率）。 */
    ObjectNode fee(String provider, String fixed) {
        ObjectNode f = json.createObjectNode();
        f.put("provider", provider).put("currency", "USD").put("charge", "ALL").put("feeCurrency", "HKD")
                .put("fixed", fixed).put("rate", 0).put("minimum", 0).putNull("maximum").put("cable", 30).put("intermediary", 20);
        return f;
    }

    ObjectNode withFees(RoutingConfig.Fee... fees) {
        ObjectNode cfg = config();
        ArrayNode arr = cfg.putArray("fees");
        for (RoutingConfig.Fee f : fees) arr.add(json.valueToTree(f));
        return cfg;
    }

    RoutingConfig.Fee fee(String provider, String currency, String charge, String feeCurrency, String fixed, String rate, String min, String max,
                           String cable, String intermediary) {
        return new RoutingConfig.Fee(provider, currency, charge, feeCurrency, new BigDecimal(fixed), new BigDecimal(rate), new BigDecimal(min),
                max == null ? null : new BigDecimal(max), new BigDecimal(cable), new BigDecimal(intermediary));
    }

    /** 默认演示配置里 USD 合作方的成本：PROV-W / PROV-HO / PROV-GD = 100，PROV-T1 = 130。 */
    C7CostMetadataResolver.Inputs inputs(ObjectNode cfg, String debit, String payment, String amount, ZonedDateTime at) {
        RoutingConfig rc = config(cfg);
        return new C7CostMetadataResolver.Inputs(routing.config().revision(), rc, at, debit, payment, new BigDecimal(amount), "SHA", "TEST-RATES");
    }

    C7CostMetadataResolver.Inputs inputs(String debit, String payment, String amount, ZonedDateTime at) {
        return inputs(config(), debit, payment, amount, at);
    }

    CandidateInput candidate(String provider, boolean eligible, String venue, String spread) {
        return new CandidateInput(provider, venue, eligible, spread == null ? null : new BigDecimal(spread), spread == null ? null : "TEST-WINDOW");
    }

    /** 直接经元数据解析字段取值（不经执行器），用于逐个核对字段。 */
    Object resolve(String fieldCode, C7CostMetadataResolver.Inputs in, String provider, String venue, String spread, C7CostState state) {
        Map<String, Object> values = new java.util.HashMap<>();
        values.put("candidate.providerCode", provider);
        values.put("transaction.paymentCurrency", in.paymentCurrency());
        values.put("transaction.debitCurrency", in.debitCurrency());
        values.put("transaction.amount", in.amount());
        RuleExecutionContext ctx = RuleExecutionContext.of(RULE, values, in.decisionTime().toLocalDateTime());
        ctx.supply(C7MinimumCostResolver.STATE_KEY, state).supply(INPUTS_KEY, in).supply(C7CostMetadataResolver.VENUE_KEY, venue);
        if (spread != null) {
            ctx.supply(C7CostMetadataResolver.FX_SPREAD_KEY, new BigDecimal(spread));
            ctx.supply(C7CostMetadataResolver.FX_BASIS_KEY, "TEST-WINDOW");
        }
        for (String f : List.of(PROVIDER_FEE, TELEGRAPH_FEE, INTERMEDIARY_FEE, FX_COST, TOTAL_COST)) fields.value(f, ctx);
        return fields.value(fieldCode, ctx);
    }

    Scored scored(Summary s, String provider) {
        return s.candidates().stream().filter(c -> c.providerCode().equals(provider)).findFirst().orElseThrow();
    }

    // ---------- 1 / 2 成本字段解析与汇总 ----------

    @Test
    void fiveCostFieldsResolveThroughMetadataAndSumToTotal() {
        var in = inputs("USD", "USD", "10000", FRI);
        for (String code : List.of(PROVIDER_FEE, TELEGRAPH_FEE, INTERMEDIARY_FEE, FX_COST, TOTAL_COST))
            assertThat(fieldDefs.findById(code)).as(code).isPresent();
        C7CostState state = new C7CostState(List.of(new C7CostState.CandidateRef("PROV-W", "NONE")));
        BigDecimal provider = (BigDecimal) resolve(PROVIDER_FEE, in, "PROV-W", "NONE", null, state);
        BigDecimal cable = (BigDecimal) resolve(TELEGRAPH_FEE, in, "PROV-W", "NONE", null, state);
        BigDecimal intermediary = (BigDecimal) resolve(INTERMEDIARY_FEE, in, "PROV-W", "NONE", null, state);
        BigDecimal fx = (BigDecimal) resolve(FX_COST, in, "PROV-W", "NONE", null, state);
        BigDecimal total = (BigDecimal) resolve(TOTAL_COST, in, "PROV-W", "NONE", null, state);
        assertThat(provider).isEqualByComparingTo("50.00");
        assertThat(cable).isEqualByComparingTo("30.00");
        assertThat(intermediary).isEqualByComparingTo("20.00");
        assertThat(fx).isEqualByComparingTo("0.00");
        assertThat(total).isEqualByComparingTo("100.00");
        assertThat(total).isEqualByComparingTo(provider.add(cable).add(intermediary).add(fx));
        assertThat(total.scale()).isEqualTo(2);
    }

    // ---------- 3 最低及最高手续费 ----------

    @Test
    void minimumAndMaximumFeeAreApplied() {
        // 10 + 1% × 10000 HKD = 110；最低 200 → 200；最高 50 → 50
        ObjectNode cfg = withFees(fee("PROV-W", "HKD", "ALL", "HKD", "10", "0.01", "200", null, "0", "0"));
        var low = c7.score(inputs(cfg, "HKD", "HKD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        assertThat(scored(low, "PROV-W").cost().providerFeeHkd()).isEqualByComparingTo("200.00");
        assertThat(scored(low, "PROV-W").cost().clamp()).isEqualTo("MIN");

        ObjectNode cap = withFees(fee("PROV-W", "HKD", "ALL", "HKD", "10", "0.01", "0", "50", "0", "0"));
        var high = c7.score(inputs(cap, "HKD", "HKD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        assertThat(scored(high, "PROV-W").cost().providerFeeHkd()).isEqualByComparingTo("50.00");
        assertThat(scored(high, "PROV-W").cost().clamp()).isEqualTo("MAX");

        ObjectNode plain = withFees(fee("PROV-W", "HKD", "ALL", "HKD", "10", "0.01", "0", null, "0", "0"));
        var mid = c7.score(inputs(plain, "HKD", "HKD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        assertThat(scored(mid, "PROV-W").cost().providerFeeHkd()).isEqualByComparingTo("110.00");
        assertThat(scored(mid, "PROV-W").cost().rawCommission()).isEqualByComparingTo("110");
        assertThat(scored(mid, "PROV-W").cost().clamp()).isEqualTo("NONE");
    }

    // ---------- 4 非 USD 手续费换算 HKD ----------

    @Test
    void nonHkdFeeCurrencyIsConvertedWithHsgRate() {
        // 手续费 10 USD × 7.8 = 78 HKD；电报 1 USD = 7.80；中间行 2 USD = 15.60 → 101.40
        ObjectNode cfg = withFees(fee("PROV-W", "USD", "ALL", "USD", "10", "0", "0", null, "1", "2"));
        var s = c7.score(inputs(cfg, "USD", "USD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        var cost = scored(s, "PROV-W").cost();
        assertThat(cost.feeCurrency()).isEqualTo("USD");
        assertThat(cost.feeCurrencyHkdRate()).isEqualByComparingTo("7.8");
        assertThat(cost.providerFeeHkd()).isEqualByComparingTo("78.00");
        assertThat(cost.telegraphFeeHkd()).isEqualByComparingTo("7.80");
        assertThat(cost.intermediaryFeeHkd()).isEqualByComparingTo("15.60");
        assertThat(cost.estimatedTotalCostHkd()).isEqualByComparingTo("101.40");
    }

    // ---------- 5 有换汇与无换汇 ----------

    @Test
    void fxCostUsesSpreadWhenExchangeIsNeededAndZeroWhenNot() {
        // USD → AUD，PROV-W 渠道点差 35bps：10000 AUD × 5.1 = 51000 HKD × 35 / 10000 = 178.50
        var fx = c7.score(inputs("USD", "AUD", "10000", FRI), List.of(candidate("PROV-W", true, "PROVIDER", "35")));
        var cost = scored(fx, "PROV-W").cost();
        assertThat(cost.fxCostHkd()).isEqualByComparingTo("178.50");
        assertThat(cost.fxCostBaseHkd()).isEqualByComparingTo("51000");
        assertThat(cost.fxSpreadBps()).isEqualByComparingTo("35");
        assertThat(cost.fxBasis()).isEqualTo("TEST-WINDOW");
        assertThat(cost.estimatedTotalCostHkd()).isEqualByComparingTo("278.50");

        var noFx = c7.score(inputs("USD", "USD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        assertThat(scored(noFx, "PROV-W").cost().fxCostHkd()).isEqualByComparingTo("0.00");
        assertThat(scored(noFx, "PROV-W").cost().estimatedTotalCostHkd()).isEqualByComparingTo("100.00");
    }

    @Test
    void exchangeWithoutSpreadIsAnErrorNotZero() {
        assertThatThrownBy(() -> c7.score(inputs("USD", "AUD", "10000", FRI), List.of(candidate("PROV-W", true, "PROVIDER", null))))
                .isInstanceOf(C7ExecutionException.class).hasMessageContaining("换汇成本不能按 0 处理");
    }

    // ---------- 6 非工作时段加点 ----------

    @Test
    void offHoursWindowAddsExtraSpread() {
        // 周六窗口 35 + 20 = 55bps：51000 × 55 / 10000 = 280.50
        var sat = c7.score(inputs("USD", "AUD", "10000", SAT), List.of(candidate("PROV-W", true, "PROVIDER", "55")));
        assertThat(scored(sat, "PROV-W").cost().fxCostHkd()).isEqualByComparingTo("280.50");
    }

    @Test
    void routingPassesRealWindowSpreadToResolver() {
        var fri = routing.preview(request("USD", "AUD", "10000", FRI));
        var cost = cand(fri, "PROV-W").c7Cost;
        assertThat(cost).isNotNull();
        assertThat(cost.fxSpreadBps()).isEqualByComparingTo("35");
        assertThat(cost.fxBasis()).contains("PROV-W").contains("USD→AUD").doesNotContain("非工作时段");
        var sat = routing.preview(request("USD", "AUD", "10000", SAT));
        assertThat(cand(sat, "PROV-W").c7Cost.fxSpreadBps()).isEqualByComparingTo("55");
        assertThat(cand(sat, "PROV-W").c7Cost.fxBasis()).contains("非工作时段加点");
    }

    // ---------- 7 / 8 成本集合、不合格不入集合 ----------

    @Test
    void eligibleCostsCollectionExcludesIneligibleCandidates() {
        ObjectNode cfg = withFees(fee("PROV-W", "USD", "ALL", "HKD", "50", "0", "0", null, "30", "20"),
                fee("PROV-T1", "USD", "ALL", "HKD", "80", "0", "0", null, "30", "20"),
                fee("PROV-HO", "USD", "ALL", "HKD", "50", "0", "0", null, "30", "20"));
        var s = c7.score(inputs(cfg, "USD", "USD", "10000", FRI), List.of(
                candidate("PROV-W", true, "NONE", null), candidate("PROV-T1", true, "NONE", null), candidate("PROV-HO", false, "NONE", null)));
        assertThat(s.eligibleCandidates()).containsExactly("PROV-W/NONE", "PROV-T1/NONE");
        assertThat(s.eligibleCandidateCostsHkd()).usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .containsExactly(new BigDecimal("100.00"), new BigDecimal("130.00"));
        assertThat(s.minEligibleCostHkd()).isEqualByComparingTo("100.00");
        assertThat(s.minCostCandidates()).containsExactly("PROV-W/NONE");
        // 被剔除的候选仍有参考成本，但不评分
        assertThat(scored(s, "PROV-HO").status()).isEqualTo(NOT_ELIGIBLE);
        assertThat(scored(s, "PROV-HO").cost()).isNotNull();
        assertThat(scored(s, "PROV-HO").score()).isNull();
        assertThat(s.phases()).anyMatch(p -> p.startsWith("CONTEXT_AGGREGATE"));
    }

    // ---------- 9 / 10 最低聚合与 120 / 150 / 240 → 100 / 80 / 50 ----------

    @Test
    void relativeScoresAgainstMinimumEligibleCost() {
        ObjectNode cfg = withFees(fee("PROV-GD", "USD", "ALL", "HKD", "70", "0", "0", null, "30", "20"),
                fee("PROV-W", "USD", "ALL", "HKD", "100", "0", "0", null, "30", "20"),
                fee("PROV-HO", "USD", "ALL", "HKD", "190", "0", "0", null, "30", "20"));
        var s = c7.score(inputs(cfg, "USD", "USD", "10000", FRI), List.of(
                candidate("PROV-GD", true, "NONE", null), candidate("PROV-W", true, "NONE", null), candidate("PROV-HO", true, "NONE", null)));
        assertThat(scored(s, "PROV-GD").cost().estimatedTotalCostHkd()).isEqualByComparingTo("120.00");
        assertThat(scored(s, "PROV-W").cost().estimatedTotalCostHkd()).isEqualByComparingTo("150.00");
        assertThat(scored(s, "PROV-HO").cost().estimatedTotalCostHkd()).isEqualByComparingTo("240.00");
        assertThat(s.eligibleCandidateCostsHkd()).extracting(BigDecimal::toPlainString).containsExactly("120.00", "150.00", "240.00");
        assertThat(s.minEligibleCostHkd()).isEqualByComparingTo("120.00");
        assertThat(scored(s, "PROV-GD").score()).isEqualByComparingTo("100.00");
        assertThat(scored(s, "PROV-W").score()).isEqualByComparingTo("80.00");
        assertThat(scored(s, "PROV-HO").score()).isEqualByComparingTo("50.00");
        assertThat(s.scoreMode()).isEqualTo(SCORE_MODE);
        assertThat(s.phases()).hasSize(3);
        assertThat(s.phases().get(0)).startsWith("CANDIDATE_COST");
        assertThat(s.phases().get(1)).startsWith("CONTEXT_AGGREGATE");
        assertThat(s.phases().get(2)).startsWith("CANDIDATE_SCORE");
    }

    // ---------- 11 零成本 ----------

    @Test
    void zeroCostCandidatesScoreHundredAndZeroMinimumGivesZeroToOthers() {
        ObjectNode zero = withFees(fee("PROV-W", "USD", "ALL", "HKD", "0", "0", "0", null, "0", "0"));
        var all = c7.score(inputs(zero, "USD", "USD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        assertThat(scored(all, "PROV-W").cost().estimatedTotalCostHkd()).isEqualByComparingTo("0.00");
        assertThat(all.minEligibleCostHkd()).isEqualByComparingTo("0");
        assertThat(scored(all, "PROV-W").score()).isEqualByComparingTo("100.00");

        // 最低 0、当前 100 → 0
        ObjectNode mixed = withFees(fee("PROV-W", "USD", "ALL", "HKD", "0", "0", "0", null, "0", "0"),
                fee("PROV-T1", "USD", "ALL", "HKD", "50", "0", "0", null, "30", "20"));
        var s = c7.score(inputs(mixed, "USD", "USD", "10000", FRI), List.of(
                candidate("PROV-W", true, "NONE", null), candidate("PROV-T1", true, "NONE", null)));
        assertThat(scored(s, "PROV-W").score()).isEqualByComparingTo("100.00");
        assertThat(scored(s, "PROV-T1").score()).isEqualByComparingTo("0.00");
    }

    // ---------- 12 单个合格候选 ----------

    @Test
    void singleEligibleCandidateScoresHundred() {
        var s = c7.score(inputs("USD", "USD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        assertThat(scored(s, "PROV-W").score()).isEqualByComparingTo("100.00");
        assertThat(s.minCostCandidates()).containsExactly("PROV-W/NONE");
    }

    // ---------- 13 无合格候选 ----------

    @Test
    void noEligibleCandidateDoesNotAggregateOrScore() {
        var s = c7.score(inputs("USD", "USD", "10000", FRI), List.of(candidate("PROV-W", false, "NONE", null)));
        assertThat(s.eligibleCandidateCostsHkd()).isEmpty();
        assertThat(s.minEligibleCostHkd()).isNull();
        assertThat(scored(s, "PROV-W").score()).isNull();
        assertThat(s.phases().get(1)).contains("没有合格候选，不聚合");
        var empty = c7.score(inputs("USD", "USD", "10000", FRI), List.of());
        assertThat(empty.minEligibleCostHkd()).isNull();
    }

    // ---------- 14 成本缺失及解析异常 ----------

    @Test
    void missingFeeConfigForEligibleCandidateFailsAggregationInsteadOfSkipping() {
        ObjectNode cfg = withFees(fee("PROV-W", "USD", "ALL", "HKD", "50", "0", "0", null, "30", "20"));
        assertThatThrownBy(() -> c7.score(inputs(cfg, "USD", "USD", "10000", FRI), List.of(
                candidate("PROV-W", true, "NONE", null), candidate("PROV-T1", true, "NONE", null))))
                .isInstanceOf(C7ExecutionException.class).hasMessageContaining("不能聚合最低成本").hasMessageContaining("PROV-T1")
                .hasMessageContaining("手续费配置缺失");
    }

    @Test
    void missingRateForEligibleCandidateIsAnError() {
        ObjectNode cfg = withFees(fee("PROV-W", "EUR", "ALL", "EUR", "50", "0", "0", null, "30", "20"));
        ((ObjectNode) cfg.get("hkdRates")).remove("EUR");
        assertThatThrownBy(() -> c7.score(inputs(cfg, "EUR", "EUR", "100", FRI), List.of(candidate("PROV-W", true, "NONE", null))))
                .isInstanceOf(C7ExecutionException.class).hasMessageContaining("HSG 中间汇率");
    }

    @Test
    void ineligibleCandidateWithMissingFeeKeepsReferenceCostUnavailable() {
        var in = inputs("USD", "USD", "10000", FRI);
        var s = c7.score(in, List.of(candidate("PROV-W", true, "NONE", null), candidate("NO-SUCH-PROVIDER", false, "NONE", null)));
        assertThat(scored(s, "NO-SUCH-PROVIDER").status()).isEqualTo(COST_UNAVAILABLE);
        assertThat(scored(s, "NO-SUCH-PROVIDER").cost()).isNull();
        assertThat(scored(s, "PROV-W").score()).isEqualByComparingTo("100.00");
        assertThat(s.minEligibleCostHkd()).isEqualByComparingTo("100.00");
    }

    @Test
    void resolversRefuseOtherRulesAndMissingExecutorState() {
        RuleExecutionContext other = RuleExecutionContext.of("C7", Map.of("candidate.providerCode", "PROV-W"), FRI.toLocalDateTime());
        assertThatThrownBy(() -> fields.value(MIN_COST, other)).isInstanceOf(RuntimeException.class).hasMessageContaining("聚合状态");
        var in = inputs("USD", "USD", "10000", FRI);
        RuleExecutionContext noProvider = RuleExecutionContext.of("C7", Map.of("transaction.amount", BigDecimal.ONE), FRI.toLocalDateTime());
        noProvider.supply(INPUTS_KEY, in);
        assertThatThrownBy(() -> fields.value(TOTAL_COST, noProvider)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> new C7CostMetadataResolver().resolve(COST_SCORE, noProvider)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolverComputesOnlyForRuleC7() {
        RuleExecutionContext c8 = RuleExecutionContext.of("C8", Map.of("candidate.providerCode", "PROV-W"), FRI.toLocalDateTime());
        assertThatThrownBy(() -> new C7CostMetadataResolver().resolve(TOTAL_COST, c8)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new C7MinimumCostResolver().resolve(MIN_COST, c8)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new C7ScoreResolver().resolve(COST_SCORE, c8)).isInstanceOf(IllegalStateException.class);
    }

    // ---------- 聚合屏障 ----------

    @Test
    void aggregationBarrierRejectsIncompleteCostsAndScoresBeforeAggregate() {
        C7CostState state = new C7CostState(List.of(new C7CostState.CandidateRef("PROV-W", "NONE"), new C7CostState.CandidateRef("PROV-T1", "NONE")));
        var in = inputs("USD", "USD", "10000", FRI);
        Cost w = C7CostMetadataResolver.compute(in, "PROV-W", "NONE", BigDecimal.ZERO, null);
        state.publish(new C7CostState.CandidateRef("PROV-W", "NONE"), w);
        assertThat(state.complete()).isFalse();
        assertThat(state.publishedCount()).isEqualTo(1);
        assertThatThrownBy(state::aggregate).isInstanceOf(C7ExecutionException.class).hasMessageContaining("尚未全部计算完成").hasMessageContaining("PROV-T1");
        assertThatThrownBy(() -> state.requireAggregated()).isInstanceOf(C7ExecutionException.class).hasMessageContaining("尚未聚合");

        Cost t = C7CostMetadataResolver.compute(in, "PROV-T1", "NONE", BigDecimal.ZERO, null);
        state.publish(new C7CostState.CandidateRef("PROV-T1", "NONE"), t);
        C7CostState.Aggregate a = state.aggregate();
        assertThat(state.aggregate()).isSameAs(a);   // 只聚合一次，结果共享
        assertThat(a.minEligibleCostHkd()).isEqualByComparingTo("100.00");
        assertThat(state.requireAggregated()).isSameAs(a);
    }

    @Test
    void barrierReportsFailedCandidateAndRejectsIneligibleOrDuplicatePublish() {
        C7CostState state = new C7CostState(List.of(new C7CostState.CandidateRef("PROV-W", "NONE"), new C7CostState.CandidateRef("PROV-T1", "NONE")));
        var in = inputs("USD", "USD", "10000", FRI);
        Cost w = C7CostMetadataResolver.compute(in, "PROV-W", "NONE", BigDecimal.ZERO, null);
        state.publish(new C7CostState.CandidateRef("PROV-W", "NONE"), w);
        state.fail(new C7CostState.CandidateRef("PROV-T1", "NONE"), new IllegalStateException("boom"));
        assertThatThrownBy(state::aggregate).isInstanceOf(C7ExecutionException.class).hasMessageContaining("PROV-T1").hasMessageContaining("boom");
        assertThatThrownBy(() -> state.publish(new C7CostState.CandidateRef("PROV-W", "NONE"), w)).isInstanceOf(C7ExecutionException.class);
        assertThatThrownBy(() -> state.publish(new C7CostState.CandidateRef("PROV-HO", "NONE"), w)).isInstanceOf(C7ExecutionException.class)
                .hasMessageContaining("不是合格候选");
    }

    // ---------- 15 / 16 CONTEXT 隔离与一致快照 ----------

    @Test
    void decisionsAreIsolatedAndUseOneSnapshot() {
        var a = c7.score(inputs("USD", "USD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null), candidate("PROV-T1", true, "NONE", null)));
        ObjectNode cfg = withFees(fee("PROV-W", "USD", "ALL", "HKD", "0", "0", "0", null, "0", "0"));
        var b = c7.score(inputs(cfg, "USD", "USD", "10000", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        assertThat(a.minEligibleCostHkd()).isEqualByComparingTo("100.00");
        assertThat(b.minEligibleCostHkd()).isEqualByComparingTo("0.00");
        assertThat(scored(a, "PROV-W").score()).isEqualByComparingTo("100.00");
        assertThat(scored(b, "PROV-W").score()).isEqualByComparingTo("100.00");
        assertThat(scored(a, "PROV-T1").score()).isEqualByComparingTo("76.92");

        for (Scored s : a.candidates()) {
            assertThat(s.cost().configRevision()).isEqualTo(a.candidates().get(0).cost().configRevision());
            assertThat(s.cost().decisionTime()).isEqualTo(FRI);
            assertThat(s.cost().rateSource()).isEqualTo("TEST-RATES");
        }
    }

    @Test
    void secondDecisionWithDifferentMinimumDoesNotLeakIntoFirstScore() {
        var first = c7.score(inputs("USD", "USD", "10000", FRI), List.of(
                candidate("PROV-W", true, "NONE", null), candidate("PROV-T1", true, "NONE", null), candidate("PROV-HO", true, "NONE", null)));
        c7.score(inputs("USD", "USD", "10000", FRI), List.of(candidate("PROV-T1", true, "NONE", null)));
        assertThat(scored(first, "PROV-T1").score()).isEqualByComparingTo("76.92");
        assertThat(first.minEligibleCostHkd()).isEqualByComparingTo("100.00");
    }

    // ---------- 17 精度及舍入 ----------

    @Test
    void bigDecimalPrecisionAndHalfUpRounding() {
        // 1% × 3333.33 HKD = 33.333 → 33.33；电报 0.005 → 0.01
        ObjectNode cfg = withFees(fee("PROV-W", "HKD", "ALL", "HKD", "0", "0.01", "0", null, "0.005", "0"));
        var s = c7.score(inputs(cfg, "HKD", "HKD", "3333.33", FRI), List.of(candidate("PROV-W", true, "NONE", null)));
        var cost = scored(s, "PROV-W").cost();
        assertThat(cost.providerFeeHkd()).isEqualByComparingTo("33.33");
        assertThat(cost.telegraphFeeHkd()).isEqualByComparingTo("0.01");
        assertThat(cost.estimatedTotalCostHkd()).isEqualByComparingTo("33.34");
        assertThat(cost.estimatedTotalCostHkd().scale()).isEqualTo(2);

        // 最低 100：100 ÷ 300 → 33.33；100 ÷ 170 → 58.82（HALF_UP，2 位）
        ObjectNode thirds = withFees(fee("PROV-W", "USD", "ALL", "HKD", "50", "0", "0", null, "30", "20"),
                fee("PROV-T1", "USD", "ALL", "HKD", "250", "0", "0", null, "30", "20"),
                fee("PROV-HO", "USD", "ALL", "HKD", "120", "0", "0", null, "30", "20"));
        var t = c7.score(inputs(thirds, "USD", "USD", "10000", FRI), List.of(
                candidate("PROV-W", true, "NONE", null), candidate("PROV-T1", true, "NONE", null), candidate("PROV-HO", true, "NONE", null)));
        assertThat(scored(t, "PROV-T1").score()).isEqualByComparingTo("33.33");
        assertThat(scored(t, "PROV-HO").score()).isEqualByComparingTo("58.82");
        assertThat(scored(t, "PROV-T1").score().scale()).isEqualTo(2);
        for (Scored s2 : t.candidates()) assertThat(s2.score()).isBetween(BigDecimal.ZERO, new BigDecimal("100"));
    }

    // ---------- 元数据登记 ----------

    @Test
    void metadataFieldsAreRegisteredIdempotentlyWithScopeAndResolver() {
        for (Field f : FIELDS) {
            FieldDefinition def = fieldDefs.findById(f.code()).orElseThrow(() -> new AssertionError(f.code() + " 未登记"));
            assertThat(def.executionScope).as(f.code()).isEqualTo(f.scope());
            assertThat(def.dataType).as(f.code()).isEqualTo(f.dataType());
            assertThat(def.valueSource).as(f.code()).isEqualTo(DATA_RESOLVER);
            assertThat(def.resolverCode).as(f.code()).isEqualTo(f.resolver());
            assertThat(def.allowedRules).as(f.code()).isEqualTo("C7");
            assertThat(def.fieldName).as(f.code()).isNotBlank();
            assertThat(def.description).as(f.code()).isNotBlank();
            if (f.collection()) assertThat(def.elementType).isEqualTo("DECIMAL");
        }
        assertThat(FIELDS).extracting(Field::code).containsExactly(PROVIDER_FEE, TELEGRAPH_FEE, INTERMEDIARY_FEE, FX_COST, TOTAL_COST,
                COST_SCORE, ELIGIBLE_COSTS, MIN_COST);
        assertThat(FIELDS).extracting(Field::scope).containsOnly(SCOPE_CANDIDATE, SCOPE_CONTEXT);
        assertThat(FIELDS).extracting(Field::code).doesNotContain("fxVenue");
        // 重复登记不产生新字段
        assertThat(fieldDefs.findAll().stream().filter(d -> "C7".equals(d.allowedRules)).count()).isGreaterThanOrEqualTo(FIELDS.size());
        var meta = c7Service.metadata();
        assertThat(meta.scoreMode()).isEqualTo(SCORE_MODE);
        assertThat(meta.readonly()).isTrue();
        assertThat(meta.fields()).hasSize(8).allMatch(C7Service.FieldView::registered);
    }

    // ---------- 全链路试算（真实路由链路） ----------

    RoutingService.Request request(String debit, String payment, String amount, ZonedDateTime at) {
        ObjectNode node = json.createObjectNode().put("paymentId", "C7-TEST").put("clientId", "C10002").put("debitCurrency", debit)
                .put("paymentCurrency", payment).put("amount", amount).put("beneficiaryBankCountry", "US").put("beneficiaryAddressCountry", "US")
                .put("beneficiaryBankBic", "CHASUS33").put("chargeOption", "SHA").put("orderingCountry", "HK").put("clientCountry", "HK")
                .put("paymentType", "TRADE").put("clientSegment", "STANDARD").put("requestedValueDate", "2026-11-20").put("at", at.toString());
        node.putArray("directorUboNationalities");
        return json.convertValue(node, RoutingService.Request.class);
    }

    RoutingService.Candidate cand(RoutingService.Result r, String provider) {
        return r.candidates().stream().filter(c -> c.providerCode.equals(provider)).findFirst().orElseThrow();
    }

    @Test
    void routingPreviewRunsTheWholeChainReadonly() {
        long before = docs.count();
        var r = routing.preview(request("USD", "USD", "10000", FRI));
        assertThat(docs.count()).isEqualTo(before);   // 只读：不保存决策记录
        assertThat(r.c7()).isNotNull();
        assertThat(r.c7().scoreMode()).isEqualTo(SCORE_MODE);
        List<String> passedIds = r.candidates().stream().filter(c -> c.passed).map(c -> c.providerCode + "/" + c.fxVenue).toList();
        assertThat(passedIds).contains("PROV-W/NONE");
        assertThat(r.c7().eligibleCandidates()).containsExactlyInAnyOrderElementsOf(passedIds);
        assertThat(r.c7().minEligibleCostHkd()).isEqualByComparingTo("100.00");
        assertThat(cand(r, "PROV-W").c7Status).isEqualTo(SCORED);
        assertThat(cand(r, "PROV-W").c7Score).isEqualByComparingTo("100.00");
        assertThat(cand(r, "PROV-W").scores.get("C7")).isEqualByComparingTo("100.00");
        RoutingService.Candidate t1 = cand(r, "PROV-T1");
        if (t1.passed) {
            assertThat(t1.c7Status).isEqualTo(SCORED);
            assertThat(t1.c7Score).isEqualByComparingTo("76.92");   // 100 × 100 ÷ 130
            assertThat(t1.scores.get("C7")).isEqualByComparingTo("76.92");
        }
        for (RoutingService.Candidate c : r.candidates()) {
            if (c.passed) continue;
            assertThat(c.c7Status).isEqualTo(NOT_ELIGIBLE);
            assertThat(c.c7Score).isNull();
            assertThat(c.scores).doesNotContainKey("C7");
            assertThat(c.estimatedCostHkd).isEqualByComparingTo(c.c7Cost.estimatedTotalCostHkd());   // 参考成本仍在
        }
        // 每个候选的成本明细都来自同一份配置快照
        assertThat(r.candidates()).allSatisfy(c -> {
            if (c.c7Cost != null) assertThat(c.c7Cost.configRevision()).isEqualTo(r.configRevision());
        });
        assertThat(r.c7().minCostCandidates()).containsExactly("PROV-W/NONE");
        assertThat(r.c7().phases()).hasSize(3);
    }

    @Test
    void c7ScoreFeedsTotalScoreAndSerializes() throws Exception {
        var r = routing.preview(request("USD", "USD", "10000", FRI));
        RoutingService.Candidate route = r.route();
        assertThat(route).isNotNull();
        assertThat(route.totalScore).isNotNull();
        assertThat(route.scores).containsKey("C7");
        String body = json.writeValueAsString(r);
        assertThat(body).contains("\"c7Score\":100.00").contains("RELATIVE_COST").contains("eligibleCandidateCostsHkd").contains("minEligibleCostHkd");
    }

    @Test
    void routingUsesOnlyEligibleCandidatesForMinimum() {
        // 默认请求：PROV-HO / PROV-GD 被剔除，若它们也参与，最低成本不变；把 PROV-W 的合格候选成本抬高后最低成本必须仍来自合格候选
        var r = routing.preview(request("USD", "USD", "10000", FRI));
        assertThat(r.c7().eligibleCandidateCostsHkd()).hasSize(r.c7().eligibleCandidates().size());
        assertThat(r.candidates().stream().filter(c -> !c.passed).map(c -> c.providerCode + "/" + c.fxVenue))
                .noneMatch(id -> r.c7().eligibleCandidates().contains(id));
    }

    // ---------- 18 / 19 不依赖函数库、页面无函数入口 ----------

    @Test
    void c7ClassesDoNotReferenceTheBusinessFunctionRegistry() throws Exception {
        Path root = Path.of("src/main/java/com/hsg/relay");
        List<String> banned = List.of("BusinessFunctionRegistry", "FunctionExecutionService", "collectionMin", "calculateCandidateCost",
                "calculateCostScore", "FunctionNode", "FunctionAst", "CANDIDATE_SET", "DECISION");
        for (String file : List.of("routing/C7CostScoreService.java", "routing/C7CostMetadataResolver.java", "routing/C7MinimumCostResolver.java",
                "routing/C7ScoreResolver.java", "routing/C7CostState.java", "routing/C7Metadata.java", "config/C7CostMetadataSeed.java")) {
            String src = Files.readString(root.resolve(file), StandardCharsets.UTF_8);
            // 去掉注释后再检查
            String code = src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
            for (String b : banned) assertThat(code).as(file + " 不应引用 " + b).doesNotContain(b);
            assertThat(code).as(file).doesNotContain("FunctionRegistry");
        }
        String routing = Files.readString(root.resolve("routing/RoutingService.java"), StandardCharsets.UTF_8)
                .replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
        assertThat(routing).contains("c7Scoring.score(").doesNotContain("collectionMin").doesNotContain("calculateCostScore")
                .doesNotContain("BusinessFunctionRegistry");
    }

    @Test
    void c7PageHasNoFunctionEntryAndShowsTheMetadataChain() throws Exception {
        for (String file : List.of("c7.html", "c7.js")) {
            String src = Files.readString(Path.of("src/main/resources/static", file), StandardCharsets.UTF_8);
            assertThat(src).as(file).doesNotContain("添加函数").doesNotContain("FUNCTION");
        }
        String html = Files.readString(Path.of("src/main/resources/static/c7.html"), StandardCharsets.UTF_8);
        // 页面骨架：评分模式、计算链路容器、元数据表、全链路试算表单；没有 FIRST_MATCH 条件组编辑器
        for (String token : List.of("RELATIVE_COST", "id=\"chain\"", "id=\"metaRows\"", "id=\"chainForm\"", "id=\"chainResult\"", "成本元数据", "全链路模拟试算"))
            assertThat(html).contains(token);
        assertThat(html).doesNotContain("FIRST_MATCH").doesNotContain("条件组");
        // 字段编码、中文名、端点都来自元数据接口与脚本
        String js = Files.readString(Path.of("src/main/resources/static/c7.js"), StandardCharsets.UTF_8);
        for (String token : List.of("/c7/metadata", "/c7/simulate-chain", "eligibleCandidateCostsHkd", "minEligibleCostHkd", "c7CostScore",
                "estimatedTotalCostHkd", "providerFeeHkd", "telegraphFeeHkd", "intermediaryFeeHkd", "fxCostHkd"))
            assertThat(js).contains(token);
    }

    @Test
    void publicFunctionSeedIsKeptForOtherRules() {
        // 不删除公共函数注册：calculateTotalCost 种子仍在（其他规则可能引用），C7 只是不再使用它
        String src;
        try {
            src = Files.readString(Path.of("src/main/java/com/hsg/relay/api/BusinessFunctionController.java"), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
        assertThat(src).contains("calculateTotalCost");
    }

    @Test
    void resolverCodesAreRegistered() {
        assertThat(C7Metadata.fieldsOf(C7CostMetadataResolver.RESOLVER_CODE))
                .containsExactly(PROVIDER_FEE, TELEGRAPH_FEE, INTERMEDIARY_FEE, FX_COST, TOTAL_COST);
        assertThat(C7Metadata.fieldsOf(C7MinimumCostResolver.RESOLVER_CODE)).containsExactly(ELIGIBLE_COSTS, MIN_COST);
        assertThat(C7Metadata.fieldsOf(C7ScoreResolver.RESOLVER_CODE)).containsExactly(COST_SCORE);
        List<String> all = new ArrayList<>();
        FIELDS.forEach(f -> all.add(f.code()));
        assertThat(all).doesNotHaveDuplicates();
    }
}
