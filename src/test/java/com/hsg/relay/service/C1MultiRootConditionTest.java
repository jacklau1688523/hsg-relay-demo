package com.hsg.relay.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.api.RelayController;
import com.hsg.relay.domain.C1ConditionConfig;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.repo.C1ConditionConfigRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * C1 全局准入条件的多个根条件组：落库为「rootGroups=true 的外层虚拟条件组」（logic 是根组之间的 AND / OR，children 是各个根条件组），
 * 编译、求值、引用统计都按普通 GROUP 处理；旧版单根条件树的 JSON 和执行结果不变。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:relaymultiroot;MODE=MySQL;DATABASE_TO_UPPER=false;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class C1MultiRootConditionTest {
    private static final Map<String, Object> EXCLUSION_ARGUMENTS = Map.of("providerCode", "$candidate.providerCode", "clientId", "$transaction.clientId");

    @Autowired
    C1Service c1;
    @Autowired
    C1ConditionService globalConditions;
    @Autowired
    C1ConditionConfigRepository configs;
    @Autowired
    ExpressionService expressions;
    @Autowired
    RelayController relay;
    @Autowired
    ObjectMapper json;

    private static ExpressionService.Node function(String code, Map<String, Object> arguments, String operator, Object value) {
        return new ExpressionService.Node("FUNCTION", null, null, null, operator, value, code, arguments);
    }

    private static ExpressionService.Node field(String code, String operator, Object value) {
        return new ExpressionService.Node(null, null, code, operator, value);
    }

    private static ExpressionService.Node group(String logic, ExpressionService.Node... children) {
        return new ExpressionService.Node(logic, List.of(children), null, null, null);
    }

    /** 多个根条件组：外层虚拟条件组（rootGroups=true），logic 是根组之间的 AND / OR，每个根组可带别名。 */
    private static ExpressionService.Node rootGroups(String join, ExpressionService.Node... roots) {
        return new ExpressionService.Node("GROUP", join, List.of(roots), null, null, null, null, null, null, null, true);
    }

    private static ExpressionService.Node named(String alias, ExpressionService.Node root) {
        return new ExpressionService.Node(root.type(), root.logic(), root.children(), null, null, null, null, null, null, alias, null);
    }

    private String save(ExpressionService.Node tree) {
        C1ConditionConfig saved = globalConditions.save(new C1ConditionService.Input(true, tree, null, true));
        assertThat(saved.conditionJson).isNotBlank();
        return saved.conditionJson;
    }

    private C1Service.Result simulate(String client, String provider, String currency, String amount) {
        return c1.evaluate(new C1Service.Simulation(client, provider, currency, "KG", new BigDecimal(amount)));
    }

    // 1. 旧版单根条件树：JSON 里没有 rootGroups / alias，照常保存和执行；表达式与改造前一致
    @Test
    @Transactional
    void legacySingleRootTreeIsUnchanged() throws Exception {
        String stored = save(group("OR", field("paymentCurrency", "EQ", "USD"), group("AND", field("paymentCurrency", "EQ", "CNY"))));
        var tree = json.readTree(stored);
        assertThat(tree.has("rootGroups")).isFalse();
        assertThat(tree.has("alias")).isFalse();
        assertThat(tree.get("logic").asText()).isEqualTo("OR");
        var compiled = expressions.compileDetailed(json.readValue(stored, ExpressionService.Node.class), "C1");
        assertThat(compiled.readable()).isEqualTo("((paymentCurrency == 'USD') || ((paymentCurrency == 'CNY')))");
        assertThat(simulate("C10001", "PROV-HO", "USD", "100").reasonCode()).isNotEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(simulate("C10001", "PROV-HO", "EUR", "100").reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
    }

    // 2. 根组之间 OR：任一根组满足即命中；别名随 JSON 往返，表达式保留各根组的括号
    @Test
    @Transactional
    void rootGroupsJoinedByOrMatchWhenAnyGroupMatches() throws Exception {
        ExpressionService.Node tree = rootGroups("OR",
                named("美元汇往吉尔吉斯", group("AND", field("paymentCurrency", "EQ", "USD"), field("beneficiaryBankCountry", "EQ", "KG"))),
                group("AND", field("paymentCurrency", "EQ", "CNY"), group("OR", field("beneficiaryBankCountry", "EQ", "CN"), field("paymentCurrency", "EQ", "CNY"))));
        String stored = save(tree);
        var read = json.readValue(stored, ExpressionService.Node.class);
        assertThat(stored).as("落库 JSON：%s", stored).contains("\"rootGroups\":true").contains("\"alias\":\"美元汇往吉尔吉斯\"");
        assertThat(read.isWrapper()).isTrue();
        assertThat(read.logic()).isEqualTo("OR");
        assertThat(read.children()).extracting(ExpressionService.Node::alias).containsExactly("美元汇往吉尔吉斯", null);
        var compiled = expressions.compileDetailed(read, "C1");
        assertThat(compiled.readable()).isEqualTo(
                "(((paymentCurrency == 'USD') && (beneficiaryBankCountry == 'KG')) || ((paymentCurrency == 'CNY') && ((beneficiaryBankCountry == 'CN') || (paymentCurrency == 'CNY'))))");
        assertThat(globalConditions.summary().functionCodes()).isEmpty();
        // 模拟请求的受益行国家固定为 KG：USD 命中第一个根组，CNY 命中第二个根组（组内 OR），其它币种两个根组都不满足
        assertThat(simulate("C10001", "PROV-HO", "USD", "100").reasonCode()).isNotEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(simulate("C10001", "PROV-HO", "CNY", "100").reasonCode()).isNotEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(simulate("C10001", "PROV-HO", "EUR", "100").reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
    }

    // 3. 根组之间 AND：每个根组都须满足
    @Test
    @Transactional
    void rootGroupsJoinedByAndRequireEveryGroup() {
        save(rootGroups("AND",
                group("AND", field("paymentCurrency", "EQ", "USD")),
                group("OR", field("paymentCurrency", "EQ", "USD"), field("paymentCurrency", "EQ", "CNY"))));
        assertThat(simulate("C10001", "PROV-HO", "USD", "100").reasonCode()).isNotEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(simulate("C10001", "PROV-HO", "CNY", "100").reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(simulate("C10001", "PROV-HO", "EUR", "100").reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
    }

    // 4. 根组里的业务函数照常执行、照常校验；缺值的字段仍按未命中处理
    @Test
    @Transactional
    void functionNodesInsideRootGroupsStillRun() {
        save(rootGroups("OR",
                group("AND", function("clientExcluded", EXCLUSION_ARGUMENTS, "EQ", true)),
                group("AND", field("paymentCurrency", "EQ", "USD"))));
        var result = simulate("C10001", "PROV-HO", "USD", "100");
        assertThat(result.reasonCode()).isEqualTo("PASS");
        assertThat(result.functionCalls()).extracting(call -> call.functionCode()).contains("clientExcluded");
        // 根组 OR 不能让非法的条件通过保存：函数编码不存在仍然 400
        assertThatThrownBy(() -> globalConditions.compile(new C1ConditionService.Input(true,
                rootGroups("OR", group("AND", field("paymentCurrency", "EQ", "USD")), group("AND", function("noSuchFunction", Map.of(), "EQ", true))), null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // 5. 只有一个根条件组时保存的就是这个 GROUP 本身（不带 rootGroups），与旧版格式一致
    @Test
    @Transactional
    void singleRootGroupIsStoredAsTheGroupItself() throws Exception {
        String stored = save(named("唯一根组", group("AND", field("paymentCurrency", "EQ", "USD"))));
        var tree = json.readTree(stored);
        assertThat(tree.has("rootGroups")).isFalse();
        assertThat(tree.get("alias").asText()).isEqualTo("唯一根组");
        var read = json.readValue(stored, ExpressionService.Node.class);
        assertThat(read.isWrapper()).isFalse();
        assertThat(expressions.compileDetailed(read, "C1").readable()).isEqualTo("((paymentCurrency == 'USD'))");
    }

    // 6. 系统必检（准入匹配、个案审批、MTD）由执行器落实，根组之间的 OR 不能绕过
    @Test
    @Transactional
    void requiredChecksCannotBeBypassedByRootGroupOr() {
        // 第一个根组恒真（币种是 USD / HKD / CNY / EUR / AUD 之一），第二个根组引用排除函数：全局条件总是满足
        save(rootGroups("OR",
                group("OR", field("paymentCurrency", "EQ", "USD"), field("paymentCurrency", "EQ", "HKD"), field("paymentCurrency", "EQ", "CNY")),
                group("AND", function("clientExcluded", EXCLUSION_ARGUMENTS, "EQ", true))));
        assertThat(simulate("C10001", "PROV-T1", "USD", "150000").reasonCode()).isEqualTo("APPETITE_EXCLUDED");      // 排除的准入动作仍是拒绝
        assertThat(simulate("C10002", "PROV-T1", "USD", "9000000").reasonCode()).isEqualTo("APPETITE_CAP_REACHED");   // MTD 上限照常检查
        var approval = simulate("C10001", "PROV-HO", "USD", "150000");
        assertThat(approval.reasonCode()).isEqualTo("PASS");
        assertThat(approval.functionCalls()).extracting(call -> call.functionCode()).contains("hasValidCaseApproval"); // 个案审批照常执行
    }

    /** 现在保存的多个根条件组：外层虚拟组不带 logic，各根条件组独立校验、独立求值。 */
    private static ExpressionService.Node independent(ExpressionService.Node... roots) {
        return new ExpressionService.Node("GROUP", null, List.of(roots), null, null, null, null, null, null, null, true);
    }

    // 9. 未配置合并方式：每个根条件组各自一个结果，不按 AND / OR 合并成一个表达式；C1 判定按每个根条件组都满足才算满足
    @Test
    @Transactional
    void rootGroupsWithoutJoinAreEvaluatedSeparately() throws Exception {
        save(independent(
                named("美元", group("AND", field("paymentCurrency", "EQ", "USD"))),
                group("OR", field("paymentCurrency", "EQ", "USD"), field("paymentCurrency", "EQ", "CNY"))));
        var read = json.readValue(configs.findById(1L).orElseThrow().conditionJson, ExpressionService.Node.class);
        assertThat(read.isWrapper()).isTrue();
        assertThat(read.logic()).isNull();
        var outcome = globalConditions.evaluate(Map.of("paymentCurrency", "USD"), RuleExecutionContext.c1("PROV-HO", "C10001", "USD", "KG", new BigDecimal("1"), LocalDateTime.now()));
        assertThat(outcome.matched()).isTrue();
        assertThat(outcome.roots()).extracting(C1ConditionService.RootResult::alias).containsExactly("美元", null);
        assertThat(outcome.roots()).allMatch(C1ConditionService.RootResult::matched);
        assertThat(outcome.expression()).isEqualTo("((paymentCurrency == 'USD'))\n((paymentCurrency == 'USD') || (paymentCurrency == 'CNY'))");
        // 第一个根条件组不满足：即使第二个满足，C1 条件也不满足，轨迹里两个根条件组各有一条
        var result = simulate("C10001", "PROV-HO", "CNY", "100");
        assertThat(result.reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(result.steps()).filteredOn(step -> step.step().startsWith("2. C1 准入条件") && step.step().contains("根条件组"))
                .extracting(C1Service.Trace::status).containsExactly("FAIL", "PASS");
        assertThat(result.steps()).filteredOn(step -> step.step().startsWith("2. C1 准入条件") && !step.step().contains("根条件组")).hasSize(1);
        // 模拟请求的字段缺值：该根条件组按不满足处理
        assertThat(globalConditions.evaluate(Map.of(), RuleExecutionContext.c1("PROV-HO", "C10001", "USD", "KG", new BigDecimal("1"), LocalDateTime.now())).roots())
                .allMatch(root -> !root.matched());
    }

    // 10. 逐组校验：每个根条件组返回自己的表达式；不合法的根条件组按序号报错
    @Test
    void rootGroupsAreCompiledOneByOne() {
        var roots = globalConditions.rootExpressions(independent(
                named("美元", group("AND", field("paymentCurrency", "EQ", "USD"))),
                group("OR", field("paymentCurrency", "EQ", "CNY"))));
        assertThat(roots).extracting(C1ConditionService.RootExpression::expression).containsExactly("((paymentCurrency == 'USD'))", "((paymentCurrency == 'CNY'))");
        assertThat(globalConditions.compile(new C1ConditionService.Input(true, independent(group("AND", field("paymentCurrency", "EQ", "USD"))), null)))
                .isEqualTo("根条件组 1：((paymentCurrency == 'USD'))");
        assertThatThrownBy(() -> globalConditions.compile(new C1ConditionService.Input(true, independent(
                group("AND", field("paymentCurrency", "EQ", "USD")), group("AND", function("noSuchFunction", Map.of(), "EQ", true))), null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("根条件组 2");
        assertThat(C1ConditionService.separate(rootGroups("OR", group("AND", field("paymentCurrency", "EQ", "USD"))))).isFalse();
    }

    // 11. 改造前保存的外层虚拟组带 logic：仍按 logic 整体合并执行，结果不变
    @Test
    @Transactional
    void legacyWrapperWithLogicStillRunsMerged() {
        save(rootGroups("OR", group("AND", field("paymentCurrency", "EQ", "USD")), group("AND", field("paymentCurrency", "EQ", "CNY"))));
        var outcome = globalConditions.evaluate(Map.of("paymentCurrency", "CNY"), RuleExecutionContext.c1("PROV-HO", "C10001", "CNY", "KG", new BigDecimal("1"), LocalDateTime.now()));
        assertThat(outcome.matched()).isTrue();
        assertThat(outcome.roots()).isEmpty();
        assertThat(outcome.expression()).isEqualTo("(((paymentCurrency == 'USD')) || ((paymentCurrency == 'CNY')))");
        assertThat(simulate("C10001", "PROV-HO", "EUR", "100").reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
    }

    // 7. 虚拟组按普通 GROUP 编译：根组之间的 logic 只允许 AND / OR，根组至少要有一个可判断的条件
    @Test
    void rootGroupJoinIsValidated() {
        assertThatThrownBy(() -> expressions.compile(rootGroups("XOR", group("AND", field("paymentCurrency", "EQ", "USD"))), "C1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("AND/OR");
        assertThatThrownBy(() -> expressions.compile(rootGroups("AND", function("clientExcluded", EXCLUSION_ARGUMENTS, null, null)), "C1"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // 8. 旧版 JSON（没有 type / rootGroups / alias）直接读取后仍是一个根条件组
    @Test
    void legacyJsonWithoutTypeReadsAsOneGroup() throws Exception {
        ExpressionService.Node legacy = json.readValue("{\"logic\":\"AND\",\"children\":[{\"field\":\"paymentCurrency\",\"operator\":\"EQ\",\"value\":\"USD\"}]}",
                ExpressionService.Node.class);
        assertThat(legacy.isWrapper()).isFalse();
        assertThat(legacy.alias()).isNull();
        assertThat(legacy.children()).hasSize(1);
        assertThat(expressions.compile(legacy, "C1")).isEqualTo("((paymentCurrency == 'USD'))");
        assertThat(expressions.evaluate(expressions.compileDetailed(legacy, "C1"), Map.of("paymentCurrency", "USD"), null).matched()).isTrue();
    }
}
