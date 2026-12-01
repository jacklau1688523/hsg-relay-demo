package com.hsg.relay.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import com.hsg.relay.routing.C6LimitFieldResolver;
import com.hsg.relay.routing.C6RuleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * C6 交易限额所需的元数据（幂等——已存在的一律不覆盖，只补缺失；每补一条写一行审计）与旧限额迁移。
 * <ol>
 *   <li>字段：本笔美元等价金额复用元数据中心已有的 amountUsd（只补「适用规则」里的 C6，不重复建同义字段）；
 *       新增 providerTodayUsedUsd / providerProjectedDailyUsedUsd（CANDIDATE 作用域、DECIMAL、DATA_RESOLVER，
 *       由 {@link C6LimitFieldResolver} 在执行时取数）。匹配范围用的币种 / 国家 / 地区是规则的适用范围属性，不进入条件树，所以不新增字段；</li>
 *   <li>迁移：把旧覆盖行上的限额转成 C6 规则草稿（只在从未发布且草稿未被人工修改时执行；只写草稿，发布由操作员在页面受控进行）。</li>
 * </ol>
 */
@Configuration
public class C6RuleMetadataSeed {
    private static final Logger log = LoggerFactory.getLogger(C6RuleMetadataSeed.class);
    static final String RULE = C6RuleService.RULE_CODE;
    static final String OPERATOR = "system";
    static final String DECIMAL_OPS = "EQ,NE,GT,GTE,LT,LTE";

    @Bean
    ApplicationListener<ApplicationReadyEvent> seedC6RuleMetadata(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json,
                                                                  C6RuleService c6Rules) {
        return event -> {
            // 本笔美元等价金额：已有字段，只补适用规则
            ensureAllowed(fields, audit, json, C6LimitFieldResolver.FIELD_AMOUNT);
            resolved(fields, audit, json, C6LimitFieldResolver.FIELD_TODAY_USED, "合作方当日累计金额 USD");
            resolved(fields, audit, json, C6LimitFieldResolver.FIELD_PROJECTED, "合作方当日预计累计金额 USD");
            try {
                var report = c6Rules.migrate();
                log.info("C6 限额迁移：{} {}", report.status(), report.detail());
            } catch (RuntimeException ex) {
                // 迁移失败不阻止应用启动：路由在 C6 规则发布前仍沿用旧覆盖行限额；错误在日志与页面上可见
                log.error("C6 限额迁移失败", ex);
            }
        };
    }

    /** 字段已存在：只补「适用规则」里的 C6；不存在则登记为数据解析字段（DECIMAL / CANDIDATE / 解析器 c6LimitFieldResolver）。 */
    public static void resolved(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code, String name) {
        if (fields.existsById(code)) {
            ensureAllowed(fields, audit, json, code);
            return;
        }
        FieldDefinition field = new FieldDefinition(code, name, "DECIMAL", DECIMAL_OPS, RULE, null);
        field.executionScope = "CANDIDATE";
        field.valueSource = "DATA_RESOLVER";
        field.resolverCode = C6LimitFieldResolver.RESOLVER_CODE;
        fields.save(field);
        audit.save(new RuleAudit("FIELD_METADATA", code, "CREATE", OPERATOR, null, write(json, field)));
    }

    /** 字段已存在：只把 C6 补进「适用规则」（不改名称、类型、运算符等人工维护内容）。 */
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
