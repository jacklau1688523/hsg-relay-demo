package com.hsg.relay.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import com.hsg.relay.routing.C9ScoreService;
import com.hsg.relay.routing.ScoreRule;
import com.hsg.relay.service.ScoreRuleService;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * C9 商业协议履约评分所需的元数据（幂等——已存在的一律不覆盖，只补缺失；每补一条写一行审计）。
 * <ol>
 *   <li>字段：c9TargetMetric / c9HasMonthlyTarget / c9MonthlyTarget / c9MtdActual / c9ExpectedProgress / c9TargetReached / c9ProgressBehind，
 *       全部为 CANDIDATE 作用域、允许用于 C9。取值由 {@code C9CommercialProgressResolver} 在评分时算出（目标不固定写在元数据里）；
 *       字段已存在时只补「适用规则」里的 C9；</li>
 *   <li>默认评分组（只在从未发布过 C9 评分规则时写入 v1）：C9-TARGET-DONE 0 分、C9-BEHIND 100 分、C9-NORMAL 50 分，条件全部用上述字段表达。</li>
 * </ol>
 * 评分组只是默认配置：之后修改必须在 C9 页面发布新版本；发布校验会穷举三个布尔字段的 8 种组合，任何一个组合没有评分组命中都不能发布。
 */
@Configuration
public class C9ScoreMetadataSeed {
    static final String RULE = C9ScoreService.RULE_CODE;
    static final String OPERATOR = "system";

    static final String DEFAULT_RULE = """
            {"ruleCode":"C9","ruleType":"SCORE","matchMode":"FIRST_MATCH","scoreRange":{"min":0,"max":100},"enabled":true,
             "groups":[
              {"groupCode":"C9-TARGET-DONE","name":"无目标或目标已完成","priority":1,
               "condition":{"type":"GROUP","logic":"OR","children":[
                 {"type":"FIELD","field":"c9HasMonthlyTarget","operator":"EQ","value":false},
                 {"type":"FIELD","field":"c9TargetReached","operator":"EQ","value":true}]},
               "result":{"type":"SCORE","score":0}},
              {"groupCode":"C9-BEHIND","name":"履约进度落后","priority":2,
               "condition":{"type":"GROUP","logic":"AND","children":[
                 {"type":"FIELD","field":"c9HasMonthlyTarget","operator":"EQ","value":true},
                 {"type":"FIELD","field":"c9TargetReached","operator":"EQ","value":false},
                 {"type":"FIELD","field":"c9ProgressBehind","operator":"EQ","value":true}]},
               "result":{"type":"SCORE","score":100}},
              {"groupCode":"C9-NORMAL","name":"履约进度正常","priority":3,
               "condition":{"type":"GROUP","logic":"AND","children":[
                 {"type":"FIELD","field":"c9HasMonthlyTarget","operator":"EQ","value":true},
                 {"type":"FIELD","field":"c9TargetReached","operator":"EQ","value":false},
                 {"type":"FIELD","field":"c9ProgressBehind","operator":"EQ","value":false}]},
               "result":{"type":"SCORE","score":50}}
             ]}
            """;

    @Bean
    ApplicationListener<ApplicationReadyEvent> seedC9ScoreMetadata(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json,
                                                                   ScoreRuleService scoreRules) {
        return event -> {
            field(fields, audit, json, C9ScoreService.FIELD_TARGET_METRIC, "C9 月度目标类型（AMOUNT 金额 / COUNT 笔数）", "STRING", "EQ,NE,IN", null);
            field(fields, audit, json, C9ScoreService.FIELD_HAS_TARGET, "C9 是否存在有效月度目标", "BOOLEAN", "EQ,NE", null);
            field(fields, audit, json, C9ScoreService.FIELD_TARGET, "C9 月度目标（按目标类型：USD 金额或笔数）", "DECIMAL", "EQ,NE,GT,GTE,LT,LTE", null);
            field(fields, audit, json, C9ScoreService.FIELD_MTD, "C9 MTD 实际完成值（按目标类型：USD 金额或笔数）", "DECIMAL", "EQ,NE,GT,GTE,LT,LTE", null);
            field(fields, audit, json, C9ScoreService.FIELD_EXPECTED, "C9 当前日期应完成进度（目标 × 当月日期 / 当月天数）", "DECIMAL", "EQ,NE,GT,GTE,LT,LTE", null);
            field(fields, audit, json, C9ScoreService.FIELD_REACHED, "C9 是否已完成月度目标", "BOOLEAN", "EQ,NE", null);
            field(fields, audit, json, C9ScoreService.FIELD_BEHIND, "C9 履约进度是否落后", "BOOLEAN", "EQ,NE", null);
            try {
                ScoreRule rule = json.readValue(DEFAULT_RULE, ScoreRule.class);
                scoreRules.seedDefault(RULE, rule, C9ScoreService.INPUT_FIELDS, C9ScoreService.PROBE_DOMAIN, OPERATOR,
                        "系统初始化：业务规格 6.9 默认履约评分（无目标或目标已完成 → 0，进度落后 → 100，进度正常 → 50）");
            } catch (JsonProcessingException | IllegalStateException ex) {
                throw new IllegalStateException("C9 默认评分规则无效", ex);
            }
        };
    }

    /** 字段已存在：只补「适用规则」里的 C9（不改名称、类型、运算符等人工维护内容）；不存在则登记。 */
    static void field(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code, String name,
                      String type, String operators, String options) {
        if (fields.existsById(code)) {
            ensureAllowed(fields, audit, json, code);
            return;
        }
        FieldDefinition field = new FieldDefinition(code, name, type, operators, RULE, options);
        field.executionScope = "CANDIDATE";
        fields.save(field);
        audit.save(new RuleAudit("FIELD_METADATA", code, "CREATE", OPERATOR, null, write(json, field)));
    }

    static void ensureAllowed(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code) {
        FieldDefinition field = fields.findById(code).orElse(null);
        if (field == null) return;
        List<String> rules = new ArrayList<>(Arrays.asList(field.allowedRules == null ? new String[0] : field.allowedRules.split("[,\\s]+")));
        if (rules.contains(RULE)) return;
        rules.add(RULE);
        String before = write(json, field);
        field.allowedRules = String.join(",", rules);
        fields.save(field);
        audit.save(new RuleAudit("FIELD_METADATA", code, "UPDATE", OPERATOR, before, write(json, field)));
    }

    private static String write(ObjectMapper json, Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("审计序列化失败", ex);
        }
    }
}
