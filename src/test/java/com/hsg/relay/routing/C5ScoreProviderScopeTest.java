package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsg.relay.repo.ScoreRuleVersionRepository;
import com.hsg.relay.service.ScoreRuleEngine;
import com.hsg.relay.service.ScoreRuleService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static com.hsg.relay.routing.RoutingConfig.Reach;

/**
 * C5 评分组的「适用合作方」：ALL / SELECTED(providerCodes)。执行时先按当前候选的 providerCode 判断评分组是否适用，
 * 不适用的评分组跳过（NOT_APPLICABLE，不是未命中），再按原有条件 AST 做 FIRST_MATCH。旧配置没有这两个字段，按 ALL 处理。
 */
@SpringBootTest
@Transactional
class C5ScoreProviderScopeTest {
    private static final String RULE = "C5";
    private static final LocalDateTime FRI = LocalDateTime.parse("2026-11-20T10:00:00");            // 周五，早于截单 17:00
    private static final LocalDateTime FRI_2050 = LocalDateTime.parse("2050-01-07T10:00:00");        // 新发布的版本默认「发布当时」生效，用远期的决策时间
    private static final LocalDate NOV_20 = LocalDate.parse("2026-11-20");
    private static final LocalDate JAN_7_2050 = LocalDate.of(2050, 1, 7);

    @Autowired C5ScoreService scoring;
    @Autowired ScoreRuleService rules;
    @Autowired C5Service c5;
    @Autowired RoutingService routing;
    @Autowired ObjectMapper json;
    @Autowired ScoreRuleVersionRepository versions;

    private static Reach reach(String provider, int offset) {
        return new Reach(provider, "USD", "ALL", "ALL", List.of(), List.of("SHA"), "Asia/Hong_Kong", LocalTime.of(17, 0), offset,
                BigDecimal.TEN, BigDecimal.TEN, List.of(), true);
    }

    /** 通用行偏移 1：请求 11-20、周五 10:00 → 候选 11-23 → 延迟 1 个工作日。 */
    /** 候选所属的覆盖行（calculateValueDate 要求覆盖行与候选是同一个合作方）。 */
    private static ReachMatch match(String provider) {
        return new ReachMatch(0, reach(provider, 1), 3, 7);
    }

    /** 用 rule 评分；2050 的决策时间配 2050 的请求日，2026 的决策时间配 2026-11-20（两种情况都是延迟 1 个工作日）。 */
    private C5ScoreService.Outcome evaluate(ScoreRuleService.PublishedView rule, String providerCode) {
        boolean far = rule.version() != 1;
        return scoring.evaluate(match(providerCode), providerCode, null, "USD", far ? JAN_7_2050 : NOV_20, far ? FRI_2050 : FRI, rule);
    }

    /** 三组：延迟 0 → 100，延迟 1 → 50，延迟 ≥2 → 0（与默认规则相同）。 */
    private ObjectNode threeGroups() {
        var tree = json.createObjectNode();
        tree.put("ruleCode", RULE).put("ruleType", "SCORE").put("matchMode", "FIRST_MATCH").put("enabled", true);
        tree.putObject("scoreRange").put("min", 0).put("max", 100);
        var groups = tree.putArray("groups");
        group(groups, "C5-ON-TIME", "按时到达", 1, "EQ", 0, 100, null);
        group(groups, "C5-NEXT-DAY", "次日到达", 2, "EQ", 1, 50, null);
        group(groups, "C5-DELAYED", "延迟", 3, "GTE", 2, 0, null);
        return tree;
    }

    /** scope 为 null：不写适用合作方字段（旧配置的形态）。 */
    private static ObjectNode group(ArrayNode groups, String code, String name, int priority, String operator, int value, int score, String... codes) {
        ObjectNode node = groups.addObject();
        node.put("groupCode", code).put("name", name).put("priority", priority).put("enabled", true);
        node.putObject("condition").put("type", "FIELD").put("field", "delayBusinessDays").put("operator", operator).put("value", value);
        node.putObject("result").put("type", "SCORE").put("score", score);
        if (codes != null) {
            node.put("providerScope", codes.length == 0 ? "ALL" : "SELECTED");
            var list = node.putArray("providerCodes");
            for (String c : codes) list.add(c);
        }
        return node;
    }

    private static ObjectNode groupOf(ObjectNode rule, String code) {
        for (JsonNode g : rule.get("groups")) if (g.get("groupCode").asText().equals(code)) return (ObjectNode) g;
        throw new AssertionError("no group " + code);
    }

    private ScoreRuleService.PublishedView manual(ObjectNode rule) {
        return new ScoreRuleService.PublishedView(99, rules.parse(rule, RULE), FRI, FRI, "tester", null);
    }

    private ScoreRuleService.PublishedView publish(ObjectNode rule, Boolean acknowledge, boolean checkProviders) {
        rules.saveDraft(RULE, rule, null, "tester", C5ScoreService.INPUT_FIELDS);
        var request = new ScoreRuleService.PublishRequest(null, "tester", "test", null, acknowledge);
        return checkProviders
                ? rules.publish(RULE, request, C5ScoreService.INPUT_FIELDS, C5ScoreService.PROBE_DOMAIN, scoring.providerCodes())
                : rules.publish(RULE, request, C5ScoreService.INPUT_FIELDS, C5ScoreService.PROBE_DOMAIN);
    }

    private ScoreRuleEngine.PublishCheck check(ObjectNode rule) {
        return scoring.check(rule);
    }

    // ---------- 1. 旧配置默认 ALL ----------

    @Test
    void legacyGroupsWithoutScopeApplyToEveryProvider() throws Exception {
        var groups = rules.version(RULE, 1).rule().groups();                       // 已发布的默认规则：JSON 里没有 providerScope / providerCodes
        assertThat(groups).allMatch(ScoreRule.Group::appliesToAll);
        assertThat(groups).allMatch(g -> g.providerCodes().isEmpty());
        // 新增评分组不写这两个字段：也是 ALL
        var rule = manual(threeGroups());
        assertThat(rule.rule().groups()).extracting(ScoreRule.Group::providerScope).containsOnly("ALL");
        for (String provider : List.of("PROV-T1", "PROV-HO", "PROV-UNKNOWN"))
            assertThat(evaluate(rule, provider).score().score()).as(provider).isEqualTo(50);
        // 已发布版本 v1 的原文没有被改写：仍然没有这两个字段
        // 改造前保存的 JSON（没有这两个字段）读取后也是 ALL
        var legacy = rules.parse(json.readValue(String.join("",
                "{\"ruleCode\":\"C5\",\"groups\":[{\"groupCode\":\"OLD\",\"name\":\"旧配置\",\"priority\":1,\"enabled\":true,",
                "\"condition\":{\"type\":\"FIELD\",\"field\":\"delayBusinessDays\",\"operator\":\"GTE\",\"value\":0},\"result\":{\"type\":\"SCORE\",\"score\":55}}]}"),
                com.fasterxml.jackson.databind.JsonNode.class), RULE);
        assertThat(legacy.groups()).extracting(ScoreRule.Group::providerScope).containsExactly("ALL");
        assertThat(legacy.groups().get(0).appliesTo("PROV-ANY")).isTrue();
    }

    // ---------- 2 / 4 / 5. 一个、多个、取消勾选、ALL ----------

    @Test
    void selectedGroupAppliesOnlyToItsProviders() {
        var tree = threeGroups();
        groupOf(tree, "C5-ON-TIME").put("providerScope", "SELECTED");
        groupOf(tree, "C5-ON-TIME").putArray("providerCodes").add("PROV-T1");
        groupOf(tree, "C5-NEXT-DAY").put("providerScope", "SELECTED");
        groupOf(tree, "C5-NEXT-DAY").putArray("providerCodes").add("PROV-T1").add("PROV-W");
        groupOf(tree, "C5-DELAYED").put("providerScope", "SELECTED");
        groupOf(tree, "C5-DELAYED").putArray("providerCodes").add("PROV-W");
        var rule = manual(tree);
        // 延迟 1：PROV-T1 和 PROV-W 都命中 NEXT-DAY
        assertThat(evaluate(rule, "PROV-T1").score().matchedGroupCode()).isEqualTo("C5-NEXT-DAY");
        assertThat(evaluate(rule, "PROV-W").score().matchedGroupCode()).isEqualTo("C5-NEXT-DAY");
        // PROV-HO 没有绑定任何评分组：三组都是 NOT_APPLICABLE，没有分数，也不会退回某个默认分数
        var ho = evaluate(rule, "PROV-HO").score();
        assertThat(ho.status()).isEqualTo("NOT_MATCHED");
        assertThat(ho.score()).isNull();
        assertThat(ho.groups()).extracting(ScoreResult.GroupOutcome::applicable).containsExactly(false, false, false);
        assertThat(ho.groups()).extracting(ScoreResult.GroupOutcome::matched).containsOnlyNulls();
        assertThat(ho.groups()).extracting(ScoreResult.GroupOutcome::note).allMatch(n -> n.startsWith("NOT_APPLICABLE"));
        assertThat(ho.message()).contains("不默认满分");
        // 取消勾选：NEXT-DAY 去掉 PROV-W → PROV-W 只剩 DELAYED（延迟 1 不命中）→ NOT_MATCHED
        ((ArrayNode) groupOf(tree, "C5-NEXT-DAY").get("providerCodes")).removeAll();
        groupOf(tree, "C5-NEXT-DAY").withArray("providerCodes").add("PROV-T1");
        var less = manual(tree);
        assertThat(evaluate(less, "PROV-T1").score().score()).isEqualTo(50);
        assertThat(evaluate(less, "PROV-W").score().status()).isEqualTo("NOT_MATCHED");
    }

    @Test
    void allGroupIgnoresProviderListAndAppliesToEveryone() {
        var tree = threeGroups();
        groupOf(tree, "C5-DELAYED").put("providerScope", "ALL").putArray("providerCodes").add("PROV-T1");     // ALL 时清单没有意义
        var rule = rules.draftRule(tree, RULE, C5ScoreService.INPUT_FIELDS);                                  // 草稿规范形式：ALL 不带清单
        assertThat(rule.groups().get(2).providerCodes()).isEmpty();
        for (String provider : List.of("PROV-T1", "PROV-HO"))
            assertThat(evaluate(manual(tree), provider).score().score()).as(provider).isEqualTo(50);
    }

    // ---------- 6. 发布校验 ----------

    @Test
    void selectedWithoutProvidersOrWithBadCodesIsRejected() {
        var empty = threeGroups();
        groupOf(empty, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes");
        assertThatThrownBy(() -> rules.draftRule(empty, RULE, C5ScoreService.INPUT_FIELDS)).hasMessageContaining("至少要选择一个合作方");
        assertThatThrownBy(() -> publish(empty, true, false)).hasMessageContaining("至少要选择一个合作方");

        var duplicate = threeGroups();
        groupOf(duplicate, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1").add("PROV-T1");
        assertThatThrownBy(() -> rules.draftRule(duplicate, RULE, C5ScoreService.INPUT_FIELDS)).hasMessageContaining("重复的合作方编码");

        var badScope = threeGroups();
        groupOf(badScope, "C5-ON-TIME").put("providerScope", "WHATEVER");
        assertThatThrownBy(() -> rules.draftRule(badScope, RULE, C5ScoreService.INPUT_FIELDS)).hasMessageContaining("ALL 或 SELECTED");

        // 不存在的合作方编码：保存草稿可以（草稿允许暂存），校验规则和发布不行
        var unknown = threeGroups();
        groupOf(unknown, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-NOPE");
        assertThat(check(unknown).errors()).anyMatch(e -> e.contains("PROV-NOPE") && e.contains("不存在的合作方编码"));
        assertThatThrownBy(() -> publish(unknown, true, true)).hasMessageContaining("PROV-NOPE");
        // 分数范围照旧检查
        var badScore = threeGroups();
        ((ObjectNode) groupOf(badScore, "C5-ON-TIME").get("result")).put("score", 101);
        assertThatThrownBy(() -> rules.draftRule(badScore, RULE, C5ScoreService.INPUT_FIELDS)).hasMessageContaining("超出合法范围");
    }

    @Test
    void publishCheckWarnsAboutShadowingAndUncoveredProviders() {
        // 7. 没有任何适用评分组的合作方：只提示，不自动补组
        var scoped = threeGroups();
        groupOf(scoped, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        groupOf(scoped, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        groupOf(scoped, "C5-DELAYED").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        var uncovered = check(scoped);
        assertThat(uncovered.errors()).noneMatch(e -> e.contains("合作方"));
        assertThat(uncovered.warnings()).anyMatch(w -> w.contains("PROV-HO") && w.contains("没有任何适用的评分组") && w.contains("不会自动创建评分组"));
        assertThat(uncovered.summary().get("providersWithoutGroup")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST).contains("PROV-GD", "PROV-HO", "PROV-W");
        // 加一个 ALL 组后每个合作方都有适用的评分组：不再提示
        groupOf(scoped, "C5-DELAYED").put("providerScope", "ALL").putArray("providerCodes");
        assertThat(check(scoped).warnings()).noneMatch(w -> w.contains("没有任何适用的评分组："));

        // 6. ALL 组排在指定合作方的组前面：可能先命中 → 提示
        var allFirst = threeGroups();
        groupOf(allFirst, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        groupOf(allFirst, "C5-DELAYED").put("priority", 0);                                                      // ALL 的 DELAYED 排到最前
        assertThat(check(allFirst).warnings()).anyMatch(w -> w.contains("适用全部合作方的评分组") && w.contains("C5-ON-TIME"));
        // 7. 只有部分合作方能命中的取值（PROV-T1 的延迟 0 / 1 有组，其它合作方没有）：提示而不是错误，也不自动补组
        var partialCoverage = threeGroups();
        groupOf(partialCoverage, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        groupOf(partialCoverage, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        var partialCheck = check(partialCoverage);
        assertThat(partialCheck.ok()).isTrue();
        assertThat(partialCheck.warnings()).anyMatch(w -> w.contains("部分合作方有取值没有任何适用的评分组命中") && w.contains("PROV-HO") && w.contains("不会自动创建评分组"));
        // 所有合作方都命不中的取值仍是错误（与改造前一致）
        var globalGap = threeGroups();
        ((ObjectNode) groupOf(globalGap, "C5-ON-TIME").get("condition")).put("value", 7);
        groupOf(globalGap, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        groupOf(globalGap, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        assertThat(check(globalGap).errors()).anyMatch(e -> e.startsWith("覆盖缺口"));

        // 8. 同一个合作方绑定多个条件不同的评分组：正常，不是冲突
        assertThat(uncovered.errors()).isEmpty();

        // 条件相同且适用范围被前面完全盖住：错误；部分盖住：提示
        var shadowed = threeGroups();
        groupOf(shadowed, "C5-ON-TIME").put("providerScope", "ALL").putArray("providerCodes");
        groupOf(shadowed, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        ((ObjectNode) groupOf(shadowed, "C5-NEXT-DAY").get("condition")).put("value", 0);
        assertThat(check(shadowed).errors()).anyMatch(e -> e.contains("C5-NEXT-DAY") && e.contains("永远不会命中"));
        var partial = threeGroups();
        ((ObjectNode) groupOf(partial, "C5-DELAYED").get("condition")).put("value", 1);                      // 延迟 ≥1 另有 ALL 的组兜住：没有全局缺口
        groupOf(partial, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        groupOf(partial, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1").add("PROV-W");
        ((ObjectNode) groupOf(partial, "C5-NEXT-DAY").get("condition")).put("value", 0);
        // 按合作方分别穷举：PROV-T1 的延迟 1 由 ON-TIME（优先级更高、条件相同）命中，NEXT-DAY 对 PROV-T1 不生效，但 PROV-W 仍由它覆盖 → 不是缺口
        assertThat(check(partial).errors()).isEmpty();
        assertThat(check(partial).warnings()).anyMatch(w -> w.contains("部分合作方") && w.contains("PROV-T1"));
        // 适用范围完全不同的两个组、条件相同：各管各的合作方，不算冲突
        var disjoint = threeGroups();
        ((ObjectNode) groupOf(disjoint, "C5-DELAYED").get("condition")).put("value", 1);
        groupOf(disjoint, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        groupOf(disjoint, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-W");
        ((ObjectNode) groupOf(disjoint, "C5-NEXT-DAY").get("condition")).put("value", 0);
        assertThat(check(disjoint).errors()).isEmpty();
    }

    // ---------- 7 / 9 / 10. 命中、同一合作方的不同延迟条件、FIRST_MATCH ----------

    @Test
    void boundProviderHitsItsOwnGroupAndFirstMatchOrderIsKept() {
        var tree = threeGroups();
        groupOf(tree, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-GD").add("PROV-W");
        groupOf(tree, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-GD").add("PROV-W");
        var rule = manual(tree);
        // PROV-GD 命中绑定自己的 NEXT-DAY；PROV-T1 没绑定前两组，前两组跳过，由 ALL 的 DELAYED 继续
        var gd = evaluate(rule, "PROV-GD").score();
        assertThat(gd.status()).isEqualTo("SCORED");
        assertThat(gd.matchedGroupCode()).isEqualTo("C5-NEXT-DAY");
        assertThat(gd.score()).isEqualTo(50);
        assertThat(gd.groups()).extracting(ScoreResult.GroupOutcome::applicable).containsExactly(true, true);
        // PROV-T1 没绑定前两组：两组跳过（条件不判断），只剩 ALL 的 DELAYED；延迟 1 不满足 → NOT_MATCHED，不会误用跳过的组
        var t1 = evaluate(rule, "PROV-T1").score();
        assertThat(t1.status()).isEqualTo("NOT_MATCHED");
        assertThat(t1.groups()).extracting(ScoreResult.GroupOutcome::groupCode).containsExactly("C5-ON-TIME", "C5-NEXT-DAY", "C5-DELAYED");
        assertThat(t1.groups()).extracting(ScoreResult.GroupOutcome::applicable).containsExactly(false, false, true);
        assertThat(t1.groups()).extracting(ScoreResult.GroupOutcome::matched).containsExactly(null, null, false);
        assertThat(t1.groups().get(0).providerCodes()).containsExactly("PROV-GD", "PROV-W");
        // FIRST_MATCH：顺序不变，命中后不再判断后面的组；ALL 的组排在最前时先于指定合作方的组命中
        assertThat(evaluate(rule, "PROV-GD").score().groups()).hasSize(2);
        var allFirst = threeGroups();
        ((ArrayNode) allFirst.get("groups")).add(allFirst.get("groups").get(0).deepCopy());
        var all = groupOf(allFirst, "C5-ON-TIME");
        all.put("groupCode", "C5-ALL-ZERO").put("priority", 0).put("providerScope", "ALL").putArray("providerCodes");
        ((ObjectNode) all.get("condition")).put("operator", "GTE");                                       // 任何延迟都命中
        ((ObjectNode) all.get("result")).put("score", 1);
        assertThat(evaluate(manual(allFirst), "PROV-GD").score().matchedGroupCode()).isEqualTo("C5-ALL-ZERO");
        // 0 分的组命中了也是 SCORED：C5 只打分，不剔除候选
        var zero = threeGroups();
        groupOf(zero, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        ((ObjectNode) groupOf(zero, "C5-NEXT-DAY").get("result")).put("score", 0);
        var zeroScore = evaluate(manual(zero), "PROV-T1").score();
        assertThat(zeroScore.status()).isEqualTo("SCORED");
        assertThat(zeroScore.score()).isZero();
    }

    // ---------- 11 / 12. 保存、重新加载、草稿与已发布隔离 ----------

    @Test
    void scopeIsSavedWithTheDraftAndPublishedVersion() {
        var tree = threeGroups();
        groupOf(tree, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-GD").add("PROV-W");
        var view = rules.saveDraft(RULE, tree, null, "tester", C5ScoreService.INPUT_FIELDS);
        var draft = view.draft().rule().groups();
        assertThat(draft).extracting(ScoreRule.Group::providerScope).containsExactly("SELECTED", "ALL", "ALL");
        assertThat(draft.get(0).providerCodes()).containsExactly("PROV-GD", "PROV-W");
        assertThat(view.draftChanged()).isTrue();
        // 12. 草稿不影响已发布版本：v1 仍对 PROV-HO 评分
        assertThat(rules.version(RULE, 1).rule().groups()).allMatch(ScoreRule.Group::appliesToAll);
        var v1 = evaluate(rules.version(RULE, 1), "PROV-HO").score();
        assertThat(v1.status()).isEqualTo("SCORED");
        assertThat(evaluate(rules.version(RULE, 1), "PROV-T1").score().score()).isEqualTo(50);
        // 发布：新版本带适用合作方；历史清单也带
        var published = publish(tree, true, true);
        assertThat(published.rule().groups().get(0).providerCodes()).containsExactly("PROV-GD", "PROV-W");
        assertThat(published.rule().groups().get(0).version()).isEqualTo(published.version());
        var summary = rules.history(RULE).stream().filter(h -> h.version() == published.version()).findFirst().orElseThrow();
        assertThat(summary.groups().get(0).providerScope()).isEqualTo("SELECTED");
        assertThat(summary.groups().get(0).providerCodes()).containsExactly("PROV-GD", "PROV-W");
        // 复制评分组 = 同样的适用合作方再建一组：保存、重新加载后仍在
        var copy = groupOf(tree, "C5-ON-TIME").deepCopy();
        copy.put("groupCode", "C5-ON-TIME-COPY").put("name", "按时到达（副本）").put("priority", 4).put("enabled", false);
        ((ArrayNode) tree.get("groups")).add(copy);
        var reloaded = rules.saveDraft(RULE, tree, null, "tester", C5ScoreService.INPUT_FIELDS).draft().rule().groups();
        assertThat(reloaded).hasSize(4);
        assertThat(reloaded.get(3).providerCodes()).containsExactly("PROV-GD", "PROV-W");
    }

    // ---------- 13. 历史版本回放 ----------

    @Test
    void replayUsesTheScopeOfTheVersionEffectiveAtDecisionTime() {
        var tree = threeGroups();
        groupOf(tree, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-GD");
        groupOf(tree, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-GD");
        var v2 = publish(tree, true, true);
        assertThat(v2.version()).isEqualTo(2);
        // 历史决策（2026）仍用 v1：PROV-HO 正常得到分数
        var replay = scoring.evaluate(match("PROV-HO"), "PROV-HO", null, "USD", NOV_20, FRI);
        assertThat(replay.score().ruleVersion()).isEqualTo(1);
        assertThat(replay.score().status()).isEqualTo("SCORED");
        assertThat(replay.score().score()).isIn(100, 50, 0);
        // v2 生效后的决策：PROV-HO 不在前两组的适用范围（跳过，不判断条件）；PROV-GD 不受影响
        var now = scoring.evaluate(match("PROV-HO"), "PROV-HO", null, "USD", JAN_7_2050, FRI_2050);
        assertThat(now.score().ruleVersion()).isEqualTo(2);
        assertThat(now.score().groups()).extracting(ScoreResult.GroupOutcome::applicable).containsExactly(false, false, true);
        assertThat(now.score().groups()).extracting(ScoreResult.GroupOutcome::matched).containsExactly(null, null, false);
        // PROV-GD 绑定了前两组：不受影响
        var gdNow = scoring.evaluate(match("PROV-GD"), "PROV-GD", null, "USD", JAN_7_2050, FRI_2050).score();
        assertThat(gdNow.status()).isEqualTo("SCORED");
        assertThat(gdNow.matchedGroupCode()).isIn("C5-ON-TIME", "C5-NEXT-DAY");
        assertThat(gdNow.groups()).extracting(ScoreResult.GroupOutcome::applicable).doesNotContain(false);
        // 用接口按版本号回放：v1 和 v2 各按自己的适用范围
        var input = new C5Service.Input("PROV-T1", "USD", "US", null, "CHASUS33", "SHA", NOV_20, ZonedDateTime.parse("2026-11-20T10:00:00+08:00"));
        assertThat(c5.simulate(input, 1).score()).isEqualTo(50);
        var byV2 = c5.simulate(input, 2);                                         // PROV-T1：前两组只适用 PROV-GD（跳过），只剩 ALL 的第三组
        assertThat(byV2.replay()).isTrue();
        assertThat(byV2.groupResults()).extracting(ScoreResult.GroupOutcome::applicable).containsExactly(false, false, true);
        assertThat(byV2.groupResults()).extracting(ScoreResult.GroupOutcome::matched).containsExactly(null, null, false);   // 延迟 1：只剩 DELAYED（≥2）未命中
        assertThat(byV2.scoreStatus()).isEqualTo("NOT_MATCHED");
        assertThat(byV2.score()).isNull();
    }

    // ---------- 14 / 15. 模拟试算里的 NOT_APPLICABLE；无命中 ----------

    @Test
    void simulationReportsNotApplicableGroupsAndNoMatchStaysNoMatch() {
        var tree = threeGroups();
        groupOf(tree, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-GD");
        groupOf(tree, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-GD");
        publish(tree, true, true);
        // 试算：PROV-T1 不在三组的适用范围 → 三组 NOT_APPLICABLE，没有任何命中的组 → NOT_MATCHED
        var input = new C5Service.Input("PROV-T1", "USD", "US", null, "CHASUS33", "SHA", JAN_7_2050, ZonedDateTime.parse("2050-01-07T10:00:00+08:00"));
        var sim = c5.simulate(input);
        assertThat(sim.status()).isEqualTo("NOT_MATCHED");
        assertThat(sim.score()).isNull();
        assertThat(sim.groupResults()).extracting(ScoreResult.GroupOutcome::groupCode).containsExactly("C5-ON-TIME", "C5-NEXT-DAY", "C5-DELAYED");
        assertThat(sim.groupResults()).extracting(ScoreResult.GroupOutcome::applicable).containsExactly(false, false, true);
        assertThat(sim.groupResults()).extracting(ScoreResult.GroupOutcome::matched).containsExactly(null, null, false);
        assertThat(sim.groupResults().get(0).providerCodes()).containsExactly("PROV-GD");
        assertThat(sim.scoreMessage()).contains("NOT_APPLICABLE");
        assertThat(sim.note()).contains("不默认满分");
        // PROV-GD：两组都适用，按延迟天数命中其中一组
        var gd = c5.simulate(new C5Service.Input("PROV-GD", "USD", "CN", "CN-GD", "ICBKCNBJXXX", "SHA", JAN_7_2050, ZonedDateTime.parse("2050-01-07T10:00:00+08:00")));
        assertThat(gd.status()).isEqualTo("SCORED");
        assertThat(gd.matchedScoreGroup()).isIn("C5-ON-TIME", "C5-NEXT-DAY");
        assertThat(gd.groupResults()).extracting(ScoreResult.GroupOutcome::applicable).doesNotContain(false);
        // 草稿试算同样带 applicable
        var draft = threeGroups();
        groupOf(draft, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-W");
        var byDraft = c5.simulateDraft(input, draft);
        assertThat(byDraft.groupResults().get(0).applicable()).isFalse();
        assertThat(byDraft.score()).isEqualTo(50);
    }

    // ---------- 16. 进入综合评分 ----------

    @Test
    void scopedScoreStillFeedsTheRoutingTotal() throws Exception {
        var tree = threeGroups();
        groupOf(tree, "C5-ON-TIME").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1");
        groupOf(tree, "C5-NEXT-DAY").put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-T1").add("PROV-W");
        publish(tree, true, true);
        var request = json.readValue("""
                {"paymentId":"C5-SCOPE","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                 "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryRegion":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                 "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                 "requestedValueDate":"2050-01-07","at":"2050-01-07T10:00:00+08:00"}
                """, RoutingService.Request.class);
        var candidate = routing.simulate(request).candidates().stream().filter(c -> c.providerCode.equals("PROV-T1")).findFirst().orElseThrow();
        assertThat(candidate.c5Status).isEqualTo("SCORED");
        assertThat(candidate.c5Score).isEqualTo(50);                                 // 通用行偏移 1 → 延迟 1 → NEXT-DAY
        assertThat(candidate.c5ScoreGroup).isEqualTo("C5-NEXT-DAY");
        assertThat(candidate.c5RuleVersion).isEqualTo(2);
        assertThat(candidate.scores.get("C5")).isEqualByComparingTo("50");
        assertThat(candidate.checks).noneMatch(x -> x.code().equals("C5"));                                  // C5 只打分，不是过滤器
        // 没有绑定 PROV-T1 的规则：候选仍可路由，只是 C5 没有分数（NOT_MATCHED），不是被 C5 拒绝
        var onlyW = threeGroups();
        for (JsonNode g : onlyW.get("groups")) ((ObjectNode) g).put("providerScope", "SELECTED").putArray("providerCodes").add("PROV-W");
        publish(onlyW, true, true);
        var unbound = routing.simulate(request).candidates().stream().filter(c -> c.providerCode.equals("PROV-T1")).findFirst().orElseThrow();
        assertThat(unbound.c5Status).isEqualTo("NOT_MATCHED");
        assertThat(unbound.c5Score).isNull();
        assertThat(unbound.c5RuleVersion).isEqualTo(3);
        assertThat(unbound.scores).doesNotContainKey("C5");
        assertThat(unbound.checks).noneMatch(x -> x.code().equals("C5"));
    }
}
