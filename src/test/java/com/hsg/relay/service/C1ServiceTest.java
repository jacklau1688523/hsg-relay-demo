package com.hsg.relay.service;

import org.junit.jupiter.api.Test;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.api.FieldMetadataController;
import com.hsg.relay.api.RelayController;
import com.hsg.relay.domain.Appetite;
import com.hsg.relay.domain.ClientExclusion;
import com.hsg.relay.repo.AppetiteRepository;
import com.hsg.relay.repo.ClientProfileRepository;
import java.util.List;
import java.util.Map;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:relaytest;MODE=MySQL;DATABASE_TO_UPPER=false;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class C1ServiceTest {
    @Autowired
    C1Service service;
    @Autowired
    RelayController controller;
    @Autowired
    AppetiteRepository appetites;
    @Autowired
    ClientProfileRepository clients;
    @Autowired
    FieldMetadataController metadata;
    @Autowired
    ObjectMapper json;
    @Autowired
    C1ConditionService globalConditions;
    @Autowired
    com.hsg.relay.repo.ClientExclusionRepository exclusions;

    // PROV-HO / PSP / USD / KG 为 CASE_BY_CASE，客户 C10001 有有效审批：命中即 PASS
    private Appetite headOfficePspRule() {
        return appetites.findAll().stream().filter(a -> a.providerCode.equals("PROV-HO") && a.flowCategory.equals("PSP")).findFirst().orElseThrow();
    }

    @Test
    @Transactional
    void clientStatusAndProviderExclusionConditionsUseStoredDataWithoutSimulationInputs() throws Exception {
        metadata.create(new FieldMetadataController.Input("clientClassificationStatus", "客户分类状态", "ENUM", "EQ,NE", "C1", "COMPLETE,PENDING", true));
        // 执行器不再为 clientProviderExcluded 注入必检结果：字段绑定到 clientExcluded，取值来自规则执行，仍不需要模拟入参
        metadata.create(new FieldMetadataController.Input("clientProviderExcluded", "客户是否被合作方排除", "BOOLEAN", "EQ,NE", "C1", null, true, "FUNCTION", "clientExcluded",
                json.readTree("{\"providerCode\":\"$candidate.providerCode\",\"clientId\":\"$transaction.clientId\"}")));
        var rule = headOfficePspRule();
        var tree = new ExpressionService.Node("AND", List.of(
                new ExpressionService.Node(null, null, "clientClassificationStatus", "EQ", "COMPLETE"),
                new ExpressionService.Node(null, null, "clientProviderExcluded", "EQ", "false")), null, null, null);
        controller.saveC1Condition(rule.id, new RelayController.C1ConditionUpdate(true, tree));

        var request = new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"));
        assertThat(service.evaluate(request).reasonCode()).isEqualTo("PASS");
        var spoofed = new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"),
                Map.of("clientClassificationStatus", "PENDING", "clientProviderExcluded", true));
        assertThat(service.evaluate(spoofed).reasonCode()).isEqualTo("PASS");
    }

    @Test
    @Transactional
    void conditionAcceptsEveryFieldEnabledForC1InMetadataCenter() {
        // 元数据中心新增的 C1 字段不再被写死的四个字段挡住：可以编译、保存并参与模拟
        metadata.create(new FieldMetadataController.Input("testRiskRating", "风险等级", "ENUM", "EQ,NE,IN", "C1", "LOW,HIGH", true));
        var rule = headOfficePspRule();
        var tree = new ExpressionService.Node("AND", List.of(new ExpressionService.Node(null, null, "testRiskRating", "EQ", "HIGH")), null, null, null);
        assertThat(controller.compileC1(new RelayController.C1ConditionInput(tree)).get("expression")).isEqualTo("((testRiskRating == 'HIGH'))");
        controller.saveC1Condition(rule.id, new RelayController.C1ConditionUpdate(true, tree));

        // 没有提供该字段的取值：规则按不命中处理（默认拒绝），并在校验过程里说明
        var result = service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100")));
        assertThat(result.reasonCode()).isEqualTo("APPETITE_NOT_SET");
        assertThat(result.steps()).anySatisfy(step -> {
            assertThat(step.status()).isEqualTo("SKIP");
            assertThat(step.detail()).isEqualTo("规则 #" + rule.id + " 的附加条件引用了字段 testRiskRating，本次没有提供取值，按不命中处理");
        });
        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"), Map.of("testRiskRating", "HIGH"))).reasonCode()).isEqualTo("PASS");
        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"), Map.of("testRiskRating", "LOW"))).reasonCode()).isEqualTo("APPETITE_NOT_SET");
    }

    @Test
    @Transactional
    void conditionStillRejectsFieldsOutsideTheC1FieldLibrary() {
        // 字段库校验保留：不适用 C1 的字段、未知字段仍不能进入 C1 条件（种子里 clientSegment 仅适用 C8）
        var otherRule = new ExpressionService.Node("AND", List.of(new ExpressionService.Node(null, null, "clientSegment", "EQ", "VIP")), null, null, null);
        assertThatThrownBy(() -> controller.compileC1(new RelayController.C1ConditionInput(otherRule))).hasMessageContaining("不适用于当前规则");
        var unknown = new ExpressionService.Node("AND", List.of(new ExpressionService.Node(null, null, "noSuchField", "EQ", "X")), null, null, null);
        assertThatThrownBy(() -> controller.compileC1(new RelayController.C1ConditionInput(unknown))).hasMessageContaining("非法字段");
    }

    @Test
    @Transactional
    void conditionThatOutlivesItsFieldLibraryEntrySkipsRuleInsteadOfFailing() {
        // 规则保存后字段在元数据中心被停用、或可选值被删：条件已失效，规则按不命中处理并指出字段，
        // 而不是让整次校验（含 C1–C10 Check）报错
        metadata.create(new FieldMetadataController.Input("testRiskRating", "风险等级", "ENUM", "EQ,NE,IN", "C1", "LOW,HIGH", true));
        var rule = headOfficePspRule();
        var tree = new ExpressionService.Node("AND", List.of(new ExpressionService.Node(null, null, "testRiskRating", "EQ", "HIGH")), null, null, null);
        controller.saveC1Condition(rule.id, new RelayController.C1ConditionUpdate(true, tree));
        var request = new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"), Map.of("testRiskRating", "HIGH"));
        assertThat(service.evaluate(request).reasonCode()).isEqualTo("PASS");

        metadata.toggle("testRiskRating");
        assertThat(service.evaluate(request).reasonCode()).isEqualTo("APPETITE_NOT_SET");
        assertThat(service.evaluate(request).steps()).anySatisfy(step -> {
            assertThat(step.status()).isEqualTo("SKIP");
            assertThat(step.detail()).isEqualTo("规则 #" + rule.id + " 的附加条件已失效（字段 testRiskRating 不适用于当前规则或不支持该操作符），按不命中处理，请在 C1 业务准入页核对后重新保存");
        });

        metadata.toggle("testRiskRating");
        metadata.update("testRiskRating", new FieldMetadataController.Input("testRiskRating", "风险等级", "ENUM", "EQ,NE,IN", "C1", "LOW,MEDIUM", true));
        assertThat(service.evaluate(request).reasonCode()).isEqualTo("APPETITE_NOT_SET");
        assertThat(service.evaluate(request).steps()).anySatisfy(step -> {
            assertThat(step.status()).isEqualTo("SKIP");
            assertThat(step.detail()).isEqualTo("规则 #" + rule.id + " 的附加条件已失效（testRiskRating 不支持该值：HIGH），按不命中处理，请在 C1 业务准入页核对后重新保存");
        });
    }

    @Test
    void simulationVariablesAreOptionalAndNeverOverrideTradeFields() throws Exception {
        // C1–C10 Check 等调用方不传 variables；页面通过 variables 提交新增字段的取值
        String body = "{\"clientId\":\"C10001\",\"providerCode\":\"PROV-HO\",\"paymentCurrency\":\"USD\",\"beneficiaryBankCountry\":\"KG\",\"amountUsd\":100";
        assertThat(json.readValue(body + "}", C1Service.Simulation.class).variables()).isNull();
        var supplied = json.readValue(body + ",\"variables\":{\"clientSegment\":\"VIP\",\"paymentCurrency\":\"CNY\"}}", C1Service.Simulation.class);
        assertThat(supplied.variables()).containsEntry("clientSegment", "VIP");
        // 四个交易要素以表单为准：variables 里的同名字段不覆盖，仍按 USD/KG 命中
        assertThat(service.evaluate(supplied).reasonCode()).isEqualTo("PASS");
    }

    @Test
    @Transactional
    void simulationValuesSubmittedByThePageAreComparedByFieldType() {
        // 模拟面板的下拉和输入框提交的都是字符串：布尔、数字字段须按类型转换后再比较，
        // 否则 "true" == true 静默不命中（且 != 反向命中）
        metadata.create(new FieldMetadataController.Input("testHighRisk", "高风险标记", "BOOLEAN", "EQ,NE", "C1", null, true));
        metadata.create(new FieldMetadataController.Input("testRiskScore", "风险评分", "DECIMAL", "EQ,NE,GT,GTE,LT,LTE", "C1", null, true));
        var rule = headOfficePspRule();
        var tree = new ExpressionService.Node("AND", List.of(
                new ExpressionService.Node(null, null, "testHighRisk", "EQ", "true"),
                new ExpressionService.Node(null, null, "testRiskScore", "GTE", "5")), null, null, null);
        controller.saveC1Condition(rule.id, new RelayController.C1ConditionUpdate(true, tree));

        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"), Map.of("testHighRisk", "true", "testRiskScore", "7"))).reasonCode()).isEqualTo("PASS");
        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"), Map.of("testHighRisk", true, "testRiskScore", new BigDecimal("7.5")))).reasonCode()).isEqualTo("PASS");
        // 条件不满足：规则不命中，但不是 SKIP（取值已提供，只是不满足）
        var notMatched = service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"), Map.of("testHighRisk", "false", "testRiskScore", "7")));
        assertThat(notMatched.reasonCode()).isEqualTo("APPETITE_NOT_SET");
        // 「3. 客户排除记录」在开关未开启时固定为 SKIP，不算条件节点的 SKIP
        assertThat(notMatched.steps()).noneMatch(step -> step.status().equals("SKIP") && !step.step().startsWith("3. 客户排除记录"));
        // 取值与字段类型不符：报错并指出字段
        assertThatThrownBy(() -> service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"), Map.of("testHighRisk", "YES", "testRiskScore", "7"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("字段 testHighRisk 的取值只能是 true 或 false：YES");
        assertThatThrownBy(() -> service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"), Map.of("testHighRisk", "true", "testRiskScore", "abc"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("字段 testRiskScore 的取值不是有效数字：abc");
    }

    @Test
    @Transactional
    void conditionValueThatDoesNotFitTheFieldIsRejectedWithTheFieldName() {
        // 数字字段的条件值为空或不是数字：返回带字段名的校验错误（空值原来会变成 500）
        metadata.create(new FieldMetadataController.Input("testRiskScore", "风险评分", "DECIMAL", "EQ,NE,GT,GTE,LT,LTE", "C1", null, true));
        var leaf = new ExpressionService.Node(null, null, "testRiskScore", "GTE", "");
        var blank = new ExpressionService.Node("AND", List.of(leaf), null, null, null);
        assertThatThrownBy(() -> controller.compileC1(new RelayController.C1ConditionInput(blank)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("字段 testRiskScore 的条件值不是有效数字：");
        assertThatThrownBy(() -> controller.saveC1Condition(headOfficePspRule().id, new RelayController.C1ConditionUpdate(true, blank)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("字段 testRiskScore 的条件值不是有效数字：");
        var text = new ExpressionService.Node("AND", List.of(new ExpressionService.Node(null, null, "testRiskScore", "GTE", "abc")), null, null, null);
        assertThatThrownBy(() -> controller.compileC1(new RelayController.C1ConditionInput(text))).hasMessage("字段 testRiskScore 的条件值不是有效数字：abc");
        var valid = new ExpressionService.Node("AND", List.of(new ExpressionService.Node(null, null, "testRiskScore", "GTE", " 5.50 ")), null, null, null);
        assertThat(controller.compileC1(new RelayController.C1ConditionInput(valid)).get("expression")).isEqualTo("((testRiskScore >= 5.50))");
    }

    @Test
    void caseByCaseWithApprovalPasses() {
        var result = service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("150000")));
        assertThat(result.passed()).isTrue();
        assertThat(result.reasonCode()).isEqualTo("PASS");
    }

    @Test
    void simulationWritesCompleteC1CalculationToDebugLog() {
        Logger logger = (Logger) LoggerFactory.getLogger(C1Service.class);
        Level previousLevel = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            var result = service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("150000")));
            assertThat(result.reasonCode()).isEqualTo("PASS");
            var rejected = service.evaluate(new C1Service.Simulation("C10001", "PROV-T1", "USD", "KG", new BigDecimal("150000")));
            assertThat(rejected.reasonCode()).isEqualTo("APPETITE_EXCLUDED");
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
        assertThat(String.join("\n", appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList()))
                .contains("C1 模拟计算｜客户 C10001｜候选合作方 PROV-HO")
                .contains("[PASS] 1. 客户档案")
                .contains("[SKIP] 3. 客户排除记录")
                .contains("[PASS] 4. 规则匹配 PSP")
                .contains("[PASS] 5. 个案审批 PSP")
                .contains("[结果] PASS｜原因码 PASS")
                .contains("[结果] FAIL｜原因码 APPETITE_EXCLUDED");
    }

    @Test
    void pspRejectedByTierOneBank() {
        var result = service.evaluate(new C1Service.Simulation("C10001", "PROV-T1", "USD", "KG", new BigDecimal("150000")));
        assertThat(result.passed()).isFalse();
        assertThat(result.reasonCode()).isEqualTo("APPETITE_EXCLUDED");
    }

    @Test
    void incompleteClientIsEvaluatedByConfiguredAppetiteRules() {
        var result = service.evaluate(new C1Service.Simulation("C10003", "PROV-T1", "USD", "KG", new BigDecimal("150000")));
        // 分类状态不再由 C1 执行器硬编码拦截；C10003 的 WEB3 规则是配置的 EXCLUDE。
        assertThat(result.reasonCode()).isEqualTo("APPETITE_EXCLUDED");
    }

    @Test
    @Transactional
    void pendingClassificationCanPassWhenRuleConditionAllowsIt() {
        metadata.create(new FieldMetadataController.Input("clientClassificationStatus", "客户分类状态", "ENUM", "EQ,NE", "C1", "COMPLETE,PENDING", true));
        var rule = appetites.findAll().stream()
                .filter(a -> a.providerCode.equals("PROV-HO") && a.flowCategory.equals("PSP"))
                .findFirst().orElseThrow();
        controller.saveC1Condition(rule.id, new RelayController.C1ConditionUpdate(true,
                new ExpressionService.Node("AND", List.of(
                        new ExpressionService.Node(null, null, "clientClassificationStatus", "EQ", "PENDING"),
                        new ExpressionService.Node(null, null, "paymentCurrency", "EQ", "USD")), null, null, null)));
        // C10003 没有 PSP 档案类别，先改用已有 PSP 客户的档案状态进行验证；规则条件本身由配置决定。
        clients.save(new com.hsg.relay.domain.ClientProfile("C1-PENDING", "PENDING", "PSP"));
        var result = service.evaluate(new C1Service.Simulation("C1-PENDING", "PROV-HO", "USD", "KG", new BigDecimal("100")));
        assertThat(result.reasonCode()).isEqualTo("APPETITE_APPROVAL_MISSING");
    }

    @Test
    @Transactional
    void globalConditionMustMatchForCandidateToContinue() {
        metadata.create(new FieldMetadataController.Input("clientClassificationStatus", "客户分类状态", "ENUM", "EQ,NE", "C1", "COMPLETE,PENDING", true));
        var tree = new ExpressionService.Node("AND", List.of(
                new ExpressionService.Node(null, null, "clientClassificationStatus", "EQ", "PENDING")), null, null, null);
        globalConditions.save(new C1ConditionService.Input(true, tree, null));

        var complete = service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100")));
        assertThat(complete.reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(complete.steps()).anySatisfy(step -> {
            assertThat(step.step()).contains("C1 准入条件");
            assertThat(step.status()).isEqualTo("FAIL");
            assertThat(step.detail()).contains("准入条件不满足");
        });

        var pending = service.evaluate(new C1Service.Simulation("C10003", "PROV-T1", "USD", "KG", new BigDecimal("100")));
        assertThat(pending.reasonCode()).isEqualTo("APPETITE_EXCLUDED");
        assertThat(pending.steps()).anySatisfy(step -> {
            assertThat(step.step()).contains("C1 准入条件");
            assertThat(step.status()).isEqualTo("PASS");
            assertThat(step.detail()).contains("准入条件满足");
        });
    }

    @Test
    @Transactional
    void appetiteSwitchSkipsOnlyProviderRuleValidationAndKeepsGlobalCondition() {
        var tree = new ExpressionService.Node("AND", List.of(
                new ExpressionService.Node(null, null, "paymentCurrency", "EQ", "USD")), null, null, null);
        assertThat(globalConditions.appetiteCheckEnabled()).isTrue(); // existing rows with a null flag keep the original behavior
        var disabled = globalConditions.save(new C1ConditionService.Input(true, tree, null, false));
        assertThat(disabled.appetiteCheckEnabled).isFalse();
        var bypassed = service.evaluate(new C1Service.Simulation("C10001", "PROV-T1", "USD", "KG", new BigDecimal("100")));
        assertThat(bypassed.reasonCode()).isEqualTo("PASS");
        assertThat(bypassed.matchedRuleId()).isNull();
        assertThat(bypassed.steps()).anySatisfy(step -> {
            assertThat(step.status()).isEqualTo("SKIP");
            assertThat(step.detail()).contains("跳过规则匹配、个案审批和 MTD 校验");
        });
        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-T1", "HKD", "KG", new BigDecimal("100"))).reasonCode())
                .isEqualTo("C1_CONDITION_NOT_MATCHED");

        globalConditions.save(new C1ConditionService.Input(true, tree, disabled.versionNo, true));
        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-T1", "USD", "KG", new BigDecimal("100"))).reasonCode())
                .isEqualTo("APPETITE_EXCLUDED");
    }

    @Test
    @Transactional
    void candidateProviderBranchUsesActualProviderAndLeavesOthersUnaffected() {
        assertThat(metadata.list().stream().filter(field -> "candidateProviderCode".equals(field.fieldCode)).toList())
                .singleElement().satisfies(field -> {
                    assertThat(field.fieldName).isEqualTo("候选合作方");
                    assertThat(field.allowedRules).contains("C1");
                });
        var provider = new ExpressionService.Node(null, null, "candidateProviderCode", "EQ", "PROV-HO");
        var otherProvider = new ExpressionService.Node(null, null, "candidateProviderCode", "NE", "PROV-HO");
        var usd = new ExpressionService.Node(null, null, "paymentCurrency", "EQ", "USD");
        var scoped = new ExpressionService.Node("OR", List.of(otherProvider,
                new ExpressionService.Node("AND", List.of(provider, usd), null, null, null)), null, null, null);
        globalConditions.save(new C1ConditionService.Input(true, scoped, null));

        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"))).reasonCode()).isEqualTo("PASS");
        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "HKD", "KG", new BigDecimal("100"),
                Map.of("candidateProviderCode", "PROV-T1"))).reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(service.evaluate(new C1Service.Simulation("C10002", "PROV-T1", "HKD", "KG", new BigDecimal("100"))).reasonCode()).isEqualTo("PASS");
    }

    @Test
    void missingRuleDefaultsToDeny() {
        var result = service.evaluate(new C1Service.Simulation("C10002", "PROV-HO", "USD", "CN", new BigDecimal("100")));
        assertThat(result.reasonCode()).isEqualTo("APPETITE_NOT_SET");
    }

    // 客户排除不再由执行器强制检查：条件树里没有 clientExcluded 节点时不查询排除记录；有节点时由准入条件过滤，解除记录后恢复
    @Test
    @Transactional
    void exclusionIsAppliedByTheGlobalConditionAndCanBeReleasedWithoutDeletingHistory() {
        var exclusion = controller.addExclusion(new ClientExclusion("C10002", "PROV-T1", "review", java.time.LocalDateTime.now().minusDays(1), null));
        assertThat(controller.exclusions("PROV-T1")).anyMatch(x -> x.id.equals(exclusion.id));
        assertThat(controller.exclusions("PROV-HO")).noneMatch(x -> x.id.equals(exclusion.id));
        var request = new C1Service.Simulation("C10002", "PROV-T1", "USD", "KG", new BigDecimal("100"));
        // 全局准入条件里没有节点：排除记录不参与判定，也不查询
        assertThat(service.evaluate(request).reasonCode()).isEqualTo("PASS");
        assertThat(service.evaluate(request).functionCalls()).noneMatch(call -> call.functionCode().equals("clientExcluded"));

        // 全局准入条件里有 clientExcluded 节点：命中排除记录即不满足
        globalConditions.save(new C1ConditionService.Input(true, new ExpressionService.Node("AND", List.of(
                new ExpressionService.Node("FUNCTION", null, null, null, "EQ", false, "clientExcluded",
                        Map.of("providerCode", "$candidate.providerCode", "clientId", "$transaction.clientId"))), null, null, null), null));
        var rejected = service.evaluate(request);
        assertThat(rejected.reasonCode()).isEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(rejected.functionCalls()).singleElement().satisfies(call -> {
            assertThat(call.functionCode()).isEqualTo("clientExcluded");
            assertThat(call.value()).isEqualTo(true);
            assertThat(call.recordId()).isEqualTo(exclusion.id.toString());
        });

        // 解除（补上失效时间）而不是删除历史：条件恢复满足
        controller.releaseExclusion(exclusion.id);
        assertThat(service.evaluate(request).reasonCode()).isEqualTo("PASS");
    }

    @Test
    @Transactional
    void configuredConditionControlsWhichAppetiteRowMatches() {
        var rule = appetites.findAll().stream().filter(a -> a.providerCode.equals("PROV-HO") && a.flowCategory.equals("PSP")).findFirst().orElseThrow();
        controller.saveC1Condition(rule.id, new RelayController.C1ConditionUpdate(true,
                new ExpressionService.Node("AND", List.of(new ExpressionService.Node(null, null, "paymentCurrency", "EQ", "CNY")), null, null, null)));
        var request = new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"));
        assertThat(service.evaluate(request).reasonCode()).isEqualTo("APPETITE_NOT_SET");
        controller.saveC1Condition(rule.id, new RelayController.C1ConditionUpdate(true,
                new ExpressionService.Node("AND", List.of(new ExpressionService.Node(null, null, "paymentCurrency", "EQ", "USD")), null, null, null)));
        assertThat(service.evaluate(request).reasonCode()).isEqualTo("PASS");
    }

    /** 「校验客户排除记录」开关：默认关闭；开启后执行器在全局准入条件之后直接检查合作方详情「客户排除管理」里的有效记录，命中即 CLIENT_EXCLUDED。 */
    @Test
    @Transactional
    void exclusionSwitchChecksClientExclusionRecordsAfterTheGlobalCondition() {
        var tree = new ExpressionService.Node("AND", List.of(
                new ExpressionService.Node(null, null, "paymentCurrency", "EQ", "USD")), null, null, null);
        assertThat(globalConditions.exclusionCheckEnabled()).isFalse();   // 升级前的配置：默认不校验
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Hong_Kong"));
        exclusions.saveAndFlush(new ClientExclusion("C10001", "PROV-HO", "演示排除", now.minusDays(1), null));
        var request = new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", new BigDecimal("100"));

        // 开关关闭：排除记录存在也不检查，步骤里说明未开启
        var off = service.evaluate(request);
        assertThat(off.reasonCode()).isEqualTo("PASS");
        assertThat(off.steps()).anySatisfy(step -> {
            assertThat(step.step()).isEqualTo("3. 客户排除记录");
            assertThat(step.status()).isEqualTo("SKIP");
        });

        // 开关开启：命中有效排除记录 → CLIENT_EXCLUDED；已失效的记录不算
        // 同时关闭合作方准入规则校验，使结果只取决于排除记录
        var saved = globalConditions.save(new C1ConditionService.Input(true, tree, null, false, true));
        assertThat(saved.exclusionCheckEnabled).isTrue();
        var excluded = service.evaluate(request);
        assertThat(excluded.reasonCode()).isEqualTo("CLIENT_EXCLUDED");
        assertThat(excluded.steps()).anySatisfy(step -> {
            assertThat(step.step()).isEqualTo("失败原因");
            assertThat(step.detail()).contains("有效排除记录中").contains("排除记录 #");
        });
        assertThat(service.evaluate(new C1Service.Simulation("C10002", "PROV-HO", "USD", "KG", new BigDecimal("100"))).reasonCode()).isEqualTo("PASS");
        var expired = new ClientExclusion("C10003", "PROV-HO", "已过期", now.minusDays(10), now.minusDays(1));
        exclusions.saveAndFlush(expired);
        assertThat(service.evaluate(new C1Service.Simulation("C10003", "PROV-HO", "USD", "KG", new BigDecimal("100"))).reasonCode()).isEqualTo("PASS");
    }

    // ---------- 请求上送的流转类别（C1–C10 Check 页）：只按这一类判断，不再读客户档案 ----------

    @Test
    @Transactional
    void requestedFlowCategoryDrivesAppetiteMatchingInsteadOfClientProfile() {
        // 客户 C10002 档案里的流转类别是 STANDARD：没有上送时沿用档案，命中 PROV-W 的 STANDARD 规则
        var fromProfile = service.evaluate(new C1Service.Simulation("C10002", "PROV-W", "USD", "US", new BigDecimal("100")));
        assertThat(fromProfile.reasonCode()).isEqualTo("PASS");
        assertThat(fromProfile.matchedRuleAction()).isEqualTo("ACCEPT");
        assertThat(fromProfile.steps()).anySatisfy(step -> {
            assertThat(step.step()).isEqualTo("1. 客户档案");
            assertThat(step.detail()).contains("流转类别读取客户档案：STANDARD");
        });

        // 上送 PSP：只按 PSP 判断，PROV-W 没有 PSP 准入规则 → 默认拒绝；不会回落到档案里的 STANDARD
        var psp = service.evaluate(new C1Service.Simulation("C10002", "PROV-W", "USD", "US", new BigDecimal("100"), null, "PSP"));
        assertThat(psp.reasonCode()).isEqualTo("APPETITE_NOT_SET");
        assertThat(psp.steps()).anySatisfy(step -> {
            assertThat(step.step()).isEqualTo("失败原因");
            assertThat(step.detail()).contains("PSP 无有效准入配置");
        });
        assertThat(psp.steps()).anySatisfy(step -> {
            assertThat(step.step()).isEqualTo("1. 客户档案");
            assertThat(step.detail()).contains("流转类别取自本次请求：PSP").contains("客户档案：STANDARD");
        });
        assertThat(psp.steps()).noneSatisfy(step -> assertThat(step.step()).contains("STANDARD"));

        // 客户 C10001 档案是 PSP（会被 PROV-T1 拒绝）：上送 STANDARD 后以请求为准——规则匹配、MTD 都按 STANDARD
        assertThat(service.evaluate(new C1Service.Simulation("C10001", "PROV-T1", "USD", "KG", new BigDecimal("100"))).reasonCode()).isEqualTo("APPETITE_EXCLUDED");
        var standard = service.evaluate(new C1Service.Simulation("C10001", "PROV-T1", "USD", "KG", new BigDecimal("100"), null, "STANDARD"));
        assertThat(standard.reasonCode()).isEqualTo("PASS");
        assertThat(standard.matchedRuleAction()).isEqualTo("ACCEPT");
        assertThat(standard.steps()).anySatisfy(step -> {
            assertThat(step.step()).isEqualTo("4. 规则匹配 STANDARD");
            assertThat(step.status()).isEqualTo("PASS");
        });
        assertThat(standard.functionCalls()).anySatisfy(call -> {
            assertThat(call.functionCode()).isEqualTo("getProviderMtd");
            assertThat(call.arguments()).containsEntry("flowCategory", "STANDARD");
        });
    }

    @Test
    @Transactional
    void requestedFlowCategoryIsAvailableToTheGlobalCondition() {
        // 全局准入条件里直接用 flowCategory 字段：取值是本次请求上送的类别
        globalConditions.save(new C1ConditionService.Input(true, new ExpressionService.Node("AND", List.of(
                new ExpressionService.Node(null, null, "flowCategory", "EQ", "PSP")), null, null, null), null));

        // 请求 PSP：全局条件满足，继续按 PSP 匹配准入规则（PROV-T1 的 PSP 规则是 EXCLUDE），虽然 C10002 的档案是 STANDARD
        var psp = service.evaluate(new C1Service.Simulation("C10002", "PROV-T1", "USD", "KG", new BigDecimal("100"), null, "PSP"));
        assertThat(psp.reasonCode()).isEqualTo("APPETITE_EXCLUDED");
        assertThat(psp.steps()).anySatisfy(step -> {
            assertThat(step.step()).isEqualTo("2. C1 准入条件 PSP");
            assertThat(step.status()).isEqualTo("PASS");
        });
        // 请求 STANDARD，或没有上送（沿用档案 STANDARD）：全局条件不满足 → 过滤
        assertThat(service.evaluate(new C1Service.Simulation("C10002", "PROV-T1", "USD", "KG", new BigDecimal("100"), null, "STANDARD")).reasonCode())
                .isEqualTo("C1_CONDITION_NOT_MATCHED");
        assertThat(service.evaluate(new C1Service.Simulation("C10002", "PROV-T1", "USD", "KG", new BigDecimal("100"))).reasonCode())
                .isEqualTo("C1_CONDITION_NOT_MATCHED");
    }

    @Test
    @Transactional
    void requestedFlowCategoryIsRegisteredAsTransactionPath() {
        globalConditions.save(new C1ConditionService.Input(true, new ExpressionService.Node("AND", List.of(
                new ExpressionService.Node(null, null, "paymentCurrency", "EQ", "USD")), null, null, null), null));
        // 求值日志的 TRANSACTION 组里能看到 transaction.flowCategory（函数参数绑定 $transaction.flowCategory 从这里取值）
        Logger logger = (Logger) LoggerFactory.getLogger(ExpressionService.class);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        Level level = logger.getLevel();
        boolean additive = logger.isAdditive();
        logger.addAppender(events);
        logger.setAdditive(false);
        logger.setLevel(Level.DEBUG);
        events.start();
        try {
            service.evaluate(new C1Service.Simulation("C10002", "PROV-W", "USD", "US", new BigDecimal("100"), null, "PSP"));
            assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(trace -> assertThat(trace).contains("[TRANSACTION 当前支付交易的数据]")
                            .contains("transaction.flowCategory = PSP\n"));
            // 没有上送：路径仍登记在 TRANSACTION 组，只是没有取值
            events.list.clear();
            service.evaluate(new C1Service.Simulation("C10002", "PROV-W", "USD", "US", new BigDecimal("100")));
            assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(trace -> assertThat(trace).contains("transaction.flowCategory = ").doesNotContain("transaction.flowCategory = PSP"));
        } finally {
            logger.detachAppender(events);
            logger.setLevel(level);
            logger.setAdditive(additive);
            events.stop();
        }
    }

    @Test
    void requestedFlowCategoryIsValidatedAndBoundFromJson() throws Exception {
        // 去首尾空白；空白视为没有上送；非法取值直接报错，不猜测、不回落到客户档案
        assertThat(C1Service.requestedFlowCategory(" PSP ")).isEqualTo("PSP");
        assertThat(C1Service.requestedFlowCategory(" ")).isNull();
        assertThat(C1Service.requestedFlowCategory(null)).isNull();
        assertThatThrownBy(() -> C1Service.requestedFlowCategory("CRYPTO")).hasMessageContaining("流转类别无效");
        assertThatThrownBy(() -> service.evaluate(new C1Service.Simulation("C10002", "PROV-W", "USD", "US", BigDecimal.TEN, null, "crypto")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("流转类别无效");

        // C1 页面的 JSON 请求体：flowCategory 可选；带兼容构造器的 record 仍按规范构造器绑定
        String body = "{\"clientId\":\"C10002\",\"providerCode\":\"PROV-W\",\"paymentCurrency\":\"USD\",\"beneficiaryBankCountry\":\"US\",\"amountUsd\":100";
        assertThat(json.readValue(body + ",\"flowCategory\":\"PSP\"}", C1Service.Simulation.class).flowCategory()).isEqualTo("PSP");
        var legacy = json.readValue(body + "}", C1Service.Simulation.class);
        assertThat(legacy.flowCategory()).isNull();
        assertThat(legacy.variables()).isNull();
        assertThat(legacy.amountUsd()).isEqualByComparingTo("100");
    }
}
