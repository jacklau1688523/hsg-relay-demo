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

    @Test
    @Transactional
    void globalConditionReceivesCandidateProviderCodeFromSimulationRequest() {
        C2ConditionConfig config = conditionConfigs.findById(1L).orElseGet(C2ConditionConfig::new);
        config.conditionJson = """
                {"type":"GROUP","logic":"AND","children":[
                  {"field":"candidateProviderCode","operator":"EQ","value":"PROV-T1"},
                  {"field":"beneficiaryAddressCountry","operator":"NE","value":"RU"}
                ]}
                """;
        conditionConfigs.save(config);

        C2Service.Result result = c2.simulate(request("PROV-T1", "USD", "US", List.of()));

        assertTrue(result.passed(), result.toString());
        assertEquals("PASS", result.reasonCode());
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

        C2Service.Result otherProvider = c2.simulate(request("PROV-T1", "USD", "US", List.of()));
        C2Service.Result selectedProvider = c2.simulate(request("PROV-HO", "USD", "US", List.of()));

        assertTrue(otherProvider.passed(), "不在适用合作方清单中的候选应跳过该根条件组");
        assertFalse(selectedProvider.passed(), "指定合作方仍须执行根条件组");
        assertEquals("C2_CONDITION_NOT_MET", selectedProvider.reasonCode());
    }

    @Test
    void fieldWhitelistRejectsArbitraryField() throws Exception {
        var tree = mapper.readTree("{\"field\":\"java.lang.Runtime\",\"operator\":\"EQ\",\"value\":\"CNY\"}");
        assertThrows(IllegalArgumentException.class, () -> compiler.compile(tree));
    }
}
