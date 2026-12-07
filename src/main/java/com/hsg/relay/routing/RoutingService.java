package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.c2.C2Service;
import com.hsg.relay.domain.*;
import com.hsg.relay.repo.*;
import com.hsg.relay.service.C1Service;
import com.hsg.relay.nostro.C4DecisionService;
import com.hsg.relay.nostro.NostroPositionService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.*;
import java.time.*;
import java.util.*;

import static com.hsg.relay.routing.RoutingConfig.*;

@Service
public class RoutingService {
    private static final MathContext MC = MathContext.DECIMAL128;
    private static final ZoneId HK = ZoneId.of("Asia/Hong_Kong");
    /** 路由接受的交易类型；综合评分权重配置（全局）也按同一组取值。 */
    public static final Set<String> TRANSACTION_TYPES = Set.of("TRADE", "TREASURY", "INTRAGROUP", "PAYROLL", "FEE", "REFUND", "OTHER");
    private final RoutingDocumentRepository docs;
    private final ObjectMapper json;
    private final ProviderRepository providers;
    private final ClientProfileRepository clients;
    private final RuleAuditRepository audit;
    private final C1Service c1;
    private final C2Service c2;
    private final C3ConditionService c3Conditions;
    private final C5ScoreService c5Scoring;
    private final RouteRankingService ranking;
    private final com.hsg.relay.service.CheckSwitchService checkSwitches;
    private final C4DecisionService c4Decision;
    private final NostroPositionService nostroPositions;
    private final C8ScoreService c8Scoring;
    private final C9ScoreService c9Scoring;
    private final CommercialMtdService c9Mtd;
    private final com.hsg.relay.service.ScoreRuleService scoreRules;
    // C6 限额规则（已发布版本的执行器）。C6RuleService 依赖本服务读路由配置，这里延迟注入避免构造环
    private final C6RuleService c6Rules;
    // C7 综合成本评分执行器：三阶段调度，数值全部由元数据字段解析器计算
    private final C7CostScoreService c7Scoring;

    public RoutingService(RoutingDocumentRepository d, ObjectMapper j, ProviderRepository p, ClientProfileRepository cl, RuleAuditRepository a, C1Service c1, C2Service c2, C3ConditionService c3Conditions,
                          C5ScoreService c5Scoring, RouteRankingService ranking,
                          com.hsg.relay.service.CheckSwitchService checkSwitches,
                          C4DecisionService c4Decision, NostroPositionService nostroPositions, C8ScoreService c8Scoring, C9ScoreService c9Scoring, CommercialMtdService c9Mtd, com.hsg.relay.service.ScoreRuleService scoreRules,
                          @org.springframework.context.annotation.Lazy C6RuleService c6Rules, C7CostScoreService c7Scoring) {
        docs = d;
        this.c7Scoring = c7Scoring;
        this.c8Scoring = c8Scoring;
        this.c9Scoring = c9Scoring;
        this.c9Mtd = c9Mtd;
        this.scoreRules = scoreRules;
        this.c6Rules = c6Rules;
        json = j;
        providers = p;
        clients = cl;
        audit = a;
        this.c1 = c1;
        this.c2 = c2;
        this.c3Conditions = c3Conditions;
        this.c5Scoring = c5Scoring;
        this.ranking = ranking;
        this.checkSwitches = checkSwitches;
        this.c4Decision = c4Decision;
        this.nostroPositions = nostroPositions;
    }

    public record ConfigView(long revision, RoutingConfig config) {
    }

    /**
     * flowCategory：本次交易的流转类别（STANDARD / PSP / WEB3），由请求上送：C1 按它判断准入，C8 把它作为条件输入 transaction.flowCategory。
     * 没有上送时保持原有口径：C1 读取客户档案里的流转类别逐类判断。
     */
    public record Request(String paymentId, String clientId, String debitCurrency, String paymentCurrency,
                          BigDecimal amount,
                          String beneficiaryBankCountry, String beneficiaryAddressCountry, String beneficiaryRegion,
                          String beneficiaryBankBic,
                          String chargeOption, String orderingCountry, String clientCountry, String intermediaryCountry,
                          String purpose,
                          List<String> directorUboNationalities, String paymentType, String flowCategory, String clientSegment,
                          @com.fasterxml.jackson.annotation.JsonAlias("requested_value_date") LocalDate requestedValueDate,
                          ZonedDateTime at, List<String> includeProviders,
                          String nostroAccountId, BigDecimal requiredNostroAmount) {
    }

    public record Check(String code, boolean passed, List<String> reasons, Object detail) {
    }

    public static class Candidate {
        public String providerCode, fxVenue, channel;
        public int priority;
        public boolean passed;
        public List<Check> checks = new ArrayList<>();
        public LocalDate valueDate;
        public BigDecimal estimatedCostHkd;
        public Map<String, BigDecimal> scores = new LinkedHashMap<>();
        // 综合评分：rawScore 是未舍入的满精度值（审计用），totalScore 是两位小数、HALF_UP 的最终总分，排序只用 totalScore
        public BigDecimal totalScore;
        public Integer rank;
        // PRIMARY / ALTERNATE_1 / ALTERNATE_2；排在第四名及以后为 NOT_SELECTED，未参与排序的候选为空
        public String role;
        public ZonedDateTime nextFxWindow;
        public C5Calculator.Result c5;
        // C3 最终选中的覆盖行（行号 + C3 条件版本）：C5 的截单时间、偏移、日历都出自这一行，C6 用同一条覆盖行
        public Integer matchedReachRowId;
        public Integer matchedReachRuleVersion;
        // C5 评分结果。c5Score 只在 c5Status = SCORED 时有值；其余状态表示评分不可计算（候选保留、不参与排序），不是 C5 剔除
        public String c5Status;
        public Integer c5Score;
        public String c5ScoreGroup;
        public Integer c5RuleVersion;
        public String c5Message;
        // C8 评分结果（已发布的 C8 累计评分规则）。c8Score 只在 c8Status = SCORED 时有值；0 分是合法得分，照常参与加权排序
        public String c8Status;
        public Integer c8Score;
        public Integer c8RuleVersion;
        public String c8Message;
        // C9 评分结果（已发布的 C9 履约评分规则）。c9Score 只在 c9Status = SCORED 时有值；NOT_PUBLISHED 时回退旧口径（此时 c9Message 说明）
        public String c9Status;
        public Integer c9Score;
        public String c9ScoreGroup;
        public Integer c9RuleVersion;
        public String c9Message;
        // C7 综合成本评分（元数据字段链路）：c7CostScore 为 CANDIDATE.c7CostScore 的解析结果，仅 c7Status = SCORED 时有值；
        // c7Cost 是本候选的成本明细（原币、汇率、各项港币金额、点差依据、配置版本）；被剔除的候选只有参考成本或没有成本
        public String c7Status;
        public BigDecimal c7Score;
        public String c7Message;
        public C7CostMetadataResolver.Cost c7Cost;
        // 执行器交给 C7 解析器的该候选换汇点差及来源（C10 窗口判定结果），不对外输出
        @com.fasterxml.jackson.annotation.JsonIgnore
        public BigDecimal fxSpreadBps;
        @com.fasterxml.jackson.annotation.JsonIgnore
        public String fxBasis;
        @com.fasterxml.jackson.annotation.JsonIgnore
        public BigDecimal rawCost, rawScore;
    }

    public record Result(String decisionId, String paymentId, String result, String reasonCode, Candidate route,
                         List<Candidate> alternatives,
                         List<Candidate> candidates, ZonedDateTime nextFxWindow, long configRevision,
                         boolean simulation, boolean opsCheckRequired, List<String> messages,
                         RouteRankingService.MatchInfo ranking, BigDecimal amountUsd,
                         C7CostScoreService.Summary c7) {
    }

    private String encode(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public ConfigView config() {
        RoutingDocument d = docs.findById("CONFIG").orElse(null);
        try {
            return d == null ? new ConfigView(0, json.readValue(getClass().getResourceAsStream("/routing-demo.json"), RoutingConfig.class)) : new ConfigView(d.revision, json.readValue(d.payload, RoutingConfig.class));
        } catch (Exception e) {
            throw new IllegalStateException("路由参考配置不可读", e);
        }
    }

    @Transactional
    public ConfigView saveConfig(ConfigView v) {
        if (v == null || v.config() == null) throw new IllegalArgumentException("配置必填");
        ConfigView before = config();
        if (v.revision() != before.revision()) throw new IllegalArgumentException("配置已更新，请重新加载");
        validateConfig(v.config());
        docs.save(new RoutingDocument("CONFIG", v.revision() + 1, encode(v.config())));
        audit.save(new RuleAudit("ROUTING_CONFIG", "CONFIG", "UPDATE", "demo.operator", encode(before), encode(v.config())));
        return new ConfigView(v.revision() + 1, v.config());
    }

    public void validateConfig(RoutingConfig c) {
        try {
            if (c.hkdRates() == null || c.reaches() == null || c.balances() == null || c.fees() == null || c.fxWindows() == null || c.preferences() == null || c.agreements() == null || c.weights() == null || c.todayUsd() == null || c.monthUsd() == null || c.monthCount() == null || c.hongKongHolidays() == null)
                throw new IllegalArgumentException("配置集合不可缺失");
            c.hkdRates().values().forEach(x -> {
                if (x == null || x.signum() <= 0) throw new IllegalArgumentException("汇率必须大于零");
            });
            if (!BigDecimal.ONE.equals(c.hkdRates().get("HKD"))) throw new IllegalArgumentException("HKD 汇率必须为1");
            Set<String> keys = new HashSet<>();
            for (Weight w : c.weights()) {
                if (w.cost() < 0 || w.speed() < 0 || w.preference() < 0 || w.agreement() < 0 || w.cost() + w.speed() + w.preference() + w.agreement() != 100 || !keys.add(w.paymentType() + ":" + w.segment()))
                    throw new IllegalArgumentException("权重必须非负、合计100且维度唯一");
            }
            if (c.weights().stream().noneMatch(w -> "OTHER".equals(w.paymentType()) && "ALL".equals(w.segment())))
                throw new IllegalArgumentException("缺少 OTHER/ALL 默认权重");
            keys.clear();
            for (Reach r : c.reaches()) {
                provider(r.provider());
                // 币种 ALL 表示不限交易币种，没有汇率也不需要汇率
                if (!"ALL".equals(r.currency())) rate(c, r.currency());
                C3Matcher.validate(r);
                ZoneId.of(r.zone());
                Objects.requireNonNull(r.cutoff());
                Objects.requireNonNull(r.country());
                Objects.requireNonNull(r.region());
                Objects.requireNonNull(r.bics());
                Objects.requireNonNull(r.charges());
                Objects.requireNonNull(r.holidays());
                nonnegative(r.perPaymentUsd(), r.dailyUsd());
                C5Calculator.validate(r.zone(), r.cutoff(), r.offsetDays(), r.holidays(), r.annualHolidays());
                if (!keys.add(r.provider() + r.currency() + r.country() + r.region() + new TreeSet<>(r.bics()) + new TreeSet<>(r.charges())))
                    throw new IllegalArgumentException("覆盖范围重复");
            }
            keys.clear();
            for (Balance b : c.balances()) {
                provider(b.provider());
                rate(c, b.currency());
                nonnegative(b.balance(), b.reserved());
                if (!keys.add(b.provider() + b.currency())) throw new IllegalArgumentException("余额账户重复");
            }
            keys.clear();
            for (Fee f : c.fees()) {
                provider(f.provider());
                rate(c, f.currency());
                rate(c, f.feeCurrency());
                nonnegative(f.fixed(), f.rate(), f.minimum(), f.cable(), f.intermediary());
                if (f.maximum() != null && f.maximum().compareTo(f.minimum()) < 0)
                    throw new IllegalArgumentException("最高手续费小于最低费");
                if (!keys.add(f.provider() + f.currency() + f.charge()))
                    throw new IllegalArgumentException("费用维度重复");
            }
            for (FxWindow w : c.fxWindows()) {
                if (!"TREASURY".equals(w.provider())) provider(w.provider());
                rate(c, w.debit());
                rate(c, w.payment());
                if (w.days() == null || w.days().isEmpty() || w.days().stream().anyMatch(d -> !Set.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN", "HOLIDAY").contains(d)) || w.start() == null || w.end() == null || !w.end().isAfter(w.start()))
                    throw new IllegalArgumentException("外汇窗口需同日且起止时间有效");
                nonnegative(w.spreadBps(), w.extraBps());
                if (w.maxUsd() != null) nonnegative(w.maxUsd());
            }
            for (Preference p : c.preferences()) {
                provider(p.provider());
                if (p.points() < 1 || p.points() > 100) throw new IllegalArgumentException("偏好奖励范围1–100");
                if (p.minUsd() != null) nonnegative(p.minUsd());
                if (p.maxUsd() != null && (p.maxUsd().signum() < 0 || (p.minUsd() != null && p.maxUsd().compareTo(p.minUsd()) < 0)))
                    throw new IllegalArgumentException("偏好金额范围无效");
            }
            for (Agreement a : c.agreements()) {
                provider(a.provider());
                if (!Set.of("AMOUNT", "COUNT").contains(a.metric()))
                    throw new IllegalArgumentException("履约指标应为 AMOUNT 或 COUNT");
                nonnegative(a.monthlyTarget());
            }
            if (c.c9TargetMetrics() == null) throw new IllegalArgumentException("C9 评分指标选择不可缺失");
            for (var e : c.c9TargetMetrics().entrySet()) {
                provider(e.getKey());
                if (!Set.of("AMOUNT", "COUNT").contains(e.getValue())) throw new IllegalArgumentException("C9 评分指标应为 AMOUNT 或 COUNT");
                if (c.agreements().stream().noneMatch(a -> a.provider().equals(e.getKey()) && a.metric().equals(e.getValue())))
                    throw new IllegalArgumentException("合作方 " + e.getKey() + " 没有配置 " + e.getValue() + " 协议，不能选为 C9 评分指标");
            }
            c.todayUsd().values().forEach(x -> nonnegative(x));
            c.monthUsd().values().forEach(x -> nonnegative(x));
            if (c.monthCount().values().stream().anyMatch(x -> x == null || x < 0))
                throw new IllegalArgumentException("累计笔数不可负");
        } catch (NullPointerException | DateTimeException e) {
            throw new IllegalArgumentException("配置字段缺失或时区无效", e);
        }
    }

    private void provider(String code) {
        if (code == null || !providers.existsById(code)) throw new IllegalArgumentException("无效合作方：" + code);
    }

    private static void nonnegative(BigDecimal... v) {
        for (BigDecimal x : v) if (x == null || x.signum() < 0) throw new IllegalArgumentException("配置金额必须非负");
    }

    private static BigDecimal rate(RoutingConfig c, String currency) {
        BigDecimal v = c.hkdRates().get(currency);
        if (v == null || v.signum() <= 0) throw new IllegalArgumentException("缺少汇率：" + currency);
        return v;
    }

    private static BigDecimal n(int x) {
        return BigDecimal.valueOf(x);
    }

    private static BigDecimal money(BigDecimal x) {
        return RouteTotalScoreCalculator.round2(x);
    }

    private static void check(Candidate c, String code, List<String> reasons, Object detail) {
        c.checks.add(new Check(code, reasons.isEmpty(), reasons, detail));
    }

    private static List<String> only(Candidate c) {
        return c.checks.stream().filter(x -> !x.passed()).map(Check::code).toList();
    }

    static boolean day(FxWindow w, LocalDate d, RoutingConfig cfg) {
        return C10Calculator.day(w, d, cfg);
    }

    public Result simulate(Request req) {
        ConfigView cv = config();
        String id = UUID.randomUUID().toString();
        // 实际决策时间：请求给了 at 就用它，否则取当前香港时间；写进台账，之后的 MTD 统计（C9）按它归月
        ZonedDateTime decisionTime = req == null || req.at() == null ? ZonedDateTime.now(HK) : req.at().withZoneSameInstant(HK);
        List<String> errors = validateRequest(req, cv.config());
        Result result;
        if (!errors.isEmpty())
            result = new Result(id, req == null ? null : req.paymentId(), "REFER", "INVALID_REQUEST", null, List.of(), List.of(), null, cv.revision(), true, true, errors, null, null, null);
        else result = evaluate(req, cv, id);
        docs.save(new RoutingDocument("DECISION-" + id, cv.revision(), encode(Map.of("request", req == null ? Map.of() : req, "response", result, "decisionTime", decisionTime))));
        return result;
    }

    /**
     * 只读试算：与 {@link #simulate} 走同一条 C1–C10 执行链路（含 C7 元数据计算链路），但不保存决策记录、不写台账、不占额。
     * 供 C7 等规则页面的全链路试算使用。
     */
    public Result preview(Request req) {
        ConfigView cv = config();
        if (req == null || !validateRequest(req, cv.config()).isEmpty())
            throw new IllegalArgumentException("试算请求无效：" + String.join("；", req == null ? List.of("请求不能为空") : validateRequest(req, cv.config())));
        return evaluate(req, cv, "PREVIEW-" + UUID.randomUUID());
    }

    private List<String> validateRequest(Request r, RoutingConfig c) {
        if (r == null) return List.of("请求不能为空");
        List<String> e = new ArrayList<>();
        if (r.paymentId() == null || r.paymentId().isBlank() || r.clientId() == null || !clients.existsById(r.clientId()))
            e.add("交易编号及有效客户必填");
        if (r.amount() == null || r.amount().signum() <= 0) e.add("交易金额必须大于0");
        if (!c.hkdRates().containsKey(r.debitCurrency()) || !c.hkdRates().containsKey(r.paymentCurrency()))
            e.add("币种无效或未配置汇率");
        if (r.beneficiaryBankBic() == null || !r.beneficiaryBankBic().matches("[A-Z]{6}[A-Z0-9]{2}([A-Z0-9]{3})?"))
            e.add("受益行 BIC 格式无效");
        if (r.chargeOption() == null || !Set.of("OUR", "SHA", "BEN").contains(r.chargeOption())) e.add("扣费方式无效");
        if (r.paymentType() == null || !TRANSACTION_TYPES.contains(r.paymentType()))
            e.add("交易类型无效");
        // 流转类别可以不上送（沿用客户档案）；上送了就必须是合法取值，不猜测、不回落
        if (r.flowCategory() != null && !r.flowCategory().isBlank() && !C1Service.FLOW_CATEGORIES.contains(r.flowCategory().trim()))
            e.add("流转类别无效（须为 STANDARD / PSP / WEB3）");
        if (r.includeProviders() != null && r.includeProviders().stream().anyMatch(x -> x == null || !providers.existsById(x)))
            e.add("指定校验的合作方无效");
        return e;
    }

    private Result evaluate(Request r, ConfigView cv, String id) {
        RoutingConfig cfg = cv.config();
        ZonedDateTime now = r.at() == null ? ZonedDateTime.now(HK) : r.at().withZoneSameInstant(HK);
        // 请求上送的流转类别（已通过 validateRequest；空白视为没有上送 → null）：C1 只按它判断准入，C8 把它作为条件输入
        String flowCategory = C1Service.requestedFlowCategory(r.flowCategory());
        BigDecimal amountHkd = r.amount().multiply(rate(cfg, r.paymentCurrency()), MC), usd = amountHkd.divide(rate(cfg, "USD"), MC);
        boolean fx = !r.debitCurrency().equals(r.paymentCurrency());
        // Freeze the balance view once per decision; every candidate sees this same snapshot version.
        var frozenNostro = nostroPositions.decisionView();
        // C9：同一笔决策只读一次决策台账、只取一次生效版本；每个合作方的履约进度在同一时间点解析并缓存在本次决策内
        var c9Stats = c9Mtd.snapshot(now);
        // C6：同一笔决策只取一次生效版本；没有已发布版本（尚未切换）时沿用旧覆盖行限额
        var c6Version = checkSwitches.enabled("C6") ? c6Rules.effectiveAt(now.toLocalDateTime()) : null;
        var c9Rule = scoreRules.effectiveAt(C9ScoreService.RULE_CODE, now.toLocalDateTime());
        Map<String, ScoreResult> c9Cache = new HashMap<>();   // 同一合作方多个候选（换汇渠道）共用一次解析与评分
        // 评分开关（C5 速度 / C7 成本 / C8 偏好 / C9 履约）：关闭的项不评分（候选标记 SKIPPED），综合评分按其余项的权重折算（见 RouteRankingService）
        boolean c5Enabled = checkSwitches.enabled("C5"), c8Enabled = checkSwitches.enabled("C8"), c9Enabled = checkSwitches.enabled("C9");
        List<Candidate> all = new ArrayList<>();
        var txn = new C8Calculator.Txn(r.paymentCurrency(), r.beneficiaryBankCountry(), r.beneficiaryRegion(), usd, r.paymentType(), r.clientSegment());
        // includeProviders 有值时只校验这些合作方（不论是否上线），其他合作方一律忽略；为空时按正式口径只看 LIVE
        List<String> only = r.includeProviders() == null ? List.of()
                : r.includeProviders().stream().filter(x -> x != null && !x.isBlank()).map(String::trim).toList();
        for (Provider p : providers.findAll()) {
            if (!only.isEmpty() ? !only.contains(p.code) : !"LIVE".equals(p.status))
                continue;
            List<String> venues = new ArrayList<>();
            if (!fx) venues.add("NONE");
            else {
                if (cfg.fxWindows().stream().anyMatch(w -> w.provider().equals("TREASURY") && w.debit().equals(r.debitCurrency()) && w.payment().equals(r.paymentCurrency())))
                    venues.add("TREASURY");
                if (cfg.fxWindows().stream().anyMatch(w -> w.provider().equals(p.code) && w.debit().equals(r.debitCurrency()) && w.payment().equals(r.paymentCurrency())))
                    venues.add("PROVIDER");
            }
            for (String venue : venues) {
                Candidate c = new Candidate();
                c.providerCode = p.code;
                c.fxVenue = venue;
                c.channel = p.channel;
                c.priority = p.priority;
                all.add(c);
                var a = c1.evaluate(new C1Service.Simulation(r.clientId(), p.code, r.paymentCurrency(), r.beneficiaryBankCountry(), usd, null, flowCategory), now.toLocalDateTime());
                check(c, "C1", a.passed() ? List.of() : List.of(a.reasonCode()), a);
                var b = c2.simulate(new C2Service.Simulation(p.code, r.paymentCurrency(), r.debitCurrency(), r.beneficiaryBankCountry(), r.beneficiaryAddressCountry(), r.beneficiaryRegion(), r.orderingCountry(), r.clientCountry(), r.intermediaryCountry(), r.purpose(), r.directorUboNationalities()), now.toLocalDateTime());
                check(c, "C2", b.passed() ? List.of() : b.hits().isEmpty() ? List.of(b.reasonCode())
                        : b.hits().stream().map(C2Service.RuleHit::reasonCode).distinct().toList(), b);
                var c3Row = c3Conditions.select(cfg.reaches(), new C3Matcher.Input(p.code, r.paymentCurrency(), r.beneficiaryBankCountry(), r.beneficiaryRegion(), r.beneficiaryBankBic(), r.chargeOption())).orElse(null);
                Reach reach = c3Row == null ? null : c3Row.reach();
                check(c, "C3", !checkSwitches.enabled("C3") || reach != null ? List.of() : List.of("NO_REACH"),
                        checkSwitches.enabled("C3") ? reach : "SKIPPED：C3 校验开关已关闭；仍查找覆盖行供 C5/C6 使用");
                BigDecimal requiredNostro = r.requiredNostroAmount();
                if (requiredNostro == null && r.debitCurrency().equals(r.paymentCurrency())) requiredNostro = r.amount();
                var c4 = c4Decision.check(p, r.nostroAccountId(), r.debitCurrency(), requiredNostro,
                        frozenNostro, cfg.balances(), now.toOffsetDateTime());
                check(c, "C4", c4.reasonCode() == null ? List.of() : List.of(c4.reasonCode()), c4);
                if (checkSwitches.enabled("C6")) {
                    if (c6Version != null) {
                        // 新 C6：限额来自已发布的 C6 规则（与 C3 覆盖行无关）；当日累计来自决策台账（按合作方 + 香港业务日，剔除本笔自身）
                        var usage = c9Stats.dayToDate(p.code, now.toLocalDate(), now, r.paymentId());
                        var c6 = c6Rules.evaluate(c6Version, new C6RuleService.Txn(p.code, r.paymentCurrency(), r.beneficiaryBankCountry(), r.beneficiaryRegion(), r.beneficiaryBankBic(), r.chargeOption(), usd), usage, now.toLocalDateTime());
                        check(c, "C6", c6.passed() ? List.of() : c6.reasons(), c6);
                    } else {
                        var c6 = reach == null ? null : C6Calculator.check(reach, usd, cfg.todayUsd().getOrDefault(p.code, BigDecimal.ZERO));
                        check(c, "C6", reach == null ? List.of() : c6.reasons(), reach == null ? "无覆盖行，限额不适用" : c6);
                    }
                } else check(c, "C6", List.of(), "SKIPPED：C6 校验开关已关闭");
                var c10 = C10Calculator.check(venue, "TREASURY".equals(venue) ? "TREASURY" : p.code, r.debitCurrency(), r.paymentCurrency(), cfg.fxWindows(), usd, now, cfg);
                c.nextFxWindow = c10.nextWindow();
                check(c, "C10", checkSwitches.enabled("C10") && fx && !c10.passed() ? List.of(c10.reason()) : List.of(),
                        !checkSwitches.enabled("C10") ? "SKIPPED：C10 校验开关已关闭" : c10.open() != null ? c10.open() : "NONE".equals(venue) ? "无需换汇" : "无可执行窗口");
                // 交给 C7 解析器的换汇点差：只取本次决策中该候选实际可用的窗口（C10 判定结果），不按候选自行推算
                if (c10.open() != null) {
                    c.fxSpreadBps = c10.totalSpreadBps();
                    FxWindow w = c10.open();
                    c.fxBasis = "外汇窗口 " + w.provider() + " " + w.debit() + "→" + w.payment() + " " + String.join("/", w.days()) + " " + w.start() + "–" + w.end()
                            + "：点差 " + w.spreadBps().stripTrailingZeros().toPlainString() + "bps" + (w.extraBps().signum() > 0 ? " ＋ 非工作时段加点 " + w.extraBps().stripTrailingZeros().toPlainString() + "bps" : "");
                }
                c.passed = only(c).isEmpty();
                if (reach != null) {
                    // C3 最终选中的覆盖行原样交给 C5 评分执行器：先算起息日（每个候选一次），再按已发布的评分规则取分
                    // C5 评分开关关闭：只算起息日（排序和路由结果仍需要），不取分
                    var c5Outcome = c5Scoring.evaluate(ReachMatch.of(c3Row, c3Conditions.get().versionNo, cv.revision()), p.code, r.clientId(),
                            r.paymentCurrency(), r.requestedValueDate(), now.toLocalDateTime(),
                            c5Enabled ? scoreRules.effectiveAt(C5ScoreService.RULE_CODE, now.toLocalDateTime()) : null);
                    var c5Score = c5Enabled ? c5Outcome.score()
                            : skipped(C5ScoreService.RULE_CODE, "C5 评分开关已关闭：只计算起息日，不评分");
                    c.c5 = c5Outcome.calculation();
                    c.valueDate = c.c5 == null ? null : c.c5.candidateValueDate();
                    c.matchedReachRowId = c3Row.index();
                    c.matchedReachRuleVersion = c3Conditions.get().versionNo;
                    c.c5Status = c5Score.status();
                    c.c5Score = c5Score.score();
                    c.c5ScoreGroup = c5Score.matchedGroupCode();
                    c.c5RuleVersion = c5Score.ruleVersion();
                    c.c5Message = c5Score.message();
                    // 分数来自已发布的 C5 评分规则；不是 SCORED 就没有分数，不伪造 0 分或 100 分
                    if (c5Outcome.scored()) c.scores.put("C5", n(c5Score.score()));
                }
                // C8 偏好评分：取决策时间生效的已发布 C8 评分规则（SUM_MATCH），旧的合作方偏好配置不再参与（启动时已迁移为评分组）
                // 评分条件的 flowCategory 取请求上送的流转类别（与 C1 同一口径；没有上送时为空）
                var c8Score = c8Enabled ? c8Scoring.evaluate(p.code, r.paymentCurrency(), r.beneficiaryBankCountry(), r.beneficiaryRegion(), usd, r.paymentType(), r.clientSegment(), flowCategory, now.toLocalDateTime())
                        : skipped(C8ScoreService.RULE_CODE, "C8 评分开关已关闭：不评分");
                c.c8Status = c8Score.status();
                c.c8Score = c8Score.score();
                c.c8RuleVersion = c8Score.ruleVersion();
                c.c8Message = c8Score.message();
                // 没有 C8 评分规则版本且旧偏好配置也为空：没有配置任何偏好，按规格得 0 分（不是技术错误）。
                // 其余非 SCORED 状态（旧偏好未迁移、评分出错）不写分数，综合评分会报「缺少 C8 偏好得分」，不按 0 分处理
                if (c8Score.scored()) c.scores.put("C8", n(c8Score.score()));
                else if ("NOT_PUBLISHED".equals(c8Score.status()) && cfg.preferences().isEmpty()) c.scores.put("C8", n(0));
                else if ("NOT_PUBLISHED".equals(c8Score.status())) c.scores.put("C8", n(C8Calculator.scoreFor(cfg.preferences(), p.code, txn)));
                // C9 履约评分：目标来自商业协议，MTD 来自决策台账；分数只来自已发布的 C9 评分规则（FIRST_MATCH），元数据出错记 ERROR 不给分
                var c9Score = c9Enabled ? c9Cache.computeIfAbsent(p.code, code -> c9Scoring.evaluate(cfg, code, now, c9Stats, c9Rule))
                        : skipped(C9ScoreService.RULE_CODE, "C9 评分开关已关闭：不评分");
                c.c9Status = c9Score.status();
                c.c9Score = c9Score.score();
                c.c9ScoreGroup = c9Score.matchedGroupCode();
                c.c9RuleVersion = c9Score.ruleVersion();
                c.c9Message = c9Score.message();
                if (c9Score.scored()) c.scores.put("C9", n(c9Score.score()));
                else if ("NOT_PUBLISHED".equals(c9Score.status())) {
                    // 没有已发布的 C9 评分规则：回退改造前的旧口径（配置里旧的手动 MTD 字段），行为与改造前一致
                    int agreement = C9Calculator.score(cfg.agreements().stream().filter(x -> x.provider().equals(p.code)).toList(), cfg.monthUsd().getOrDefault(p.code, BigDecimal.ZERO), cfg.monthCount().getOrDefault(p.code, 0L), now);
                    c.scores.put("C9", n(agreement));
                }
            }
        }
        // 通过全部过滤但 C5 评分不可计算的候选：保留在 candidates 里（passed = true），不参与加权排序，并在结果消息里逐个说明——这不是 C5 剔除
        List<Candidate> unscored = all.stream().filter(c -> c.passed && (c5Enabled ? c.c5Score == null : c.valueDate == null)).toList();
        List<String> messages = new ArrayList<>(List.of("模拟结果不占用资金或限额；客户分类读取本地客户档案；"
                + (r.flowCategory() == null || r.flowCategory().isBlank() ? "流转类别读取本地客户档案" : "流转类别 " + r.flowCategory().trim() + " 取自请求")
                + "；国籍、余额、汇率及累计量为演示输入。"));
        for (Candidate c : unscored)
            messages.add(c.providerCode + (c5Enabled
                    ? "：C5 评分不可计算（" + c.c5Status + " — " + c.c5Message + "），保留在候选清单但不参与排序；这不是 C5 剔除候选"
                    : "：没有可计算的起息日（C3 未选中覆盖行），保留在候选清单但不参与排序；这不是 C5 剔除候选"));
        // 评分开关关闭的项不参与综合评分：总分按其余评分项的权重折算（Σ 得分×权重 ÷ Σ 权重，见 RouteTotalScoreCalculator）
        Set<String> scoring = new LinkedHashSet<>();
        for (String item : RouteRankingService.ALL_ITEMS) if (checkSwitches.enabled(item)) scoring.add(item);
        if (scoring.isEmpty()) throw new IllegalStateException("评分开关配置异常：C5 / C7 / C8 / C9 全部关闭，没有评分项可以计算综合评分");
        if (!c5Enabled) messages.add("C5 评分开关已关闭：本次决策只计算起息日、不计算 C5 得分，综合评分不含 C5（W2）。");
        if (!c8Enabled) messages.add("C8 评分开关已关闭：本次决策不计算 C8 得分，综合评分不含 C8（W3）。");
        if (!c9Enabled) messages.add("C9 评分开关已关闭：本次决策不计算 C9 得分，综合评分不含 C9（W4）。");
        // C5 评分开关关闭时候选没有 C5 分数，但有起息日照常参与排序
        List<Candidate> valid = new ArrayList<>(all.stream().filter(c -> c.passed && (c5Enabled ? c.c5Score != null : c.valueDate != null)).toList());
        // C7 综合成本评分：硬过滤已全部结束，由 C7 执行器按三阶段调度元数据解析器（成本 → 最低成本聚合 → 得分）。
        // 相对成本只以通过全部硬过滤的合格候选为基准；被剔除的候选只有参考成本，不参与聚合、不评分。
        // C7 不过滤候选，但合格候选的成本计算失败（缺手续费配置、缺汇率等）按执行异常上报，不按 0 成本 / 0 分处理。
        // C7 校验开关关闭：不计算成本、不评分，候选标记 SKIPPED，综合评分按 C5 / C8 / C9 折算（见 RouteRankingService）
        boolean c7Enabled = checkSwitches.enabled("C7");
        C7CostScoreService.Summary c7 = null;
        if (c7Enabled) {
            c7 = c7Scoring.score(new C7CostMetadataResolver.Inputs(cv.revision(), cfg, now, r.debitCurrency(), r.paymentCurrency(), r.amount(), r.chargeOption(),
                    "HSG 中间汇率（路由配置 v" + cv.revision() + "）"),
                    all.stream().map(c -> new C7CostScoreService.CandidateInput(c.providerCode, c.fxVenue, c.passed, c.fxSpreadBps, c.fxBasis)).toList());
            Map<String, C7CostScoreService.Scored> c7ByCandidate = new HashMap<>();
            for (C7CostScoreService.Scored scored : c7.candidates()) c7ByCandidate.put(scored.providerCode() + "/" + scored.fxVenue(), scored);
            for (Candidate c : all) {
                C7CostScoreService.Scored scored = c7ByCandidate.get(c.providerCode + "/" + c.fxVenue);
                c.c7Status = scored.status();
                c.c7Message = scored.message();
                c.c7Cost = scored.cost();
                c.c7Score = scored.score();
                if (scored.cost() != null) {
                    c.rawCost = scored.cost().estimatedTotalCostHkd();
                    c.estimatedCostHkd = money(c.rawCost);
                }
                // 分数只能来自 CANDIDATE.c7CostScore 的解析结果；不是 SCORED（被剔除）就不写分
                if (C7CostScoreService.SCORED.equals(scored.status())) c.scores.put("C7", scored.score());
            }
        } else {
            for (Candidate c : all) {
                c.c7Status = "SKIPPED";
                c.c7Message = "C7 校验开关已关闭：不计算成本、不评分，综合评分按 C5 / C8 / C9 折算";
            }
            messages.add("C7 校验开关已关闭：本次决策不计算预估成本和 C7 得分，综合评分 = (C5×W2 + C8×W3 + C9×W4) ÷ (W2+W3+W4)，预估成本不作为排序依据。");
        }
        // 综合评分与排序：按交易类型 + 客户层级从全局权重配置匹配一套权重（P1 → P2 → P3），全部候选用同一个版本计算、按多级条件排序；
        // 没有合格候选时不匹配权重，保持下面的 REFER 原因码不变；没有生效的权重配置或评分数据异常时抛出异常（不默认 0 权重、不按 0 分）
        var outcome = ranking.rank(r.paymentId(), id, r.paymentType(), r.clientSegment(), valid, now.toLocalDateTime(), scoring);
        // 排名 1 → Primary，2 → Alternate 1，3 → Alternate 2；不足三个有多少取多少
        List<Candidate> ordered = outcome.ranked().stream().map(RouteRankingService.Scored::candidate).toList();
        if (!ordered.isEmpty()) {
            List<String> off = new ArrayList<>();
            for (String item : RouteRankingService.ALL_ITEMS) if (!scoring.contains(item)) off.add(item);
            messages.add("综合评分使用权重 " + RouteRankingService.describe(outcome.match())
                    + (off.isEmpty() ? "" : "（" + String.join(" / ", off) + " 评分开关已关闭，按其余评分项折算）")
                    + (c7Enabled ? "；排序：总分降序 → 预估成本 HKD 升序 → 起息日升序 → 合作方优先级 → 合作方编码。"
                    : "；排序：总分降序 → 起息日升序 → 合作方优先级 → 合作方编码。"));
        }
        String reason = null;
        if (ordered.isEmpty()) {
            if (fx && all.isEmpty()) reason = "NO_FX_VENUE";
            else if (!unscored.isEmpty()) reason = "C5_NOT_SCOREABLE";
            else if (!all.isEmpty() && all.stream().allMatch(c -> c.checks.stream().anyMatch(x -> Set.of("C1", "C2").contains(x.code()) && !x.passed())))
                reason = "NO_PROVIDER_ACCEPTS";
            else if (all.stream().anyMatch(c -> only(c).equals(List.of("C10")))) reason = "FX_WINDOW_CLOSED";
            else if (all.stream().anyMatch(c -> only(c).equals(List.of("C4")))) {
                reason = all.stream().filter(c -> only(c).equals(List.of("C4")))
                        .map(c -> c.checks.stream().filter(x -> x.code().equals("C4")).findFirst().orElseThrow())
                        .map(x -> ((C4DecisionService.Decision)x.detail()).reasonCode())
                        .filter(Objects::nonNull).findFirst().orElse("C4_DATA_ERROR");
            }
            else reason = "NO_ROUTE";
        }
        ZonedDateTime next = "FX_WINDOW_CLOSED".equals(reason) ? all.stream().filter(c -> only(c).equals(List.of("C10"))).map(c -> c.nextFxWindow).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null) : null;
        return new Result(id, r.paymentId(), ordered.isEmpty() ? "REFER" : "ROUTE", reason, ordered.isEmpty() ? null : ordered.get(0), ordered.stream().skip(1).limit(2).toList(), all, next, cv.revision(), true, true, messages, outcome.match(), usd, c7);
    }

    /** 评分开关关闭时的评分结果：状态 SKIPPED、无分数、无版本。 */
    private static ScoreResult skipped(String ruleCode, String message) {
        return new ScoreResult(ruleCode, "SKIPPED", null, null, null, List.of(), message, Map.of());
    }

    public Object decision(String id) {
        return docs.findById("DECISION-" + id).map(d -> {
            try {
                return json.readTree(d.payload);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).orElseThrow(() -> new IllegalArgumentException("决策不存在"));
    }

    /** Check 页面每次执行 /routing/simulate 后保存的审计记录摘要。完整请求、过程和结果仍保存在 DECISION-* 文档中。 */
    public record CheckResultSummary(String decisionId, String decisionTime, String paymentId, String clientId,
                                     String result, String reasonCode, String routeProvider, int candidateCount,
                                     long configRevision) {}

    public List<CheckResultSummary> checkResults(int limit) {
        if (limit < 1 || limit > 500) throw new IllegalArgumentException("查询条数须为 1–500");
        return docs.findByIdStartingWith("DECISION-").stream().map(document -> {
            try {
                var root = json.readTree(document.payload);
                var request = root.path("request");
                var response = root.path("response");
                String routeProvider = response.path("route").path("providerCode").isMissingNode()
                        ? null : response.path("route").path("providerCode").asText(null);
                return new CheckResultSummary(document.id.substring("DECISION-".length()),
                        root.path("decisionTime").asText(null), request.path("paymentId").asText(null),
                        request.path("clientId").asText(null), response.path("result").asText(null),
                        response.path("reasonCode").asText(null), routeProvider,
                        response.path("candidates").isArray() ? response.path("candidates").size() : 0,
                        response.path("configRevision").asLong(document.revision));
            } catch (Exception ex) {
                throw new IllegalStateException("Check 结果记录损坏：" + document.id, ex);
            }
        }).sorted(Comparator.comparing(CheckResultSummary::decisionTime,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(limit).toList();
    }
}
