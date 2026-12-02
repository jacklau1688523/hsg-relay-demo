package com.hsg.relay.c2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.function.BusinessFunctionRegistry;
import com.hsg.relay.repo.BusinessFunctionRepository;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.service.ExpressionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** C2 规范 6.2 第 1–7 条（合作方限制）的元数据：七个函数绑定的 BOOLEAN 字段，配置进全局附加条件后按合作方限制记录判断。 */
@SpringBootTest
class C2RestrictionFieldTest {
    private static final List<String> FIELDS = List.of("beneficiaryCountryRestricted", "directorUboNationalityRestricted",
            "beneficiaryRegionRestricted", "orderingCountryRestricted", "intermediaryCountryRestricted", "currencyRestricted", "purposeRestricted");

    @Autowired
    C2Service c2;
    @Autowired
    C2ConditionConfigRepository conditionConfigs;
    @Autowired
    FieldDefinitionRepository fields;
    @Autowired
    BusinessFunctionRepository functions;
    @Autowired
    BusinessFunctionRegistry registry;
    @Autowired
    ObjectMapper mapper;

    /** 第 1–7 条全部配置为「命中 = false」的全局附加条件。 */
    private void configureAll() throws Exception {
        // 合作方限制记录（测试库没有种子）：PROV-W 屏蔽 KG / RU（国籍、受益人国家、发起方国家、中间行国家）和 KGS；PROV-HO 屏蔽 PURPOSE GOODS、地区 CN-GD、国家 CN、币种 CNY
        LocalDateTime from = LocalDateTime.of(2025, 10, 1, 0, 0);
        for (String[] r : new String[][]{{"PROV-W", "DIRECTOR_UBO_NATIONALITY", "KG,RU"}, {"PROV-W", "BENEFICIARY_COUNTRY", "KG,RU"},
                {"PROV-W", "ORDERING_COUNTRY", "KG,RU"}, {"PROV-W", "INTERMEDIARY_COUNTRY", "KG,RU"}, {"PROV-W", "CURRENCY", "KGS"},
                {"PROV-HO", "PURPOSE", "GOODS"}, {"PROV-HO", "BENEFICIARY_REGION", "CN-GD"}, {"PROV-HO", "BENEFICIARY_COUNTRY", "CN"},
                {"PROV-HO", "CURRENCY", "CNY"}})
            c2.saveRestriction(new C2Service.RestrictionInput(null, r[0], r[1], r[2], true, null, from, null, null));
        List<ExpressionService.Node> leaves = FIELDS.stream()
                .map(code -> new ExpressionService.Node(null, null, code, "EQ", false)).toList();
        C2ConditionConfig row = conditionConfigs.findById(1L).orElseGet(C2ConditionConfig::new);
        row.conditionJson = mapper.writeValueAsString(new ExpressionService.Node("AND", leaves, null, null, null));
        row.versionNo++;
        conditionConfigs.save(row);
    }

    private static C2Service.Simulation payment(String provider, String paymentCurrency, String bankCountry, String addressCountry,
                                                String region, String clientCountry, String orderingCountry, String intermediary,
                                                String purpose, List<String> nationalities) {
        return new C2Service.Simulation(provider, paymentCurrency, paymentCurrency, bankCountry, addressCountry, region,
                orderingCountry, clientCountry, intermediary, purpose, nationalities, null);
    }

    private static C2Service.Simulation clean(String provider) {
        return payment(provider, "USD", "HK", "HK", null, "HK", "HK", null, null, List.of("HK"));
    }

    @Test
    void metadataIsSeeded() {
        for (String code : FIELDS) {
            assertTrue(registry.isImplemented(code), code);
            assertTrue(functions.existsById(code), code);
            var field = fields.findById(code).orElseThrow();
            assertEquals("BOOLEAN", field.dataType);
            assertEquals("C2", field.allowedRules);
            assertEquals("FUNCTION", field.valueSource);
            assertEquals(code, field.functionCode);
        }
    }

    @Test
    @Transactional
    void configuredFieldsRejectEveryRestrictedElement() throws Exception {
        configureAll();
        assertTrue(c2.simulate(clean("PROV-W")).passed());
        // 1. 受益行国家 / 受益人地址国家
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-W", "USD", "KG", "HK", null, "HK", "HK", null, null, List.of("HK"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-W", "USD", "HK", "RU", null, "HK", "HK", null, null, List.of("HK"))).reasonCode());
        // 2. 任一董事 / UBO 国籍
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-W", "USD", "HK", "HK", null, "HK", "HK", null, null, List.of("HK", "RU"))).reasonCode());
        // 没有上送国籍：按未通过处理，不会按「未命中」放行；上送空清单才是确认没有董事 / UBO
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-W", "USD", "HK", "HK", null, "HK", "HK", null, null, null)).reasonCode());
        assertTrue(c2.simulate(payment("PROV-W", "USD", "HK", "HK", null, "HK", "HK", null, null, List.of())).passed());
        // 3. 受益人地区：交易没有地区时不命中
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-HO", "USD", "HK", "HK", "CN-GD", "HK", "HK", null, null, List.of("HK"))).reasonCode());
        assertTrue(c2.simulate(payment("PROV-HO", "USD", "HK", "HK", "CN-BJ", "HK", "HK", null, null, List.of("HK"))).passed());
        // 4. 付款客户国家 / 发起方国家
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-W", "USD", "HK", "HK", null, "RU", "HK", null, null, List.of("HK"))).reasonCode());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-W", "USD", "HK", "HK", null, "HK", "KG", null, null, List.of("HK"))).reasonCode());
        // 5. 中间行国家：没有中间行时不命中
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-W", "USD", "HK", "HK", null, "HK", "HK", "KG", null, List.of("HK"))).reasonCode());
        assertTrue(c2.simulate(payment("PROV-W", "USD", "HK", "HK", null, "HK", "HK", "HK", null, List.of("HK"))).passed());
        // 6. 交易币种 / 扣账币种
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-W", "KGS", "HK", "HK", null, "HK", "HK", null, null, List.of("HK"))).reasonCode());
        // 7. 交易用途：没有用途时不命中
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-HO", "USD", "HK", "HK", null, "HK", "HK", null, "GOODS", List.of("HK"))).reasonCode());
        // 只配置其中一条：其余限制记录不参与
        C2ConditionConfig row = conditionConfigs.findById(1L).orElseThrow();
        row.conditionJson = mapper.writeValueAsString(new ExpressionService.Node(null, null, "purposeRestricted", "EQ", false));
        conditionConfigs.save(row);
        assertTrue(c2.simulate(payment("PROV-W", "KGS", "KG", "RU", null, "RU", "RU", "RU", null, List.of("RU"))).passed());
        assertEquals("C2_CONDITION_NOT_MET", c2.simulate(payment("PROV-HO", "USD", "HK", "HK", null, "HK", "HK", null, "GOODS", List.of("HK"))).reasonCode());
    }

    @Test
    @Transactional
    void expiredAndDisabledRestrictionsAreNotApplied() throws Exception {
        configureAll();
        c2.saveRestriction(new C2Service.RestrictionInput(null, "PROV-T1", "BENEFICIARY_COUNTRY", "SG", true, null,
                java.time.LocalDateTime.now().minusDays(10), java.time.LocalDateTime.now().minusDays(1), null));
        assertTrue(c2.simulate(payment("PROV-T1", "USD", "SG", "SG", null, "HK", "HK", null, null, List.of("HK"))).passed());
        c2.saveRestriction(new C2Service.RestrictionInput(null, "PROV-T1", "BENEFICIARY_COUNTRY", "SG", false, null,
                java.time.LocalDateTime.now().minusDays(1), null, null));
        assertTrue(c2.simulate(payment("PROV-T1", "USD", "SG", "SG", null, "HK", "HK", null, null, List.of("HK"))).passed());
    }
}
