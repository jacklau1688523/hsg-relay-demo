package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.repo.ProviderRepository;
import com.hsg.relay.routing.C9CommercialProgressResolver.Progress;
import com.hsg.relay.service.ScoreRuleEngine;
import com.hsg.relay.service.ScoreRuleService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * C9 商业协议履约评分执行器（SCORE / FIRST_MATCH，复用 C5 的评分组机制）。每个候选路由调用一次：
 * <ol>
 *   <li>取决策时间生效的已发布 C9 评分规则版本；没有生效版本时不算分（NOT_PUBLISHED，由路由执行器决定是否回退旧口径）；</li>
 *   <li>C9 的元数据（{@link C9CommercialProgressResolver} 解析的商业协议进度）作为条件输入字段；</li>
 *   <li>交给 {@link ScoreRuleEngine}：按顺序判断已启用的评分组，第一个命中的给出分数；没有组命中是配置异常（NOT_MATCHED，不默认 100 / 50）；</li>
 *   <li>元数据取数或条件求值出错记为 ERROR（score 为 null），不当成未命中。</li>
 * </ol>
 * C9 只打分：不过滤候选，分数参与综合评分（W4）。
 */
@Service
public class C9ScoreService {
    public static final String RULE_CODE = "C9";
    public static final ZoneId HKT = ZoneId.of("Asia/Hong_Kong");

    public static final String FIELD_TARGET_METRIC = "c9TargetMetric", FIELD_HAS_TARGET = "c9HasMonthlyTarget", FIELD_TARGET = "c9MonthlyTarget",
            FIELD_MTD = "c9MtdActual", FIELD_EXPECTED = "c9ExpectedProgress", FIELD_REACHED = "c9TargetReached", FIELD_BEHIND = "c9ProgressBehind";

    /** 评分条件可以引用的输入字段（与元数据字段库的编码一致），全部由履约进度解析器一次算出。 */
    public static final Set<String> INPUT_FIELDS = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(
            FIELD_TARGET_METRIC, FIELD_HAS_TARGET, FIELD_TARGET, FIELD_MTD, FIELD_EXPECTED, FIELD_REACHED, FIELD_BEHIND)));

    /**
     * 发布前穷举覆盖范围用的取值：三个布尔字段取 true / false（8 种组合必须都有评分组命中，删除一个分支会报覆盖缺口）；
     * 金额类字段取代表性档位，指标取 AMOUNT / COUNT。
     */
    public static final Map<String, List<Object>> PROBE_DOMAIN = probeDomain();

    /** 模拟试算输入：合作方与决策时间必填；目标类型 / 月度目标 / MTD 实际值为可选的临时覆盖（只用于试算，不写入任何数据）。 */
    public record Input(String providerCode, ZonedDateTime at, String targetMetric, BigDecimal monthlyTarget, BigDecimal mtdActual) {
        public boolean overriding() {
            return targetMetric != null || monthlyTarget != null || mtdActual != null;
        }

        public LocalDateTime decisionTime(Clock clock) {
            return (at == null ? ZonedDateTime.now(clock) : at).withZoneSameInstant(HKT).toLocalDateTime();
        }
    }

    /** 模拟试算结果：解析出的全部元数据（含来源）、评分结果、规则来源（草稿 / 已发布 / 历史回放）。只读。 */
    public record Simulation(Input input, Progress progress, boolean overridden, ScoreResult score, boolean draft, boolean replay,
                             String source, String note) {
    }

    private final ScoreRuleService rules;
    private final ScoreRuleEngine engine;
    private final Clock clock;
    private final ProviderRepository providers;
    private final C9CommercialProgressResolver resolver;
    private final CommercialMtdService mtd;
    // 已发布版本只增不改，编译结果按「规则编码:版本号:规则内容」缓存
    private final Map<String, ScoreRuleEngine.Prepared> compiled = new ConcurrentHashMap<>();

    public C9ScoreService(ScoreRuleService rules, ScoreRuleEngine engine, Clock clock, ProviderRepository providers,
                          C9CommercialProgressResolver resolver, CommercialMtdService mtd) {
        this.rules = rules;
        this.engine = engine;
        this.clock = clock;
        this.providers = providers;
        this.resolver = resolver;
        this.mtd = mtd;
    }

    /** 用决策时间生效的已发布版本评分（路由执行用；rule 由调用方取好，同一笔决策只取一次）。 */
    public ScoreResult evaluate(Progress progress, ScoreRuleService.PublishedView rule) {
        Map<String, Object> details = new LinkedHashMap<>();
        Integer version = rule == null ? null : rule.version();
        String provider = progress == null ? null : progress.providerCode();
        try {
            if (progress == null) throw new IllegalArgumentException("履约进度不可为空");
            details.putAll(progress.variables());
            details.put("dayOfMonth", progress.dayOfMonth());
            details.put("daysInMonth", progress.daysInMonth());
            details.put("monthKey", progress.monthKey());
            details.put("decisionTime", progress.decisionTime().toString());
            details.put("targetSource", progress.targetSource());
            details.put("mtdSource", progress.mtdSource());
            details.put("statsCutoff", progress.statsCutoff() == null ? null : progress.statsCutoff().toString());
            if (rule == null)
                return new ScoreResult(RULE_CODE, "NOT_PUBLISHED", null, null, null, List.of(),
                        "没有在决策时间 " + progress.decisionTime() + " 生效的已发布 C9 评分规则版本，未按评分规则给出履约分数", details);
            if (!RULE_CODE.equals(rule.rule().ruleCode()) || ScoreRuleEngine.isSumMatch(rule.rule()))
                throw new IllegalStateException("评分规则版本不属于 C9 首个命中评分（FIRST_MATCH）");
            RuleExecutionContext context = RuleExecutionContext.of(RULE_CODE, contextValues(progress), progress.decisionTime().toLocalDateTime());
            ScoreResult score = engine.evaluate(prepare(rule), progress.variables(), context, group -> group.appliesTo(progress.providerCode()));
            details.putAll(score.details());
            return new ScoreResult(RULE_CODE, score.status(), score.score(), score.matchedGroupCode(), rule.version(), score.groups(), score.message(), details);
        } catch (RuntimeException ex) {
            String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            return new ScoreResult(RULE_CODE, "ERROR", null, null, version, List.of(),
                    "合作方 " + provider + " 的 C9 元数据解析或评分执行出错，未给出分数：" + reason, details);
        }
    }

    /** 解析履约进度并用决策时间生效的已发布版本评分（页面展示用）。 */
    public ScoreResult evaluate(RoutingConfig cfg, String providerCode, ZonedDateTime decisionTime) {
        return evaluate(cfg, providerCode, decisionTime, mtd.snapshot(decisionTime), rules.effectiveAt(RULE_CODE, decisionTime.withZoneSameInstant(HKT).toLocalDateTime()));
    }

    /**
     * 路由执行用：从本次决策的台账快照解析履约进度再评分。解析失败（指标无法确定、统计读取失败等）记为 ERROR、不给分，
     * 不会把缺失当成 0 / false，也不会当成未命中。
     */
    public ScoreResult evaluate(RoutingConfig cfg, String providerCode, ZonedDateTime decisionTime, CommercialMtdService.Snapshot stats, ScoreRuleService.PublishedView rule) {
        try {
            return evaluate(resolver.resolve(cfg, providerCode, decisionTime, stats), rule);
        } catch (RuntimeException ex) {
            String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            return new ScoreResult(RULE_CODE, "ERROR", null, null, rule == null ? null : rule.version(), List.of(),
                    "合作方 " + providerCode + " 的 C9 元数据解析出错，未给出分数：" + reason, Map.of());
        }
    }

    /** 页面「校验规则」/ 发布：与发布同一套检查（覆盖缺口、永不命中的评分组、适用合作方编码）。 */
    public ScoreRuleEngine.PublishCheck check(JsonNode rule) {
        return rules.check(rule, RULE_CODE, INPUT_FIELDS, PROBE_DOMAIN, providerCodes());
    }

    public Set<String> providerCodes() {
        return providers.findAll().stream().map(p -> p.code).collect(java.util.stream.Collectors.toSet());
    }

    /** 用页面上的草稿试算：只做结构校验和编译，草稿不需要已保存。 */
    public Simulation simulateDraft(Input input, JsonNode rule, RoutingConfig cfg) {
        requireFirstMatch(rule);
        ScoreRule draft = rules.draftRule(rule, RULE_CODE, INPUT_FIELDS);
        Input in = validate(input);
        Resolved r = resolve(in, cfg);
        ScoreResult score;
        try {
            score = engine.evaluate(engine.compile(draft, 0, INPUT_FIELDS), r.progress().variables(),
                    RuleExecutionContext.of(RULE_CODE, contextValues(r.progress()), r.progress().decisionTime().toLocalDateTime()),
                    group -> group.appliesTo(r.progress().providerCode()));
        } catch (RuntimeException ex) {
            score = error(r.progress(), null, ex);
        }
        return new Simulation(in, r.progress(), r.overridden(), score, true, false, "当前页面草稿（未发布）", NOTE);
    }

    /** C9 的评分规则必须是首个命中：页面提交 SUM_MATCH（C8 的匹配方式）直接拒绝。 */
    public static void requireFirstMatch(JsonNode rule) {
        if (rule == null || rule.isNull()) throw new IllegalArgumentException("评分规则不能为空");
        if (!ScoreRuleEngine.MATCH_MODE.equals(rule.path("matchMode").asText()))
            throw new IllegalArgumentException("C9 评分规则的匹配方式必须为 " + ScoreRuleEngine.MATCH_MODE + "（首个命中）");
    }

    /** 用指定已发布版本回放试算。 */
    public Simulation replay(Input input, int version, RoutingConfig cfg) {
        Input in = validate(input);
        Resolved r = resolve(in, cfg);
        return new Simulation(in, r.progress(), r.overridden(), evaluate(r.progress(), rules.version(RULE_CODE, version)), false, true,
                "历史版本 v" + version + "（回放）", NOTE);
    }

    /** 用决策时间生效的已发布版本试算。 */
    public Simulation simulate(Input input, RoutingConfig cfg) {
        Input in = validate(input);
        Resolved r = resolve(in, cfg);
        LocalDateTime at = in.decisionTime(clock);
        var published = rules.effectiveAt(RULE_CODE, at);
        return new Simulation(in, r.progress(), r.overridden(), evaluate(r.progress(), published), false, false,
                published == null ? "无已发布版本" : "已发布版本 v" + published.version(), NOTE);
    }

    private record Resolved(Progress progress, boolean overridden) {
    }

    /** 解析履约进度；试算输入里有覆盖项时按覆盖值生成进度（只在内存里，不写任何数据）。 */
    private Resolved resolve(Input in, RoutingConfig cfg) {
        ZonedDateTime at = in.at() == null ? ZonedDateTime.now(clock) : in.at();
        Progress real = resolver.resolve(cfg, in.providerCode(), at, mtd.snapshot(at));
        if (!in.overriding()) return new Resolved(real, false);
        String metric = in.targetMetric() != null ? in.targetMetric() : real.targetMetric();
        if (in.monthlyTarget() != null && metric == null)
            throw new IllegalArgumentException("覆盖月度目标时请同时选择目标类型（合作方没有已配置的协议指标）");
        if (metric == null) return new Resolved(real, false);
        if (!C9CommercialProgressResolver.METRICS.contains(metric)) throw new IllegalArgumentException("目标类型应为 AMOUNT 或 COUNT");
        BigDecimal target = in.monthlyTarget() != null ? in.monthlyTarget()
                : real.hasMonthlyTarget() && metric.equals(real.targetMetric()) ? real.monthlyTarget() : null;
        if (target == null)
            throw new IllegalArgumentException("合作方没有 " + metric + " 的月度目标，请填写覆盖的月度目标");
        if (target.signum() < 0) throw new IllegalArgumentException("月度目标必须非负");
        if (target.signum() == 0)
            return new Resolved(new Progress(real.providerCode(), real.decisionTime(), real.date(), real.dayOfMonth(), real.daysInMonth(), real.monthKey(),
                    false, null, null, null, null, null, null, "试算覆盖（月度目标 0 = 无目标）", null, real.statsCutoff(), 0, List.of()), true);
        BigDecimal actual = in.mtdActual() != null ? in.mtdActual()
                : metric.equals(real.targetMetric()) && real.mtdActual() != null ? real.mtdActual() : null;
        if (actual == null) {
            var stats = mtd.snapshot(at).monthToDate(real.providerCode(), real.monthKey(), real.decisionTime());
            actual = C9CommercialProgressResolver.METRIC_COUNT.equals(metric) ? BigDecimal.valueOf(stats.transactionCount()) : stats.amountUsd();
        }
        var mp = C9CommercialProgressResolver.metricProgress(metric, target, actual, real.date());
        return new Resolved(new Progress(real.providerCode(), real.decisionTime(), real.date(), real.dayOfMonth(), real.daysInMonth(), real.monthKey(),
                true, metric, target, actual, mp.expectedProgress(), mp.targetReached(), mp.progressBehind(),
                in.monthlyTarget() != null ? "试算覆盖" : real.targetSource(), in.mtdActual() != null ? "试算覆盖（未写入 MTD）" : real.mtdSource(),
                real.statsCutoff(), real.statsCount(), List.of(mp)), true);
    }

    private ScoreResult error(Progress progress, Integer version, RuntimeException ex) {
        String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        return new ScoreResult(RULE_CODE, "ERROR", null, null, version, List.of(), "C9 评分执行出错，未给出分数：" + reason, progress.variables());
    }

    /** 试算输入的页面级校验。 */
    public static Input validate(Input in) {
        if (in == null) throw new IllegalArgumentException("模拟请求必填");
        if (in.providerCode() == null || in.providerCode().isBlank()) throw new IllegalArgumentException("合作方必填");
        if (in.targetMetric() != null && !C9CommercialProgressResolver.METRICS.contains(in.targetMetric()))
            throw new IllegalArgumentException("目标类型应为 AMOUNT（金额）或 COUNT（笔数）");
        if (in.monthlyTarget() != null && in.monthlyTarget().signum() < 0) throw new IllegalArgumentException("月度目标必须非负");
        if (in.mtdActual() != null && in.mtdActual().signum() < 0) throw new IllegalArgumentException("MTD 实际值必须非负");
        if (in.mtdActual() != null && in.targetMetric() == null)
            throw new IllegalArgumentException("覆盖 MTD 实际值时请选择目标类型（金额或笔数）");
        return new Input(in.providerCode().trim(), in.at(), in.targetMetric(), in.monthlyTarget(), in.mtdActual());
    }

    private ScoreRuleEngine.Prepared prepare(ScoreRuleService.PublishedView rule) {
        return compiled.computeIfAbsent(RULE_CODE + ":" + rule.version() + ":" + rule.rule().hashCode(),
                key -> engine.compile(rule.rule(), rule.version(), INPUT_FIELDS));
    }

    /** 履约进度 → 规则执行上下文的受控路径（与 RuleExecutionContext.C9_PATHS 一致）。 */
    static Map<String, Object> contextValues(Progress progress) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("candidate.providerCode", progress.providerCode());
        return values;
    }

    static final String NOTE = "C9 为履约打分项：按顺序判断已启用的评分组，第一个命中的给出分数（默认 0 / 50 / 100），没有组命中是配置异常，不默认给分；"
            + "候选不会因 C9 被剔除，分数按 W4 权重参与综合评分。金额与进度均按 BigDecimal 满精度比较。";

    private static Map<String, List<Object>> probeDomain() {
        Map<String, List<Object>> domain = new LinkedHashMap<>();
        domain.put(FIELD_TARGET_METRIC, List.of("AMOUNT", "COUNT"));
        domain.put(FIELD_HAS_TARGET, List.of(Boolean.TRUE, Boolean.FALSE));
        domain.put(FIELD_REACHED, List.of(Boolean.TRUE, Boolean.FALSE));
        domain.put(FIELD_BEHIND, List.of(Boolean.TRUE, Boolean.FALSE));
        for (String f : List.of(FIELD_TARGET, FIELD_MTD, FIELD_EXPECTED))
            domain.put(f, List.of(BigDecimal.ZERO, new BigDecimal("1000"), new BigDecimal("10000"), new BigDecimal("100000"), new BigDecimal("1000000")));
        return Collections.unmodifiableMap(domain);
    }
}
