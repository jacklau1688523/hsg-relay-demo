package com.hsg.relay.c2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.service.ExpressionService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

// C2 全局附加条件（按字段库构建）的解析与摘要；求值语义在 C2ServiceTest、C2TransactionFieldTest 里连同字段库一起验证
class RegulatoryTriggerTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private ExpressionService.Node read(String json) throws Exception {
        return mapper.readValue(json, ExpressionService.Node.class);
    }

    /** 附加条件是命中条件：没有条件就没有可命中的限制，不算命中（未命中才通过）。 */
    @Test
    void noConditionIsNothingToEnforce() {
        assertNull(RegulatoryTrigger.parse(null, mapper));
        assertNull(RegulatoryTrigger.parse("  ", mapper));
        assertNull(RegulatoryTrigger.text(null));
        assertNull(RegulatoryTrigger.problem(null, null));
        assertFalse(RegulatoryTrigger.evaluate(null, Map.of(), null).matched());
    }

    @Test
    void textDescribesGroupsAndLeaves() throws Exception {
        var tree = read("""
                {"logic":"OR","children":[
                  {"field":"purpose","operator":"IN","value":"GOODS,SERVICES"},
                  {"logic":"AND","children":[{"field":"debitCurrency","operator":"NE","value":"USD"}]},
                  {"children":[],"field":"c2TestScore","operator":"LTE","value":"5.5"}
                ]}
                """);
        assertEquals("(purpose 属于 GOODS,SERVICES 或 (debitCurrency ≠ USD) 或 c2TestScore ≤ 5.5)", RegulatoryTrigger.text(tree));
    }

    @Test
    void malformedJsonIsRejected() {
        assertThrows(IllegalStateException.class, () -> RegulatoryTrigger.parse("{not json", mapper));
    }

    /**
     * 多个根条件组是各自独立的限制，固定按 OR 合并：落库的外层虚拟组带 logic=AND（语义调整前页面固定写 AND）也不采用；
     * 不适用当前合作方的根组被跳过，全部不适用时返回 null（没有可命中的限制）。
     */
    @Test
    void rootGroupsAreJoinedByOrRegardlessOfStoredLogic() throws Exception {
        var tree = read("""
                {"type":"GROUP","logic":"AND","rootGroups":true,"children":[
                  {"type":"GROUP","logic":"AND","children":[{"field":"purpose","operator":"EQ","value":"GOODS"}]},
                  {"type":"GROUP","logic":"OR","providerScope":"SELECTED","providerCodes":["PROV-HO"],"children":[{"field":"debitCurrency","operator":"EQ","value":"USD"}]}
                ]}
                """);
        var selected = RegulatoryTrigger.forProvider(tree, "PROV-HO");
        assertTrue(selected.isWrapper());
        assertEquals("OR", selected.logic());
        assertEquals(2, selected.children().size());

        var other = RegulatoryTrigger.forProvider(tree, "PROV-W");
        assertEquals("OR", other.logic());
        assertEquals(1, other.children().size());
        assertEquals("purpose", other.children().get(0).children().get(0).field());

        var onlySelected = read("""
                {"type":"GROUP","logic":"OR","rootGroups":true,"children":[
                  {"type":"GROUP","logic":"AND","providerScope":"SELECTED","providerCodes":["PROV-HO"],"children":[{"field":"debitCurrency","operator":"EQ","value":"USD"}]}
                ]}
                """);
        assertNull(RegulatoryTrigger.forProvider(onlySelected, "PROV-W"));
        assertEquals(1, RegulatoryTrigger.forProvider(onlySelected, "PROV-HO").children().size());
    }
}
