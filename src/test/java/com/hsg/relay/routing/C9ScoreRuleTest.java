package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.ProviderUsage;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.ProviderUsageRepository;
import com.hsg.relay.routing.RoutingConfig.Agreement;
import com.hsg.relay.service.ScoreRuleEngine;
import com.hsg.relay.service.ScoreRuleService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/**
 * C9 商业协议履约评分（SCORE / FIRST_MATCH）：目标来自商业协议、MTD 来自路由决策台账、进度按决策时间（香港）计算，
 * 三个默认评分组按首个命中给分；没有命中是配置错误；元数据出错不给分；模拟试算不写数据；C5 / C8 行为不变。
 * 台账数据写在 2031 年的月份、合作方用专用编码，与其它测试留下的决策记录互不影响。
 */
@SpringBootTest
@Transactional
class C9ScoreRuleTest {
    private static final String RULE = "C9";
    private static final ZonedDateTime JUL_01 = ZonedDateTime.parse("2031-07-01T10:00:00+08:00");
    private static final ZonedDateTime JUL_16 = ZonedDateTime.parse("2031-07-16T10:00:00+08:00");
    private static final ZonedDateTime JUL_31 = ZonedDateTime.parse("2031-07-31T12:00:00+08:00");
    private static ZonedDateTime jul(int day) { return ZonedDateTime.parse(String.format("2031-07-%02dT10:00:00+08:00", day)); }
    private static final String A = "PROV-C9T-A", B = "PROV-C9T-B", C = "PROV-C9T-C";

    @Autowired C9ScoreService scoring;
    @Autowired C9CommercialProgressResolver resolver;
    @Autowired CommercialMtdService mtd;
    @Autowired ScoreRuleService rules;
    @Autowired ScoreRuleEngine engine;
    @Autowired RoutingService routing;
    @Autowired RoutingDocumentRepository docs;
    @Autowired ProviderUsageRepository usages;
    @Autowired ObjectMapper json;
    @Autowired FieldDefinitionRepository fields;

    // ---------- 构造 ----------

    private RoutingConfig cfg(List<Agreement> agreements) {
        return routing.config().config().withAgreements(agreements).withC9TargetMetrics(Map.of());
    }

    private RoutingConfig cfg(Map<String, String> selected, Agreement... agreements) {
        return routing.config().config().withAgreements(List.of(agreements)).withC9TargetMetrics(selected);
    }

    private int ledgerSeq = 0;

    /** 写一条已路由的决策记录（台账）。day 是 2031 年当月的几号；paymentId 相同的记录视为同一笔付款。 */
    private String ledger(String provider, ZonedDateTime at, String amountUsd, String paymentId) {
        String id = "c9t-" + (++ledgerSeq);
        ObjectNode root = json.createObjectNode();
        ObjectNode request = root.putObject("request");
        request.put("paymentId", paymentId == null ? "" : paymentId).put("amount", new BigDecimal(amountUsd)).put("currency", "USD").put("at", at.toString());
        ObjectNode response = root.putObject("response");
        response.put("decisionId", id).put("result", "ROUTE").put("amountUsd", new BigDecimal(amountUsd));
        response.putObject("route").put("providerCode", provider);
        docs.save(new RoutingDocument("DECISION-" + id, 0, root.toString()));
        return id;
    }

    private ScoreRuleService.PublishedView manual(ObjectNode rule) {
        return new ScoreRuleService.PublishedView(99, rules.draftRule(rule, RULE, C9ScoreService.INPUT_FIELDS), null, null, "tester", null);
    }

    private ScoreRuleService.PublishedView defaultRule() {
        var v = rules.version(RULE, 1);
        assertThat(v.rule().matchMode()).isEqualTo("FIRST_MATCH");
        return v;
    }

    private ObjectNode rule() {
        var tree = json.createObjectNode();
        tree.put("ruleCode", RULE).put("ruleType", "SCORE").put("matchMode", "FIRST_MATCH").put("enabled", true);
        tree.putObject("scoreRange").put("min", 0).put("max", 100);
        tree.putArray("groups");
        return tree;
    }

    private ObjectNode group(ObjectNode rule, String code, String name, int priority, int score, ObjectNode condition) {
        ObjectNode g = ((ArrayNode) rule.get("groups")).addObject();
        g.put("groupCode", code).put("name", name).put("priority", priority).put("enabled", true);
        if (condition != null) g.set("condition", condition);
        g.putObject("result").put("type", "SCORE").put("score", score);
        g.put("providerScope", "ALL").putArray("providerCodes");
        return g;
    }

    private ObjectNode field(String fieldCode, String operator, Object value) {
        ObjectNode n = json.createObjectNode();
        n.put("type", "FIELD").put("field", fieldCode).put("operator", operator);
        if (value instanceof Boolean b) n.put("value", b);
        else if (value instanceof BigDecimal d) n.put("value", d);
        else n.put("value", String.valueOf(value));
        return n;
    }

    private ObjectNode groupNode(String logic, ObjectNode... children) {
        ObjectNode g = json.createObjectNode();
        g.put("type", "GROUP").put("logic", logic);
        var list = g.putArray("children");
        for (ObjectNode c : children) list.add(c);
        return g;
    }

    private ScoreResult run(RoutingConfig cfg, String provider, ZonedDateTime at) {
        return scoring.evaluate(resolver.resolve(cfg, provider, at, mtd.snapshot(at)), defaultRule());
    }

    private ScoreResult run(ObjectNode rule, RoutingConfig cfg, String provider, ZonedDateTime at) {
        return scoring.evaluate(resolver.resolve(cfg, provider, at, mtd.snapshot(at)), manual(rule));
    }

    private C9CommercialProgressResolver.Progress progress(RoutingConfig cfg, String provider, ZonedDateTime at) {
        return resolver.resolve(cfg, provider, at, mtd.snapshot(at));
    }

    // ---------- 元数据注册 ----------

    @Test
    void metadataFieldsAreRegisteredForC9AsCandidateScope() {
        for (String code : C9ScoreService.INPUT_FIELDS) {
            FieldDefinition f = fields.findById(code).orElseThrow(() -> new AssertionError("缺少字段 " + code));
            assertThat(f.allowedRules).as(code).contains("C9");
            assertThat(f.executionScope).as(code).isEqualTo("CANDIDATE");
            assertThat(f.valueSource == null ? "REQUEST" : f.valueSource).as(code).isEqualTo("REQUEST");   // 取值由 C9 评分执行器写入，不是写死的
        }
        assertThat(fields.findById("c9HasMonthlyTarget").orElseThrow().dataType).isEqualTo("BOOLEAN");
        assertThat(fields.findById("c9MonthlyTarget").orElseThrow().dataType).isEqualTo("DECIMAL");
        assertThat(fields.findById("c9TargetMetric").orElseThrow().dataType).isEqualTo("STRING");
    }

    @Test
    void defaultRuleHasThreeGroupsInOrder() {
        var rule = defaultRule();
        assertThat(rule.rule().groups()).extracting(ScoreRule.Group::groupCode).containsExactly("C9-TARGET-DONE", "C9-BEHIND", "C9-NORMAL");
        assertThat(rule.rule().groups()).extracting(g -> g.result().score()).containsExactly(0, 100, 50);
        assertThat(rule.rule().groups().get(0).condition().toString()).contains("c9HasMonthlyTarget").contains("c9TargetReached");
        assertThat(rule.rule().groups().get(1).condition().toString()).contains("c9ProgressBehind");
    }

    // ---------- 1–6 基础评分 ----------

    @Test
    void noMonthlyTargetScoresZero() {
        var cfg = cfg(List.of());
        ScoreResult r = run(cfg, A, jul(16));
        assertThat(r.status()).isEqualTo("SCORED");
        assertThat(r.score()).isZero();
        assertThat(r.matchedGroupCode()).isEqualTo("C9-TARGET-DONE");
        var p = progress(cfg, A, jul(16));
        assertThat(p.hasMonthlyTarget()).isFalse();
        assertThat(p.monthlyTarget()).isNull();
        assertThat(p.targetReached()).isNull();      // 不适用，不是 false
    }

    @Test
    void mtdEqualToTargetScoresZero() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(10), "310000", "p1");
        var r = run(cfg, A, jul(16));
        assertThat(r.score()).isZero();
        assertThat(r.matchedGroupCode()).isEqualTo("C9-TARGET-DONE");
    }

    @Test
    void mtdAboveTargetScoresZero() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(10), "400000.50", "p1");
        assertThat(run(cfg, A, jul(16)).score()).isZero();
    }

    @Test
    void mtdBelowTargetAndBehindPaceScores100() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(01), "8000", "p1");
        var r = run(cfg, A, jul(01));
        assertThat(r.score()).isEqualTo(100);
        assertThat(r.matchedGroupCode()).isEqualTo("C9-BEHIND");
        var p = progress(cfg, A, jul(01));
        assertThat(p.expectedProgress()).isEqualByComparingTo("10000");
        assertThat(p.mtdActual()).isEqualByComparingTo("8000");
        assertThat(p.targetReached()).isFalse();
        assertThat(p.progressBehind()).isTrue();
    }

    @Test
    void mtdEqualToExpectedProgressScores50() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(01), "10000", "p1");
        var r = run(cfg, A, jul(01));
        assertThat(r.score()).isEqualTo(50);
        assertThat(r.matchedGroupCode()).isEqualTo("C9-NORMAL");
        assertThat(progress(cfg, A, jul(01)).progressBehind()).isFalse();
    }

    @Test
    void mtdAbovePaceButBelowTargetScores50() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(15), "200000", "p1");
        var r = run(cfg, A, jul(16));   // 应完成 160000，200000 ≥ 160000 且 < 310000
        assertThat(r.score()).isEqualTo(50);
        assertThat(r.matchedGroupCode()).isEqualTo("C9-NORMAL");
    }

    // ---------- 7–13 日期 ----------

    @Test
    void firstDayOfMonthUsesDayOne() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        var p = progress(cfg, A, jul(01));
        assertThat(p.dayOfMonth()).isEqualTo(1);
        assertThat(p.daysInMonth()).isEqualTo(31);
        assertThat(p.expectedProgress()).isEqualByComparingTo("10000");
        assertThat(run(cfg, A, jul(01)).score()).isEqualTo(100);    // MTD 0 < 10000 → 落后
    }

    @Test
    void lastDayOfMonthExpectedEqualsTarget() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(30), "309999.99", "p1");
        var p = progress(cfg, A, jul(31));
        assertThat(p.dayOfMonth()).isEqualTo(31);
        assertThat(p.expectedProgress()).isEqualByComparingTo("310000");
        assertThat(run(cfg, A, jul(31)).score()).isEqualTo(100);    // 未达标即落后
    }

    @Test
    void twentyEightDayMonth() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("2800"))));
        ledger(A, ZonedDateTime.parse("2031-02-14T09:00:00+08:00"), "1400", "p1");
        var at = ZonedDateTime.parse("2031-02-14T10:00:00+08:00");
        assertThat(progress(cfg, A, at).daysInMonth()).isEqualTo(28);
        assertThat(progress(cfg, A, at).expectedProgress()).isEqualByComparingTo("1400");
        assertThat(run(cfg, A, at).score()).isEqualTo(50);
    }

    @Test
    void leapYearFebruaryHasTwentyNineDays() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("2900"))));
        var at = ZonedDateTime.parse("2032-02-14T10:00:00+08:00");
        var p = progress(cfg, A, at);
        assertThat(p.daysInMonth()).isEqualTo(29);
        assertThat(p.expectedProgress()).isEqualByComparingTo(new BigDecimal("2900").multiply(new BigDecimal("14")).divide(new BigDecimal("29"), java.math.MathContext.DECIMAL128));
        ledger(A, ZonedDateTime.parse("2032-02-14T09:00:00+08:00"), "1400", "p1");
        assertThat(run(cfg, A, at).score()).isEqualTo(50);     // 1400 ≥ 1400
    }

    @Test
    void thirtyDayMonth() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("3000"))));
        var at = ZonedDateTime.parse("2031-04-10T10:00:00+08:00");
        assertThat(progress(cfg, A, at).daysInMonth()).isEqualTo(30);
        assertThat(progress(cfg, A, at).expectedProgress()).isEqualByComparingTo("1000");
        ledger(A, ZonedDateTime.parse("2031-04-10T09:00:00+08:00"), "999.99", "p1");
        assertThat(run(cfg, A, at).score()).isEqualTo(100);    // 边界：差 0.01 也是落后，不先四舍五入
    }

    @Test
    void thirtyOneDayMonth() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        assertThat(progress(cfg, A, jul(16)).expectedProgress()).isEqualByComparingTo(new BigDecimal("310000").multiply(new BigDecimal("16")).divide(new BigDecimal("31"), java.math.MathContext.DECIMAL128));
    }

    @Test
    void hongKongTimezoneDecidesDayAndMonth() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        // UTC 7-31 16:30 = 香港 8-1 00:30：跨日且跨月，按 8 月 1 日、31 天计算
        var cross = progress(cfg, A, ZonedDateTime.parse("2031-07-31T16:30:00Z"));
        assertThat(cross.monthKey()).isEqualTo("2031-08");
        assertThat(cross.dayOfMonth()).isEqualTo(1);
        assertThat(cross.daysInMonth()).isEqualTo(31);
        // UTC 7-31 15:59 = 香港 7-31 23:59：仍是 7 月 31 日
        var same = progress(cfg, A, ZonedDateTime.parse("2031-07-31T15:59:00Z"));
        assertThat(same.monthKey()).isEqualTo("2031-07");
        assertThat(same.dayOfMonth()).isEqualTo(31);
        // 只有 7 月的台账：跨月后（香港 8-1）8 月的 MTD 为真实 0
        ledger(A, jul(31), "5000", "p1");
        var again = progress(cfg, A, ZonedDateTime.parse("2031-07-31T16:30:00Z"));
        assertThat(again.mtdActual()).isEqualByComparingTo("0");
        assertThat(progress(cfg, A, ZonedDateTime.parse("2031-07-31T15:59:00Z")).mtdActual()).isEqualByComparingTo("5000");
    }

    // ---------- 14–16 目标类型 ----------

    @Test
    void amountTargetComparesUsdAmount() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(01), "8000", "p1");
        ledger(A, jul(01), "2000", "p2");
        var p = progress(cfg, A, jul(01));
        assertThat(p.targetMetric()).isEqualTo("AMOUNT");
        assertThat(p.mtdActual()).isEqualByComparingTo("10000");
        assertThat(p.progressBehind()).isFalse();
        assertThat(run(cfg, A, jul(01)).score()).isEqualTo(50);
    }

    @Test
    void countTargetComparesTransactionCount() {
        var cfg = cfg(List.of(new Agreement(A, "COUNT", new BigDecimal("31"))));
        ledger(A, jul(01), "1", "p1");
        ledger(A, jul(01), "1", "p2");
        var p = progress(cfg, A, jul(01));
        assertThat(p.targetMetric()).isEqualTo("COUNT");
        assertThat(p.mtdActual()).isEqualByComparingTo("2");
        assertThat(p.expectedProgress()).isEqualByComparingTo(new BigDecimal("31").divide(new BigDecimal("31"), java.math.MathContext.DECIMAL128));
        assertThat(run(cfg, A, jul(01)).score()).isEqualTo(50);     // 2 ≥ 1 且 < 31
        // 笔数目标的应完成进度允许小数：第 2 天应完成 2 笔
        assertThat(progress(cfg, A, ZonedDateTime.parse("2031-07-02T10:00:00+08:00")).expectedProgress()).isEqualByComparingTo("2");
        ledger(A, jul(03), "999999", "p3");
        assertThat(progress(cfg, A, ZonedDateTime.parse("2031-07-04T10:00:00+08:00")).mtdActual()).isEqualByComparingTo("3");   // 金额再大也只算 1 笔
    }

    @Test
    void amountAndCountAreNeverMixed() {
        // 笔数目标：金额累计很高但只有 1 笔 → 按笔数判断落后；金额目标：笔数很多但金额为 0 → 按金额判断落后
        var count = cfg(Map.of(A, "COUNT"), new Agreement(A, "AMOUNT", new BigDecimal("1")), new Agreement(A, "COUNT", new BigDecimal("100")));
        ledger(A, jul(16), "5000000", "p1");
        var pc = progress(count, A, jul(16));
        assertThat(pc.targetMetric()).isEqualTo("COUNT");
        assertThat(pc.mtdActual()).isEqualByComparingTo("1");
        assertThat(pc.monthlyTarget()).isEqualByComparingTo("100");
        assertThat(run(count, A, jul(16)).score()).isEqualTo(100);
        var amount = cfg(Map.of(B, "AMOUNT"), new Agreement(B, "AMOUNT", new BigDecimal("310000")), new Agreement(B, "COUNT", new BigDecimal("1")));
        for (int i = 0; i < 20; i++) ledger(B, jul(16), "0", "b" + i);
        var pa = progress(amount, B, jul(16));
        assertThat(pa.targetMetric()).isEqualTo("AMOUNT");
        assertThat(pa.mtdActual()).isEqualByComparingTo("0");
        assertThat(run(amount, B, jul(16)).score()).isEqualTo(100);
    }

    @Test
    void bothTargetsWithoutExplicitSelectionIsAnErrorNotACombination() {
        var cfg = cfg(Map.of(), new Agreement(A, "AMOUNT", new BigDecimal("310000")), new Agreement(A, "COUNT", new BigDecimal("100")));
        ledger(A, jul(16), "400000", "p1");      // 金额已达标、笔数只有 1：不能用 OR / AND / 最大最小分组合
        assertThatThrownBy(() -> progress(cfg, A, jul(16))).hasMessageContaining("同时配置了金额目标和笔数目标");
        var r = scoring.evaluate(null, defaultRule());
        assertThat(r.status()).isEqualTo("ERROR");
        // 路由执行口径：解析失败记 ERROR、不给分
        var failed = scoring.evaluate(cfg, A, jul(16), mtd.snapshot(jul(16)), defaultRule());
        assertThat(failed.status()).isEqualTo("ERROR");
        assertThat(failed.message()).contains("同时配置了金额目标和笔数目标");
        // 试算接口：直接给出明确错误
        assertThatThrownBy(() -> scoring.simulate(new C9ScoreService.Input(A, jul(16), null, null, null), cfg)).hasMessageContaining("同时配置了金额目标和笔数目标");
    }

    // ---------- 17–22 MTD 来源 ----------

    @Test
    void mtdComesFromDecisionLedgerWithStatusDedupAndCutoff() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("1000"))));
        // 计入：ROUTE 且决策时间 ≤ 本次决策时间
        ledger(A, jul(10), "100", "p1");
        ledger(A, jul(12), "200", "p2");
        // 去重：同一 paymentId 两次决策只算最晚一次（200，不是 100+200）
        ledger(A, jul(13), "200", "p2");
        // 截止：本次决策（7-16）之后的决策不计入
        ledger(A, jul(20), "500", "p3");
        var p = progress(cfg, A, jul(16));
        assertThat(p.mtdActual()).isEqualByComparingTo("300");
        assertThat(p.statsCount()).isEqualTo(2);
        assertThat(p.mtdSource()).contains("2 笔");
        assertThat(p.statsCutoff()).isEqualTo(jul(16));
        assertThat(run(cfg, A, jul(16)).score()).isEqualTo(100);    // 应完成 516.13，300 < 516.13 → 落后
    }

    @Test
    void blankAtFallsBackToRecordedDecisionTimeAndUndatedLegacyRecordsAreReported() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("1000"))));
        // 请求 at 为空：用台账记录的 decisionTime（服务端实际使用的时间）归月
        ObjectNode root = json.createObjectNode();
        root.putObject("request").put("paymentId", "no-at").put("at", "").put("amount", 100).put("currency", "USD");
        ObjectNode response = root.putObject("response");
        response.put("decisionId", "c9t-noat").put("result", "ROUTE").put("amountUsd", 100);
        response.putObject("route").put("providerCode", A);
        root.put("decisionTime", jul(10).toString());
        docs.save(new RoutingDocument("DECISION-c9t-noat", 0, root.toString()));
        // 旧记录：at 与 decisionTime 都没有 → 无法归月，不计入，但在来源说明里注明
        ObjectNode legacy = ((ObjectNode) root.deepCopy());
        ((ObjectNode) legacy.get("request")).put("paymentId", "legacy");
        legacy.remove("decisionTime");
        docs.save(new RoutingDocument("DECISION-c9t-legacy", 0, legacy.toString()));
        var snapshot = mtd.snapshot(jul(16));
        assertThat(snapshot.undated()).isEqualTo(1);
        var p = progress(cfg, A, jul(16));
        assertThat(p.mtdActual()).isEqualByComparingTo("100");
        assertThat(p.mtdSource()).contains("1 笔").contains("另有 1 条旧决策记录没有决策时间");
        assertThat(mtd.snapshot(jul(16)).monthToDate(B, "2031-07", jul(16)).source()).contains("真实为 0").contains("另有 1 条");
    }

    @Test
    void reroutedPaymentMovesToLatestProvider() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("1000")), new Agreement(B, "AMOUNT", new BigDecimal("1000"))));
        String p1 = "shared";
        ledger(A, jul(10), "100", p1);
        // 同一笔付款改判到 B：A 冲正、B 计入
        ObjectNode root = json.createObjectNode();
        root.putObject("request").put("paymentId", p1).put("amount", 100).put("currency", "USD").put("at", jul(12).toString());
        ObjectNode response = root.putObject("response");
        response.put("decisionId", "c9t-reroute").put("result", "ROUTE").put("amountUsd", 100);
        response.putObject("route").put("providerCode", B);
        docs.save(new RoutingDocument("DECISION-c9t-reroute", 0, root.toString()));
        assertThat(progress(cfg, A, jul(16)).mtdActual()).isEqualByComparingTo("0");
        assertThat(progress(cfg, B, jul(16)).mtdActual()).isEqualByComparingTo("100");
    }

    @Test
    void c1UsageMtdIsNotUsedForC9() {
        // C1 的 MTD 按「合作方 + 流转类别 + 月份」存在 ProviderUsage；C9 不拿它冒充整体履约
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        usages.save(new ProviderUsage(A, "STANDARD", "2031-07", new BigDecimal("9000000")));
        usages.save(new ProviderUsage(A, "URGENT", "2031-07", new BigDecimal("1")));
        ledger(A, jul(01), "8000", "p1");
        var p = progress(cfg, A, jul(01));
        assertThat(p.mtdActual()).isEqualByComparingTo("8000");
        assertThat(run(cfg, A, jul(01)).score()).isEqualTo(100);
    }

    @Test
    void pageEnteredManualMtdIsNotUsedAsProductionData() {
        var base = routing.config().config();
        var cfg = new RoutingConfig(base.hkdRates(), base.reaches(), base.balances(), base.fees(), base.fxWindows(), base.preferences(),
                List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))), base.weights(), base.todayUsd(),
                Map.of(A, new BigDecimal("9000000")), Map.of(A, 99L), base.hongKongHolidays(), Map.of());
        var p = progress(cfg, A, jul(01));
        assertThat(p.mtdActual()).isEqualByComparingTo("0");
        assertThat(run(cfg, A, jul(01)).score()).isEqualTo(100);
    }

    @Test
    void trueZeroMtdIsNotAnError() {
        var cfg = cfg(List.of(new Agreement(A, "COUNT", new BigDecimal("10")), new Agreement(B, "AMOUNT", new BigDecimal("10"))));
        ledger(A, jul(10), "5", "p1");
        var a = run(cfg, A, jul(16));
        var b = run(cfg, B, jul(16));
        assertThat(a.status()).isEqualTo("SCORED");
        assertThat(b.status()).isEqualTo("SCORED");
        assertThat(b.score()).isEqualTo(100);
        assertThat(progress(cfg, B, jul(16)).mtdActual()).isEqualByComparingTo("0");
        assertThat(progress(cfg, B, jul(16)).mtdSource()).contains("真实为 0");
    }

    @Test
    void mtdReadFailureIsAnErrorNotZeroOrBehind() throws Exception {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        docs.save(new RoutingDocument("DECISION-c9t-bad", 0, "{not json"));
        assertThatThrownBy(() -> mtd.snapshot(jul(16))).hasMessageContaining("MTD 读取失败");
        // 路由执行里同样记为 ERROR、不给分，而不是当成 0 分或落后
        ObjectNode req = (ObjectNode) json.readTree("""
                {"paymentId":"C9-BAD","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                "requestedValueDate":"2031-07-16","at":"2031-07-16T10:00:00+08:00"}
                """);
        // 路由执行与页面查询：台账读取失败直接报错（整笔决策不出分），不会把读取失败当成 0 或落后
        assertThatThrownBy(() -> routing.simulate(json.convertValue(req, RoutingService.Request.class))).isInstanceOf(IllegalStateException.class).hasMessageContaining("MTD 读取失败");
        assertThatThrownBy(() -> scoring.evaluate(cfg, A, jul(16))).hasMessageContaining("MTD 读取失败");
    }

    @Test
    void invalidTargetIsTreatedAsNoTarget() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", BigDecimal.ZERO)));
        assertThat(progress(cfg, A, jul(16)).hasMonthlyTarget()).isFalse();
        assertThat(run(cfg, A, jul(16)).score()).isZero();
        assertThatThrownBy(() -> routing.saveConfig(new RoutingService.ConfigView(routing.config().revision(),
                routing.config().config().withAgreements(List.of(new Agreement("PROV-T1", "AMOUNT", new BigDecimal("-1"))))))).hasMessageContaining("非负");
        // 选了没有对应协议的评分指标：错误
        var cfg2 = cfg(Map.of(A, "COUNT"), new Agreement(A, "AMOUNT", new BigDecimal("1")));
        assertThatThrownBy(() -> progress(cfg2, A, jul(16))).hasMessageContaining("没有对应的商业协议");
    }

    @Test
    void providersAreIsolated() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000")), new Agreement(B, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(15), "300000", "p1");
        assertThat(progress(cfg, A, jul(16)).mtdActual()).isEqualByComparingTo("300000");
        assertThat(run(cfg, A, jul(16)).score()).isEqualTo(50);
        assertThat(progress(cfg, B, jul(16)).mtdActual()).isEqualByComparingTo("0");
        assertThat(run(cfg, B, jul(16)).score()).isEqualTo(100);
    }

    // ---------- 23 版本 ----------

    @Test
    void historicalMonthUsesThatMonthsLedgerAndHistoricalVersionReplays() {
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(10), "8000", "p1");
        ledger(A, ZonedDateTime.parse("2031-06-10T10:00:00+08:00"), "300000", "p0");
        var june = progress(cfg, A, ZonedDateTime.parse("2031-06-20T10:00:00+08:00"));
        var july = progress(cfg, A, jul(16));
        assertThat(june.monthKey()).isEqualTo("2031-06");
        assertThat(june.mtdActual()).isEqualByComparingTo("300000");
        assertThat(july.mtdActual()).isEqualByComparingTo("8000");
        assertThat(run(cfg, A, ZonedDateTime.parse("2031-06-20T10:00:00+08:00")).score()).isEqualTo(50);
        assertThat(run(cfg, A, jul(16)).score()).isEqualTo(100);
        // 历史版本回放：v1 是默认的 0 / 100 / 50；再发布一个分数不同的 v2，当前用 v2、回放 v1 仍是旧分数
        ObjectNode r2 = rule();
        group(r2, "C9-GROUP-1", "有目标一律 25", 1, 25, field("c9HasMonthlyTarget", "EQ", true));
        group(r2, "C9-GROUP-2", "无目标 0", 2, 0, field("c9HasMonthlyTarget", "EQ", false));
        rules.saveDraft(RULE, r2, null, "tester", C9ScoreService.INPUT_FIELDS);
        var published = rules.publish(RULE, new ScoreRuleService.PublishRequest(null, "tester", "test", null, null), C9ScoreService.INPUT_FIELDS, C9ScoreService.PROBE_DOMAIN, scoring.providerCodes());
        assertThat(published.version()).isEqualTo(2);
        var input = new C9ScoreService.Input(A, jul(16), null, null, null);
        var current = scoring.simulate(input, cfg);
        assertThat(current.score().ruleVersion()).isEqualTo(2);
        assertThat(current.score().score()).isEqualTo(25);
        var replay = scoring.replay(input, 1, cfg);
        assertThat(replay.score().ruleVersion()).isEqualTo(1);
        assertThat(replay.score().score()).isEqualTo(100);
        assertThat(replay.replay()).isTrue();
    }

    // ---------- 24–26 条件组保存 / 顺序 / 无命中 ----------

    @Test
    void groupsAreSavedLoadedAndExecutedThroughSharedStorage() {
        ObjectNode r = rule();
        group(r, "C9-TARGET-DONE", "无目标或目标已完成", 1, 0, groupNode("OR", field("c9HasMonthlyTarget", "EQ", false), field("c9TargetReached", "EQ", true)));
        group(r, "C9-BEHIND", "履约进度落后", 2, 100, groupNode("AND", field("c9HasMonthlyTarget", "EQ", true), field("c9TargetReached", "EQ", false), field("c9ProgressBehind", "EQ", true)));
        group(r, "C9-NORMAL", "履约进度正常", 3, 50, groupNode("AND", field("c9HasMonthlyTarget", "EQ", true), field("c9TargetReached", "EQ", false), field("c9ProgressBehind", "EQ", false)));
        var view = rules.saveDraft(RULE, r, null, "tester", C9ScoreService.INPUT_FIELDS);
        assertThat(view.draft().rule().groups()).extracting(ScoreRule.Group::groupCode).containsExactly("C9-TARGET-DONE", "C9-BEHIND", "C9-NORMAL");
        assertThat(view.draft().rule().matchMode()).isEqualTo("FIRST_MATCH");
        var check = scoring.check(r);
        assertThat(check.errors()).as("三个默认评分组覆盖全部 8 种布尔取值").isEmpty();
        // 草稿试算用页面上的评分组（不需要先发布）
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(01), "8000", "p1");
        var sim = scoring.simulateDraft(new C9ScoreService.Input(A, jul(01), null, null, null), r, cfg);
        assertThat(sim.draft()).isTrue();
        assertThat(sim.score().score()).isEqualTo(100);
        assertThat(sim.score().matchedGroupCode()).isEqualTo("C9-BEHIND");
        // 发布后按版本执行，结果一致
        rules.publish(RULE, new ScoreRuleService.PublishRequest(null, "tester", "test", null, null), C9ScoreService.INPUT_FIELDS, C9ScoreService.PROBE_DOMAIN, scoring.providerCodes());
        assertThat(run(cfg, A, jul(01)).score()).isEqualTo(100);
    }

    @Test
    void publishCheckRejectsUncoveredCombinationsAndEmptyRule() {
        // 删掉「进度落后」分支：有目标、未达标、落后的取值没有任何评分组命中 → 不能发布
        ObjectNode missing = rule();
        group(missing, "C9-TARGET-DONE", "无目标或目标已完成", 1, 0, groupNode("OR", field("c9HasMonthlyTarget", "EQ", false), field("c9TargetReached", "EQ", true)));
        group(missing, "C9-NORMAL", "履约进度正常", 2, 50, groupNode("AND", field("c9HasMonthlyTarget", "EQ", true), field("c9TargetReached", "EQ", false), field("c9ProgressBehind", "EQ", false)));
        var check = scoring.check(missing);
        assertThat(check.errors()).anySatisfy(e -> assertThat(e).contains("覆盖缺口"));
        // 删掉所有评分组：不能发布
        assertThat(scoring.check(rule()).errors()).anySatisfy(e -> assertThat(e).contains("没有已启用的评分组"));
        // SUM_MATCH（C8 的匹配方式）不能用于 C9
        ObjectNode sum = rule();
        sum.put("matchMode", "SUM_MATCH");
        group(sum, "C9-GROUP-1", "x", 1, 100, field("c9HasMonthlyTarget", "EQ", true));
        assertThatThrownBy(() -> C9ScoreService.requireFirstMatch(sum)).hasMessageContaining("FIRST_MATCH");
        // 条件引用 C9 之外的字段：编译拒绝
        ObjectNode foreign = rule();
        group(foreign, "C9-GROUP-1", "x", 1, 100, field("paymentCurrency", "EQ", "USD"));
        assertThatThrownBy(() -> rules.draftRule(foreign, RULE, C9ScoreService.INPUT_FIELDS)).hasMessageContaining("paymentCurrency");
    }

    @Test
    void firstMatchTakesTheFirstHitInPriorityOrder() {
        // 顺序反过来：「进度未落后」排在最前，落后与正常都先被它判断——只有真正落后的才落到第二组
        ObjectNode r = rule();
        group(r, "C9-GROUP-NOT-BEHIND", "未落后 10", 1, 10, groupNode("AND", field("c9HasMonthlyTarget", "EQ", true), field("c9ProgressBehind", "EQ", false)));
        group(r, "C9-GROUP-HAS-TARGET", "有目标 90", 2, 90, field("c9HasMonthlyTarget", "EQ", true));
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        ledger(A, jul(01), "10000", "p1");      // 未落后 → 第一组
        var normal = run(r, cfg, A, jul(01));
        assertThat(normal.score()).isEqualTo(10);
        assertThat(normal.matchedGroupCode()).isEqualTo("C9-GROUP-NOT-BEHIND");
        assertThat(normal.groups()).extracting(ScoreResult.GroupOutcome::groupCode).containsExactly("C9-GROUP-NOT-BEHIND");   // 命中后的组不再判断
        var behind = run(r, cfg, B, jul(01));  // B 无目标：第一组未命中，第二组也未命中
        assertThat(behind.score()).isNull();
        assertThat(behind.matchedGroupCode()).isNull();
    }

    @Test
    void noGroupHitIsConfigErrorNotDefaultScore() {
        ObjectNode r = rule();
        group(r, "C9-GROUP-HIT", "只有有目标", 1, 100, field("c9HasMonthlyTarget", "EQ", true));
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        var noTarget = run(r, cfg, B, jul(01));
        assertThat(noTarget.status()).isEqualTo("NOT_MATCHED");
        assertThat(noTarget.score()).isNull();
        assertThat(noTarget.message()).contains("没有评分组命中");
        assertThat(scoring.evaluate(progress(cfg, B, jul(01)), null).status()).isEqualTo("NOT_PUBLISHED");
        assertThat(scoring.evaluate(progress(cfg, B, jul(01)), null).score()).isNull();
        // 元数据错误 ≠ 不命中
        var both = cfg(Map.of(), new Agreement(C, "AMOUNT", new BigDecimal("1")), new Agreement(C, "COUNT", new BigDecimal("1")));
        // 元数据错误 ≠ 不命中：同样的规则，遇到无法确定指标的合作方得到 ERROR（不是 NOT_MATCHED，也没有分数）
        var error = scoring.evaluate(both, C, jul(01), mtd.snapshot(jul(01)), manual(r));
        assertThat(error.status()).isEqualTo("ERROR");
        assertThat(error.score()).isNull();
        assertThat(error.message()).contains("同时配置了金额目标和笔数目标");
        assertThatThrownBy(() -> scoring.simulate(new C9ScoreService.Input(C, jul(01), null, null, null), both)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void selectedProviderScopeSkipsOtherProviders() {
        ObjectNode r = rule();
        ObjectNode g = group(r, "C9-GROUP-ONLY-A", "只适用 A", 1, 100, field("c9HasMonthlyTarget", "EQ", true));
        g.put("providerScope", "SELECTED");
        ((ArrayNode) g.get("providerCodes")).add(A);
        var cfg = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("1")), new Agreement(B, "AMOUNT", new BigDecimal("1"))));
        var a = run(r, cfg, A, jul(01));
        var b = run(r, cfg, B, jul(01));
        assertThat(a.score()).isEqualTo(100);
        assertThat(b.status()).isEqualTo("NOT_MATCHED");
        assertThat(b.groups()).extracting(ScoreResult.GroupOutcome::groupCode).containsExactly("C9-GROUP-ONLY-A");
        assertThat(b.groups().get(0).applicable()).isFalse();
    }

    // ---------- 27–30 综合评分集成 ----------

    private ObjectNode request(String paymentId, String at) throws Exception {
        return (ObjectNode) json.readTree("""
                {"paymentId":"%s","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                "requestedValueDate":"2026-11-20","at":"%s"}
                """.formatted(paymentId, at));
    }

    @Test
    void c9ScoreFeedsCandidateScoreTableWithoutFiltering() throws Exception {
        // 候选上带有 C9 评分状态 / 分数 / 命中组 / 规则版本，分数写入候选评分表（综合评分按 W4 权重读取）；C9 不是检查项
        var at = ZonedDateTime.parse("2026-11-20T10:00:00+08:00");
        var result = routing.simulate(json.convertValue(request("C9-INT-1", "2026-11-20T10:00:00+08:00"), RoutingService.Request.class));
        var c = result.candidates().stream().filter(x -> x.providerCode.equals("PROV-T1")).findFirst().orElseThrow();
        assertThat(c.checks).extracting(RoutingService.Check::code).doesNotContain("C9");
        assertThat(c.c9Status).isEqualTo("SCORED");
        assertThat(c.c9Score).isIn(0, 50, 100);
        assertThat(c.c9RuleVersion).isNotNull();
        assertThat(c.scores).containsKey("C9");
        assertThat(c.scores.get("C9")).isEqualByComparingTo(String.valueOf(c.c9Score));
        // 同一时间点独立解析评分与路由里的一致
        var standalone = scoring.evaluate(routing.config().config(), "PROV-T1", at);
        assertThat(standalone.score()).isEqualTo(c.c9Score);
        assertThat(standalone.matchedGroupCode()).isEqualTo(c.c9ScoreGroup);
    }

    @Test
    void c9ScoreIsWeightedByW4InTotalScore() {
        // 直接验证综合评分读取候选的 C9 分数（W4 权重 10）：C9 0 分与 100 分的总分相差 10 分
        var weights = new ScoreWeightMatcher.Weights(40, 30, 20, 10);
        var calc = new RouteTotalScoreCalculator();
        var base = new RouteTotalScoreCalculator.Scores(new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("0"), null);
        var zero = calc.calculateChecked(new RouteTotalScoreCalculator.Scores(base.c7Cost(), base.c5Speed(), base.c8Preference(), new BigDecimal("0")), weights, "PROV-T1");
        var hundred = calc.calculateChecked(new RouteTotalScoreCalculator.Scores(base.c7Cost(), base.c5Speed(), base.c8Preference(), new BigDecimal("100")), weights, "PROV-T1");
        assertThat(zero.rounded()).isEqualByComparingTo("70.00");
        assertThat(hundred.rounded()).isEqualByComparingTo("80.00");
        // C9 分数缺失（元数据出错、不给分）：综合评分报错，不按 0 分
        assertThatThrownBy(() -> calc.calculateChecked(base, weights, "PROV-T1")).isInstanceOf(IllegalStateException.class).hasMessageContaining("C9 商业履约");
    }

    @Test
    void zeroScoreCandidatesAreNotFilteredByC9() throws Exception {
        // PROV-GD 协议 5,000,000；台账里已有 5,000,000 → 目标完成 → 0 分，候选仍然留在候选清单里，C9 不是检查项
        ledger("PROV-GD", ZonedDateTime.parse("2026-11-15T10:00:00+08:00"), "5000000", "gd-done");
        var result = routing.simulate(json.convertValue(request("C9-INT-2", "2026-11-20T10:00:00+08:00"), RoutingService.Request.class));
        var gd = result.candidates().stream().filter(c -> c.providerCode.equals("PROV-GD")).findFirst().orElseThrow();
        assertThat(gd.c9Status).isEqualTo("SCORED");
        assertThat(gd.c9Score).isZero();
        assertThat(gd.c9ScoreGroup).isEqualTo("C9-TARGET-DONE");
        assertThat(gd.scores.get("C9")).isEqualByComparingTo("0");
        assertThat(result.candidates()).allSatisfy(c -> assertThat(c.checks).extracting(RoutingService.Check::code).doesNotContain("C9"));
    }

    @Test
    void resolverErrorInRoutingGivesNoScoreInsteadOfDefault() throws Exception {
        // 两个目标却未选择评分指标的合作方（PROV-T1）：路由里 C9 记 ERROR、不写分数；综合评分因缺少 C9 得分报错，而不是按 0 / 100 处理
        long revision = routing.config().revision();
        var agreements = new ArrayList<>(routing.config().config().agreements());
        agreements.add(new Agreement("PROV-T1", "COUNT", new BigDecimal("10")));
        routing.saveConfig(new RoutingService.ConfigView(revision, routing.config().config().withAgreements(agreements)));
        var result = scoring.evaluate(routing.config().config(), "PROV-T1", ZonedDateTime.parse("2026-11-20T10:00:00+08:00"));
        assertThat(result.status()).isEqualTo("ERROR");
        assertThat(result.score()).isNull();
        // 路由里的该候选：C9 记 ERROR，评分表里没有 C9（综合评分遇到它进入排序时报「缺少 C9 商业履约得分」，不按 0 分）
        var result2 = routing.simulate(json.convertValue(request("C9-INT-4", "2026-11-20T10:00:00+08:00"), RoutingService.Request.class));
        var c = result2.candidates().stream().filter(x -> x.providerCode.equals("PROV-T1")).findFirst().orElseThrow();
        assertThat(c.c9Status).isEqualTo("ERROR");
        assertThat(c.c9Score).isNull();
        assertThat(c.scores).doesNotContainKey("C9");
    }

    @Test
    void c5AndC8BehaviourIsUnchanged() throws Exception {
        var c5 = rules.view("C5").published();
        var c8 = rules.view("C8").published();
        assertThat(c5.rule().matchMode()).isEqualTo("FIRST_MATCH");
        if (c8 != null) assertThat(c8.rule().matchMode()).isEqualTo("SUM_MATCH");
        var result = routing.simulate(json.convertValue(request("C9-INT-3", "2026-11-20T10:00:00+08:00"), RoutingService.Request.class));
        assertThat(result.candidates()).allSatisfy(c -> {
            assertThat(c.c8Status).isNotNull();
            if (c.c5Status != null) assertThat(c.c5ScoreGroup).isNotNull();   // C5 仍按首个命中给出命中组
        });
        // 用改造前的旧口径算出来的分数与规则分数一致（台账为空 = 手动 MTD 0）：C5 / C8 的分数字段不受 C9 改造影响
        var legacy = C9Calculator.score(routing.config().config().agreements().stream().filter(a -> a.provider().equals("PROV-T1")).toList(), BigDecimal.ZERO, 0L, jul(16));
        assertThat(result.candidates().stream().filter(c -> c.providerCode.equals("PROV-T1")).findFirst().orElseThrow().c9Score).isEqualTo(legacy);
    }

    @Test
    void routingLedgerDrivesMtdForLaterDecisions() throws Exception {
        // 之前已路由到 PROV-T1 的决策进入台账；之后的决策按它统计 MTD（金额来自决策结果的 amountUsd）
        var at1 = ZonedDateTime.parse("2026-11-20T10:00:00+08:00");
        var at2 = ZonedDateTime.parse("2026-11-20T11:00:00+08:00");
        var first = routing.simulate(json.convertValue(request("C9-LEDGER-1", "2026-11-20T10:00:00+08:00"), RoutingService.Request.class));
        assertThat(first.result()).isEqualTo("ROUTE");
        // 请求给了 at：台账记录的 decisionTime 与之一致
        assertThat(((com.fasterxml.jackson.databind.JsonNode) routing.decision(first.decisionId())).path("decisionTime").asText()).startsWith("2026-11-20T10:00");
        String routed = first.route().providerCode;
        var before = mtd.snapshot(at2).monthToDate(routed, "2026-11", at2);
        var second = routing.simulate(json.convertValue(request("C9-LEDGER-2", "2026-11-20T11:00:00+08:00"), RoutingService.Request.class));
        var after = mtd.snapshot(at2).monthToDate(routed, "2026-11", at2);
        assertThat(after.transactionCount()).isEqualTo(before.transactionCount() + 1);
        assertThat(after.amountUsd()).isEqualByComparingTo(before.amountUsd().add(new BigDecimal("10000")));
        assertThat(after.source()).isEqualTo("路由决策台账（" + after.transactionCount() + " 笔）");
        var c = second.candidates().stream().filter(x -> x.providerCode.equals(routed)).findFirst().orElseThrow();
        assertThat(c.c9Status).isEqualTo("SCORED");
    }

    @Test
    void fxVenueIsNotReintroduced() throws Exception {
        var noFx = routing.simulate(json.convertValue(request("C9-FX-0", "2026-11-20T10:00:00+08:00"), RoutingService.Request.class));
        assertThat(noFx.candidates()).allSatisfy(c -> assertThat(c.fxVenue).isEqualTo("NONE"));
        ObjectNode fxReq = request("C9-FX-1", "2026-11-20T10:00:00+08:00");
        fxReq.put("debitCurrency", "HKD").put("paymentCurrency", "USD");
        var fx = routing.simulate(json.convertValue(fxReq, RoutingService.Request.class));
        assertThat(fx.candidates()).allSatisfy(c -> assertThat(c.fxVenue).isIn("TREASURY", "PROVIDER"));
        assertThat(fx.candidates()).allSatisfy(c -> assertThat(c.c9Status).isEqualTo("SCORED"));
    }

    @Test
    void simulationNeverWritesData() {
        var cfg = cfg(List.of(new Agreement("PROV-T1", "AMOUNT", new BigDecimal("310000"))));
        var base = cfg(List.of(new Agreement(A, "AMOUNT", new BigDecimal("310000"))));
        long revision = routing.config().revision(), docsBefore = docs.count(), versionsBefore = rules.history(RULE).size();
        var agreementsBefore = routing.config().config().agreements();
        var sim = scoring.simulate(new C9ScoreService.Input(A, jul(01), "AMOUNT", new BigDecimal("310000"), new BigDecimal("8000")), base);
        assertThat(sim.overridden()).isTrue();
        assertThat(sim.score().score()).isEqualTo(100);
        assertThat(sim.progress().mtdSource()).startsWith("试算覆盖");
        ObjectNode r = rule();
        group(r, "C9-GROUP-1", "有目标 100", 1, 100, field("c9HasMonthlyTarget", "EQ", true));
        var sim2 = scoring.simulateDraft(new C9ScoreService.Input(A, jul(01), null, null, null), r, base);
        assertThat(sim2.score().status()).isEqualTo("SCORED");
        assertThat(sim2.score().score()).isEqualTo(100);
        assertThat(scoring.replay(new C9ScoreService.Input(A, jul(01), "COUNT", new BigDecimal("10"), BigDecimal.TEN), 1, base).score().status()).isEqualTo("SCORED");
        assertThat(routing.config().revision()).isEqualTo(revision);
        assertThat(docs.count()).isEqualTo(docsBefore);
        assertThat(rules.history(RULE).size()).isEqualTo(versionsBefore);
        assertThat(routing.config().config().agreements()).isEqualTo(agreementsBefore);
        assertThat(cfg.agreements()).hasSize(1);
    }
}
