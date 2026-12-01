package com.hsg.relay.routing;

import com.hsg.relay.domain.Provider;
import com.hsg.relay.repo.ProviderRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.stream.IntStream;

import static com.hsg.relay.routing.RoutingConfig.Agreement;

/**
 * 合作方商业协议（RoutingConfig.agreements）的维护：月度目标、目标类型、C9 评分指标的选择，以及按真实 MTD 展示的进度与 C9 评分。
 * 协议目标只在这里维护一份；C9 评分页（c9.html）只维护评分组，不重复配置目标。MTD 由路由决策台账统计，页面不能再手动回填。
 */
@Service
public class C9Service {
    private final RoutingService routing;
    private final ProviderRepository providers;
    private final CommercialMtdService mtd;
    private final C9CommercialProgressResolver resolver;
    private final C9ScoreService scoring;
    private final com.hsg.relay.service.ScoreRuleService rules;

    public C9Service(RoutingService r, ProviderRepository p, CommercialMtdService mtd, C9CommercialProgressResolver resolver,
                     C9ScoreService scoring, com.hsg.relay.service.ScoreRuleService rules) {
        routing = r;
        providers = p;
        this.mtd = mtd;
        this.resolver = resolver;
        this.scoring = scoring;
        this.rules = rules;
    }

    public static final String RETIRED_MTD = "手动回填 MTD 已停用：C9 的月累计金额与笔数由路由决策台账自动统计（CommercialMtdService），不再接受页面填写。模拟试算请到 C9 页面用临时覆盖验证，不会写入正式数据。";

    /** 一条商业协议及其真实 MTD（当月、按本指标口径）与进度状态。index 是协议在配置里的行号。 */
    public record AgreementView(int index, String provider, String metric, BigDecimal monthlyTarget, BigDecimal mtd, String outcome) {
    }

    /** metricSelection 评分指标的选择来源：EXPLICIT 显式选择 / SINGLE 只有一种协议指标 / AMBIGUOUS 两种都有但未选择（C9 报错）/ NONE 没有协议。 */
    public record RowView(int index, String provider, String name, String status, List<AgreementView> agreements,
                          String targetMetric, String metricSelection, BigDecimal monthUsd, long monthCount, String mtdSource,
                          ZonedDateTime mtdCutoff, String c9Status, Integer c9Score, String c9ScoreGroup, Integer c9RuleVersion, String c9Message) {
    }

    public record Listing(long revision, List<RowView> rows) {
    }

    /** 保存 / 修改一条协议。targetMetric 可选：合作方同时有金额、笔数两种协议时必须给出（C9 评分指标）。 */
    public record Save(Long revision, String provider, String metric, BigDecimal monthlyTarget, String targetMetric) {
    }

    public record Delete(Long revision, String provider, String metric) {
    }

    /** 选择 C9 评分指标（合作方同时配置金额与笔数目标时必选）。 */
    public record Select(Long revision, String provider, String metric) {
    }

    @Deprecated
    public record Mtd(Long revision, String provider, BigDecimal monthUsd, Long monthCount) {
    }

    @Deprecated
    public record DeleteMtd(Long revision, String provider) {
    }

    /** 旧口径试算输入（按配置里旧的手动 MTD 字段逐条判断），仅作改造前后的对照。 */
    public record Input(String providerCode, String metric, BigDecimal monthlyTarget, BigDecimal monthUsd,
                        Long monthCount, ZonedDateTime at) {
    }

    public record Simulation(long revision, String providerCode, List<AgreementView> agreements, BigDecimal monthUsd,
                             long monthCount, C9Calculator.Result calculation, String note) {
    }

    private void requireProvider(String code) {
        if (code == null || code.isBlank() || !providers.existsById(code))
            throw new IllegalArgumentException("合作方不存在");
    }

    public Listing list() {
        return list(routing.config());
    }

    /** 当前配置 + 决策时间（香港当前时间）下的协议、真实 MTD 与 C9 评分。 */
    public Listing list(RoutingService.ConfigView cv) {
        var cfg = cv.config();
        ZonedDateTime now = ZonedDateTime.now(C9CommercialProgressResolver.HKT);
        var stats = mtd.snapshot(now);
        String monthKey = CommercialMtdService.monthKey(now);
        var rule = rules.effectiveAt(C9ScoreService.RULE_CODE, now.toLocalDateTime());
        List<RowView> rows = providers.findAll().stream().sorted(Comparator.comparing(p -> p.code)).map(p -> {
            List<RoutingConfig.Agreement> saved = cfg.agreements().stream().filter(a -> a.provider().equals(p.code)).toList();
            var st = stats.monthToDate(p.code, monthKey, now);
            List<AgreementView> views = IntStream.range(0, cfg.agreements().size()).filter(i -> cfg.agreements().get(i).provider().equals(p.code))
                    .mapToObj(i -> {
                        RoutingConfig.Agreement a = cfg.agreements().get(i);
                        BigDecimal mtd = "COUNT".equals(a.metric()) ? BigDecimal.valueOf(st.transactionCount()) : st.amountUsd();
                        String outcome = a.monthlyTarget() == null || a.monthlyTarget().signum() <= 0 ? "NO_TARGET"
                                : C9CommercialProgressResolver.metricProgress(a.metric(), a.monthlyTarget(), mtd, now.toLocalDate()).progressBehind() ? "BEHIND_PACE" : "ON_PACE";
                        if (!"NO_TARGET".equals(outcome) && mtd.compareTo(a.monthlyTarget()) >= 0) outcome = "TARGET_MET";
                        return new AgreementView(i, a.provider(), a.metric(), a.monthlyTarget(), mtd, outcome);
                    }).toList();
            String selection;
            String metric;
            try {
                metric = C9CommercialProgressResolver.selectMetric(cfg, p.code, saved);
                selection = metric == null ? "NONE" : cfg.c9TargetMetrics().containsKey(p.code) ? "EXPLICIT" : "SINGLE";
            } catch (IllegalStateException ambiguous) {
                metric = null;
                selection = "AMBIGUOUS";
            }
            String status; Integer score; String group; Integer version; String message;
            try {
                var result = scoring.evaluate(resolver.resolve(cfg, p.code, now, stats), rule);
                status = result.status(); score = result.score(); group = result.matchedGroupCode(); version = result.ruleVersion(); message = result.message();
            } catch (RuntimeException ex) {
                status = "ERROR"; score = null; group = null; version = rule == null ? null : rule.version(); message = ex.getMessage();
            }
            return new RowView(0, p.code, p.name, p.status, views, metric, selection, st.amountUsd(), st.transactionCount(), st.source(), st.cutoff(),
                    status, score, group, version, message);
        }).toList();
        return new Listing(cv.revision(), rows);
    }

    /** 当前路由配置（协议与评分指标选择都在其中）。 */
    public RoutingConfig currentConfig() {
        return routing.config().config();
    }

    private RoutingService.ConfigView updated(Long revision, java.util.function.UnaryOperator<RoutingConfig> change) {
        if (revision == null) throw new IllegalArgumentException("配置版本必填");
        var cv = routing.config();
        if (revision != cv.revision()) throw new IllegalArgumentException("配置已更新，请刷新后重试");
        return routing.saveConfig(new RoutingService.ConfigView(cv.revision(), change.apply(cv.config())));
    }

    @Transactional
    public Listing save(Save in) {
        if (in == null) throw new IllegalArgumentException("保存请求必填");
        requireProvider(in.provider());
        C9Calculator.validate(in.metric(), in.monthlyTarget());
        updated(in.revision(), cfg -> {
            List<Agreement> rows = new ArrayList<>(cfg.agreements());
            Agreement next = new Agreement(in.provider(), in.metric(), in.monthlyTarget());
            int at = IntStream.range(0, rows.size()).filter(i -> rows.get(i).provider().equals(in.provider()) && rows.get(i).metric().equals(in.metric())).findFirst().orElse(rows.size());
            if (at < rows.size()) rows.set(at, next);
            else rows.add(next);
            RoutingConfig next1 = cfg.withAgreements(rows);
            if (in.targetMetric() != null) return withTargetMetric(next1, in.provider(), in.targetMetric());
            // 保存后金额、笔数两种协议都有而未选择评分指标：拒绝，必须明确以哪一项计算 C9（不擅自组合两个目标）
            C9CommercialProgressResolver.selectMetric(next1, in.provider(), rows.stream().filter(a -> a.provider().equals(in.provider())).toList());
            return next1;
        });
        return list();
    }

    @Transactional
    public Listing delete(Delete in) {
        if (in == null) throw new IllegalArgumentException("删除请求必填");
        requireProvider(in.provider());
        if (in.metric() == null || !Set.of("AMOUNT", "COUNT").contains(in.metric()))
            throw new IllegalArgumentException("履约指标应为 AMOUNT 或 COUNT");
        updated(in.revision(), cfg -> {
            List<Agreement> rows = new ArrayList<>(cfg.agreements().stream().filter(a -> !(a.provider().equals(in.provider()) && a.metric().equals(in.metric()))).toList());
            if (rows.size() == cfg.agreements().size()) throw new IllegalArgumentException("协议不存在");
            RoutingConfig next = cfg.withAgreements(rows);
            // 删掉的正是已选的评分指标：选择随之清除
            Map<String, String> selected = new TreeMap<>(cfg.c9TargetMetrics());
            if (in.metric().equals(selected.remove(in.provider()))) return next.withC9TargetMetrics(selected);
            return next;
        });
        return list();
    }

    /** 选择 C9 评分指标：该指标必须有对应的商业协议。 */
    @Transactional
    public Listing select(Select in) {
        if (in == null) throw new IllegalArgumentException("选择请求必填");
        requireProvider(in.provider());
        if (in.metric() == null || !Set.of("AMOUNT", "COUNT").contains(in.metric()))
            throw new IllegalArgumentException("C9 评分指标应为 AMOUNT 或 COUNT");
        updated(in.revision(), cfg -> withTargetMetric(cfg, in.provider(), in.metric()));
        return list();
    }

    private static RoutingConfig withTargetMetric(RoutingConfig cfg, String provider, String metric) {
        if (cfg.agreements().stream().noneMatch(a -> a.provider().equals(provider) && a.metric().equals(metric)))
            throw new IllegalArgumentException("合作方 " + provider + " 没有配置 " + metric + " 协议，不能选为 C9 评分指标");
        Map<String, String> selected = new TreeMap<>(cfg.c9TargetMetrics());
        selected.put(provider, metric);
        return cfg.withC9TargetMetrics(selected);
    }

    @Deprecated
    public Listing mtd(Mtd in) {
        throw new IllegalArgumentException(RETIRED_MTD);
    }

    @Deprecated
    public Listing deleteMtd(DeleteMtd in) {
        throw new IllegalArgumentException(RETIRED_MTD);
    }

    /** 旧口径对照：按配置里旧的手动 MTD 字段逐条判断协议。正式评分走已发布的 C9 评分规则（C9ScoreService）。 */
    public Simulation simulate(Input in) {
        if (in == null || in.providerCode() == null) throw new IllegalArgumentException("试算请求及合作方必填");
        requireProvider(in.providerCode());
        var cv = routing.config();
        var cfg = cv.config();
        List<Agreement> saved = cfg.agreements().stream().filter(a -> a.provider().equals(in.providerCode())).toList();
        List<Agreement> used = in.metric() == null ? saved : List.of(new Agreement(in.providerCode(), in.metric(),
                in.monthlyTarget() != null ? in.monthlyTarget() : saved.stream().filter(a -> a.metric().equals(in.metric())).map(Agreement::monthlyTarget).findFirst().orElseThrow(() -> new IllegalArgumentException("该指标尚无已保存协议，请填写月度目标"))));
        for (Agreement a : used) C9Calculator.validate(a.metric(), a.monthlyTarget());
        BigDecimal monthUsd = in.monthUsd() != null ? in.monthUsd() : cfg.monthUsd().getOrDefault(in.providerCode(), BigDecimal.ZERO);
        long monthCount = in.monthCount() != null ? in.monthCount() : cfg.monthCount().getOrDefault(in.providerCode(), 0L);
        var calc = C9Calculator.calculate(used, monthUsd, monthCount, in.at());
        return new Simulation(cv.revision(), in.providerCode(),
                IntStream.range(0, used.size()).mapToObj(i -> new AgreementView(-1, used.get(i).provider(), used.get(i).metric(), used.get(i).monthlyTarget(),
                        "COUNT".equals(used.get(i).metric()) ? BigDecimal.valueOf(monthCount) : monthUsd, calc.items().get(i).outcome())).toList(),
                monthUsd, monthCount, calc, "旧口径对照：按配置里旧的手动 MTD 字段逐条判断。正式 C9 评分以已发布的评分规则（c9.html）和路由决策台账统计的 MTD 为准。");
    }
}
