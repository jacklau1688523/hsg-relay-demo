package com.hsg.relay.routing;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;

/**
 * 元数据字段 providerTodayUsedUsd / providerProjectedDailyUsedUsd 的解析器（C6 交易限额，CANDIDATE 作用域）。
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
    public static final String DAILY_USAGE_KEY = "c6.dailyUsage";
    private static final MathContext MC = MathContext.DECIMAL128;

    @Override
    public String resolverCode() {
        return RESOLVER_CODE;
    }

    @Override
    public Object resolve(String fieldCode, RuleExecutionContext context) {
        if (!FIELD_TODAY_USED.equals(fieldCode) && !FIELD_PROJECTED.equals(fieldCode))
            throw new IllegalArgumentException("字段解析器 " + RESOLVER_CODE + " 不支持字段 " + fieldCode);
        if (context == null || context.data(DAILY_USAGE_KEY) == null)
            throw new IllegalStateException("C6 当日累计金额尚未加载（执行器未提供统计数据），不能按 0 处理");
        BigDecimal todayUsed = ((CommercialMtdService.Snapshot.DailyUsage) context.data(DAILY_USAGE_KEY)).todayUsedUsd();
        if (todayUsed == null) throw new IllegalStateException("C6 当日累计金额为空，不能按 0 处理");
        if (FIELD_TODAY_USED.equals(fieldCode)) return todayUsed;
        BigDecimal amount = context.value("transaction.amountUsd") == null ? null : (BigDecimal) context.value("transaction.amountUsd");
        if (amount == null) throw new IllegalStateException("本笔美元等价金额未提供，无法计算预计累计");
        return todayUsed.add(amount, MC);
    }
}
