package com.hsg.relay.config;

import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.repo.BusinessFunctionRepository;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * C2 全局附加条件用的「普通字段」（请求输入 / 由执行器按本次交易填值），用于配置合作方限制（规范 6.2 第 1–7 条）：
 * <ul>
 *   <li>{@code beneficiaryCountry} 受益人国家：受益行国家与受益人地址国家（两个都有时用逗号连接）；</li>
 *   <li>{@code directorUboNationality} 董事 / UBO 国籍：客户全部董事与 UBO 的国籍（多个用逗号连接）；</li>
 *   <li>{@code currency} 币种：交易币种与扣账币种（不同时用逗号连接）。</li>
 * </ul>
 * 受益人地区、中间行国家、付款客户 / 发起方国家、交易用途沿用已有的交易字段（beneficiaryRegion、intermediaryCountry、
 * orderingCountry / clientCountry、purpose）。多值字段配「属于 / 不属于」时按任一值判断，见 ExpressionService 的 IN / NOT_IN。
 * <p>启动时同时清理早期版本登记的 7 个「xxxRestricted」函数绑定字段及同名函数（已被普通字段取代；
 * 被改成请求输入的同名字段也一并删除，因为编码要留给普通字段）。幂等；每补 / 删一条写一行审计。
 */
@Configuration
public class C2TransactionFieldSeed {
    /** 早期版本登记的函数绑定字段（= 函数编码）。 */
    static final List<String> LEGACY = List.of("beneficiaryCountryRestricted", "directorUboNationalityRestricted", "beneficiaryRegionRestricted",
            "orderingCountryRestricted", "intermediaryCountryRestricted", "currencyRestricted", "purposeRestricted");

    /** 普通字段：编码、名称、可选值来源字段（沿用该字段在元数据中心的可选值）。 */
    private record Spec(String code, String name, String optionsFrom, String description) {
    }

    static final List<Spec> SPECS = List.of(
            new Spec("beneficiaryCountry", "受益人国家", "beneficiaryBankCountry",
                    "本次交易填值：受益行国家与受益人地址国家（两个都有时用逗号连接）。配「属于 / 不属于」按任一值判断。对应 C2 规范第 1 条。"),
            new Spec("directorUboNationality", "董事/UBO 国籍", "beneficiaryBankCountry",
                    "This transaction is being valued.：The nationalities of all the UBOs and all the DIRECTORS of the paying customer"),
            new Spec("currency", "币种", "paymentCurrency",
                    "本次交易填值：交易币种与扣账币种（不同时用逗号连接）。配「属于 / 不属于」按任一值判断。对应第 6 条。"));

    @Bean
    ApplicationListener<ApplicationReadyEvent> seedC2TransactionFields(FieldDefinitionRepository fields, BusinessFunctionRepository functions,
                                                                      RuleAuditRepository audit) {
        return event -> {
            for (String code : LEGACY) {
                var function = functions.findById(code).orElse(null);
                if (function != null) {
                    functions.delete(function);
                    audit.save(new RuleAudit("BUSINESS_FUNCTION", code, "DELETE", "system", function.functionName, null));
                }
                var field = fields.findById(code).orElse(null);
                if (field != null) {
                    fields.delete(field);
                    audit.save(new RuleAudit("FIELD_METADATA", code, "DELETE", "system", field.fieldName + "（改用普通字段配置合作方限制）", null));
                }
            }
            for (Spec spec : SPECS) {
                if (fields.existsById(spec.code())) continue;
                String options = fields.findById(spec.optionsFrom()).map(f -> f.valueOptions == null ? "" : f.valueOptions).orElse("");
                FieldDefinition field = new FieldDefinition(spec.code(), spec.name(), "ENUM", "EQ,NE,IN,NOT_IN", "C2", options);
                field.description = spec.description();
                fields.save(field);
                audit.save(new RuleAudit("FIELD_METADATA", field.fieldCode, "CREATE", "system", null, field.fieldName));
            }
        };
    }
}
