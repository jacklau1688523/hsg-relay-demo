package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.repo.ProviderRepository;
import com.hsg.relay.service.C1Service;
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
 * C8 偏好评分执行器（SCORE / SUM_MATCH）。每个候选路由调用一次：
 * <ol>
 *   <li>取决策时间生效的已发布 C8 评分规则版本（{@link ScoreRuleService#effectiveAt}）；没有生效版本时不算分（NOT_PUBLISHED，不伪造 0 分）；</li>
 *   <li>把当前交易要素和候选合作方作为条件输入字段（与元数据字段库的编码一致）；</li>
 *   <li>交给 {@link ScoreRuleEngine}：遍历全部已启用的评分组，不适用的跳过（NOT_APPLICABLE），命中的奖励分累加，封顶 100；一个都没命中得 0 分。</li>
 * </ol>
 * C8 只打分：得 0 分的候选仍然参与综合评分和排序，不会因为 C8 被剔除。条件求值或元数据读取出错时记为 ERROR（score 为 null），
 * 由调用方按「评分不可计算」处理，不静默当成 0 分。
 */
@Service
public class C8ScoreService {
    public static final String RULE_CODE = "C8";
    public static final ZoneId HKT = ZoneId.of("Asia/Hong_Kong");

    public static final String FIELD_PROVIDER = "providerCode", FIELD_CURRENCY = "paymentCurrency", FIELD_COUNTRY = "beneficiaryBankCountry",
            FIELD_REGION = "beneficiaryRegion", FIELD_AMOUNT_USD = "amountUsd", FIELD_TYPE = "transactionType", FIELD_SEGMENT = "clientSegment",
            FIELD_FLOW_CATEGORY = "flowCategory";

    /**
     * 评分条件可以引用的输入字段，全部由本执行器写入求值变量。美元等价金额沿用元数据里已有的 amountUsd（不重复注册）；
     * flowCategory 是本次请求上送的流转类别（STANDARD / PSP / WEB3），没有上送时为空，引用它的条件不成立。
     */
    public static final Set<String> INPUT_FIELDS = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(
            FIELD_PROVIDER, FIELD_CURRENCY, FIELD_COUNTRY, FIELD_REGION, FIELD_AMOUNT_USD, FIELD_TYPE, FIELD_SEGMENT, FIELD_FLOW_CATEGORY)));

    /** 交易类型（与路由接受的交易类型一致）。 */
    public static final Set<String> PAYMENT_TYPES = Set.copyOf(RoutingService.TRANSACTION_TYPES);

    /** 发布前检查用的探测取值：可枚举字段取现有字典，金额取有代表性的档位。 */
    public static final Map<String, List<Object>> PROBE_DOMAIN = probeDomain();

    /**
     * 模拟试算 / 评分用的交易要素。金额是美元等价金额（BigDecimal，比较不用浮点）。
     * flowCategory 是请求上送的流转类别（没有上送时为 null）。
     */
    public record Input(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                        BigDecimal amountUsd, String paymentType, String clientSegment, String flowCategory, ZonedDateTime at) {
        /** 兼容不带流转类别的调用（视为没有上送）。 */
        public Input(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                     BigDecimal amountUsd, String paymentType, String clientSegment, ZonedDateTime at) {
            this(providerCode, paymentCurrency, beneficiaryBankCountry, beneficiaryRegion, amountUsd, paymentType, clientSegment, null, at);
        }

        /** 模拟时间 → 决策时间（HKT 本地时间）；为空取当前时间。 */
        public LocalDateTime decisionTime(Clock clock) {
            return at == null ? LocalDateTime.now(clock) : at.withZoneSameInstant(HKT).toLocalDateTime();
        }
    }

    /** 模拟试算结果：评分结果（含每个评分组的判断）、规则来源（草稿 / 已发布版本 / 历史回放）。只读，不写任何数据。 */
    public record Simulation(Input input, ScoreResult score, boolean draft, boolean replay, String source, String note) {
    }

    private final ScoreRuleService rules;
    private final ScoreRuleEngine engine;
    private final Clock clock;
    private final ProviderRepository providers;
    private final Map<String, ScoreRuleEngine.Prepared> compiled = new ConcurrentHashMap<>();

    public C8ScoreService(ScoreRuleService rules, ScoreRuleEngine engine, Clock clock, ProviderRepository providers) {
        this.rules = rules;
        this.engine = engine;
        this.clock = clock;
        this.providers = providers;
    }

    /** 用决策时间生效的已发布版本评分（路由执行用）；本次请求没有上送流转类别。 */
    public ScoreResult evaluate(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                                BigDecimal amountUsd, String paymentType, String clientSegment, LocalDateTime decisionTime) {
        return evaluate(providerCode, paymentCurrency, beneficiaryBankCountry, beneficiaryRegion, amountUsd, paymentType, clientSegment, null, decisionTime);
    }

    /** 同上，带上本次请求上送的流转类别（flowCategory 条件输入；没有上送传 null）。 */
    public ScoreResult evaluate(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                                BigDecimal amountUsd, String paymentType, String clientSegment, String flowCategory, LocalDateTime decisionTime) {
        if (decisionTime == null) decisionTime = LocalDateTime.now(clock);
        return evaluate(providerCode, paymentCurrency, beneficiaryBankCountry, beneficiaryRegion, amountUsd, paymentType, clientSegment, flowCategory,
                decisionTime, rules.effectiveAt(RULE_CODE, decisionTime));
    }

    /** 用指定的已发布版本评分（rule 为 null 表示该时间没有生效版本）；本次请求没有上送流转类别。 */
    public ScoreResult evaluate(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                                BigDecimal amountUsd, String paymentType, String clientSegment, LocalDateTime decisionTime, ScoreRuleService.PublishedView rule) {
        return evaluate(providerCode, paymentCurrency, beneficiaryBankCountry, beneficiaryRegion, amountUsd, paymentType, clientSegment, null, decisionTime, rule);
    }

    /** 用指定的已发布版本评分（rule 为 null 表示该时间没有生效版本），带上本次请求上送的流转类别（没有上送传 null）。 */
    public ScoreResult evaluate(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                                BigDecimal amountUsd, String paymentType, String clientSegment, String flowCategory, LocalDateTime decisionTime,
                                ScoreRuleService.PublishedView rule) {
        Map<String, Object> details = new LinkedHashMap<>();
        Integer version = rule == null ? null : rule.version();
        try {
            if (rule == null)
                return new ScoreResult(RULE_CODE, "NOT_PUBLISHED", null, null, null, List.of(),
                        "没有在决策时间 " + decisionTime + " 生效的已发布 C8 评分规则版本，未给出偏好分数", details);
            if (!RULE_CODE.equals(rule.rule().ruleCode()) || !ScoreRuleEngine.isSumMatch(rule.rule()))
                throw new IllegalStateException("评分规则版本不属于 C8 累计评分（SUM_MATCH）");
            // 交易要素同时写入规则执行上下文（C8_PATHS），条件树里的 FUNCTION 节点通过受控路径读取同一笔交易
            RuleExecutionContext context = RuleExecutionContext.of(RULE_CODE, contextValues(providerCode, paymentCurrency, beneficiaryBankCountry,
                    beneficiaryRegion, amountUsd, paymentType, clientSegment, flowCategory), decisionTime);
            ScoreResult score = engine.evaluate(prepare(rule), variables(providerCode, paymentCurrency, beneficiaryBankCountry, beneficiaryRegion,
                    amountUsd, paymentType, clientSegment, flowCategory), context, group -> group.appliesTo(providerCode));
            details.putAll(score.details());
            details.put("decisionTime", decisionTime.toString());
            return new ScoreResult(RULE_CODE, score.status(), score.score(), score.matchedGroupCode(), rule.version(), score.groups(), score.message(), details);
        } catch (RuntimeException ex) {
            String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            return new ScoreResult(RULE_CODE, "ERROR", null, null, version, List.of(), "C8 评分执行出错，未给出分数：" + reason, details);
        }
    }

    /** 页面「校验规则」/ 发布：与发布同一套检查（含适用合作方编码是否存在、无条件奖励与重复累计提示）。 */
    public ScoreRuleEngine.PublishCheck check(JsonNode rule) {
        return rules.check(rule, RULE_CODE, INPUT_FIELDS, PROBE_DOMAIN, providerCodes());
    }

    /** 当前全部合作方编码（含未上线的：停用的合作方仍保留在历史版本的适用清单里）。 */
    public Set<String> providerCodes() {
        return providers.findAll().stream().map(p -> p.code).collect(java.util.stream.Collectors.toSet());
    }

    /** 用页面上的草稿试算：只做结构校验和编译，草稿不需要已保存。 */
    public Simulation simulateDraft(Input input, JsonNode rule) {
        requireSumMatch(rule);
        ScoreRule draft = rules.draftRule(rule, RULE_CODE, INPUT_FIELDS);
        Input in = validate(input);
        LocalDateTime at = in.decisionTime(clock);
        ScoreResult score;
        try {
            score = engine.evaluate(engine.compile(draft, 0, INPUT_FIELDS), variables(in.providerCode(), in.paymentCurrency(), in.beneficiaryBankCountry(), in.beneficiaryRegion(), in.amountUsd(), in.paymentType(), in.clientSegment(), in.flowCategory()),
                    RuleExecutionContext.of(RULE_CODE, contextValues(in.providerCode(), in.paymentCurrency(), in.beneficiaryBankCountry(), in.beneficiaryRegion(), in.amountUsd(), in.paymentType(), in.clientSegment(), in.flowCategory()), at),
                    group -> group.appliesTo(in.providerCode()));
        } catch (RuntimeException ex) {
            String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            score = new ScoreResult(RULE_CODE, "ERROR", null, null, null, List.of(), "C8 评分执行出错，未给出分数：" + reason, Map.of());
        }
        return new Simulation(in, score, true, false, "当前页面草稿（未发布）", NOTE);
    }

    /** C8 的评分规则必须是累计评分：页面提交 FIRST_MATCH（C5 的匹配方式）直接拒绝。 */
    public static void requireSumMatch(JsonNode rule) {
        if (rule == null || rule.isNull()) throw new IllegalArgumentException("评分规则不能为空");
        if (!ScoreRuleEngine.SUM_MATCH.equals(rule.path("matchMode").asText()))
            throw new IllegalArgumentException("C8 评分规则的匹配方式必须为 " + ScoreRuleEngine.SUM_MATCH + "（累计评分）");
    }

    /** 用指定已发布版本回放试算。 */
    public Simulation replay(Input input, int version) {
        var published = rules.version(RULE_CODE, version);
        return new Simulation(input, evaluate(input, published), false, true, "历史版本 v" + version + "（回放）", NOTE);
    }

    /** 用决策时间生效的已发布版本试算。 */
    public Simulation simulate(Input input) {
        LocalDateTime at = input.decisionTime(clock);
        var published = rules.effectiveAt(RULE_CODE, at);
        return new Simulation(input, evaluate(input, published), false, false,
                published == null ? "无已发布版本" : "已发布版本 v" + published.version(), NOTE);
    }

    private ScoreResult evaluate(Input in, ScoreRuleService.PublishedView rule) {
        in = validate(in);
        LocalDateTime at = in.decisionTime(clock);
        return evaluate(in.providerCode(), in.paymentCurrency(), in.beneficiaryBankCountry(), in.beneficiaryRegion(), in.amountUsd(),
                in.paymentType(), in.clientSegment(), in.flowCategory(), at, rule);
    }

    private ScoreRuleEngine.Prepared prepare(ScoreRuleService.PublishedView rule) {
        return compiled.computeIfAbsent(RULE_CODE + ":" + rule.version() + ":" + rule.rule().hashCode(),
                key -> engine.compile(rule.rule(), rule.version(), INPUT_FIELDS));
    }

    /**
     * 交易要素 → 评分条件的输入字段。美元等价金额没有取值时直接报错（不能把原币金额当 USD，也不能当成通配）；
     * 没有填写国家 / 地区时为 null（条件比较不成立，不代表不限制）；流转类别没有上送时同样为 null。
     */
    static Map<String, Object> variables(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                                         BigDecimal amountUsd, String paymentType, String clientSegment, String flowCategory) {
        if (amountUsd == null) throw new IllegalStateException("本笔美元等价金额 transactionAmountUsd 没有取值，无法判断偏好规则");
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put(FIELD_PROVIDER, providerCode);
        vars.put(FIELD_CURRENCY, paymentCurrency);
        vars.put(FIELD_COUNTRY, blankToNull(beneficiaryBankCountry));
        vars.put(FIELD_REGION, blankToNull(beneficiaryRegion));
        vars.put(FIELD_AMOUNT_USD, amountUsd);
        vars.put(FIELD_TYPE, paymentType);
        vars.put(FIELD_SEGMENT, clientSegment);
        vars.put(FIELD_FLOW_CATEGORY, blankToNull(flowCategory));
        return Collections.unmodifiableMap(vars);
    }

    /**
     * 模拟试算输入的页面级校验：金额为美元等价金额且大于 0；币种、国家、地区编码格式沿用现有规则；交易类型和客户分层必填；
     * 流转类别可以不上送，上送了就必须是 STANDARD / PSP / WEB3。
     */
    public static Input validate(Input in) {
        if (in == null) throw new IllegalArgumentException("模拟请求必填");
        if (in.providerCode() == null || in.providerCode().isBlank()) throw new IllegalArgumentException("合作方必填");
        if (in.amountUsd() == null || in.amountUsd().signum() <= 0) throw new IllegalArgumentException("交易金额（USD）必须大于 0");
        if (in.paymentCurrency() == null || !in.paymentCurrency().matches("[A-Z]{3}")) throw new IllegalArgumentException("交易币种须为三位大写编码");
        String country = upper(in.beneficiaryBankCountry()), region = upper(in.beneficiaryRegion());
        if (country != null && !country.matches("[A-Z]{2}")) throw new IllegalArgumentException("受益行国家须为两位大写编码");
        if (region != null && !region.matches("[A-Z]{2}-[A-Z0-9]{1,3}")) throw new IllegalArgumentException("受益人地区格式无效");
        if (region != null && country != null && !region.startsWith(country + "-")) throw new IllegalArgumentException("受益人地区 " + region + " 不属于受益行国家 " + country);
        if (in.paymentType() == null || !PAYMENT_TYPES.contains(in.paymentType())) throw new IllegalArgumentException("交易类型无效");
        if (in.clientSegment() == null || in.clientSegment().isBlank()) throw new IllegalArgumentException("客户分层必填");
        String flowCategory = C1Service.requestedFlowCategory(in.flowCategory());
        return new Input(in.providerCode().trim(), in.paymentCurrency(), country, region, in.amountUsd(), in.paymentType(), in.clientSegment().trim(), flowCategory, in.at());
    }

    /** 交易要素 → 规则执行上下文的受控路径（与 RuleExecutionContext.C8_PATHS 一致）。 */
    static Map<String, Object> contextValues(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                                             BigDecimal amountUsd, String paymentType, String clientSegment, String flowCategory) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("candidate.providerCode", providerCode);
        values.put("transaction.paymentCurrency", paymentCurrency);
        values.put("transaction.beneficiaryBankCountry", blankToNull(beneficiaryBankCountry));
        values.put("transaction.beneficiaryRegion", blankToNull(beneficiaryRegion));
        values.put("transaction.amountUsd", amountUsd == null ? null : amountUsd);
        values.put("transaction.paymentType", paymentType);
        values.put("transaction.clientSegment", clientSegment);
        values.put("transaction.flowCategory", blankToNull(flowCategory));
        return values;
    }

    private static final String NOTE = "C8 为累计打分项：遍历全部启用的评分组，适用当前合作方且条件命中的奖励分累加，合计封顶 100；未命中得 0 分，"
            + "候选仍然参与综合评分和排序。金额按美元等价金额（BigDecimal，含边界）比较。";

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String upper(String s) {
        String v = blankToNull(s);
        return v == null ? null : v.trim().toUpperCase();
    }

    private static Map<String, List<Object>> probeDomain() {
        Map<String, List<Object>> domain = new LinkedHashMap<>();
        domain.put(FIELD_CURRENCY, List.of("CNY", "USD", "HKD", "KGS", "CNH", "EUR", "AUD"));
        domain.put(FIELD_COUNTRY, List.of("CN", "KG", "RU", "HK", "US", "SG", "AE", "TR", "KZ", "AM"));
        domain.put(FIELD_REGION, List.of("CN-GD", "CN-BJ", "HK-HK", "KG-GB", "RU-MOW"));
        domain.put(FIELD_TYPE, List.of("TRADE", "TREASURY", "INTRAGROUP", "PAYROLL", "FEE", "REFUND", "OTHER"));
        domain.put(FIELD_SEGMENT, List.of("SME", "CORPORATE", "STANDARD"));
        domain.put(FIELD_FLOW_CATEGORY, List.copyOf(C1Service.FLOW_CATEGORIES.stream().sorted().toList()));
        domain.put(FIELD_AMOUNT_USD, List.of(new BigDecimal("1000"), new BigDecimal("50000"), new BigDecimal("1000000"), new BigDecimal("1500000")));
        return Collections.unmodifiableMap(domain);
    }
}
