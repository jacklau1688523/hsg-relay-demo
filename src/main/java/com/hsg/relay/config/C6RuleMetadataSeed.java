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
 *   <li>字段：本笔美元等价金额登记为 transactionAmountUsd（CONTEXT 作用域，供「当日累计 + 本笔金额」加法条件使用）；
 *       旧字段 amountUsd 仍保留给已有配置（只补「适用规则」里的 C6，不重复建同义字段）；
 *       新增 providerTodayUsedUsd / providerProjectedDailyUsedUsd（CANDIDATE 作用域、DECIMAL、DATA_RESOLVER，
 *       由 {@link C6LimitFieldResolver} 在执行时取数）；
 *       适用范围字段 txnPaymentCurrency / txnBeneficiaryBankCountry / txnBeneficiaryRegion / txnBeneficiaryBankBic8 / txnChargeOption（STRING，EQ / NE / IN）：
 *       规则的币种 / 国家 / 地区 / 银行 / 扣费方式范围写在条件树里（2026-12-02 起不再作为规则属性配置，旧数据自动转换）；</li>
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
            resolved(fields, audit, json, C6LimitFieldResolver.FIELD_TODAY_USED, "合作方当日累计金额 USD", "CANDIDATE");
            resolved(fields, audit, json, C6LimitFieldResolver.FIELD_PROJECTED, "合作方当日预计累计金额 USD（旧版派生字段）", "CANDIDATE");
            resolved(fields, audit, json, C6LimitFieldResolver.FIELD_TXN_AMOUNT, "本笔交易美元等价金额", "CONTEXT");
            // 适用范围字段：规则的交易要素范围写在条件树里（币种 / 国家 / 地区 / 银行 BIC8 / 扣费方式），取自本次评估输入
            text(fields, audit, json, C6LimitFieldResolver.FIELD_CURRENCY, "交易币种", "USD,HKD,CNY,CNH,AUD,SGD,KRW,EUR,GBP,JPY");
            text(fields, audit, json, C6LimitFieldResolver.FIELD_COUNTRY, "受益行国家", null);
            text(fields, audit, json, C6LimitFieldResolver.FIELD_REGION, "受益人地区", null);
            text(fields, audit, json, C6LimitFieldResolver.FIELD_BIC8, "受益行银行 BIC8", null);
            text(fields, audit, json, C6LimitFieldResolver.FIELD_CHARGE, "扣费方式", "OUR,SHA,BEN");
            try {
                c6Rules.upgradeDraft();   // 旧版派生字段条件 → 「当日累计 + 本笔金额」加法条件（只改草稿，不碰已发布版本）
            } catch (RuntimeException ex) {
                log.error("C6 草稿升级失败", ex);
            }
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
    /** CANDIDATE 作用域字段的登记（已有调用方与测试沿用）。 */
    public static void resolved(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code, String name) {
        resolved(fields, audit, json, code, name, "CANDIDATE");
    }

    public static void resolved(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code, String name, String scope) {
        if (fields.existsById(code)) {
            ensureAllowed(fields, audit, json, code);
            return;
        }
        FieldDefinition field = new FieldDefinition(code, name, "DECIMAL", DECIMAL_OPS, RULE, null);
        field.executionScope = scope;   // 只用引擎已有的 CANDIDATE / CONTEXT 两种作用域
        field.valueSource = "DATA_RESOLVER";
        field.resolverCode = C6LimitFieldResolver.RESOLVER_CODE;
        fields.save(field);
        audit.save(new RuleAudit("FIELD_METADATA", code, "CREATE", OPERATOR, null, write(json, field)));
    }

    /** 适用范围字段：STRING / EQ,NE,IN / CONTEXT / 数据解析 c6LimitFieldResolver；values 为可选值清单（空 = 手工填写）。已存在的不覆盖。 */
    static void text(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json, String code, String name, String values) {
        if (fields.existsById(code)) { ensureAllowed(fields, audit, json, code); return; }
        FieldDefinition field = new FieldDefinition(code, name, "STRING", "EQ,NE,IN", RULE, values);
        field.executionScope = "CONTEXT";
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
