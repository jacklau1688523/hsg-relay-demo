package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.*;

/** 商业协议维护（目标、C9 评分指标）与只读的真实 MTD / C9 评分展示。 */
@SpringBootTest
@Transactional
class C9ServiceTest {
    @Autowired
    C9Service c9;
    @Autowired
    RoutingService routing;
    @Autowired
    ObjectMapper json;
    @Autowired
    C9ScoreService scoring;
    private static final ZonedDateTime AT = ZonedDateTime.parse("2026-11-20T10:00:00+08:00"); // 第20/30天，金额基准3,333,333.33

    private C9Service.RowView row(String provider) {
        return c9.list().rows().stream().filter(r -> r.provider().equals(provider)).findFirst().orElseThrow();
    }

    @Test
    void listingCoversProvidersWithAgreementsRealMtdAndScore() {
        var listing = c9.list();
        assertThat(listing.rows()).isNotEmpty();
        var t1 = row("PROV-T1");
        assertThat(t1.agreements()).hasSize(1);
        assertThat(t1.agreements().get(0).metric()).isEqualTo("AMOUNT");
        assertThat(t1.agreements().get(0).mtd()).isEqualByComparingTo(t1.monthUsd());
        // MTD 来自路由决策台账（本测试事务内没有决策记录 → 真实为 0），来源与截止时间随行返回
        assertThat(t1.mtdSource()).contains("路由决策台账");
        assertThat(t1.mtdCutoff()).isNotNull();
        assertThat(t1.targetMetric()).isEqualTo("AMOUNT");
        assertThat(t1.metricSelection()).isEqualTo("SINGLE");
        // C9 分数来自已发布的评分规则（系统初始化的三个默认评分组）：只能是 0 / 50 / 100，且与命中组一致
        assertThat(t1.c9Status()).isEqualTo("SCORED");
        assertThat(t1.c9Score()).isIn(0, 50, 100);
        assertThat(t1.c9ScoreGroup()).isEqualTo(t1.c9Score() == 0 ? "C9-TARGET-DONE" : t1.c9Score() == 100 ? "C9-BEHIND" : "C9-NORMAL");
        assertThat(t1.c9RuleVersion()).isNotNull();
    }

    @Test
    void upsertAgreementSharesConfigWithRoutingAndDoesNotDuplicate() {
        var before = routing.config().config().agreements().size();
        c9.save(new C9Service.Save(c9.list().revision(), "PROV-T1", "AMOUNT", new BigDecimal("6000000"), null));
        var t1 = row("PROV-T1");
        assertThat(t1.agreements()).hasSize(1);
        assertThat(t1.agreements().get(0).monthlyTarget()).isEqualByComparingTo("6000000");
        assertThat(routing.config().config().agreements()).hasSize(before);
    }

    @Test
    void bothMetricsRequireExplicitC9TargetSelection() {
        var revision = c9.list().revision();
        // 同时有金额、笔数两种目标却没有选择：拒绝保存，必须明确以哪一项计算 C9
        assertThatThrownBy(() -> c9.save(new C9Service.Save(revision, "PROV-T1", "COUNT", new BigDecimal("120"), null)))
                .hasMessageContaining("同时配置了金额目标和笔数目标");
        // 保存时带上评分指标即可
        c9.save(new C9Service.Save(revision, "PROV-T1", "COUNT", new BigDecimal("120"), "COUNT"));
        var t1 = row("PROV-T1");
        assertThat(t1.agreements()).extracting(C9Service.AgreementView::metric).containsExactly("AMOUNT", "COUNT");
        assertThat(t1.targetMetric()).isEqualTo("COUNT");
        assertThat(t1.metricSelection()).isEqualTo("EXPLICIT");
        assertThat(routing.config().config().c9TargetMetrics()).containsEntry("PROV-T1", "COUNT");
        // 改选金额：C9 按金额口径
        c9.select(new C9Service.Select(c9.list().revision(), "PROV-T1", "AMOUNT"));
        assertThat(row("PROV-T1").targetMetric()).isEqualTo("AMOUNT");
        // 删掉已选的金额协议：选择随之清除，只剩笔数一种指标自动使用
        c9.delete(new C9Service.Delete(c9.list().revision(), "PROV-T1", "AMOUNT"));
        var after = row("PROV-T1");
        assertThat(after.targetMetric()).isEqualTo("COUNT");
        assertThat(after.metricSelection()).isEqualTo("SINGLE");
        assertThat(routing.config().config().c9TargetMetrics()).doesNotContainKey("PROV-T1");
    }

    @Test
    void selectingMetricWithoutAgreementIsRejected() {
        assertThatThrownBy(() -> c9.select(new C9Service.Select(c9.list().revision(), "PROV-T1", "COUNT"))).hasMessageContaining("没有配置");
        assertThatThrownBy(() -> c9.save(new C9Service.Save(c9.list().revision(), "PROV-T1", "AMOUNT", new BigDecimal("1"), "COUNT"))).hasMessageContaining("没有配置");
    }

    @Test
    void staleRevisionCannotOverwrite() {
        var revision = c9.list().revision();
        c9.save(new C9Service.Save(revision, "PROV-T1", "AMOUNT", new BigDecimal("1"), null));
        assertThatThrownBy(() -> c9.save(new C9Service.Save(revision, "PROV-T1", "AMOUNT", new BigDecimal("2"), null))).hasMessageContaining("更新");
    }

    @Test
    void deleteRemovesAgreementAndFallsBackToNoTarget() {
        var revision = c9.list().revision();
        c9.delete(new C9Service.Delete(revision, "PROV-GD", "AMOUNT"));
        var sim = c9.simulate(new C9Service.Input("PROV-GD", null, null, null, null, AT));
        assertThat(sim.calculation().score()).isZero();
        assertThat(sim.calculation().outcome()).isEqualTo("NO_TARGET");
        var gd = row("PROV-GD");
        assertThat(gd.targetMetric()).isNull();
        assertThat(gd.metricSelection()).isEqualTo("NONE");
        assertThat(gd.c9Score()).isZero();
        assertThat(gd.c9ScoreGroup()).isEqualTo("C9-TARGET-DONE");
        assertThatThrownBy(() -> c9.delete(new C9Service.Delete(c9.list().revision(), "PROV-GD", "AMOUNT"))).hasMessageContaining("不存在");
    }

    @Test
    void manualMtdIsRetired() {
        assertThatThrownBy(() -> c9.mtd(new C9Service.Mtd(c9.list().revision(), "PROV-T1", new BigDecimal("4000000"), 42L))).hasMessageContaining("已停用");
        assertThatThrownBy(() -> c9.deleteMtd(new C9Service.DeleteMtd(c9.list().revision(), "PROV-T1"))).hasMessageContaining("已停用");
    }

    @Test
    void legacySimulateUsesSavedAgreementAndOldManualMtd() {
        var sim = c9.simulate(new C9Service.Input("PROV-T1", null, null, null, null, AT));
        assertThat(sim.calculation().score()).isEqualTo(100);
        assertThat(sim.calculation().outcome()).isEqualTo("BEHIND_PACE");
        assertThat(sim.calculation().items().get(0).expectedPace()).isEqualByComparingTo("3333333.33");
    }

    @Test
    void legacySimulateOverridesApplyWithoutSaving() {
        var sim = c9.simulate(new C9Service.Input("PROV-T1", "AMOUNT", new BigDecimal("3000000"), new BigDecimal("2000000"), 5L, AT));
        assertThat(sim.calculation().score()).isEqualTo(50);
        assertThat(sim.calculation().outcome()).isEqualTo("ON_PACE");
        assertThat(sim.monthCount()).isEqualTo(5L);
        assertThat(routing.config().config().agreements().stream().filter(a -> a.provider().equals("PROV-T1")).findFirst().orElseThrow().monthlyTarget()).isEqualByComparingTo("5000000");
        assertThat(routing.config().config().monthUsd().get("PROV-T1")).isEqualByComparingTo("0");
    }

    @Test
    void simulateCountWithoutSavedTargetNeedsTarget() {
        assertThatThrownBy(() -> c9.simulate(new C9Service.Input("PROV-T1", "COUNT", null, null, null, AT))).hasMessageContaining("月度目标");
    }

    @Test
    void unknownProviderIsRejected() {
        assertThatThrownBy(() -> c9.simulate(new C9Service.Input("PROV-XX", null, null, null, null, AT))).hasMessageContaining("不存在");
        assertThatThrownBy(() -> c9.save(new C9Service.Save(c9.list().revision(), "PROV-XX", "AMOUNT", BigDecimal.TEN, null))).hasMessageContaining("不存在");
    }

    @Test
    void routingCandidateCarriesC9RuleResult() throws Exception {
        ObjectNode req = (ObjectNode) json.readTree("""
                 {"paymentId":"C9-TEST","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                 "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                 "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                 "requestedValueDate":"2026-11-20","at":"2026-11-20T10:00:00+08:00"}
                """);
        var result = routing.simulate(json.convertValue(req, RoutingService.Request.class));
        var candidate = result.candidates().stream().filter(c -> c.providerCode.equals("PROV-T1")).findFirst().orElseThrow();
        // C9 不是检查项：候选的通过 / 剔除只由 C1–C4、C6、C10 决定（这里 C4 头寸校验未通过，与 C9 无关）
        assertThat(candidate.checks).extracting(RoutingService.Check::code).doesNotContain("C9");
        assertThat(candidate.checks).extracting(RoutingService.Check::code).contains("C4");
        // 已发布规则（v1）评分：分数只能是 0 / 50 / 100，候选上的分数字段与评分结果一致，且与同一时间点的独立解析一致
        assertThat(candidate.c9Status).isEqualTo("SCORED");
        assertThat(candidate.c9Score).isIn(0, 50, 100);
        assertThat(candidate.c9ScoreGroup).isEqualTo(candidate.c9Score == 0 ? "C9-TARGET-DONE" : candidate.c9Score == 100 ? "C9-BEHIND" : "C9-NORMAL");
        assertThat(candidate.scores.get("C9")).isEqualByComparingTo(String.valueOf(candidate.c9Score));
        var standalone = scoring.evaluate(routing.config().config(), "PROV-T1", AT);
        assertThat(standalone.score()).isEqualTo(candidate.c9Score);
        assertThat(standalone.matchedGroupCode()).isEqualTo(candidate.c9ScoreGroup);
        assertThat(result.amountUsd()).isEqualByComparingTo("10000");
        // 决策记录带美元等价金额：之后按合作方 + 月份统计 MTD 用它
        var saved = (com.fasterxml.jackson.databind.node.ObjectNode) routing.decision(result.decisionId());
        assertThat(new BigDecimal(saved.path("response").path("amountUsd").asText())).isEqualByComparingTo("10000");
    }
}
