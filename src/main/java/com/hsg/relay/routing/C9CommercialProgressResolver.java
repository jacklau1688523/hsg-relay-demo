package com.hsg.relay.routing;

import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.hsg.relay.routing.RoutingConfig.Agreement;

/**
 * C9 商业协议履约进度的解析器：为一次决策里的某个候选合作方，取齐 C9 评分条件要用的全部元数据（目标、MTD、应完成进度、是否达标、是否落后）。
 * <p>取数规则：
 * <ol>
 *   <li>月份与日期来自<b>本次决策时间</b>（Asia/Hong_Kong），不读当前时钟；</li>
 *   <li>目标来自合作方商业协议配置（{@code RoutingConfig.agreements}，合作方详情维护）。评分指标由 {@code RoutingConfig.c9TargetMetrics}
 *       显式选择；没有选择时只有一种指标就用它；金额、笔数两种目标都有而没有选择 → 报错，不擅自组合两个目标；</li>
 *   <li>月度目标 ≤ 0 视为没有有效目标：hasMonthlyTarget = false，其余字段为 null（不适用，不是缺失）；</li>
 *   <li>MTD 来自共享交易统计（{@link CommercialMtdService}），由调用方传入本次决策的台账快照与路由配置——同一笔决策里各合作方、各候选用同一时间点的数据；</li>
 *   <li>应完成进度 = 目标 × 当月已过天数 / 当月天数（BigDecimal，不舍入）；达标 = MTD ≥ 目标；落后 = MTD &lt; 应完成进度。</li>
 * </ol>
 * 数据源异常（指标无法确定、统计读取失败等）抛异常，由评分执行器记为 ERROR；不会把缺失当成 0 或 false。
 */
@Service
public class C9CommercialProgressResolver {
    public static final String METRIC_AMOUNT = "AMOUNT", METRIC_COUNT = "COUNT";
    public static final Set<String> METRICS = Set.of(METRIC_AMOUNT, METRIC_COUNT);
    public static final ZoneId HKT = ZoneId.of("Asia/Hong_Kong");
    public static final String TARGET_SOURCE = "合作方商业协议配置（RoutingConfig.agreements）";
    private static final MathContext MC = MathContext.DECIMAL128;

    /** 单个指标的进度。 */
    public record MetricProgress(String metric, BigDecimal monthlyTarget, BigDecimal mtdActual, BigDecimal expectedProgress,
                                 Boolean targetReached, Boolean progressBehind) {
    }

    /**
     * 一个合作方在本次决策时间点的 C9 元数据。没有有效目标时 hasMonthlyTarget = false，metric 之后的字段为 null。
     * mtdSource / statsCutoff 说明 MTD 的来源与统计截止时间。
     */
    public record Progress(String providerCode, ZonedDateTime decisionTime, LocalDate date, int dayOfMonth, int daysInMonth, String monthKey,
                           boolean hasMonthlyTarget, String targetMetric, BigDecimal monthlyTarget, BigDecimal mtdActual,
                           BigDecimal expectedProgress, Boolean targetReached, Boolean progressBehind,
                           String targetSource, String mtdSource, ZonedDateTime statsCutoff, long statsCount,
                           List<MetricProgress> agreements) {
        /** 评分条件的输入字段（与元数据字段库的编码一致）。无目标时不适用的字段为 null。 */
        public Map<String, Object> variables() {
            Map<String, Object> vars = new java.util.LinkedHashMap<>();
            vars.put(C9ScoreService.FIELD_TARGET_METRIC, targetMetric);
            vars.put(C9ScoreService.FIELD_HAS_TARGET, hasMonthlyTarget);
            vars.put(C9ScoreService.FIELD_TARGET, monthlyTarget);
            vars.put(C9ScoreService.FIELD_MTD, mtdActual);
            vars.put(C9ScoreService.FIELD_EXPECTED, expectedProgress);
            vars.put(C9ScoreService.FIELD_REACHED, targetReached);
            vars.put(C9ScoreService.FIELD_BEHIND, progressBehind);
            return java.util.Collections.unmodifiableMap(vars);
        }
    }

    public Progress resolve(RoutingConfig cfg, String providerCode, ZonedDateTime decisionTime, CommercialMtdService.Snapshot stats) {
        if (providerCode == null || providerCode.isBlank()) throw new IllegalArgumentException("合作方编码必填");
        if (decisionTime == null) throw new IllegalArgumentException("决策时间必填");
        if (stats == null) throw new IllegalStateException("MTD 统计快照缺失，无法解析履约进度");
        ZonedDateTime at = decisionTime.withZoneSameInstant(HKT);
        LocalDate date = at.toLocalDate();
        String monthKey = CommercialMtdService.monthKey(at);
        List<Agreement> saved = cfg.agreements() == null ? List.of() : cfg.agreements().stream().filter(a -> a.provider().equals(providerCode)).toList();
        String metric = selectMetric(cfg, providerCode, saved);
        if (metric == null)
            return new Progress(providerCode, at, date, date.getDayOfMonth(), date.lengthOfMonth(), monthKey, false, null, null, null, null, null, null,
                    TARGET_SOURCE, null, at, 0, List.of());
        Agreement agreement = saved.stream().filter(a -> a.metric().equals(metric)).findFirst().orElseThrow();
        BigDecimal target = agreement.monthlyTarget();
        if (target == null || target.signum() <= 0)
            return new Progress(providerCode, at, date, date.getDayOfMonth(), date.lengthOfMonth(), monthKey, false, null, null, null, null, null, null,
                    TARGET_SOURCE, null, at, 0, List.of());
        CommercialMtdService.Stats st = stats.monthToDate(providerCode, monthKey, at);
        BigDecimal actual = METRIC_COUNT.equals(metric) ? BigDecimal.valueOf(st.transactionCount()) : st.amountUsd();
        if (actual == null) throw new IllegalStateException("合作方 " + providerCode + " 的 MTD 统计缺失（" + metric + "），不能当作 0");
        MetricProgress main = metricProgress(metric, target, actual, date);
        return new Progress(providerCode, at, date, date.getDayOfMonth(), date.lengthOfMonth(), monthKey, true, metric, target, actual,
                main.expectedProgress(), main.targetReached(), main.progressBehind(), TARGET_SOURCE, st.source(), st.cutoff(), st.transactionCount(),
                List.of(main));
    }

    /** 应完成进度 = 目标 × 当月已过天数 / 当月天数（不舍入；daysInMonth ≥ 28，不会除以 0）。 */
    public static BigDecimal expectedProgress(BigDecimal target, LocalDate date) {
        if (target == null) throw new IllegalArgumentException("月度目标不可为空");
        int days = date.lengthOfMonth();
        if (days <= 0) throw new IllegalStateException("当月天数无效：" + date);
        return target.multiply(BigDecimal.valueOf(date.getDayOfMonth()), MC).divide(BigDecimal.valueOf(days), MC);
    }

    /** 单个指标的达标 / 落后判断：比较用满精度，不先舍入。 */
    public static MetricProgress metricProgress(String metric, BigDecimal target, BigDecimal actual, LocalDate date) {
        if (target == null || target.signum() <= 0) throw new IllegalArgumentException("月度目标必须大于 0");
        if (actual == null) throw new IllegalArgumentException("MTD 实际值不可为空");
        BigDecimal expected = expectedProgress(target, date);
        boolean reached = actual.compareTo(target) >= 0;
        boolean behind = actual.compareTo(expected) < 0;
        return new MetricProgress(metric, target, actual, expected, reached, behind);
    }

    /**
     * C9 评分指标的选择：显式选择（c9TargetMetrics）优先；没有选择时只有一种协议指标就用它；
     * 金额、笔数都有而没有选择 → 报错（不允许用 OR / AND / 最大最小分组合两个目标）。
     */
    public static String selectMetric(RoutingConfig cfg, String providerCode, List<Agreement> saved) {
        Map<String, String> selected = cfg.c9TargetMetrics() == null ? Map.of() : cfg.c9TargetMetrics();
        String explicit = selected.get(providerCode);
        if (explicit != null) {
            if (!METRICS.contains(explicit)) throw new IllegalStateException("合作方 " + providerCode + " 的 C9 评分指标配置无效：" + explicit);
            if (saved.stream().noneMatch(a -> a.metric().equals(explicit)))
                throw new IllegalStateException("合作方 " + providerCode + " 选择的 C9 评分指标 " + explicit + " 没有对应的商业协议");
            return explicit;
        }
        List<String> metrics = saved.stream().map(Agreement::metric).filter(METRICS::contains).distinct().toList();
        if (metrics.size() > 1)
            throw new IllegalStateException("合作方 " + providerCode + " 同时配置了金额目标和笔数目标，请先在合作方详情的「商业协议与月度进度」选择 C9 评分指标");
        return metrics.isEmpty() ? null : metrics.get(0);
    }
}
