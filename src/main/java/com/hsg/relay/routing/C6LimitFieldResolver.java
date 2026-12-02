package com.hsg.relay.routing;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Set;

/**
 * 元数据字段 providerTodayUsedUsd / providerProjectedDailyUsedUsd / transactionAmountUsd 的解析器（C6 交易限额）。
 * <p>当日累计由 C6 执行器在本次求值前放进请求级缓存（键 {@link #DAILY_USAGE_KEY}，{@link CommercialMtdService.Snapshot.DailyUsage}），
 * 合作方取自候选路由。这里不查库、不默认 0：缓存里没有累计数据（执行器没有提供、或读取失败）就直接报错，由执行器按「评估失败」阻断。
 * <p>预计累计 = 当日累计 + 本笔美元等价金额（BigDecimal）。当日累计不含本笔自身（执行器按 paymentId 剔除、台账写入发生在评估之后），
 * 所以不会重复相加。
 */
@Component
public class C6LimitFieldResolver implements FieldValueResolver {
    public static final String RESOLVER_CODE = "c6LimitFieldResolver";
    public static final String FIELD_TODAY_USED = "providerTodayUsedUsd";
    public static final String FIELD_PROJECTED = "providerProjectedDailyUsedUsd";
    public static final String FIELD_AMOUNT = "amountUsd";
    /** 本笔交易美元等价金额（CONTEXT 作用域）：取自本次评估的输入，与当日累计快照同属一次决策。 */
    public static final String FIELD_TXN_AMOUNT = "transactionAmountUsd";
    public static final String DAILY_USAGE_KEY = "c6.dailyUsage";
    /** 适用范围字段（条件树里的范围条件）：取自本次评估输入的交易要素；未上送时取值为空串（与任何非空条件值都不相等）。 */
    public static final String FIELD_CURRENCY = "txnPaymentCurrency", FIELD_COUNTRY = "txnBeneficiaryBankCountry", FIELD_REGION = "txnBeneficiaryRegion",
            FIELD_BIC8 = "txnBeneficiaryBankBic8", FIELD_CHARGE = "txnChargeOption";
    public static final Set<String> SCOPE_FIELDS = Set.of(FIELD_CURRENCY, FIELD_COUNTRY, FIELD_REGION, FIELD_BIC8, FIELD_CHARGE);
    private static final MathContext MC = MathContext.DECIMAL128;

    @Override
    public String resolverCode() {
        return RESOLVER_CODE;
    }

    @Override
    public Object resolve(String fieldCode, RuleExecutionContext context) {
        if (SCOPE_FIELDS.contains(fieldCode)) return scopeValue(fieldCode, context);
        if (!FIELD_TODAY_USED.equals(fieldCode) && !FIELD_PROJECTED.equals(fieldCode) && !FIELD_TXN_AMOUNT.equals(fieldCode))
            throw new IllegalArgumentException("字段解析器 " + RESOLVER_CODE + " 不支持字段 " + fieldCode);
        if (context == null || context.data(DAILY_USAGE_KEY) == null)
            throw new IllegalStateException("C6 当日累计金额尚未加载（执行器未提供统计数据），不能按 0 处理");
        BigDecimal todayUsed = ((CommercialMtdService.Snapshot.DailyUsage) context.data(DAILY_USAGE_KEY)).todayUsedUsd();
        if (todayUsed == null) throw new IllegalStateException("C6 当日累计金额为空，不能按 0 处理");
        if (FIELD_TODAY_USED.equals(fieldCode)) return todayUsed;
        Object raw = context.value("transaction.amountUsd");
        BigDecimal amount = raw instanceof BigDecimal decimal ? decimal : null;
        if (FIELD_PROJECTED.equals(fieldCode)) {
            // 旧版派生字段（已含本笔金额）：仅为兼容已保存 / 已发布配置；新的「加法计算」不得再把它与本笔金额相加
            if (amount == null) throw new IllegalStateException("本笔美元等价金额未提供，无法计算预计累计");
            return todayUsed.add(amount, MC);
        }
        if (amount == null) throw new IllegalStateException("本笔交易美元等价金额未提供，不能按 0 处理");
        return amount;
    }

    /** 适用范围字段取值：统一大写；BIC 取前 8 位；未上送的要素返回空串（解析器不接受 null，空串与任何条件值都不相等）。 */
    static String scopeValue(String fieldCode, RuleExecutionContext context) {
        String path = FIELD_CURRENCY.equals(fieldCode) ? "transaction.paymentCurrency" : FIELD_COUNTRY.equals(fieldCode) ? "transaction.beneficiaryBankCountry"
                : FIELD_REGION.equals(fieldCode) ? "transaction.beneficiaryRegion" : FIELD_BIC8.equals(fieldCode) ? "transaction.beneficiaryBankBic" : "transaction.chargeOption";
        Object raw = context == null ? null : context.value(path);
        String text = raw == null ? "" : raw.toString().trim().toUpperCase();
        if (FIELD_BIC8.equals(fieldCode) && text.length() > 8) text = text.substring(0, 8);
        return text;
    }
}
