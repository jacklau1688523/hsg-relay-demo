package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.service.ScoreRuleEngine;
import com.hsg.relay.service.ScoreRuleService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * C8 偏好评分（SCORE / SUM_MATCH）：全部启用的评分组都判断，适用当前合作方且条件命中的奖励分累加、封顶 100，未命中得 0 分且不剔除候选。
 * 覆盖：基础累计、合作方绑定、条件匹配（含金额含边界）、旧偏好迁移与一致性、版本隔离、模拟试算、与综合评分集成、C5 FIRST_MATCH 不变。
 */
@SpringBootTest
@Transactional
class C8ScoreRuleTest {
    private static final String RULE = "C8";
    private static final LocalDateTime T = LocalDateTime.parse("2026-11-20T10:00:00");
    private static final java.time.ZonedDateTime TZ = T.atZone(C8ScoreService.HKT);
    private static final LocalDateTime T_2050 = LocalDateTime.parse("2050-01-07T10:00:00");
    private static final BigDecimal USD_1_5M = new BigDecimal("1500000");

    @Autowired C8ScoreService scoring;
    @Autowired ScoreRuleService rules;
    @Autowired ScoreRuleEngine engine;
    @Autowired RoutingService routing;
    @Autowired ObjectMapper json;
    @Autowired FieldDefinitionRepository fields;

    // ---------- 规则构造 ----------

    private ObjectNode rule() {
        var tree = json.createObjectNode();
        tree.put("ruleCode", RULE).put("ruleType", "SCORE").put("matchMode", "SUM_MATCH").put("enabled", true);
        tree.putObject("scoreRange").put("min", 0).put("max", 100);
        tree.putArray("groups");
        return tree;
    }

    /** 一个评分组；condition 为 null 表示无条件；scope = ALL / SELECTED。 */
    private ObjectNode group(ObjectNode rule, String code, String name, int priority, int bonus, ObjectNode condition, String... providers) {
        ObjectNode g = ((ArrayNode) rule.get("groups")).addObject();
        g.put("groupCode", code).put("name", name).put("priority", priority).put("enabled", true);
        if (condition != null) g.set("condition", condition);
        g.putObject("result").put("type", "SCORE").put("score", bonus);
        if (providers.length == 1 && "ALL".equals(providers[0])) g.put("providerScope", "ALL").putArray("providerCodes");
        else {
            g.put("providerScope", "SELECTED");
            var list = g.putArray("providerCodes");
            for (String p : providers) list.add(p);
        }
        return g;
    }

    private ObjectNode field(String fieldCode, String operator, Object value) {
        ObjectNode n = json.createObjectNode();
        n.put("type", "FIELD").put("field", fieldCode).put("operator", operator);
        if (value instanceof BigDecimal d) n.put("value", d);
        else n.put("value", String.valueOf(value));
        return n;
    }

    private ObjectNode and(ObjectNode... children) {
        ObjectNode g = json.createObjectNode();
        g.put("type", "GROUP").put("logic", "AND");
        var list = g.putArray("children");
        for (ObjectNode c : children) list.add(c);
        return g;
    }

    /** 验收用例：C8-001..004。 */
    private ObjectNode acceptance() {
        ObjectNode rule = rule();
        group(rule, "C8-001", "USD 且金额 >= 1000000", 1, 100, and(field("paymentCurrency", "EQ", "USD"), field("amountUsd", "GTE", new BigDecimal("1000000"))), "PROV-T1");
        group(rule, "C8-002", "受益地区 CN-GD", 2, 70, field("beneficiaryRegion", "EQ", "CN-GD"), "PROV-GD");
        group(rule, "C8-003", "币种 USD", 3, 40, field("paymentCurrency", "EQ", "USD"), "PROV-GD", "PROV-HO");
        group(rule, "C8-004", "受益行国家 KG", 4, 100, field("beneficiaryBankCountry", "EQ", "KG"), "PROV-HO");
        return rule;
    }

    /** 不经过发布、直接指定版本号来执行（用于验证 SUM_MATCH 行为本身）。 */
    private ScoreRuleService.PublishedView manual(ObjectNode rule) {
        return new ScoreRuleService.PublishedView(99, rules.draftRule(rule, RULE, C8ScoreService.INPUT_FIELDS), T, T, "tester", null);
    }

    private ScoreRuleService.PublishedView publish(ObjectNode rule, Boolean acknowledge) {
        rules.saveDraft(RULE, rule, null, "tester", C8ScoreService.INPUT_FIELDS);
        return rules.publish(RULE, new ScoreRuleService.PublishRequest(null, "tester", "test", null, acknowledge),
                C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes());
    }

    private ScoreResult run(ObjectNode rule, String provider, String currency, String country, String region, String amount, String type, String segment) {
        return scoring.evaluate(provider, currency, country, region, new BigDecimal(amount), type, segment, T, manual(rule));
    }

    private ScoreResult run(ObjectNode rule, String provider, String country, String region, String amount) {
        return run(rule, provider, "USD", country, region, amount, "TRADE", "STANDARD");
    }

    private static ScoreResult.GroupOutcome outcome(ScoreResult r, String code) {
        return r.groups().stream().filter(g -> g.groupCode().equals(code)).findFirst().orElseThrow();
    }

    /** 再次执行迁移（已发布过的规则不应再迁移）。 */
    private void migrateAgain() {
        com.hsg.relay.config.C8ScoreMetadataSeed.migrateLegacyPreferences(null, json, rules, routing);
    }

    // ---------- 基础评分 1–8 ----------

    @Test
    void acceptanceCaseT1GdHo() {
        ObjectNode rule = acceptance();
        ScoreResult t1 = run(rule, "PROV-T1", "CN", "CN-GD", "1500000");
        assertThat(t1.score()).isEqualTo(100);
        ScoreResult gd = run(rule, "PROV-GD", "CN", "CN-GD", "1500000");
        assertThat(gd.score()).isEqualTo(100);
        assertThat(gd.details()).containsEntry(ScoreRuleEngine.DETAILS_RAW_SUM, 110).containsEntry(ScoreRuleEngine.DETAILS_HIT_COUNT, 2).containsEntry(ScoreRuleEngine.DETAILS_CAPPED, true);
        assertThat(gd.groups().stream().filter(g -> Boolean.TRUE.equals(g.matched())).map(ScoreResult.GroupOutcome::groupCode)).containsExactly("C8-002", "C8-003");
        assertThat(gd.message()).contains("110").contains("封顶");
        assertThat(run(rule, "PROV-HO", "CN", "CN-GD", "1500000").score()).isEqualTo(40);
    }

    @Test
    void noRuleMatchedScoresZeroAndKeepsEveryGroup() {
        ObjectNode rule = acceptance();
        ScoreResult r = run(rule, "PROV-T1", "CN", null, "100");
        assertThat(r.status()).isEqualTo("SCORED");
        assertThat(r.score()).isZero();
        assertThat(r.matchedGroupCode()).isNull();
        assertThat(r.groups()).hasSize(4).allMatch(g -> !Boolean.TRUE.equals(g.matched()));
        assertThat(r.details()).containsEntry(ScoreRuleEngine.DETAILS_HIT_COUNT, 0);
        // 不适用的评分组是 NOT_APPLICABLE（matched = null），不是未命中
        assertThat(outcome(r, "C8-002").applicable()).isFalse();
        assertThat(outcome(r, "C8-002").matched()).isNull();
        assertThat(outcome(r, "C8-001").applicable()).isTrue();
        assertThat(outcome(r, "C8-001").matched()).isFalse();
    }

    @Test
    void oneTwoThreeRulesAccumulate() {
        ObjectNode rule = rule();
        group(rule, "A", "A", 1, 10, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        group(rule, "B", "B", 2, 20, field("beneficiaryBankCountry", "EQ", "CN"), "PROV-T1");
        group(rule, "C", "C", 3, 30, field("transactionType", "EQ", "TRADE"), "PROV-T1");
        group(rule, "D", "D", 4, 40, field("beneficiaryBankCountry", "EQ", "KG"), "PROV-T1");
        assertThat(run(rule, "PROV-T1", "CN", null, "1").score()).isEqualTo(60);
        // 四条全部命中累加（不封顶）
        assertThat(run(rule, "PROV-T1", "KG", null, "1").score()).isEqualTo(80);   // 10+30+40
    }

    @Test
    void sumAboveHundredIsCappedButAllHitsKept() {
        ObjectNode rule = rule();
        group(rule, "A", "A", 1, 70, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        group(rule, "B", "B", 2, 40, field("beneficiaryBankCountry", "EQ", "CN"), "PROV-T1");
        ScoreResult r = run(rule, "PROV-T1", "CN", null, "1");
        assertThat(r.score()).isEqualTo(100);
        assertThat(r.details()).containsEntry(ScoreRuleEngine.DETAILS_RAW_SUM, 110);
        assertThat(r.groups().stream().filter(g -> Boolean.TRUE.equals(g.matched()))).hasSize(2);
    }

    @Test
    void orderDoesNotMatter() {
        ObjectNode a = rule(), b = rule();
        group(a, "A", "A", 1, 70, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        group(a, "B", "B", 2, 30, field("beneficiaryBankCountry", "EQ", "CN"), "PROV-T1");
        group(b, "B", "B", 1, 30, field("beneficiaryBankCountry", "EQ", "CN"), "PROV-T1");
        group(b, "A", "A", 2, 70, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        assertThat(run(a, "PROV-T1", "CN", null, "1").score()).isEqualTo(run(b, "PROV-T1", "CN", null, "1").score()).isEqualTo(100);
        // 两个评分组条件相同也分别累计（不是错误）
        ObjectNode c = rule();
        group(c, "A", "A", 1, 30, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        group(c, "A2", "A2", 2, 30, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        assertThat(run(c, "PROV-T1", "CN", null, "1").score()).isEqualTo(60);
    }

    @Test
    void disabledGroupDoesNotCount() {
        ObjectNode rule = acceptance();
        ((ObjectNode) rule.get("groups").get(2)).put("enabled", false);
        ScoreResult r = run(rule, "PROV-GD", "CN", "CN-GD", "1500000");
        assertThat(r.score()).isEqualTo(70);
        assertThat(r.groups()).extracting(ScoreResult.GroupOutcome::groupCode).containsExactly("C8-001", "C8-002", "C8-004");
    }

    @Test
    void differentProvidersScoredSeparately() {
        ObjectNode rule = acceptance();
        assertThat(run(rule, "PROV-GD", "KG", null, "100").score()).isEqualTo(40);      // 只命中 C8-003（USD）
        assertThat(run(rule, "PROV-HO", "KG", null, "100").score()).isEqualTo(100);
        assertThat(run(rule, "PROV-W", "KG", null, "100").score()).isZero();
    }

    // ---------- 合作方绑定 9–13 ----------

    @Test
    void providerBinding() {
        ObjectNode rule = rule();
        group(rule, "ONE", "ONE", 1, 25, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        group(rule, "MANY", "MANY", 2, 35, field("paymentCurrency", "EQ", "USD"), "PROV-GD", "PROV-HO");
        assertThat(run(rule, "PROV-T1", "CN", null, "1").score()).isEqualTo(25);
        assertThat(run(rule, "PROV-GD", "CN", null, "1").score()).isEqualTo(35);
        assertThat(run(rule, "PROV-HO", "CN", null, "1").score()).isEqualTo(35);
        assertThat(run(rule, "PROV-W", "CN", null, "1").score()).isZero();
        assertThat(outcome(run(rule, "PROV-W", "CN", null, "1"), "ONE").note()).startsWith(ScoreRuleEngine.NOT_APPLICABLE);
    }

    @Test
    void selectedWithoutProviderIsRejectedDraftAndPublish() {
        ObjectNode rule = rule();
        group(rule, "EMPTY", "EMPTY", 1, 10, field("paymentCurrency", "EQ", "USD"));
        assertThatThrownBy(() -> rules.saveDraft(RULE, rule, null, "tester", C8ScoreService.INPUT_FIELDS)).hasMessageContaining("至少要选择一个合作方");
        ObjectNode missing = rule();
        ObjectNode g = group(missing, "NOSCOPE", "NOSCOPE", 1, 10, field("paymentCurrency", "EQ", "USD"));
        g.remove("providerScope");
        g.remove("providerCodes");
        assertThatThrownBy(() -> rules.parse(missing, RULE)).hasMessageContaining("必须明确选择");
        ObjectNode unknown = rule();
        group(unknown, "U", "U", 1, 10, field("paymentCurrency", "EQ", "USD"), "PROV-XX");
        var check = rules.check(unknown, RULE, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes());
        assertThat(check.errors()).anyMatch(e -> e.contains("不存在的合作方编码"));
    }

    @Test
    void copyKeepsProviderScope() {
        ObjectNode rule = rule();
        ObjectNode g = group(rule, "A", "A", 1, 10, field("paymentCurrency", "EQ", "USD"), "PROV-GD", "PROV-HO");
        ObjectNode copy = g.deepCopy();
        copy.put("groupCode", "A-COPY").put("priority", 2);
        ((ArrayNode) rule.get("groups")).add(copy);
        ScoreRule parsed = rules.draftRule(rule, RULE, C8ScoreService.INPUT_FIELDS);
        ScoreRule.Group copied = parsed.groups().stream().filter(x -> x.groupCode().equals("A-COPY")).findFirst().orElseThrow();
        assertThat(copied.providerScope()).isEqualTo("SELECTED");
        assertThat(copied.providerCodes()).containsExactly("PROV-GD", "PROV-HO");
        assertThat(run(rule, "PROV-HO", "CN", null, "1").score()).isEqualTo(20);
    }

    // ---------- 条件匹配 14–24 ----------

    @Test
    void conditionMatching() {
        ObjectNode rule = rule();
        group(rule, "CUR", "CUR", 1, 10, field("paymentCurrency", "EQ", "EUR"), "PROV-T1");
        group(rule, "CTY", "CTY", 2, 20, field("beneficiaryBankCountry", "EQ", "CN"), "PROV-T1");
        group(rule, "REG", "REG", 3, 30, field("beneficiaryRegion", "EQ", "CN-GD"), "PROV-T1");
        group(rule, "TYP", "TYP", 4, 40, field("transactionType", "EQ", "PAYROLL"), "PROV-T1");
        group(rule, "SEG", "SEG", 5, 50, field("clientSegment", "EQ", "SME"), "PROV-T1");
        // 全部满足：10+20+30+40+50 = 150 → 100
        assertThat(run(rule, "PROV-T1", "EUR", "CN", "CN-GD", "1", "PAYROLL", "SME").score()).isEqualTo(100);
        assertThat(run(rule, "PROV-T1", "USD", "CN", "CN-GD", "1", "PAYROLL", "SME").score()).isEqualTo(100);  // 20+30+40+50 = 140 → 封顶
        assertThat(run(rule, "PROV-T1", "EUR", "US", "CN-GD", "1", "PAYROLL", "SME").score()).isEqualTo(100);  // 国家不匹配：10+30+40+50 = 130 → 封顶
        assertThat(run(rule, "PROV-T1", "EUR", "CN", null, "1", "PAYROLL", "SME").score()).isEqualTo(100);  // 地区不匹配：10+20+40+50 = 120 → 封顶
        assertThat(run(rule, "PROV-T1", "EUR", "CN", "CN-GD", "1", "TRADE", "SME").score()).isEqualTo(100);
        assertThat(run(rule, "PROV-T1", "EUR", "CN", "CN-GD", "1", "PAYROLL", "FI").score()).isEqualTo(100);  // 分层不匹配：10+20+30+40 = 100
        assertThat(run(rule, "PROV-T1", "EUR", "CN", "CN-GD", "1", "TRADE", "FI").score()).isEqualTo(60);   // 未封顶：10+20+30
    }

    @Test
    void amountBoundsAreInclusive() {
        ObjectNode rule = rule();
        group(rule, "MIN", "MIN", 1, 10, field("amountUsd", "GTE", new BigDecimal("1000")), "PROV-T1");
        group(rule, "MAX", "MAX", 2, 20, field("amountUsd", "LTE", new BigDecimal("1000")), "PROV-T1");
        assertThat(run(rule, "PROV-T1", "CN", null, "1000").score()).isEqualTo(30);
        assertThat(run(rule, "PROV-T1", "CN", null, "999.99").score()).isEqualTo(20);
        assertThat(run(rule, "PROV-T1", "CN", null, "1000.00").score()).isEqualTo(30);
        assertThat(run(rule, "PROV-T1", "CN", null, "1000.01").score()).isEqualTo(10);
        // 小数金额按 BigDecimal 比较，不受浮点误差影响
        assertThat(run(rule, "PROV-T1", "CN", null, "999.999999999").score()).isEqualTo(20);
    }

    @Test
    void allConfiguredConditionsMustMatch() {
        ObjectNode rule = rule();
        group(rule, "A", "A", 1, 100, and(field("paymentCurrency", "EQ", "USD"), field("amountUsd", "GTE", new BigDecimal("1000000"))), "PROV-T1");
        assertThat(run(rule, "PROV-T1", "CN", null, "1500000").score()).isEqualTo(100);
        assertThat(run(rule, "PROV-T1", "CN", null, "999999").score()).isZero();
        assertThat(run(rule, "PROV-T1", "EUR", "CN", null, "1500000", "TRADE", "STANDARD").score()).isZero();
    }

    @Test
    void requestedFlowCategoryIsAConditionInput() {
        // 评分组条件引用 flowCategory：取值是路由请求上送的流转类别（与 C1 同一口径），不是客户档案里的类别
        ObjectNode rule = rule();
        group(rule, "FLW", "FLW", 1, 30, field("flowCategory", "EQ", "PSP"), "PROV-T1");
        var view = manual(rule);
        BigDecimal usd = new BigDecimal("1000");
        assertThat(scoring.evaluate("PROV-T1", "USD", "CN", null, usd, "TRADE", "STANDARD", "PSP", T, view).score()).isEqualTo(30);
        assertThat(scoring.evaluate("PROV-T1", "USD", "CN", null, usd, "TRADE", "STANDARD", "STANDARD", T, view).score()).isZero();
        // 没有上送：条件不成立，不得 0 分以外的结果；旧签名（不带流转类别）等同于没有上送
        var none = scoring.evaluate("PROV-T1", "USD", "CN", null, usd, "TRADE", "STANDARD", null, T, view);
        assertThat(none.score()).isZero();
        assertThat(outcome(none, "FLW").matched()).isFalse();
        assertThat(scoring.evaluate("PROV-T1", "USD", "CN", null, usd, "TRADE", "STANDARD", T, view).score()).isZero();

        // 页面试算输入：流转类别可选；上送了就去掉首尾空白，非法取值拒绝
        var psp = C8ScoreService.validate(new C8ScoreService.Input("PROV-T1", "USD", "CN", null, usd, "TRADE", "STANDARD", " PSP ", TZ));
        assertThat(psp.flowCategory()).isEqualTo("PSP");
        assertThat(C8ScoreService.validate(new C8ScoreService.Input("PROV-T1", "USD", "CN", null, usd, "TRADE", "STANDARD", TZ)).flowCategory()).isNull();
        assertThatThrownBy(() -> C8ScoreService.validate(new C8ScoreService.Input("PROV-T1", "USD", "CN", null, usd, "TRADE", "STANDARD", "CRYPTO", TZ)))
                .hasMessageContaining("流转类别无效");
        // 草稿试算同样按上送的流转类别判断
        assertThat(scoring.simulateDraft(psp, rule).score().score()).isEqualTo(30);
        assertThat(scoring.simulateDraft(new C8ScoreService.Input("PROV-T1", "USD", "CN", null, usd, "TRADE", "STANDARD", "STANDARD", TZ), rule).score().score()).isZero();
    }

    @Test
    void emptyFieldMeansNoRestrictionAndWildcardIsAll() {
        // 未配置国家 / 地区的交易：条件比较不成立（不是通配）
        ObjectNode rule = rule();
        group(rule, "REG", "REG", 1, 30, field("beneficiaryRegion", "EQ", "CN-GD"), "PROV-T1");
        assertThat(run(rule, "PROV-T1", "CN", "", "1").score()).isZero();
        assertThat(run(rule, "PROV-T1", "CN", null, "1").score()).isZero();
        // 条件为空 = 不限制（无条件奖励），发布前检查提示
        ObjectNode unconditional = rule();
        group(unconditional, "ALL", "ALL", 1, 30, null, "PROV-T1");
        assertThat(run(unconditional, "PROV-T1", "CN", null, "1").score()).isEqualTo(30);
        var check = rules.check(unconditional, RULE, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes());
        assertThat(check.ok()).isTrue();
        assertThat(check.warnings()).anyMatch(w -> w.contains("无条件奖励"));
    }

    @Test
    void invalidMetadataIsNotAWildcard() {
        // 字段不存在 / 不允许用于 C8 / 已停用的函数：编译直接报错，不会当成「不限制」
        ObjectNode bad = rule();
        group(bad, "X", "X", 1, 30, field("noSuchField", "EQ", "1"), "PROV-T1");
        assertThatThrownBy(() -> rules.draftRule(bad, RULE, C8ScoreService.INPUT_FIELDS)).isInstanceOf(IllegalArgumentException.class);
        ObjectNode notAllowed = rule();
        group(notAllowed, "X", "X", 1, 30, field("delayBusinessDays", "EQ", "1"), "PROV-T1");   // C5 的输入字段，不允许用于 C8
        assertThatThrownBy(() -> rules.draftRule(notAllowed, RULE, C8ScoreService.INPUT_FIELDS)).hasMessageContaining("不适用于当前规则");   // 条件编译先于引擎的输入字段检查拦截
        ObjectNode deletedFn = rule();
        ObjectNode fn = json.createObjectNode();
        fn.put("type", "FUNCTION").put("functionCode", "no-such-function").put("operator", "EQ").put("value", "true");
        group(deletedFn, "X", "X", 1, 30, fn, "PROV-T1");
        assertThatThrownBy(() -> rules.draftRule(deletedFn, RULE, C8ScoreService.INPUT_FIELDS)).isInstanceOf(IllegalArgumentException.class);
        // 美元等价金额缺失：明确报错，不把原币当 USD，也不当成通配
        ScoreResult r = scoring.evaluate("PROV-T1", "USD", "CN", null, null, "TRADE", "STANDARD", T, manual(rule()));
        assertThat(r.status()).isEqualTo("ERROR");
        assertThat(r.score()).isNull();
        assertThat(r.message()).contains("美元等价金额");
    }

    // ---------- 迁移与集成 25–34 ----------

    @Test
    void legacyPreferencesMigratedIdempotentlyAndConsistently() {
        var view = rules.view(RULE);
        assertThat(view.matchMode()).isEqualTo("SUM_MATCH");
        assertThat(view.published().version()).isEqualTo(1);
        List<RoutingConfig.Preference> legacy = routing.config().config().preferences();
        assertThat(view.published().rule().groups()).hasSize(legacy.size());
        // 迁移不改动旧数据
        assertThat(legacy).extracting(RoutingConfig.Preference::provider).contains("PROV-T1", "PROV-HO", "PROV-GD");
        // 迁移前后评分一致（按旧口径逐个合作方、多笔交易核对）
        String[][] txns = {{"USD", "US", null, "1500000"}, {"USD", "US", null, "500"}, {"CNY", "CN", "CN-GD", "50000"}, {"KGS", "KG", null, "30000"}, {"EUR", "DE", null, "5000"}};
        for (String[] t : txns) {
            BigDecimal usd = new BigDecimal(t[3]);
            for (String p : List.of("PROV-T1", "PROV-GD", "PROV-HO", "PROV-W")) {
                int expected = C8Calculator.scoreFor(legacy, p, new C8Calculator.Txn(t[0], t[1], t[2], usd, "TRADE", "STANDARD"));
                ScoreResult actual = scoring.evaluate(p, t[0], t[1], t[2], usd, "TRADE", "STANDARD", T);
                assertThat(actual.score()).as("%s %s", p, String.join("/", t)).isEqualTo(expected);
            }
        }
        assertThat(view.published().rule().groups()).allMatch(g -> "SELECTED".equals(g.providerScope()) && g.condition() != null);
        assertThat(view.published().rule().groups().get(0).groupCode()).isEqualTo("C8-LEGACY-1");
        assertThat(view.published().note()).contains("系统迁移");
        // 幂等：再次执行迁移不产生新版本（已发布过的规则不再迁移）
        migrateAgain();
        assertThat(rules.view(RULE).published().version()).isEqualTo(1);
        assertThat(rules.history(RULE)).hasSize(1);
    }

    @Test
    void metadataFieldsExistAndAllowC8() {
        for (String code : C8ScoreService.INPUT_FIELDS) {
            FieldDefinition f = fields.findById(code).orElseThrow(() -> new AssertionError("缺少字段 " + code));
            assertThat(List.of(f.allowedRules.split(","))).as(code).contains("C8");
        }
        assertThat(fields.findById("amountUsd").orElseThrow().dataType).isEqualTo("DECIMAL");
        assertThat(fields.findById("providerCode").orElseThrow().executionScope).isEqualTo("CANDIDATE");
        assertThat(fields.findById("transactionType").orElseThrow().dataType).isEqualTo("ENUM");
        // 本笔美元等价金额：amountUsd（C8 等通用）与 transactionAmountUsd（C6 加法条件专用，CONTEXT、仅适用 C6）并存，后者不影响其它规则
        FieldDefinition txnAmount = fields.findById("transactionAmountUsd").orElseThrow();
        assertThat(txnAmount.dataType).isEqualTo("DECIMAL");
        assertThat(txnAmount.executionScope).isEqualTo("CONTEXT");
        assertThat(txnAmount.allowedRules).isEqualTo("C6");
        // 人工维护的字段不被覆盖
        assertThat(fields.findById("clientSegment").orElseThrow().fieldName).isEqualTo("客户分层");
    }

    @Test
    void historicalReplayUsesVersionEffectiveAtDecisionTime() {
        // 决策时间早于新版本：用迁移来的 v1；之后：用新版本
        ObjectNode rule = rule();
        group(rule, "NEW", "NEW", 1, 55, field("paymentCurrency", "EQ", "USD"), "PROV-GD");
        publish(rule, true);
        ScoreResult before = scoring.evaluate("PROV-GD", "USD", "CN", "CN-GD", USD_1_5M, "TRADE", "STANDARD", T);
        ScoreResult after = scoring.evaluate("PROV-GD", "USD", "CN", "CN-GD", USD_1_5M, "TRADE", "STANDARD", T_2050);
        assertThat(before.ruleVersion()).isEqualTo(1);
        assertThat(before.score()).isEqualTo(100);
        assertThat(after.ruleVersion()).isEqualTo(2);
        assertThat(after.score()).isEqualTo(55);
        // 回放历史版本
        var replay = scoring.replay(C8ScoreService.validate(new C8ScoreService.Input("PROV-GD", "USD", "CN", "CN-GD", USD_1_5M, "TRADE", "STANDARD", TZ)), 1);
        assertThat(replay.replay()).isTrue();
        assertThat(replay.score().score()).isEqualTo(100);
        assertThat(replay.score().ruleVersion()).isEqualTo(1);
    }

    @Test
    void draftAndPublishedAreIsolated() {
        ObjectNode rule = rule();
        group(rule, "NEW", "NEW", 1, 55, field("paymentCurrency", "EQ", "USD"), "PROV-GD");
        rules.saveDraft(RULE, rule, null, "tester", C8ScoreService.INPUT_FIELDS);
        ScoreResult official = scoring.evaluate("PROV-GD", "USD", "CN", "CN-GD", USD_1_5M, "TRADE", "STANDARD", T_2050);
        assertThat(official.ruleVersion()).isEqualTo(1);
        assertThat(official.score()).isEqualTo(100);
        assertThat(rules.view(RULE).draftChanged()).isTrue();
        var sim = scoring.simulateDraft(C8ScoreService.validate(new C8ScoreService.Input("PROV-GD", "USD", "CN", "CN-GD", USD_1_5M, "TRADE", "STANDARD", T_2050.atZone(C8ScoreService.HKT))), rule);
        assertThat(sim.draft()).isTrue();
        assertThat(sim.score().score()).isEqualTo(55);
        assertThat(scoring.evaluate("PROV-GD", "USD", "CN", "CN-GD", USD_1_5M, "TRADE", "STANDARD", T_2050).score()).isEqualTo(100);
    }

    @Test
    void simulationShowsEveryHitAndTotals() {
        var sim = scoring.simulateDraft(C8ScoreService.validate(new C8ScoreService.Input("PROV-GD", "USD", "CN", "CN-GD", USD_1_5M, "TRADE", "STANDARD", TZ)), acceptance());
        assertThat(sim.score().groups()).hasSize(4);
        assertThat(sim.score().groups()).extracting(ScoreResult.GroupOutcome::groupCode).containsExactly("C8-001", "C8-002", "C8-003", "C8-004");
        assertThat(sim.score().details()).containsEntry(ScoreRuleEngine.DETAILS_HIT_COUNT, 2).containsEntry(ScoreRuleEngine.DETAILS_RAW_SUM, 110).containsEntry("cap", 100);
        assertThat(sim.score().score()).isEqualTo(100);
        assertThat(outcome(sim.score(), "C8-001").applicable()).isFalse();
        assertThat(outcome(sim.score(), "C8-004").applicable()).isFalse();
        assertThatThrownBy(() -> C8ScoreService.validate(new C8ScoreService.Input("PROV-GD", "USD", "CN", null, null, "TRADE", "STANDARD", TZ))).hasMessageContaining("交易金额");
        assertThatThrownBy(() -> C8ScoreService.validate(new C8ScoreService.Input("PROV-GD", "USD", "CN", "KG-GB", USD_1_5M, "TRADE", "STANDARD", TZ))).hasMessageContaining("不属于");
        assertThatThrownBy(() -> C8ScoreService.validate(new C8ScoreService.Input("PROV-GD", "USD", "CN", null, USD_1_5M, "BAD", "STANDARD", TZ))).hasMessageContaining("交易类型");
    }

    @Test
    void publishChecks() {
        ObjectNode dup = acceptance();
        group(dup, "DUP", "DUP", 5, 40, field("paymentCurrency", "EQ", "USD"), "PROV-GD");
        var c1 = rules.check(dup, RULE, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes());
        assertThat(c1.ok()).isTrue();
        assertThat(c1.warnings()).anyMatch(w -> w.contains("C8-003") && w.contains("重叠"));
        ObjectNode bounds = rule();
        group(bounds, "B", "B", 1, 10, and(field("amountUsd", "GTE", new BigDecimal("1000")), field("amountUsd", "LTE", new BigDecimal("100"))), "PROV-T1");
        assertThat(rules.check(bounds, RULE, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes()).errors()).anyMatch(e -> e.contains("下限"));
        ObjectNode region = rule();
        group(region, "R", "R", 1, 10, and(field("beneficiaryBankCountry", "EQ", "KG"), field("beneficiaryRegion", "EQ", "CN-GD")), "PROV-T1");
        assertThat(rules.check(region, RULE, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes()).errors()).anyMatch(e -> e.contains("不属于受益行国家"));
        ObjectNode or = rule();
        ObjectNode o = json.createObjectNode();
        o.put("type", "GROUP").put("logic", "OR");
        var list = o.putArray("children");
        list.add(field("paymentCurrency", "EQ", "USD"));
        list.add(field("amountUsd", "GTE", new BigDecimal("1000000")));
        group(or, "O", "O", 1, 10, o, "PROV-T1");
        assertThat(rules.check(or, RULE, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes()).warnings()).anyMatch(w -> w.contains("OR"));
        ObjectNode bonus = rule();
        group(bonus, "N", "N", 1, 101, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        assertThatThrownBy(() -> rules.draftRule(bonus, RULE, C8ScoreService.INPUT_FIELDS)).hasMessageContaining("超出合法范围");
        ObjectNode emptyCode = rule();
        group(emptyCode, "", "N", 1, 10, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        assertThatThrownBy(() -> rules.draftRule(emptyCode, RULE, C8ScoreService.INPUT_FIELDS)).hasMessageContaining("评分组 ID");
        ObjectNode twice = rule();
        group(twice, "S", "S", 1, 10, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        group(twice, "S", "S", 2, 10, field("paymentCurrency", "EQ", "USD"), "PROV-T1");
        assertThatThrownBy(() -> rules.draftRule(twice, RULE, C8ScoreService.INPUT_FIELDS)).hasMessageContaining("重复");
        ObjectNode first = acceptance();
        first.put("matchMode", "FIRST_MATCH");
        assertThatThrownBy(() -> C8ScoreService.requireSumMatch(first)).hasMessageContaining("SUM_MATCH");
        assertThat(rules.view("C5").matchMode()).isEqualTo("FIRST_MATCH");
        var summary = rules.check(acceptance(), RULE, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes()).summary();
        assertThat(summary.get("groupHits")).isNotNull();
    }

    @Test
    void c8ScoreEntersTotalWeightAndZeroDoesNotFilterCandidate() throws Exception {
        var request = json.readValue("""
                {"paymentId":"C8-SCORE","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":1500000,
                 "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryRegion":null,"beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                 "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                 "requestedValueDate":"2026-11-20","at":"2026-11-20T10:00:00+08:00"}
                """, RoutingService.Request.class);
        var result = routing.simulate(request);
        var t1 = result.candidates().stream().filter(c -> c.providerCode.equals("PROV-T1")).findFirst().orElseThrow();
        assertThat(t1.c8Status).isEqualTo("SCORED");
        assertThat(t1.c8RuleVersion).isEqualTo(1);
        assertThat(t1.scores.get("C8").intValue()).isEqualTo(100);          // 旧规则：USD 且 ≥ 100 万 → PROV-T1 +100（迁移后口径不变）
        // 其他合作方没有任何 C8 评分组命中：0 分，仍在候选里参与排序（C8 不剔除候选）
        var others = result.candidates().stream().filter(c -> !c.providerCode.equals("PROV-T1")).toList();
        assertThat(others).isNotEmpty().allMatch(c -> "SCORED".equals(c.c8Status) && c.scores.get("C8").intValue() == 0);
    }

    @Test
    void c8ErrorIsNotSilentlyZero() {
        ObjectNode rule = rule();
        ObjectNode fn = json.createObjectNode();
        fn.put("type", "FUNCTION").put("functionCode", "calculateValueDate").put("operator", "EQ").put("value", "true");
        group(rule, "F", "F", 1, 10, fn, "PROV-T1");
        // 函数节点的必填参数没有绑定：编译失败，不会发布出去、也不会在执行时被当成未命中
        assertThatThrownBy(() -> rules.draftRule(rule, RULE, C8ScoreService.INPUT_FIELDS)).isInstanceOf(IllegalArgumentException.class);
        ScoreResult r = scoring.evaluate("PROV-T1", "USD", "CN", null, null, "TRADE", "STANDARD", T);
        assertThat(r.status()).isEqualTo("ERROR");
        assertThat(r.score()).isNull();
    }

    @Test
    void c5FirstMatchUnchanged() {
        var c5 = rules.view("C5");
        assertThat(c5.matchMode()).isEqualTo("FIRST_MATCH");
        var prepared = engine.compile(c5.published().rule(), 1, com.hsg.relay.routing.C5ScoreService.INPUT_FIELDS);
        ScoreResult zero = engine.evaluate(prepared, java.util.Map.of("delayBusinessDays", 2), null);
        assertThat(zero.score()).isZero();
        assertThat(zero.matchedGroupCode()).isEqualTo("C5-TWO-PLUS");
        ScoreResult notMatched = engine.evaluate(prepared, java.util.Map.of("delayBusinessDays", -1), null);
        assertThat(notMatched.status()).isEqualTo("NOT_MATCHED");
        assertThat(notMatched.score()).isNull();
        // FIRST_MATCH 不允许无条件评分组
        ObjectNode c5rule = json.createObjectNode();
        c5rule.put("ruleCode", "C5").put("ruleType", "SCORE").put("matchMode", "FIRST_MATCH");
        c5rule.putObject("scoreRange").put("min", 0).put("max", 100);
        var g = c5rule.putArray("groups").addObject();
        g.put("groupCode", "X").put("name", "X").put("priority", 1).put("providerScope", "ALL");
        g.putObject("result").put("type", "SCORE").put("score", 1);
        assertThatThrownBy(() -> rules.draftRule(c5rule, "C5", com.hsg.relay.routing.C5ScoreService.INPUT_FIELDS)).hasMessageContaining("条件不能为空");
    }
}
