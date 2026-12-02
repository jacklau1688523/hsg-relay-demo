package com.hsg.relay.c2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.repo.BusinessFunctionRepository;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.service.ExpressionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C2 规范 6.2 第 1–7 条（合作方限制）用普通字段配置：执行器按本次交易给 beneficiaryCountry / currency / directorUboNationality 填值
 * （多值用逗号连接），条件里用「属于 / 不属于」按任一值判断；其余条款沿用已有交易字段。早期版本的 xxxRestricted 字段和函数已清理。
 */
@SpringBootTest
class C2TransactionFieldTest {
    @Autowired
    C2Service c2;
    @Autowired
    C2ConditionConfigRepository conditionConfigs;
    @Autowired
    FieldDefinitionRepository fields;
    @Autowired
    BusinessFunctionRepository functions;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    ExpressionService expressions;

    private void configure(ExpressionService.Node... leaves) throws Exception {
        C2ConditionConfig row = conditionConfigs.findById(1L).orElseGet(C2ConditionConfig::new);
        row.conditionJson = mapper.writeValueAsString(new ExpressionService.Node("AND", List.of(leaves), null, null, null));
        row.versionNo++;
        conditionConfigs.save(row);
    }

    private static ExpressionService.Node leaf(String field, String operator, String value) {
        return new ExpressionService.Node(null, null, field, operator, value);
    }

    private static C2Service.Simulation payment(String bankCountry, String addressCountry, String paymentCurrency, String debitCurrency,
                                                List<String> nationalities) {
        return new C2Service.Simulation("PROV-W", paymentCurrency, debitCurrency, bankCountry, addressCountry, null, "HK", "HK", null, null, nationalities, null);
    }

    @Test
    void transactionFieldsReplaceTheLegacyRestrictedFields() {
        for (String code : List.of("beneficiaryCountryRestricted", "directorUboNationalityRestricted", "beneficiaryRegionRestricted",
                "orderingCountryRestricted", "intermediaryCountryRestricted", "currencyRestricted", "purposeRestricted")) {
            assertFalse(fields.existsById(code), code);
            assertFalse(functions.existsById(code), code);
        }
        for (String code : List.of("beneficiaryCountry", "currency", "directorUboNationality")) {
            var field = fields.findById(code).orElseThrow();
            assertEquals("ENUM", field.dataType);
            assertEquals("C2", field.allowedRules);
            assertEquals("EQ,NE,IN,NOT_IN", field.allowedOperators);
            assertNull(field.valueSource);
        }
    }

    @Test
    @Transactional
    void multiValuedFieldsMatchAnyValueForInAndNotIn() throws Exception {
        // 2. 董事 / UBO 国籍：任一国籍在屏蔽名单里即不满足「不属于」（条件值须是可选值，取值已归一化为大写）
        configure(leaf("directorUboNationality", "NOT_IN", "RU,KG"));
        assertEquals("PASS", c2.simulate(payment("HK", "HK", "USD", "USD", List.of("CN"))).reasonCode());
        // 国籍清单为空或没有上送：字段没有取值，按未通过处理
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "HK", "USD", "USD", List.of())).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "HK", "USD", "USD", List.of("CN", "RU"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "HK", "USD", "USD", List.of("kg"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "HK", "USD", "USD", null)).reasonCode());
        // 属于：任一国籍在名单里即满足
        configure(leaf("directorUboNationality", "IN", "RU,KG"));
        assertEquals("PASS", c2.simulate(payment("HK", "HK", "USD", "USD", List.of("CN", "KG"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "HK", "USD", "USD", List.of("CN"))).reasonCode());
        // 可选值之外的值在编译（保存条件）时拦下
        assertThrows(IllegalArgumentException.class, () -> expressions.compile(
                new ExpressionService.Node("AND", List.of(leaf("directorUboNationality", "IN", "RU,XX")), null, null, null), "C2"));

        // 1. 受益人国家 = 受益行国家 + 受益人地址国家
        configure(leaf("beneficiaryCountry", "NOT_IN", "KG,RU"));
        assertEquals("PASS", c2.simulate(payment("HK", "HK", "USD", "USD", List.of("CN"))).reasonCode());
        assertEquals("PASS", c2.simulate(payment("HK", null, "USD", "USD", List.of("CN"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "RU", "USD", "USD", List.of("CN"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("KG", "HK", "USD", "USD", List.of("CN"))).reasonCode());

        // 6. 币种 = 交易币种 + 扣账币种
        configure(leaf("currency", "NOT_IN", "KGS,CNY"));
        assertEquals("PASS", c2.simulate(payment("HK", "HK", "USD", "USD", List.of("CN"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "HK", "USD", "KGS", List.of("CN"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "HK", "CNY", "USD", List.of("CN"))).reasonCode());

        // 3 / 4 / 5 / 7：沿用已有交易字段
        configure(leaf("beneficiaryRegion", "NOT_IN", "CN-GD"), leaf("orderingCountry", "NOT_IN", "KG,RU"),
                leaf("clientCountry", "NOT_IN", "KG,RU"), leaf("intermediaryCountry", "NOT_IN", "KG,RU"), leaf("purpose", "NOT_IN", "GOODS"));
        var clean = new C2Service.Simulation("PROV-W", "USD", "USD", "HK", "HK", "CN-BJ", "HK", "HK", "SG", "SERVICES", List.of("CN"));
        assertEquals("PASS", c2.simulate(clean).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(new C2Service.Simulation("PROV-W", "USD", "USD", "HK", "HK", "CN-GD", "HK", "HK", null, null, List.of("CN"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(new C2Service.Simulation("PROV-W", "USD", "USD", "HK", "HK", "CN-BJ", "RU", "HK", null, null, List.of("CN"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(new C2Service.Simulation("PROV-W", "USD", "USD", "HK", "HK", "CN-BJ", "HK", "KG", null, null, List.of("CN"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(new C2Service.Simulation("PROV-W", "USD", "USD", "HK", "HK", "CN-BJ", "HK", "HK", "KG", null, List.of("CN"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(new C2Service.Simulation("PROV-W", "USD", "USD", "HK", "HK", "CN-BJ", "HK", "HK", null, "GOODS", List.of("CN"))).reasonCode());
        // 可选字段没有填写（地区 / 中间行 / 用途为空）：字段没有取值，引用它的条件按未通过处理
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("HK", "HK", "USD", "USD", List.of("CN"))).reasonCode());
    }
}
