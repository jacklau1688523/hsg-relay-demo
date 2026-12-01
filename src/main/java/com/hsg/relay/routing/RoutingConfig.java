package com.hsg.relay.routing;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/**
 * All monetary balances are in their named currency; limits and targets are USD equivalents.
 */
public record RoutingConfig(Map<String, BigDecimal> hkdRates, List<Reach> reaches, List<Balance> balances,
                            List<Fee> fees, List<FxWindow> fxWindows, List<Preference> preferences,
                            List<Agreement> agreements,
                            List<Weight> weights, Map<String, BigDecimal> todayUsd, Map<String, BigDecimal> monthUsd,
                            Map<String, Long> monthCount, List<LocalDate> hongKongHolidays,
                            Map<String, String> c9TargetMetrics) {
    public RoutingConfig {
        // 旧配置没有 C9 评分指标选择，读取时视作空（由 C9 按协议配置推断，无法推断时报错）
        if (c9TargetMetrics == null) c9TargetMetrics = Map.of();
    }

    /** 改造前的 13 参形态（不含 C9 评分指标选择），供既有调用方使用。 */
    public RoutingConfig(Map<String, BigDecimal> hkdRates, List<Reach> reaches, List<Balance> balances, List<Fee> fees,
                         List<FxWindow> fxWindows, List<Preference> preferences, List<Agreement> agreements, List<Weight> weights,
                         Map<String, BigDecimal> todayUsd, Map<String, BigDecimal> monthUsd, Map<String, Long> monthCount,
                         List<LocalDate> hongKongHolidays) {
        this(hkdRates, reaches, balances, fees, fxWindows, preferences, agreements, weights, todayUsd, monthUsd, monthCount, hongKongHolidays, Map.of());
    }

    public record Reach(String provider, String currency, String country, String region, List<String> bics,
                        List<String> charges,
                        String zone, LocalTime cutoff, int offsetDays, BigDecimal perPaymentUsd, BigDecimal dailyUsd,
                        List<LocalDate> holidays, Boolean enabled, List<String> annualHolidays) {
        public Reach {
            // 旧配置没有 annualHolidays，读取时视作空列表。
            if (annualHolidays == null) annualHolidays = List.of();
        }

        public Reach(String provider, String currency, String country, String region, List<String> bics,
                     List<String> charges, String zone, LocalTime cutoff, int offsetDays,
                     BigDecimal perPaymentUsd, BigDecimal dailyUsd, List<LocalDate> holidays, Boolean enabled) {
            this(provider, currency, country, region, bics, charges, zone, cutoff, offsetDays,
                    perPaymentUsd, dailyUsd, holidays, enabled, List.of());
        }

        public boolean active() {
            return !Boolean.FALSE.equals(enabled);
        }
    }

    public RoutingConfig withReaches(List<Reach> rows) {
        return new RoutingConfig(hkdRates, rows, balances, fees, fxWindows, preferences, agreements, weights, todayUsd, monthUsd, monthCount, hongKongHolidays, c9TargetMetrics);
    }

    public RoutingConfig withBalances(List<Balance> rows) {
        return new RoutingConfig(hkdRates, reaches, rows, fees, fxWindows, preferences, agreements, weights, todayUsd, monthUsd, monthCount, hongKongHolidays, c9TargetMetrics);
    }

    public RoutingConfig withFees(List<Fee> rows) {
        return new RoutingConfig(hkdRates, reaches, balances, rows, fxWindows, preferences, agreements, weights, todayUsd, monthUsd, monthCount, hongKongHolidays, c9TargetMetrics);
    }

    public RoutingConfig withFxWindows(List<FxWindow> rows) {
        return new RoutingConfig(hkdRates, reaches, balances, fees, rows, preferences, agreements, weights, todayUsd, monthUsd, monthCount, hongKongHolidays, c9TargetMetrics);
    }

    public RoutingConfig withPreferences(List<Preference> rows) {
        return new RoutingConfig(hkdRates, reaches, balances, fees, fxWindows, rows, agreements, weights, todayUsd, monthUsd, monthCount, hongKongHolidays, c9TargetMetrics);
    }

    public RoutingConfig withTodayUsd(Map<String, BigDecimal> rows) {
        return new RoutingConfig(hkdRates, reaches, balances, fees, fxWindows, preferences, agreements, weights, rows, monthUsd, monthCount, hongKongHolidays, c9TargetMetrics);
    }

    public RoutingConfig withAgreements(List<Agreement> rows) {
        return new RoutingConfig(hkdRates, reaches, balances, fees, fxWindows, preferences, rows, weights, todayUsd, monthUsd, monthCount, hongKongHolidays, c9TargetMetrics);
    }

    public RoutingConfig withC9TargetMetrics(Map<String, String> selected) {
        return new RoutingConfig(hkdRates, reaches, balances, fees, fxWindows, preferences, agreements, weights, todayUsd, monthUsd, monthCount, hongKongHolidays, selected);
    }

    public record Balance(String provider, String currency, BigDecimal balance, BigDecimal reserved) {
    }

    public record Fee(String provider, String currency, String charge, String feeCurrency, BigDecimal fixed,
                      BigDecimal rate,
                      BigDecimal minimum, BigDecimal maximum, BigDecimal cable, BigDecimal intermediary) {
    }

    public record FxWindow(String provider, String debit, String payment, List<String> days, LocalTime start,
                           LocalTime end,
                           BigDecimal spreadBps, BigDecimal extraBps, BigDecimal maxUsd) {
    }

    public record Preference(String provider, String currency, String country, String region, BigDecimal minUsd,
                             BigDecimal maxUsd,
                             String paymentType, String segment, int points) {
    }

    public record Agreement(String provider, String metric, BigDecimal monthlyTarget) {
    }

    public record Weight(String paymentType, String segment, int cost, int speed, int preference, int agreement) {
    }
}
