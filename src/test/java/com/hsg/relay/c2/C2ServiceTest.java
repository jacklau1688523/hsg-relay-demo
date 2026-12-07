package com.hsg.relay.c2;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class C2ServiceTest {
    @Autowired
    C2Service c2;
    @Autowired
    RegulatoryRuleRepository regulatoryRules;
    @Autowired
    C2ExpressionCompiler compiler;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    C2ConditionConfigRepository conditionConfigs;

    private C2Service.Simulation request(String provider, String currency, String bankCountry, List<String> nationalities) {
        return new C2Service.Simulation(provider, currency, currency, bankCountry, bankCountry, null, "HK", "HK", null, null, nationalities);
    }

    /** 交易币种 / 扣账币种固定为 USD 的请求：合作方、受益行国家（同时作为受益人地址国家）、合并的董事 / UBO 国籍。 */
    private C2Service.Simulation request(String provider, String country, List<String> nationalities) {
        return request(provider, "USD", country, nationalities);
    }

    @Test
    void regulatoryRuleRequiresOnshoreCapability() {
        C2Service.Result failed = c2.simulate(request("PROV-HO", "CNY", "CN", List.of()));
        assertFalse(failed.passed());
        assertEquals("REG_RULE_NOT_MET", failed.reasonCode());
        C2Service.RegulatoryCheck check = failed.regulatoryChecks().get(0);
        assertEquals("CNY_ONSHORE", check.missingTags().get(0));
        assertEquals("交易币种 = CNY 且 受益行国家 = CN", check.condition());
        C2Service.Result passed = c2.simulate(request("PROV-T1", "CNY", "CN", List.of()));
        assertTrue(passed.passed());
    }

    /** 合作方限制已下线：即使库里有限制记录（历史数据或新建），C2 也不再执行，不产生 RESTRICTED_* 命中。 */
    @Test
    @Transactional
    void providerRestrictionsAreNoLongerExecuted() {
        c2.saveRestriction(new C2Service.RestrictionInput(null, "PROV-W", "BENEFICIARY_COUNTRY", "KG,RU", true, null,
                LocalDateTime.of(2025, 10, 1, 0, 0), null, null));
        c2.saveRestriction(new C2Service.RestrictionInput(null, "PROV-W", "DIRECTOR_UBO_NATIONALITY", "RU", true, null,
                LocalDateTime.of(2025, 10, 1, 0, 0), null, null));
        C2Service.Result result = c2.simulate(request("PROV-W", "USD", "KG", List.of("RU")));
        assertTrue(result.passed());
        assertEquals("PASS", result.reasonCode());
        assertTrue(result.hits().stream().noneMatch(h -> h.ruleId().startsWith("C2-RESTRICTION-")));
        // 校验过程里没有任何限制规则组，也没有以限制类型命名的叶子
        assertTrue(result.groups().stream().noneMatch(g -> g.code().endsWith("_COUNTRY") || g.code().equals("PURPOSE")));
        assertTrue(result.groups().stream().flatMap(g -> g.leaves().stream()).map(C2Service.LeafCheck::field)
                .noneMatch(f -> f.equals("beneficiaryBankCountry") || f.equals("uboNationalities")));
    }

    /** 校验过程按配置生成：只有「监管路由要求」一组（每条生效监管规则一个叶子）和配置了才有的「全局附加条件」。 */
    @Test
    void checksFollowTheConfiguredGroupsInOrder() {
        C2Service.Result result = c2.simulate(request("PROV-T1", "CNY", "CN", List.of()));
        assertTrue(result.passed());
        assertEquals(List.of("REGULATORY"), codes(result));
        assertEquals(List.of(1), result.groups().stream().map(C2Service.GroupCheck::order).toList());
        assertEquals(List.of("rule:REG-001"), fields(result, 0));
        assertEquals(List.of("REG_RULE_NOT_MET"), result.groups().stream().map(C2Service.GroupCheck::reasonCode).toList());
        assertTrue(result.groups().stream().flatMap(g -> g.leaves().stream()).noneMatch(C2Service.LeafCheck::hit));
    }

    /** 没有配置任何监管规则时，监管路由要求组没有叶子、直接通过。 */
    @Test
    @Transactional
    void noConfiguredRegulatoryRuleLeavesAnEmptyGroup() {
        regulatoryRules.deleteAll();
        C2Service.Result result = c2.simulate(request("PROV-T1", "CNY", "CN", List.of()));
        assertTrue(result.passed());
        assertEquals(List.of("REGULATORY"), codes(result));
        assertTrue(result.groups().get(0).leaves().isEmpty());
        assertTrue(result.groups().get(0).passed());
    }

    /** 合作方限制已下线：董事 / UBO 国籍即使与库里的限制记录一致也不再命中，国籍取值照旧不出现在响应里。 */
    @Test
    void directorAndUboNationalitiesAreNoLongerScreened() throws Exception {
        C2Service.Result result = c2.simulate(request("PROV-W", "KG", List.of("US"), List.of("RU")));
        assertTrue(result.passed());
        assertTrue(result.hits().isEmpty());
        assertTrue(result.groups().stream().allMatch(C2Service.GroupCheck::passed));
        String response = mapper.writeValueAsString(result);
        assertFalse(response.contains("\"RU\""));
        assertFalse(response.contains("\"US\""));
    }

    @Test
    void unmetRegulatoryRuleFailsTheLastGroup() {
        C2Service.GroupCheck group = c2.simulate(request("PROV-HO", "CNY", "CN", List.of())).groups().get(0);
        assertEquals("REGULATORY", group.code());
        assertEquals(1, group.order());
        assertFalse(group.passed());
        assertEquals("REG_RULE_NOT_MET", group.reasonCode());
        // 每条监管规则一个叶子：field = rule: + 规则编号，ruleIds 为该规则缺少的能力标签
        assertEquals("rule:REG-001", group.leaves().get(0).field());
        assertTrue(group.leaves().get(0).hit());
        assertEquals(List.of("CNY_ONSHORE"), group.leaves().get(0).ruleIds());
    }

    private static List<String> codes(C2Service.Result result) {
        return result.groups().stream().map(C2Service.GroupCheck::code).toList();
    }

    private static List<String> fields(C2Service.Result result, int index) {
        return result.groups().get(index).leaves().stream().map(C2Service.LeafCheck::field).toList();
    }

    private C2Service.Simulation request(String provider, String country, List<String> directors, List<String> ubos) {
        return new C2Service.Simulation(provider, "USD", "USD", country, country, null, "HK", "HK", null, null,
                null, null, directors, ubos);
    }

    @Test
    void nestedConditionGroupSupportsAndOr() throws Exception {
        var tree = mapper.readTree("""
                {"operator":"OR","children":[
                  {"operator":"AND","children":[
                    {"field":"paymentCurrency","operator":"EQ","value":"CNY"},
                    {"field":"beneficiaryBankCountry","operator":"EQ","value":"CN"}
                  ]},
                  {"field":"purpose","operator":"EQ","value":"GOODS"}
                ]}
                """);
        assertTrue(compiler.evaluate(tree, Map.of("paymentCurrency", "USD", "beneficiaryBankCountry", "HK", "purpose", "GOODS")));
        assertFalse(compiler.evaluate(tree, Map.of("paymentCurrency", "USD", "beneficiaryBankCountry", "HK", "purpose", "SALARY")));
    }

    /** 附加条件是命中条件：candidateProviderCode 取自模拟请求，命中的合作方不通过，其它合作方不命中、通过。 */
    @Test
    @Transactional
    void globalConditionReceivesCandidateProviderCodeFromSimulationRequest() {
        C2ConditionConfig config = conditionConfigs.findById(1L).orElseGet(C2ConditionConfig::new);
        config.conditionJson = """
                {"type":"GROUP","logic":"AND","children":[
                  {"field":"candidateProviderCode","operator":"EQ","value":"PROV-T1"},
                  {"field":"beneficiaryAddressCountry","operator":"EQ","value":"US"}
                ]}
                """;
        conditionConfigs.save(config);

        C2Service.Result hit = c2.simulate(request("PROV-T1", "USD", "US", List.of()));

        assertFalse(hit.passed(), hit.toString());
        assertEquals("C2_CONDITION_NOT_MET", hit.reasonCode());

        C2Service.Result miss = c2.simulate(request("PROV-W", "USD", "US", List.of()));

        assertTrue(miss.passed(), miss.toString());
        assertEquals("PASS", miss.reasonCode());
    }

    @Test
    @Transactional
    void globalRootGroupCanBeScopedToSelectedProviders() {
        C2ConditionConfig config = conditionConfigs.findById(1L).orElseGet(C2ConditionConfig::new);
        config.conditionJson = """
                {"type":"GROUP","logic":"AND","rootGroups":true,"children":[
                  {"type":"GROUP","logic":"AND","providerScope":"SELECTED","providerCodes":["PROV-HO"],"children":[
                    {"field":"beneficiaryAddressCountry","operator":"EQ","value":"RU"}
                  ]}
                ]}
                """;
        conditionConfigs.save(config);

        C2Service.Result otherProvider = c2.simulate(request("PROV-T1", "RU", List.of()));
        C2Service.Result selectedProvider = c2.simulate(request("PROV-HO", "RU", List.of()));

        assertTrue(otherProvider.passed(), "不在适用合作方清单中的候选应跳过该根条件组");
        assertFalse(selectedProvider.passed(), "指定合作方仍须执行根条件组");
        assertEquals("C2_CONDITION_NOT_MET", selectedProvider.reasonCode());
    }

    /**
     * 全局附加条件是命中条件，多个根条件组是各自独立的限制，按 OR 合并：任一根条件组命中即不通过。
     * 落库的外层虚拟组带 logic=AND（语义调整前页面固定写 AND）时执行结果相同，已保存的配置不需要重新保存。
     */
    @Test
    @Transactional
    void globalRootGroupsAreJoinedByOrSoAnyHitFailsC2() {
        C2ConditionConfig config = conditionConfigs.findById(1L).orElseGet(C2ConditionConfig::new);
        config.conditionJson = """
                {"type":"GROUP","logic":"AND","rootGroups":true,"children":[
                  {"type":"GROUP","logic":"AND","providerScope":"SELECTED","providerCodes":["PROV-W"],"children":[
                    {"field":"directorUboNationality","operator":"IN","value":"KG,RU"}
                  ]},
                  {"type":"GROUP","logic":"AND","providerScope":"SELECTED","providerCodes":["PROV-W"],"children":[
                    {"field":"directorUboNationality","operator":"EQ","value":"CN"}
                  ]}
                ]}
                """;
        conditionConfigs.save(config);

        // 第 1 组未命中、第 2 组命中：任一命中即不通过（按 AND 合并时这两组永远不能同时成立，这一笔会被放过）
        C2Service.Result china = c2.simulate(request("PROV-W", "US", List.of("CN")));

        assertFalse(china.passed(), china.toString());
        assertEquals("C2_CONDITION_NOT_MET", china.reasonCode());
        assertEquals(List.of("C2-GLOBAL-CONDITION"), china.hits().stream().map(C2Service.RuleHit::ruleId).toList());
        assertEquals("命中 C2 全局附加条件（制裁及监管限制）", china.hits().get(0).detail());

        // 只有第 1 组命中，同样不通过
        C2Service.Result russia = c2.simulate(request("PROV-W", "US", List.of("RU")));

        assertFalse(russia.passed(), russia.toString());
        assertEquals("C2_CONDITION_NOT_MET", russia.reasonCode());

        // 两组都未命中才通过
        C2Service.Result miss = c2.simulate(request("PROV-W", "US", List.of("US")));

        assertTrue(miss.passed(), miss.toString());
        assertEquals("PASS", miss.reasonCode());

        // 两组都不适用于该合作方：没有可命中的限制
        C2Service.Result otherProvider = c2.simulate(request("PROV-T1", "US", List.of("CN")));

        assertTrue(otherProvider.passed(), otherProvider.toString());
    }

    /** C2 是制裁及监管限制：全局附加条件是命中条件，交易命中即不通过，未命中才通过。 */
    @Test
    @Transactional
    void globalConditionIsAHitCondition() {
        C2ConditionConfig config = conditionConfigs.findById(1L).orElseGet(C2ConditionConfig::new);
        config.conditionJson = """
                {"type":"GROUP","logic":"AND","children":[
                  {"field":"beneficiaryBankCountry","operator":"IN","value":"RU,KG"}
                ]}
                """;
        conditionConfigs.save(config);

        C2Service.Result hit = c2.simulate(request("PROV-T1", "KG", List.of()));

        assertFalse(hit.passed());
        assertEquals("C2_CONDITION_NOT_MET", hit.reasonCode());
        assertEquals(List.of("C2-GLOBAL-CONDITION"), hit.hits().stream().map(C2Service.RuleHit::ruleId).toList());
        assertEquals("命中 C2 全局附加条件（制裁及监管限制）", hit.hits().get(0).detail());
        C2Service.GroupCheck group = hit.groups().get(hit.groups().size() - 1);
        assertEquals("GLOBAL_CONDITION", group.code());
        assertFalse(group.passed());
        assertTrue(group.leaves().get(0).hit());

        C2Service.Result miss = c2.simulate(request("PROV-T1", "US", List.of()));

        assertTrue(miss.passed(), miss.toString());
        assertEquals("PASS", miss.reasonCode());
        assertTrue(miss.hits().isEmpty());
        assertTrue(miss.groups().stream().allMatch(C2Service.GroupCheck::passed));
    }

    /** 条件已失效或引用的字段没有取值时无法判断是否命中：不放宽监管要求，按未通过处理并说明原因。 */
    @Test
    @Transactional
    void unevaluableGlobalConditionFailsClosed() {
        C2ConditionConfig config = conditionConfigs.findById(1L).orElseGet(C2ConditionConfig::new);
        config.conditionJson = """
                {"type":"GROUP","logic":"AND","children":[
                  {"field":"noSuchC2Field","operator":"EQ","value":"X"}
                ]}
                """;
        conditionConfigs.save(config);

        C2Service.Result stale = c2.simulate(request("PROV-T1", "US", List.of()));

        assertFalse(stale.passed());
        assertEquals("C2_CONDITION_NOT_MET", stale.reasonCode());
        assertTrue(stale.hits().get(0).detail().contains("已失效"), stale.hits().get(0).detail());

        config.conditionJson = """
                {"type":"GROUP","logic":"AND","children":[
                  {"field":"beneficiaryRegion","operator":"EQ","value":"CN-GD"}
                ]}
                """;
        conditionConfigs.save(config);

        // 受益人地区没有填写：字段没有取值
        C2Service.Result missing = c2.simulate(request("PROV-T1", "US", List.of()));

        assertFalse(missing.passed());
        assertEquals("C2_CONDITION_NOT_MET", missing.reasonCode());
        assertTrue(missing.hits().get(0).detail().contains("没有提供取值"), missing.hits().get(0).detail());
    }

    @Test
    void fieldWhitelistRejectsArbitraryField() throws Exception {
        var tree = mapper.readTree("{\"field\":\"java.lang.Runtime\",\"operator\":\"EQ\",\"value\":\"CNY\"}");
        assertThrows(IllegalArgumentException.class, () -> compiler.compile(tree));
    }
}
