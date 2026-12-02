package com.hsg.relay.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.c2.ProviderRestrictionHitFunctions;
import com.hsg.relay.domain.BusinessFunctionDefinition;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.function.BusinessFunction;
import com.hsg.relay.function.BusinessFunctionRegistry;
import com.hsg.relay.repo.BusinessFunctionRepository;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * C2 合作方限制规则（规范 6.2 第 1–7 条）的元数据：启动时为每条规则补一个函数库函数和一个绑定该函数的 BOOLEAN 字段，
 * 供 C2 全局附加条件配置（字段 = false 即「未命中合作方限制」）。
 * 对应关系：
 * <ol>
 *   <li>beneficiaryCountryRestricted 受益行 / 受益人地址国家命中限制（RESTRICTED_COUNTRY）</li>
 *   <li>directorUboNationalityRestricted 董事 / UBO 国籍命中限制（RESTRICTED_NATIONALITY）</li>
 *   <li>beneficiaryRegionRestricted 受益人地区命中限制（RESTRICTED_REGION）</li>
 *   <li>orderingCountryRestricted 付款客户 / 发起方国家命中限制（RESTRICTED_COUNTRY）</li>
 *   <li>intermediaryCountryRestricted 中间行国家命中限制（RESTRICTED_COUNTRY）</li>
 *   <li>currencyRestricted 交易 / 扣账币种命中限制（RESTRICTED_CURRENCY）</li>
 *   <li>purposeRestricted 交易用途命中限制（RESTRICTED_PURPOSE）</li>
 * </ol>
 * 第 8 条（监管路由规则 + 能力标签）由执行器按「监管路由规则」配置执行，不需要字段。
 * <p>幂等：已存在的函数或字段（含运营改过的）不覆盖，只补缺失的；每补一条写一行审计。
 */
@Configuration
public class C2RestrictionMetadataSeed {
    /** 一条限制规则：函数编码（= handlerCode = 字段编码）、名称、说明。 */
    private record Spec(String code, String name, String description) {
    }

    static final List<Spec> SPECS = List.of(
            new Spec("beneficiaryCountryRestricted", "受益人国家命中合作方限制",
                    "受益行国家或受益人地址国家在该合作方当前生效的「受益人国家」限制里返回 true。对应 C2 规范第 1 条，命中原因码 RESTRICTED_COUNTRY。"),
            new Spec("directorUboNationalityRestricted", "董事/UBO 国籍命中合作方限制",
                    "客户的任一董事或 UBO 国籍在该合作方当前生效的「董事 / UBO 国籍」限制里返回 true；逐个核对全部国籍。对应第 2 条，RESTRICTED_NATIONALITY。没有上送国籍时按未通过处理。"),
            new Spec("beneficiaryRegionRestricted", "受益人地区命中合作方限制",
                    "受益人地区在该合作方当前生效的「受益人地区」限制里返回 true；交易没有地区时不命中。对应第 3 条，RESTRICTED_REGION。"),
            new Spec("orderingCountryRestricted", "付款客户/发起方国家命中合作方限制",
                    "付款客户国家或发起方国家在该合作方当前生效的「付款客户 / 发起方国家」限制里返回 true。对应第 4 条，RESTRICTED_COUNTRY。"),
            new Spec("intermediaryCountryRestricted", "中间行国家命中合作方限制",
                    "中间行国家在该合作方当前生效的「中间行国家」限制里返回 true；交易没有中间行时不命中，也不检查合作方自己的代理行。对应第 5 条，RESTRICTED_COUNTRY。"),
            new Spec("currencyRestricted", "币种命中合作方限制",
                    "交易币种或扣账币种在该合作方当前生效的「币种」限制里返回 true。对应第 6 条，RESTRICTED_CURRENCY。"),
            new Spec("purposeRestricted", "交易用途命中合作方限制",
                    "交易用途代码在该合作方当前生效的「交易用途」限制里返回 true；交易没有用途时不命中。对应第 7 条，RESTRICTED_PURPOSE。"));

    static final String CATEGORY = "合作方限制", RULES = "C2", SCOPE = "CANDIDATE";

    @Bean
    ApplicationListener<ApplicationReadyEvent> seedC2RestrictionMetadata(FieldDefinitionRepository fields, BusinessFunctionRepository functions,
                                                                         RuleAuditRepository audit, ObjectMapper json,
                                                                         BusinessFunctionRegistry registry) {
        return event -> {
            for (Spec spec : SPECS) {
                BusinessFunction handler = registry.find(spec.code()).orElse(null);
                if (handler == null) throw new IllegalStateException("合作方限制函数缺少 Handler：" + spec.code());
                if (!functions.existsById(spec.code())) {
                    BusinessFunctionDefinition definition = new BusinessFunctionDefinition();
                    definition.functionCode = spec.code();
                    definition.functionName = spec.name();
                    definition.category = CATEGORY;
                    definition.returnType = handler.returnType();
                    definition.allowedRules = RULES;
                    definition.executionScope = SCOPE;
                    definition.cacheStrategy = "REQUEST";
                    definition.handlerCode = handler.handlerCode();
                    definition.dataSource = handler.dataSource();
                    definition.parametersJson = write(json, visible(handler));
                    definition.description = spec.description();
                    definition.implemented = true;
                    functions.save(definition);
                    audit.save(new RuleAudit("BUSINESS_FUNCTION", spec.code(), "CREATE", "system", null, write(json, definition)));
                }
                if (fields.existsById(spec.code())) continue;
                FieldDefinition field = new FieldDefinition(spec.code(), spec.name(), "BOOLEAN", "EQ,NE", RULES);
                field.valueSource = "FUNCTION";
                field.functionCode = spec.code();
                field.argumentBindings = "{}";
                field.executionScope = SCOPE;
                field.cachePolicy = "REQUEST";
                field.description = "系统登记：取值为合作方限制函数 " + spec.code() + " 的结果（true = 命中该合作方当前生效的限制，命中原因码 "
                        + reasonCode(spec.code()) + "）。请求提交的同名取值不采用。"
                        + ("directorUboNationalityRestricted".equals(spec.code()) ? "没有上送董事 / UBO 国籍时按未通过处理。" : "");
                fields.save(field);
                audit.save(new RuleAudit("FIELD_METADATA", field.fieldCode, "CREATE", "system", null, write(json, field)));
            }
        };
    }

    /** 字段说明里的命中原因码（规范 6.2 第 1–7 条）。 */
    static String reasonCode(String code) {
        return switch (code) {
            case "beneficiaryCountryRestricted", "orderingCountryRestricted", "intermediaryCountryRestricted" -> "RESTRICTED_COUNTRY";
            case "directorUboNationalityRestricted" -> "RESTRICTED_NATIONALITY";
            case "beneficiaryRegionRestricted" -> "RESTRICTED_REGION";
            case "currencyRestricted" -> "RESTRICTED_CURRENCY";
            case "purposeRestricted" -> "RESTRICTED_PURPOSE";
            default -> throw new IllegalArgumentException(code);
        };
    }

    private static List<Map<String, Object>> visible(BusinessFunction handler) {
        List<Map<String, Object>> parameters = new ArrayList<>();
        for (BusinessFunction.Parameter p : handler.parameters())
            parameters.add(Map.of("code", p.code(), "type", p.type(), "source", p.source(), "required", p.required(),
                    "defaultPath", p.defaultPath() == null ? "" : p.defaultPath(), "label", p.label() == null ? "" : p.label()));
        return parameters;
    }

    private static String write(ObjectMapper json, Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("审计序列化失败", ex);
        }
    }
}
