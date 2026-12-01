package com.hsg.relay.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import com.hsg.relay.routing.C7CostMetadataResolver;
import com.hsg.relay.routing.C7Metadata;
import com.hsg.relay.routing.C7MinimumCostResolver;
import com.hsg.relay.routing.C7ScoreResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * C7 综合成本评分的元数据登记（幂等——已存在的一律不覆盖，只补缺失；每补一条写一行审计）。
 * 登记的是字段定义，不保存任何实时金额。字段清单见 {@link C7Metadata#FIELDS}：
 * CANDIDATE：providerFeeHkd / telegraphFeeHkd / intermediaryFeeHkd / fxCostHkd / estimatedTotalCostHkd（c7CostMetadataResolver）、
 * c7CostScore（c7ScoreResolver）；CONTEXT：eligibleCandidateCostsHkd（NUMBER_LIST，元素 DECIMAL，即 DECIMAL_LIST）、
 * minEligibleCostHkd（c7MinimumCostResolver）。只用引擎已有的 CANDIDATE / CONTEXT 两种作用域，适用规则只有 C7。
 * 已存在的字段只补「适用规则」里的 C7 与缺失的解析器 / 执行域 / 说明，不改名称、类型、运算符。
 */
@Configuration
public class C7CostMetadataSeed {
    private static final Logger log = LoggerFactory.getLogger(C7CostMetadataSeed.class);
    static final String OPERATOR = "system";

    @Bean
    ApplicationListener<ApplicationReadyEvent> seedC7CostMetadata(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json) {
        return event -> {
            int created = 0, updated = 0;
            for (C7Metadata.Field spec : C7Metadata.FIELDS) {
                FieldDefinition existing = fields.findById(spec.code()).orElse(null);
                if (existing == null) {
                    fields.save(create(spec));
                    audit.save(new RuleAudit("FIELD_METADATA", spec.code(), "CREATE", OPERATOR, null, write(json, fields.findById(spec.code()).orElseThrow())));
                    created++;
                    continue;
                }
                String before = write(json, existing);
                List<String> rules = new ArrayList<>(Arrays.asList(existing.allowedRules == null ? new String[0] : existing.allowedRules.split("[,\\s]+")));
                if (!rules.contains(C7Metadata.RULE)) rules.add(C7Metadata.RULE);
                existing.allowedRules = String.join(",", rules);
                // 系统解析字段的取值方式、解析器与执行域由系统维护：缺失时补齐，保证取值走 C7 解析器
                boolean systemOwned = C7Metadata.DATA_RESOLVER.equals(existing.valueSource) || existing.resolverCode == null || existing.resolverCode.isBlank();
                if (systemOwned) {
                    existing.valueSource = C7Metadata.DATA_RESOLVER;
                    existing.resolverCode = spec.resolver();
                    existing.executionScope = spec.scope();
                }
                if (existing.description == null || existing.description.isBlank()) existing.description = spec.description();
                if (!before.equals(write(json, existing))) {
                    fields.save(existing);
                    audit.save(new RuleAudit("FIELD_METADATA", spec.code(), "UPDATE", OPERATOR, before, write(json, existing)));
                    updated++;
                }
            }
            log.info("C7 成本评分元数据：新建 {} 个字段，补齐 {} 个字段", created, updated);
        };
    }

    private static FieldDefinition create(C7Metadata.Field spec) {
        FieldDefinition field = new FieldDefinition(spec.code(), spec.name(), spec.dataType(), spec.operators(), C7Metadata.RULE, null);
        field.elementType = spec.collection() ? "DECIMAL" : null;
        field.valueSource = C7Metadata.DATA_RESOLVER;
        field.resolverCode = spec.resolver();
        field.executionScope = spec.scope();
        field.cachePolicy = "REQUEST";
        field.description = spec.description();
        return field;
    }

    private static String write(ObjectMapper json, Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("审计序列化失败", ex);
        }
    }
}
