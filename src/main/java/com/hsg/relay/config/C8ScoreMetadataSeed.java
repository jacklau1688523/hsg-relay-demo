package com.hsg.relay.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import com.hsg.relay.routing.C8ScoreService;
import com.hsg.relay.routing.RoutingConfig;
import com.hsg.relay.routing.RoutingService;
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
 * C8 偏好评分所需的元数据与旧偏好规则的一次性迁移（幂等——已存在的一律不覆盖，只补缺失；每补一条写一行审计）。
 * <ol>
 *   <li>字段：元数据中心已有的 paymentCurrency / beneficiaryBankCountry / beneficiaryRegion / amountUsd / clientSegment / flowCategory 直接复用（不重复注册），
 *       只在「适用规则」里缺少 C8 时追加 C8；缺失的 providerCode（CANDIDATE）与 transactionType（CONTEXT）按现有字段解析方式登记；</li>
 *   <li>迁移：旧的「合作方偏好规则」（RoutingConfig.preferences，合作方详情里维护的七个条件）→ C8 评分组（SUM_MATCH）v1。
 *       每条旧规则一个评分组：适用合作方 = 旧规则的合作方（SELECTED），条件 = 非空条件按 AND 组合，奖励分 = 旧奖励分；
 *       评分组编码 {@code C8-LEGACY-<行号>} 记录旧规则在偏好配置里的行号（旧 ID 映射）。七个条件都是空 / ALL 的旧规则不迁移
 *       （迁移后等于无条件奖励），在审计里列明。</li>
 * </ol>
 * 旧偏好数据不删除、不改写：仍留在路由配置里供历史决策回放（旧版本的决策按当时的配置回放），执行时只认已发布的 C8 评分规则，不会重复计分。
 * 只在「从未发布过 C8 评分规则」时迁移；之后修改奖励分必须走 C8 页面发布新版本。
 */
@Configuration
public class C8ScoreMetadataSeed {
    static final String RULE = C8ScoreService.RULE_CODE;
    static final String OPERATOR = "system";
    static final String LEGACY_PREFIX = "C8-LEGACY-";
    /** 旧规则的交易类型字段：与元数据里 C8 可用的交易类型字段一致。 */
    static final String TYPE_FIELD = C8ScoreService.FIELD_TYPE;
    static final String SUM_MATCH = com.hsg.relay.service.ScoreRuleEngine.SUM_MATCH;

    /**
     * 在应用就绪后执行。注意：Spring 对 lambda 形式的监听器 bean 不按 @Order 排序，而 beneficiaryRegion 等字段由
     * {@code seedC2}（C2DemoData，同样是就绪监听器）登记；这里显式先执行 seedC2 再做 C8 的补字段与迁移。seedC2 只补缺失的字段，重复执行无副作用。
     */
    @Bean
    ApplicationListener<ApplicationReadyEvent> seedC8ScoreMetadata(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json,
                                                                  ScoreRuleService scoreRules, RoutingService routing,
                                                                  @org.springframework.beans.factory.annotation.Qualifier("seedC2")
                                                                  ApplicationListener<ApplicationReadyEvent> seedC2) {
        return event -> {
            seedC2.onApplicationEvent(event);
            ensureField(fields, audit, json, C8ScoreService.FIELD_PROVIDER, "候选合作方编码", "STRING", "EQ,NE,IN", "CANDIDATE");
            ensureField(fields, audit, json, TYPE_FIELD, "交易类型", "ENUM", "EQ,NE,IN", "CONTEXT",
                    String.join(",", C8ScoreService.PAYMENT_TYPES.stream().sorted().toList()));
            // 元数据中心已有的交易字段直接复用：不重复注册，也不改名称 / 类型 / 运算符 / 取值选项，只在「适用规则」里缺少 C8 时追加 C8
            ensureC8Allowed(fields, audit, json, C8ScoreService.FIELD_CURRENCY);
            ensureC8Allowed(fields, audit, json, C8ScoreService.FIELD_COUNTRY);
            ensureC8Allowed(fields, audit, json, C8ScoreService.FIELD_REGION);
            ensureC8Allowed(fields, audit, json, C8ScoreService.FIELD_AMOUNT_USD);
            ensureC8Allowed(fields, audit, json, C8ScoreService.FIELD_SEGMENT);
            // 流转类别：元数据中心已登记（名称「客户流转类别」，C1 用），只在「适用规则」里追加 C8，不改名称 / 类型 / 运算符
            ensureC8Allowed(fields, audit, json, C8ScoreService.FIELD_FLOW_CATEGORY);
            migrateLegacyPreferences(audit, json, scoreRules, routing);
        };
    }

    /** 字段已存在：只在「适用规则」缺少 C8 时追加 C8（不改名称、类型、运算符等人工维护内容）；不存在且给了定义时登记，没有定义则跳过。 */
    static void ensureField(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code, String name,
                            String type, String operators, String scope) {
        ensureField(fields, audit, json, code, name, type, operators, scope, null);
    }

    static void ensureField(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code, String name,
                            String type, String operators, String scope, String options) {
        if (fields.existsById(code) || type == null) {
            ensureC8Allowed(fields, audit, json, code);
            return;
        }
        FieldDefinition field = new FieldDefinition(code, name, type, operators, RULE, options);
        field.executionScope = scope;
        fields.save(field);
        audit.save(new RuleAudit("FIELD_METADATA", code, "CREATE", OPERATOR, null, write(json, field)));
    }

    static void ensureC8Allowed(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code) {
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

    /**
     * 旧偏好规则 → C8 评分组 v1（只在 C8 从未发布过时执行一次）。
     * 返回迁移说明写入版本备注与审计。
     */
    public static void migrateLegacyPreferences(RuleAuditRepository audit, ObjectMapper json, ScoreRuleService scoreRules, RoutingService routing) {
        if (scoreRules.view(RULE).published() != null) return;
        List<RoutingConfig.Preference> legacy = routing.config().config().preferences();
        ObjectNode tree = json.createObjectNode();
        tree.put("ruleCode", RULE).put("ruleType", "SCORE").put("matchMode", SUM_MATCH).put("enabled", true);
        tree.putObject("scoreRange").put("min", 0).put("max", 100);
        ArrayNode groups = tree.putArray("groups");
        List<String> skipped = new ArrayList<>(), mapped = new ArrayList<>();
        int priority = 1;
        for (int i = 0; i < legacy.size(); i++) {
            RoutingConfig.Preference p = legacy.get(i);
            ArrayNode children = json.createArrayNode();
            // 非空 / 非 ALL 的条件按 AND 组合；未配置的维度不生成比较节点
            eq(children, C8ScoreService.FIELD_CURRENCY, p.currency());
            eq(children, C8ScoreService.FIELD_COUNTRY, p.country());
            eq(children, C8ScoreService.FIELD_REGION, p.region());
            if (p.minUsd() != null) field(children, C8ScoreService.FIELD_AMOUNT_USD, "GTE", p.minUsd());
            if (p.maxUsd() != null) field(children, C8ScoreService.FIELD_AMOUNT_USD, "LTE", p.maxUsd());
            eq(children, TYPE_FIELD, p.paymentType());
            eq(children, C8ScoreService.FIELD_SEGMENT, p.segment());
            if (children.isEmpty()) {
                skipped.add("#" + i + "（" + p.provider() + "）");
                continue;
            }
            ObjectNode g = groups.addObject();
            g.put("groupCode", LEGACY_PREFIX + (i + 1)).put("name", p.provider() + " 偏好 #" + (i + 1) + "（自合作方偏好迁移）").put("priority", priority++).put("enabled", true);
            ObjectNode cond = g.putObject("condition");
            cond.put("type", "GROUP").put("logic", "AND");
            cond.set("children", children);
            g.putObject("result").put("type", "SCORE").put("score", p.points());
            g.put("providerScope", "SELECTED");
            g.putArray("providerCodes").add(p.provider());
            mapped.add("#" + i + " → " + LEGACY_PREFIX + (i + 1) + "（" + p.provider() + "，+" + p.points() + "）");
        }
        if (legacy.isEmpty()) return;                       // 没有旧偏好：不写入空版本（页面显示「尚无已发布版本」）
        try {
            ScoreRule rule = json.treeToValue(tree, ScoreRule.class);
            String note = "系统迁移：合作方偏好规则 " + legacy.size() + " 条 → C8 评分组 " + groups.size() + " 个（SUM_MATCH，映射：" + String.join("；", mapped)
                    + (skipped.isEmpty() ? "" : "；未迁移（条件全为空 / ALL，迁移后等于无条件奖励）：" + String.join("、", skipped)) + "）";
            scoreRules.seedDefault(RULE, rule, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, OPERATOR, note);
        } catch (JsonProcessingException | RuntimeException ex) {
            // 迁移失败不影响启动：旧偏好配置原样保留，执行时在「没有已发布 C8 版本」的情况下按旧口径计算；失败原因写入审计，修正后重启即重试
            String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            audit.save(new RuleAudit(ScoreRuleService.AUDIT_TYPE, RULE, "MIGRATION_FAILED", OPERATOR, null,
                    write(json, java.util.Map.of("reason", reason, "groups", groups.size(), "skipped", skipped))));
        }
    }

    private static void eq(ArrayNode children, String field, String value) {
        if (value == null || value.isBlank() || "ALL".equals(value)) return;
        field(children, field, "EQ", value);
    }

    private static void field(ArrayNode children, String field, String operator, Object value) {
        ObjectNode node = children.addObject();
        node.put("type", "FIELD").put("field", field).put("operator", operator);
        // 金额用十进制节点（不经过浮点），其余按文本
        if (value instanceof java.math.BigDecimal decimal) node.put("value", decimal);
        else node.put("value", value == null ? null : String.valueOf(value));
    }

    private static String write(ObjectMapper json, Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("审计序列化失败", ex);
        }
    }
}
