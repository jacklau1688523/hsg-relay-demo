package com.hsg.relay.config;

import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 运算符「不属于 NOT_IN」的升级：文本 / 枚举字段原来只有「属于 IN」，现在多一个取反的 NOT_IN。
 * 启动时给库里已有的、允许 IN 的 STRING / ENUM 字段补上 NOT_IN（条件编辑器的运算符下拉按字段的 allowedOperators 生成）。
 * 幂等：已有 NOT_IN 的不重复追加；每补一个字段写一行审计。
 */
@Configuration
public class OperatorMetadataSeed {
    static final String NOT_IN = "NOT_IN";

    @Bean
    ApplicationListener<ApplicationReadyEvent> seedNotInOperator(FieldDefinitionRepository fields, RuleAuditRepository audit) {
        return event -> {
            for (FieldDefinition field : fields.findAll()) {
                if (!List.of("STRING", "ENUM").contains(field.dataType)) continue;
                List<String> operators = Arrays.stream(field.allowedOperators.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
                if (!operators.contains("IN") || operators.contains(NOT_IN)) continue;
                String before = field.allowedOperators;
                field.allowedOperators = operators.stream().map(op -> "IN".equals(op) ? "IN,NOT_IN" : op).collect(Collectors.joining(","));
                FieldDefinition saved = fields.save(field);
                audit.save(new RuleAudit("FIELD_METADATA", saved.fieldCode, "UPDATE", "system", before, saved.allowedOperators));
            }
        };
    }
}
