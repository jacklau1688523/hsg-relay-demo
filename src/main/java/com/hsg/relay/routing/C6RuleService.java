package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsg.relay.domain.C6LimitMigration;
import com.hsg.relay.domain.C6RuleConfig;
import com.hsg.relay.domain.C6RuleVersion;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.repo.C6LimitMigrationRepository;
import com.hsg.relay.repo.C6RuleConfigRepository;
import com.hsg.relay.repo.C6RuleVersionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import com.hsg.relay.service.ExpressionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * C6 交易限额规则（FILTER，不计分）：草稿、发布、生效版本、历史版本、模拟试算、旧限额迁移，以及路由引擎调用的执行器。
 * <p>模型：一个 C6 配置 = 多条「限额规则」。每条规则 = 适用合作方 + 一棵 FIELD / GROUP 条件树（复用 C1 编辑器与服务端编译器）。规则之间没有 AND / OR：
 * 先按适用范围选出唯一的最优规则，再执行它的条件树。适用范围 = 合作方 + 条件树里的范围条件（交易币种 / 受益行国家 / 受益人地区 / 银行 BIC8 / 扣费方式，
 * 见 {@link C6LimitFieldResolver#SCOPE_FIELDS}）：范围条件全部成立规则才适用；旧版把币种 / 国家 / 地区 / BIC / 扣费方式存为规则属性（scope），
 * 执行时同样参与匹配，已发布版本不受影响。
 * <ul>
 *   <li>条件树可自由组合 C6 字段；只有整棵树不匹配才剔除候选，已配置的限额条件保留对应原因码。</li>
 *   <li>适用优先级：精确地区 8 &gt; 精确国家 4 &gt; 指定 BIC 2 &gt; 精确币种 1（规则属性与范围条件按字段取一次，不重复计分；扣费方式不计分）；
 *       同精度且范围重叠的两条规则不能同时启用（发布拒绝）；
 *       运行期出现同精度并列按 LIMIT_CONFIG_CONFLICT 阻断，不挑任意一条；选中最优规则后即使超限也不回退到其它规则；</li>
 *   <li>没有适用规则：LIMIT_CONFIG_MISSING 阻断（不默认 PASS）；求值异常：LIMIT_EVALUATION_ERROR 阻断（读取失败不当 0）；</li>
 *   <li>草稿不参与执行；执行只用已发布版本；某一决策时间生效的是「生效时间不晚于它」的最高版本，回放按决策时间取版本。</li>
 * </ul>
 * 金额一律 BigDecimal（美元等价）；条件常量以十进制文本保存，解析时不经过 double。
 */
@Service
public class C6RuleService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(C6RuleService.class);
    public static final String RULE_CODE = "C6", RULE_TYPE = "FILTER";
    public static final String AUDIT_TYPE = "C6_RULE";
    public static final String REASON_PER_PAYMENT = "LIMIT_PER_PAYMENT", REASON_DAILY = "LIMIT_DAILY";
    public static final String REASON_CONDITION = "LIMIT_CONDITION", REASON_MISSING = "LIMIT_CONFIG_MISSING";
    public static final String REASON_CONFLICT = "LIMIT_CONFIG_CONFLICT", REASON_ERROR = "LIMIT_EVALUATION_ERROR";
    public static final String STATUS_PASS = "PASS", STATUS_FAIL = "FAIL";
    static final String REACH_SOURCE = "REACH";
    static final int MAX_RULES = 50, MAX_NAME = 60;
    private static final Set<String> CHARGES = Set.of("OUR", "SHA", "BEN");

    private final C6RuleConfigRepository configs;
    private final C6RuleVersionRepository versions;
    private final C6LimitMigrationRepository migrations;
    private final RuleAuditRepository audit;
    private final ExpressionService expressions;
    private final ObjectMapper json;
    private final Clock clock;
    private final String publishers;
    private final RoutingService routing;
    private final CommercialMtdService mtd;
    /** 已编译条件缓存：键 = 条件节点 JSON 的摘要（同一份条件只编译一次；条件变了这个键自然失效）。 */
    private final Map<String, ExpressionService.Compiled> compiledCache = new ConcurrentHashMap<>();

    public C6RuleService(C6RuleConfigRepository configs, C6RuleVersionRepository versions, C6LimitMigrationRepository migrations,
                         RuleAuditRepository audit, ExpressionService expressions, ObjectMapper json, Clock clock,
                         @Value("${relay.score-rule.publishers:}") String publishers, RoutingService routing,
                         CommercialMtdService mtd) {
        this.configs = configs;
        this.versions = versions;
        this.migrations = migrations;
        this.audit = audit;
        this.expressions = expressions;
        this.json = json;
        this.clock = clock;
        this.publishers = publishers == null ? "" : publishers.trim();
        this.routing = routing;
        this.mtd = mtd;
    }

    // ---------- 模型 ----------

    /** 一条限额规则的适用范围。ALL 为通配；bics 为空表示任意银行；charges 为空表示任意扣费方式。 */
    public record Scope(List<String> providers, String currency, String country, String region, List<String> bics, List<String> charges) {
        public Scope {
            providers = providers == null ? List.of() : List.copyOf(new ArrayList<>(new TreeSet<>(providers)));
            bics = bics == null ? List.of() : List.copyOf(new ArrayList<>(new TreeSet<>(bics)));
            charges = charges == null ? List.of() : List.copyOf(new ArrayList<>(new TreeSet<>(charges)));
        }

        /** 匹配精度：精确地区 8、精确国家 4、指定 BIC 2、精确币种 1。 */
        public int specificity() {
            return (!"ALL".equals(region) ? 8 : 0) + (!"ALL".equals(country) ? 4 : 0) + (bics.isEmpty() ? 0 : 2) + (!"ALL".equals(currency) ? 1 : 0);
        }

        /** 稳定指纹（迁移映射、规则 ID 派生用）：与行号无关，同一范围指纹相同。 */
        public String fingerprint() {
            return sha256(String.join("|", String.join(",", new TreeSet<>(providers)), currency, country, region,
                    String.join(",", new TreeSet<>(bics)), String.join(",", new TreeSet<>(charges)))).substring(0, 16).toUpperCase();
        }
    }

    /** 一条限额规则。condition 是 GROUP 条件树（叶子带可选 failureCode）；source 记录它从哪来（旧覆盖行迁移时带原行快照）。 */
    public record Rule(String ruleId, String name, boolean enabled, Scope scope, JsonNode condition, JsonNode source) {
    }

    /** 一个版本的完整配置。 */
    public record RuleSet(String ruleCode, String ruleType, List<Rule> rules) {
        public RuleSet {
            rules = rules == null ? List.of() : List.copyOf(rules);
        }
    }

    public record RuleSummary(String ruleId, String name, boolean enabled, Scope scope, BigDecimal perPaymentUsd, BigDecimal dailyUsd,
                              String expression, String sourceType, Integer sourceReachIndex) {
    }

    public record DraftView(RuleSet rules, JsonNode tree, int version, String updatedBy, LocalDateTime updatedAt, boolean migrated) {
    }

    public record PublishedView(int version, RuleSet rules, JsonNode tree, LocalDateTime effectiveFrom, LocalDateTime publishedAt,
                                String publishedBy, String note, List<RuleSummary> summary) {
    }

    public record VersionSummary(int version, LocalDateTime effectiveFrom, LocalDateTime publishedAt, String publishedBy, String note,
                                 List<RuleSummary> rules) {
    }

    public record CheckResult(boolean ok, List<String> errors, List<String> warnings, List<RuleSummary> rules) {
    }

    /** 页面一次取齐：草稿、当前最新已发布版本、草稿是否与已发布不同、历史版本、迁移状态。 */
    public record View(String ruleCode, String ruleType, DraftView draft, PublishedView published, boolean draftChanged,
                       boolean publishedAhead, List<VersionSummary> history, Map<String, Object> migration) {
    }

    public record PublishRequest(Integer expectedDraftVersion, String operator, String note, LocalDateTime effectiveFrom) {
    }

    public LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    // ---------- 读取 ----------

    public View view() {
        C6RuleConfig config = configs.findById(RULE_CODE).orElse(null);
        PublishedView published = latest();
        RuleSet draft = config == null || config.draftJson == null ? null : read(config.draftJson);
        boolean changed = published == null ? draft != null : draft == null || !same(draft, published.rules());
        return new View(RULE_CODE, RULE_TYPE,
                draft == null ? null : new DraftView(draft, toTree(draft), config.draftVersion, config.draftUpdatedBy, config.draftUpdatedAt, config.draftMigrated),
                published, changed, published != null && published.effectiveFrom().isAfter(now()), history(), migrationReport());
    }

    public List<VersionSummary> history() {
        return versions.findByRuleCodeOrderByVersionDesc(RULE_CODE).stream().map(this::summarize).toList();
    }

    public PublishedView version(int version) {
        return toView(versions.findByRuleCodeAndVersion(RULE_CODE, version)
                .orElseThrow(() -> new IllegalArgumentException("C6 限额规则没有版本 v" + version)));
    }

    /** 决策时间 at 生效的版本；没有（从未发布，或最早版本的生效时间还没到）返回 null，此时路由引擎沿用旧覆盖行限额。 */
    public PublishedView effectiveAt(LocalDateTime at) {
        if (at == null) return null;
        return versions.findTopByRuleCodeAndEffectiveFromLessThanEqualOrderByEffectiveFromDescVersionDesc(RULE_CODE, at).map(this::toView).orElse(null);
    }

    /** 已发布版本清单（测试与页面用）。 */
    public boolean hasPublished() {
        return versions.findTopByRuleCodeOrderByVersionDesc(RULE_CODE).isPresent();
    }

    private PublishedView latest() {
        return versions.findTopByRuleCodeOrderByVersionDesc(RULE_CODE).map(this::toView).orElse(null);
    }

    private PublishedView toView(C6RuleVersion v) {
        RuleSet set = read(v.payloadJson);
        return new PublishedView(v.version, set, toTree(set), v.effectiveFrom, v.publishedAt, v.publishedBy, v.note, summarize(set));
    }

    private VersionSummary summarize(C6RuleVersion v) {
        return new VersionSummary(v.version, v.effectiveFrom, v.publishedAt, v.publishedBy, v.note, summarize(read(v.payloadJson)));
    }

    List<RuleSummary> summarize(RuleSet set) {
        List<RuleSummary> out = new ArrayList<>();
        for (Rule r : set.rules()) {
            // 摘要用于展示：条件不合法（校验未通过的草稿）时限额留空、表达式说明原因，不在这里抛错
            BigDecimal perPayment = null, daily = null;
            String expression;
            try {
                Mandatory m = mandatory(r.condition());
                perPayment = m.perPaymentUsd();
                daily = m.dailyUsd();
                expression = readable(r.condition());
            } catch (RuntimeException ex) {
                expression = "（无法编译：" + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()) + "）";
            }
            out.add(new RuleSummary(r.ruleId(), r.name(), r.enabled(), r.scope(), perPayment, daily, expression,
                    r.source() == null ? null : r.source().path("type").asText(null), r.source() == null ? null : r.source().has("reachIndex") ? Integer.valueOf(r.source().path("reachIndex").asInt()) : null));
        }
        return out;
    }

    public List<RuleAudit> audits() {
        return audit.findAll().stream().filter(a -> AUDIT_TYPE.equals(a.objectType) && RULE_CODE.equals(a.objectId))
                .sorted(Comparator.comparing((RuleAudit a) -> a.operatedAt).reversed().thenComparing(a -> a.id, Comparator.reverseOrder())).toList();
    }

    // ---------- 草稿 / 校验 / 发布 ----------

    /** 解析页面提交的条件树（C1 编辑器形态：外层虚拟组 + 多个根条件组，根上带 ruleId / alias / enabled / scope / source）。金额常量按精确十进制读取。 */
    public RuleSet parse(String body) {
        JsonNode tree = readExact(body);
        if (tree == null || !tree.isObject()) throw new IllegalArgumentException("条件树不能为空");
        JsonNode roots = tree.path("children");
        if (tree.path("rules").isArray()) return fromRulesJson(tree);   // 也接受 {rules:[...]} 的规范形态
        if (!roots.isArray() || roots.isEmpty()) throw new IllegalArgumentException("至少需要一个根条件组（限额规则）");
        if (roots.size() > MAX_RULES) throw new IllegalArgumentException("最多 " + MAX_RULES + " 条限额规则");
        List<Rule> rules = new ArrayList<>();
        for (int i = 0; i < roots.size(); i++) {
            JsonNode root = roots.get(i);
            if (!"GROUP".equals(root.path("type").asText("GROUP")) || !root.path("children").isArray())
                throw new IllegalArgumentException("规则 " + (i + 1) + " 必须是条件组");
            String name = root.path("alias").asText("").trim();
            if (name.isEmpty()) name = "限额规则 " + (i + 1);
            rules.add(new Rule(root.path("ruleId").asText("").trim(), name, root.path("enabled").asBoolean(true), parseScope(root.path("scope")), root, root.get("source")));
        }
        return new RuleSet(RULE_CODE, RULE_TYPE, rules);
    }

    /** 规范形态 {ruleCode, ruleType, rules:[{ruleId,name,enabled,scope,condition,source}]}（版本快照里保存的就是它）。 */
    private RuleSet fromRulesJson(JsonNode node) {
        List<Rule> rules = new ArrayList<>();
        for (JsonNode r : node.path("rules")) rules.add(new Rule(r.path("ruleId").asText(""), r.path("name").asText(""), r.path("enabled").asBoolean(true),
                parseScope(r.path("scope")), r.path("condition"), r.get("source")));
        return new RuleSet(RULE_CODE, RULE_TYPE, rules);
    }

    RuleSet read(String payload) {
        try {
            return fromRulesJson(json.readTree(payload));
        } catch (Exception ex) {
            throw new IllegalStateException("C6 限额规则配置不可读", ex);
        }
    }

    /** C1 编辑器形态：外层虚拟组（无 logic）+ 各规则作为根条件组，规则属性挂在根节点上。 */
    public JsonNode toTree(RuleSet set) {
        ObjectNode wrapper = json.createObjectNode();
        wrapper.put("rootGroups", true);
        ArrayNode children = wrapper.putArray("children");
        for (Rule r : set.rules()) {
            ObjectNode root = r.condition() != null && r.condition().isObject() ? ((ObjectNode) r.condition().deepCopy()) : json.createObjectNode();
            root.put("type", "GROUP").put("alias", r.name()).put("ruleId", r.ruleId()).put("enabled", r.enabled());
            root.set("scope", json.valueToTree(r.scope()));
            if (!root.path("children").isArray()) root.putArray("children");
            if (r.source() != null) root.set("source", r.source());
            children.add(root);
        }
        return wrapper;
    }

    private JsonNode readExact(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            // 小数按精确十进制读取，避免 JSON 数字先变成 double
            return json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(body);
        } catch (Exception ex) {
            throw new IllegalArgumentException("请求 JSON 无效： " + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()), ex);
        }
    }

    private static Scope parseScope(JsonNode s) {
        List<String> providers = new ArrayList<>(), bics = new ArrayList<>(), charges = new ArrayList<>();
        for (JsonNode p : s.path("providers")) providers.add(p.asText().trim());
        for (JsonNode p : s.path("bics")) bics.add(p.asText().trim().toUpperCase());
        for (JsonNode p : s.path("charges")) charges.add(p.asText().trim().toUpperCase());
        String currency = text(s.path("currency"), "ALL"), country = text(s.path("country"), "ALL"), region = text(s.path("region"), "ALL");
        return new Scope(providers, currency, country, region, bics, charges);
    }

    private static String text(JsonNode node, String fallback) {
        String v = node.asText("").trim().toUpperCase();
        return v.isEmpty() ? fallback : v;
    }

    /** 保存草稿：只做基础检查（规则 ID 唯一、条件能编译、不含函数条件）；合作方与强制限额条件可留待后续补齐，发布前再严格检查。 */
    @Transactional
    public View saveDraft(String body, Integer expectedDraftVersion, String operator) {
        RuleSet set = normalize(parse(body));
        CheckResult check = structure(set, false);
        if (!check.ok()) throw new IllegalArgumentException("草稿校验未通过：\n- " + String.join("\n- ", check.errors()));
        String who = requireText(operator, "操作人不能为空");
        C6RuleConfig config = configs.findById(RULE_CODE).orElseGet(() -> new C6RuleConfig(RULE_CODE));
        if (expectedDraftVersion != null && expectedDraftVersion != config.draftVersion)
            throw new IllegalArgumentException("草稿已被他人修改（当前草稿 v" + config.draftVersion + "），请刷新后重新编辑");
        String before = config.draftJson;
        config.draftJson = write(set);
        config.draftUpdatedBy = who;
        config.draftUpdatedAt = now();
        config.draftMigrated = false;
        config.draftVersion++;
        configs.save(config);
        audit.save(new RuleAudit(AUDIT_TYPE, RULE_CODE, "SAVE_DRAFT", who, before, config.draftJson));
        return view();
    }

    /** 结构校验 + 发布前检查（同精度范围不重叠），不落库。 */
    public CheckResult check(String body) {
        return check(normalize(parse(body)));
    }

    public CheckResult check(RuleSet set) {
        return structure(set, true);
    }

    /** 规范形式：规则按提交顺序；规则 ID 为空的补号。 */
    private RuleSet normalize(RuleSet set) {
        List<Rule> rules = new ArrayList<>();
        for (Rule r : set.rules()) rules.add(new Rule(r.ruleId() == null || r.ruleId().isBlank() ? newRuleId() : r.ruleId().trim(), r.name(), r.enabled(), r.scope(), r.condition(), r.source()));
        return new RuleSet(RULE_CODE, RULE_TYPE, rules);
    }

    static String newRuleId() {
        return "C6-R-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    }

    private static final List<String> CONDITION_KEYS = List.of("type", "logic", "children", "field", "operator", "value", "functionCode", "arguments", "id", "leftOperand");

    /**
     * 结构校验。草稿（forPublish=false）只做基础检查：规则 ID / 名称、条件树存在且能编译、不含函数条件、字段与原因码有效——
     * 合作方为空表示全部合作方；限额字段可按业务需要组合。发布前检查还会检查规则之间的范围冲突。errors 为空即通过。
     */
    private CheckResult structure(RuleSet set, boolean forPublish) {
        List<String> errors = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        if (set.rules().isEmpty()) errors.add("至少需要一条限额规则");
        for (Rule r : set.rules()) {
            String who = "规则「" + r.name() + "」";
            if (r.ruleId() == null || !r.ruleId().matches("[A-Z0-9][A-Z0-9-]{2,63}")) errors.add(who + "：规则 ID 须为 3~64 位大写字母、数字与连字符");
            if (!ids.add(r.ruleId())) errors.add(who + "：规则 ID " + r.ruleId() + " 重复");
            if (r.name() == null || r.name().isBlank() || r.name().length() > MAX_NAME) errors.add(who + "：名称须为 1~" + MAX_NAME + " 个字符");
            errors.addAll(scopeErrors(who, r.scope()));
            errors.addAll(conditionErrors(who, r.condition(), forPublish));
        }
        if (forPublish) {
            for (int i = 0; i < set.rules().size(); i++)
                for (int j = i + 1; j < set.rules().size(); j++) {
                    Rule a = set.rules().get(i), b = set.rules().get(j);
                    if (!a.enabled() || !b.enabled() || totalSpecificity(a) != totalSpecificity(b)) continue;
                    List<String> shared = new ArrayList<>(a.scope().providers().isEmpty()
                            ? b.scope().providers() : a.scope().providers());
                    if (!b.scope().providers().isEmpty()) shared.retainAll(b.scope().providers());
                    if (a.scope().providers().isEmpty() && b.scope().providers().isEmpty()) shared.add("全部合作方");
                    if (shared.isEmpty() || !overlap(a, b)) continue;
                    errors.add("规则「" + a.name() + "」与「" + b.name() + "」的匹配范围重叠且精度相同（合作方 " + String.join("/", shared) + "），无法确定优先级；请收窄其中一条的范围");
                }
        }
        return new CheckResult(errors.isEmpty(), errors, List.of(), summarize(set));
    }

    private static List<String> scopeErrors(String who, Scope s) {
        List<String> errors = new ArrayList<>();
        if (!s.currency().matches("ALL|[A-Z]{3}")) errors.add(who + "：交易币种须为 ALL 或三位大写编码");
        if (!s.country().matches("ALL|[A-Z]{2}")) errors.add(who + "：受益行国家须为 ALL 或两位大写编码");
        if (!s.region().matches("ALL|[A-Z]{2}-[A-Z0-9]{1,3}")) errors.add(who + "：受益人地区须为 ALL 或 ISO3166-2 编码");
        if (!"ALL".equals(s.region()) && !"ALL".equals(s.country()) && !s.region().startsWith(s.country() + "-"))
            errors.add(who + "：受益人地区 " + s.region() + " 与受益行国家 " + s.country() + " 不一致");
        if (!"ALL".equals(s.region()) && "ALL".equals(s.country())) errors.add(who + "：指定受益人地区 " + s.region() + " 时受益行国家须为 " + s.region().substring(0, 2) + "，不能为 ALL");
        if (s.bics().stream().anyMatch(b -> !b.matches("[A-Z]{6}[A-Z0-9]{2}"))) errors.add(who + "：银行范围须为 BIC8 编码");
        if (!CHARGES.containsAll(s.charges())) errors.add(who + "：扣费方式须为 OUR / SHA / BEN");
        return errors;
    }

    /**
     * 两条规则的适用范围是否可能同时命中（发布前检查用）。每条规则按范围字段归集允许的取值（旧规则属性 + AND 锚定的等于 / IN 范围条件；
     * OR 组里的范围条件和「不等于」无法静态判定，按不限处理），某字段两边都有限制且取值不相交 → 不重叠。
     */
    private static boolean overlap(Rule a, Rule b) {
        Map<String, Set<String>> ca = constraints(a), cb = constraints(b);
        for (String field : C6LimitFieldResolver.SCOPE_FIELDS) {
            Set<String> x = ca.get(field), y = cb.get(field);
            if (x != null && y != null && x.stream().noneMatch(y::contains)) return false;
        }
        return true;
    }

    private static Map<String, Set<String>> constraints(Rule r) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        Scope s = r.scope();
        if (!"ALL".equals(s.currency())) out.put(C6LimitFieldResolver.FIELD_CURRENCY, new HashSet<>(Set.of(s.currency())));
        if (!"ALL".equals(s.country())) out.put(C6LimitFieldResolver.FIELD_COUNTRY, new HashSet<>(Set.of(s.country())));
        if (!"ALL".equals(s.region())) out.put(C6LimitFieldResolver.FIELD_REGION, new HashSet<>(Set.of(s.region())));
        if (!s.bics().isEmpty()) out.put(C6LimitFieldResolver.FIELD_BIC8, new HashSet<>(s.bics()));
        if (!s.charges().isEmpty()) out.put(C6LimitFieldResolver.FIELD_CHARGE, new HashSet<>(s.charges()));
        List<JsonNode> leaves = new ArrayList<>();
        if (r.condition() != null && r.condition().path("children").isArray()) anchored(r.condition(), leaves);
        for (JsonNode leaf : leaves) {
            String field = leaf.path("field").asText(""), op = leaf.path("operator").asText("");
            if (!C6LimitFieldResolver.SCOPE_FIELDS.contains(field) || !"EQ".equals(op) && !"IN".equals(op)) continue;
            Set<String> values = out.computeIfAbsent(field, k -> new HashSet<>());
            for (String part : leaf.path("value").asText("").split(",")) if (!part.isBlank()) values.add(part.trim());
        }
        return out;
    }

    /** 两个强制限额条件（AND 锚定、字段固定、LTE、非负十进制常量）。 */
    record Mandatory(JsonNode amountLeaf, String amountPath, BigDecimal perPaymentUsd, JsonNode dailyLeaf, String dailyPath, BigDecimal dailyUsd) {
    }

    /** 条件树结构：不含函数条件、叶子字段均为 C6 字段且能编译。 */
    private List<String> conditionErrors(String who, JsonNode root, boolean forPublish) {
        List<String> errors = new ArrayList<>();
        if (root == null || !root.path("children").isArray()) { errors.add(who + "：缺少条件树"); return errors; }
        List<JsonNode> leaves = new ArrayList<>(), anchoredLeaves = new ArrayList<>();
        anchored(root, anchoredLeaves);
        walk(root, n -> {
            if ("FUNCTION".equals(n.path("type").asText()) || n.hasNonNull("functionCode")) errors.add(who + "：C6 限额规则不开放函数条件");
            if (!n.path("children").isArray()) leaves.add(n);
        });
        for (JsonNode leaf : leaves) {
            String field = leaf.path("field").asText("");
            if (!C6_LIMIT_FIELDS.contains(field)) errors.add(who + "：字段 " + field + " 不能用于 C6 限额条件（可用：" + String.join(" / ", C6_LIMIT_FIELDS) + "）");
            errors.addAll(addErrors(who, leaf, forPublish));
            String code = failureCode(leaf);
            if (!code.isEmpty() && !REASON_CODES.contains(code)) errors.add(who + "：失败原因码 " + code + " 无效");
            if (C6LimitFieldResolver.SCOPE_FIELDS.contains(field)) errors.addAll(scopeLeafErrors(who, leaf, anchoredLeaves.contains(leaf)));
            else if (C6_LIMIT_FIELDS.contains(field)) {
                try {
                    if (new BigDecimal(leaf.path("value").asText("").trim()).signum() < 0)
                        errors.add(who + "：金额条件不能为负数");
                } catch (NumberFormatException ex) {
                    errors.add(who + "：金额条件须为有效数字（" + leaf.path("value").asText("") + "）");
                }
            }
        }
        return compileErrors(who, root, errors);
    }

    /** 范围条件（适用范围字段）：只做等值 / 不等 / IN 比较，条件值按字段格式校验（大写编码；IN 为逗号分隔的多个值）。 */
    private static List<String> scopeLeafErrors(String who, JsonNode leaf, boolean anchored) {
        List<String> errors = new ArrayList<>();
        if (!anchored) errors.add(who + "：范围条件只表示「规则是否适用」，须放在 AND 条件组里（不能放在 OR 组里，否则范围成立时整组成立，限额条件会被绕过）");
        errors.addAll(scopeLeafValueErrors(who, leaf));
        return errors;
    }

    private static List<String> scopeLeafValueErrors(String who, JsonNode leaf) {
        List<String> errors = new ArrayList<>();
        String field = leaf.path("field").asText(""), op = leaf.path("operator").asText(""), value = leaf.path("value").asText("").trim();
        if (!List.of("EQ", "NE", "IN").contains(op)) errors.add(who + "：范围条件 " + field + " 只支持 等于 / 不等于 / 属于（IN）");
        String format = C6LimitFieldResolver.FIELD_CURRENCY.equals(field) ? "[A-Z]{3}" : C6LimitFieldResolver.FIELD_COUNTRY.equals(field) ? "[A-Z]{2}"
                : C6LimitFieldResolver.FIELD_REGION.equals(field) ? "[A-Z]{2}-[A-Z0-9]{1,3}" : C6LimitFieldResolver.FIELD_BIC8.equals(field) ? "[A-Z]{6}[A-Z0-9]{2}" : "OUR|SHA|BEN";
        String label = C6LimitFieldResolver.FIELD_CURRENCY.equals(field) ? "交易币种须为三位大写编码" : C6LimitFieldResolver.FIELD_COUNTRY.equals(field) ? "受益行国家须为两位大写编码"
                : C6LimitFieldResolver.FIELD_REGION.equals(field) ? "受益人地区须为 ISO3166-2 编码（如 CN-GD）" : C6LimitFieldResolver.FIELD_BIC8.equals(field) ? "银行范围须为 BIC8 编码" : "扣费方式须为 OUR / SHA / BEN";
        String[] parts = "IN".equals(op) ? value.split(",") : new String[]{value};
        if (value.isEmpty() || Arrays.stream(parts).anyMatch(x -> !x.trim().matches(format))) errors.add(who + "：范围条件 " + field + "：" + label);
        return errors;
    }

    /** 已有明确错误时不再编译（编译器对不适用字段 / 非数字常量的报错不如上面具体）。 */
    private List<String> compileErrors(String who, JsonNode root, List<String> errors) {
        if (errors.isEmpty()) {
            try {
                compileCached(root, "draft", "root");
            } catch (RuntimeException ex) {
                errors.add(who + "：条件无法编译：" + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
            }
        }
        return errors;
    }

    // ---------- 「加法计算」左操作数：元数据字段 A + 元数据字段 B ----------

    /** 叶子是否为加法条件（左操作数 EXPRESSION / ADD）。 */
    static boolean isAdd(JsonNode leaf) {
        JsonNode left = leaf.get("leftOperand");
        return left != null && "EXPRESSION".equals(left.path("source").asText()) && "ADD".equals(left.path("operation").asText()) && left.path("operands").isArray();
    }

    /** 加法条件的两个操作数字段（按顺序）；不是加法条件返回空表。 */
    static List<String> addOperands(JsonNode leaf) {
        if (!isAdd(leaf)) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode o : leaf.get("leftOperand").path("operands")) if ("FIELD".equals(o.path("source").asText())) out.add(o.path("fieldCode").asText(""));
        return out;
    }

    /** 每日限额强制条件：当日累计 + 本笔金额 ≤ 限额。 */
    static boolean isDailyAdd(JsonNode leaf) {
        List<String> operands = addOperands(leaf);
        return operands.size() == 2 && operands.contains(C6LimitFieldResolver.FIELD_TODAY_USED)
                && (operands.contains(C6LimitFieldResolver.FIELD_TXN_AMOUNT) || operands.contains(C6LimitFieldResolver.FIELD_AMOUNT));
    }

    /**
     * 加法条件结构校验：恰好两个 FIELD 操作数、都是 C6 可用字段、第一个与条件字段一致；旧版派生字段 providerProjectedDailyUsedUsd
     * 已经包含本笔金额，不允许再出现在加法里（会把本笔金额算两次；草稿可先保存，发布前检查拦住）。
     */
    private static List<String> addErrors(String who, JsonNode leaf, boolean forPublish) {
        if (leaf.get("leftOperand") == null) return List.of();
        List<String> errors = new ArrayList<>();
        JsonNode left = leaf.get("leftOperand");
        if (!isAdd(leaf) || left.path("operands").size() != 2) {
            errors.add(who + "：左操作数只支持「字段 + 字段」加法（EXPRESSION / ADD，两个 FIELD 操作数）");
            return errors;
        }
        List<String> operands = addOperands(leaf);
        if (operands.size() != 2) errors.add(who + "：加法表达式的操作数只能是元数据字段");
        for (String operand : operands) {
            if (!C6_LIMIT_FIELDS.contains(operand)) errors.add(who + "：加法表达式的字段 " + operand + " 不能用于 C6 限额条件");
            else if (forPublish && C6LimitFieldResolver.FIELD_PROJECTED.equals(operand))
                errors.add(who + "：字段 providerProjectedDailyUsedUsd 已包含本笔金额，不能再参与相加（会重复计算本笔）；请改用「合作方当日累计金额 + 本笔交易金额」");
        }
        if (!operands.isEmpty() && !operands.get(0).equals(leaf.path("field").asText("")))
            errors.add(who + "：加法表达式的第一个字段须与条件字段一致");
        if (!"LTE".equals(leaf.path("operator").asText())) errors.add(who + "：加法条件须为「小于等于 ≤」");
        return errors;
    }

    /** 加法条件叶子：field = 字段 A，leftOperand = {EXPRESSION, ADD, [FIELD A, FIELD B]}，operator / value / failureCode 与普通条件相同。 */
    private ObjectNode addLeaf(String fieldA, String fieldB, BigDecimal limit, String failureCode) {
        ObjectNode leaf = json.createObjectNode();
        leaf.put("type", "FIELD").put("field", fieldA).put("operator", "LTE").put("value", limit.toPlainString()).put("failureCode", failureCode);
        ObjectNode left = leaf.putObject("leftOperand");
        left.put("source", "EXPRESSION").put("operation", "ADD");
        com.fasterxml.jackson.databind.node.ArrayNode operands = left.putArray("operands");
        operands.addObject().put("source", "FIELD").put("fieldCode", fieldA);
        operands.addObject().put("source", "FIELD").put("fieldCode", fieldB);
        return leaf;
    }

    /** 叶子上的失败原因码（C6 扩展属性）；没有或为空节点时返回空串。 */
    private static String failureCode(JsonNode leaf) {
        JsonNode code = leaf.get("failureCode");
        return code == null || !code.isTextual() ? "" : code.asText().trim();
    }

    private static void walk(JsonNode node, java.util.function.Consumer<JsonNode> visitor) {
        visitor.accept(node);
        for (JsonNode child : node.path("children")) walk(child, visitor);
    }

    /** AND 锚定的叶子：从根开始只经过 AND 组（单元素组视为直通）；OR 组里的条件不锚定。 */
    private static void anchored(JsonNode group, List<JsonNode> out) {
        boolean and = !"OR".equals(group.path("logic").asText("AND")) || group.path("children").size() == 1;
        for (JsonNode child : group.path("children")) {
            if (child.path("children").isArray()) { if (and) anchored(child, out); }
            else if (and) out.add(child);
        }
    }

    /**
     * 两个强制限额条件（整棵树内按出现顺序找第一个，不限于 AND 锚定——放在 OR 组里的强制条件执行时照样生效，不能被 OR 绕过）：
     * 单笔 = 普通字段条件「本笔金额 ≤ 限额」；每日 = 加法条件「当日累计 + 本笔金额 ≤ 限额」，或旧版的派生字段条件 providerProjectedDailyUsedUsd ≤ 限额（兼容）。
     */
    private Mandatory mandatory(JsonNode root) {
        List<JsonNode> leaves = new ArrayList<>();
        if (root != null && root.path("children").isArray()) walk(root, n -> { if (!n.path("children").isArray()) leaves.add(n); });
        JsonNode amount = null, daily = null;
        for (JsonNode leaf : leaves) {
            String field = leaf.path("field").asText("");
            if (amount == null && !isAdd(leaf) && AMOUNT_FIELDS.contains(field)) amount = leaf;
            if (daily == null && (isDailyAdd(leaf) || (!isAdd(leaf) && C6LimitFieldResolver.FIELD_PROJECTED.equals(field)))) daily = leaf;
        }
        return new Mandatory(amount, null, amount == null ? null : decimal(amount), daily, null, daily == null ? null : decimal(daily));
    }

    private static BigDecimal decimal(JsonNode leaf) {
        return new BigDecimal(leaf.path("value").asText("").trim());
    }

    /** 发布草稿。任一项不满足都拒绝，已发布版本不变：权限 → 草稿未被他人改动 → 结构 → 规则间范围冲突 → 生效时间。 */
    @Transactional
    public PublishedView publish(PublishRequest request) {
        if (request == null) throw new IllegalArgumentException("发布请求不能为空");
        String who = requireText(request.operator(), "发布必须提供操作人");
        if (!publishers.isEmpty() && Arrays.stream(publishers.split(",")).map(String::trim).noneMatch(who::equals))
            throw new IllegalArgumentException("操作人 " + who + " 不在规则发布名单内，不能发布 " + RULE_CODE);
        C6RuleConfig config = configs.findById(RULE_CODE).orElseThrow(() -> new IllegalArgumentException("C6 限额规则没有草稿，不能发布"));
        if (request.expectedDraftVersion() != null && request.expectedDraftVersion() != config.draftVersion)
            throw new IllegalArgumentException("草稿已被他人修改（当前草稿 v" + config.draftVersion + "），请刷新后重新发布");
        RuleSet draft = normalize(read(config.draftJson));
        CheckResult check = structure(draft, true);
        if (!check.ok()) throw new IllegalArgumentException("发布校验未通过：\n- " + String.join("\n- ", check.errors()));
        C6RuleVersion last = versions.findTopByRuleCodeOrderByVersionDesc(RULE_CODE).orElse(null);
        int next = last == null ? 1 : last.version + 1;
        LocalDateTime effectiveFrom = request.effectiveFrom() == null ? now() : request.effectiveFrom();
        if (effectiveFrom.isAfter(now().plusDays(366))) throw new IllegalArgumentException("生效时间不能晚于一年以后");
        if (last != null) {
            if (effectiveFrom.isBefore(last.effectiveFrom)) throw new IllegalArgumentException("生效时间不能早于上一版本 v" + last.version + " 的生效时间 " + last.effectiveFrom);
            if (effectiveFrom.isBefore(last.publishedAt)) throw new IllegalArgumentException("生效时间不能早于上一版本 v" + last.version + " 的发布时间 " + last.publishedAt + "，否则会改变已发生决策的回放结果");
        }
        String payload = write(draft);
        versions.save(new C6RuleVersion(RULE_CODE, next, RULE_TYPE, payload, effectiveFrom, now(), who, request.note() == null ? null : request.note().trim()));
        config.publishedVersion = next;
        config.publishedAt = now();
        config.publishedBy = who;
        configs.save(config);
        audit.save(new RuleAudit(AUDIT_TYPE, RULE_CODE, "PUBLISH", who, last == null ? null : last.payloadJson, payload));
        return version(next);
    }

    /** 校验已保存的草稿（页面「校验」按钮）。 */
    public CheckResult checkDraft() {
        C6RuleConfig config = configs.findById(RULE_CODE).orElse(null);
        if (config == null || config.draftJson == null) return new CheckResult(false, List.of("没有草稿"), List.of(), List.of());
        return check(normalize(read(config.draftJson)));
    }

    // ---------- 编译 ----------

    private static final Set<String> C6_AMOUNT_FIELDS = Set.of(C6LimitFieldResolver.FIELD_AMOUNT, C6LimitFieldResolver.FIELD_TODAY_USED, C6LimitFieldResolver.FIELD_PROJECTED, C6LimitFieldResolver.FIELD_TXN_AMOUNT);
    /** 条件树里可用的全部字段：金额字段 + 范围字段。 */
    private static final Set<String> C6_LIMIT_FIELDS = union(C6_AMOUNT_FIELDS, C6LimitFieldResolver.SCOPE_FIELDS);

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> out = new HashSet<>(a);
        out.addAll(b);
        return Set.copyOf(out);
    }
    /** 范围字段及其精度权重（与旧规则属性的精度一致）；扣费方式权重 0，只参与匹配。 */
    private static final Map<String, Integer> SCOPE_WEIGHT = Map.of(C6LimitFieldResolver.FIELD_REGION, 8, C6LimitFieldResolver.FIELD_COUNTRY, 4,
            C6LimitFieldResolver.FIELD_BIC8, 2, C6LimitFieldResolver.FIELD_CURRENCY, 1);
    /** 「本笔金额」字段：新配置用 transactionAmountUsd，旧配置用 amountUsd；两者语义相同，识别强制条件时一视同仁。 */
    private static final Set<String> AMOUNT_FIELDS = Set.of(C6LimitFieldResolver.FIELD_AMOUNT, C6LimitFieldResolver.FIELD_TXN_AMOUNT);
    private static final Set<String> REASON_CODES = Set.of(REASON_PER_PAYMENT, REASON_DAILY, REASON_CONDITION);

    /** 去掉 C6 扩展属性（failureCode 等），数字常量转成十进制文本，交给 ExpressionService 编译。 */
    private ExpressionService.Node toNode(JsonNode node) {
        try {
            return json.treeToValue(conditionOnly(node), ExpressionService.Node.class);
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("条件节点无效：" + node.path("field").asText(node.path("type").asText("")), ex);
        }
    }

    private JsonNode conditionOnly(JsonNode node) {
        if (node.path("children").isArray()) {
            ObjectNode out = json.createObjectNode();
            for (String key : CONDITION_KEYS) if (!key.equals("children") && node.has(key) && !node.get(key).isNull()) out.set(key, node.get(key));
            ArrayNode children = out.putArray("children");
            for (JsonNode child : node.path("children")) children.add(conditionOnly(child));
            return out;
        }
        ObjectNode out = json.createObjectNode();
        for (String key : CONDITION_KEYS) if (node.has(key) && !node.get(key).isNull()) out.set(key, node.get(key));
        if (out.path("value").isNumber()) out.put("value", out.get("value").decimalValue().toPlainString());
        return out;
    }

    private ExpressionService.Compiled compileCached(JsonNode node, String cacheKey, String path) {
        String key = sha256(node.toString());
        return compiledCache.computeIfAbsent(key, k -> expressions.compileDetailed(toNode(node), RULE_CODE));
    }

    /** 可读表达式（单条规则）。 */
    public String readable(JsonNode condition) {
        return expressions.compile(toNode(condition), RULE_CODE);
    }

    /** 页面「校验并生成表达式」：逐条规则给出表达式与校验结果。 */
    public Map<String, Object> compileView(String body) {
        RuleSet set = normalize(parse(body));
        CheckResult check = structure(set, false);
        List<Map<String, Object>> roots = new ArrayList<>();
        for (int i = 0; i < set.rules().size(); i++) {
            Rule r = set.rules().get(i);
            String expression;
            try { expression = readable(r.condition()); } catch (RuntimeException ex) { expression = null; }
            roots.add(mapOf("index", i, "ruleId", r.ruleId(), "alias", r.name(), "expression", expression));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("expression", roots.stream().map(x -> x.get("alias") + "：" + (x.get("expression") == null ? "（无法编译）" : x.get("expression"))).reduce((a, b) -> a + "\n" + b).orElse(""));
        out.put("roots", roots);
        out.put("ok", check.ok());
        out.put("errors", check.errors());
        out.put("rules", check.rules());
        return out;
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    // ---------- 执行 ----------

    /** 一次限额评估的输入：候选合作方、范围匹配要素、本笔美元等价金额。 */
    public record Txn(String providerCode, String paymentCurrency, String beneficiaryBankCountry, String beneficiaryRegion,
                      String beneficiaryBankBic, String chargeOption, BigDecimal amountUsd) {
    }

    public record Criterion(String field, boolean passed, String expected, String actual) {
    }

    /** 一个条件的求值结果。 */
    /** 加法条件的操作数实际取值（展示用）。 */
    public record OperandValue(String fieldCode, String value, String label) {
    }

    /** 一个条件的求值结果。加法条件的 operands 为两个字段的原始值，actual 为相加结果；普通条件 operands 为空表。 */
    public record ConditionResult(String path, String field, String operator, String value, Boolean passed, String failureCode, String actual, List<OperandValue> operands) {
    }

    /** 一次限额评估的完整结果。passed 只在 status = PASS 时为 true；其它状态一律阻断该候选。 */
    public record Outcome(String status, boolean passed, List<String> reasons, String ruleId, String ruleName, Scope scope, Integer ruleVersion,
                          BigDecimal amountUsd, BigDecimal todayUsedUsd, BigDecimal projectedDailyUsd, BigDecimal perPaymentLimitUsd, BigDecimal dailyLimitUsd,
                          List<ConditionResult> conditions, CommercialMtdService.Snapshot.DailyUsage usage, String note) {
    }

    /**
     * 执行一个已发布版本的 C6 限额：选出适用规则（enabled 且范围命中，精度最高；并列 → LIMIT_CONFIG_CONFLICT）→
     * 逐条件与整棵树求值。usage 是执行器提供的当日累计（正式路由来自台账；模拟可传入覆盖值），本方法不读库、不写任何数据。
     */
    public Outcome evaluate(PublishedView version, Txn txn, CommercialMtdService.Snapshot.DailyUsage usage, LocalDateTime decisionTime) {
        if (txn == null || txn.providerCode() == null || txn.amountUsd() == null)
            return failed(REASON_ERROR, null, null, null, version, null, "限额评估输入不完整（缺少合作方或本笔美元等价金额）", null);
        try {
            return doEvaluate(version, txn, usage, decisionTime);
        } catch (RuntimeException ex) {
            // 任何读取 / 解析 / 求值异常都阻断，不把失败当成 0 或 PASS
            log.warn("C6 限额评估异常（v{}，合作方 {}）：阻断并返回 {}", version == null ? null : version.version(), txn.providerCode(), REASON_ERROR, ex);
            return failed(REASON_ERROR, null, null, null, version, txn.amountUsd(), "限额评估失败：" + ex, usage);
        }
    }

    private Outcome doEvaluate(PublishedView version, Txn txn, CommercialMtdService.Snapshot.DailyUsage usage, LocalDateTime decisionTime) {
        if (usage == null || usage.todayUsedUsd() == null)
            throw new IllegalStateException("当日累计金额未加载，不能按 0 处理");
        Map<String, Object> values = new HashMap<>();   // HashMap 允许空值（受益人地区等未上送时为空）
        values.put("candidate.providerCode", txn.providerCode());
        values.put("transaction.paymentCurrency", txn.paymentCurrency());
        values.put("transaction.beneficiaryBankCountry", txn.beneficiaryBankCountry());
        values.put("transaction.beneficiaryRegion", txn.beneficiaryRegion());
        values.put("transaction.beneficiaryBankBic", txn.beneficiaryBankBic());
        values.put("transaction.chargeOption", txn.chargeOption());
        values.put("transaction.amountUsd", txn.amountUsd());
        RuleExecutionContext context = RuleExecutionContext.c6(values, decisionTime);
        context.supply(C6LimitFieldResolver.DAILY_USAGE_KEY, usage);
        Map<String, Object> vars = new HashMap<>();
        vars.put(C6LimitFieldResolver.FIELD_AMOUNT, txn.amountUsd());
        String cacheKey = "v" + version.version();
        Rule best = null;
        int bestScore = -1;
        List<Criterion> bestCriteria = null;
        for (Rule r : version.rules().rules()) {
            if (!r.enabled() || (!r.scope().providers().isEmpty() && !r.scope().providers().contains(txn.providerCode()))) continue;
            List<Criterion> criteria = match(r.scope(), txn);
            if (criteria.stream().anyMatch(c -> !c.passed())) continue;
            // 条件树里的范围条件：全部成立规则才适用（只保留范围条件的子树单独求值；没有范围条件即适用）
            JsonNode applicable = applicability(r.condition());
            if (applicable != null && !leafTruth(applicable, r.ruleId() + ":scope", vars, context, cacheKey)) continue;
            int score = r.scope().specificity() + specificity(applicable);
            if (score > bestScore) { best = r; bestScore = score; bestCriteria = criteria; }
            else if (score == bestScore) {
                // 并列：已发布版本理论上不会出现（发布校验拒绝）；万一出现按配置冲突阻断，不挑任意一条
                return failed(REASON_CONFLICT, r.ruleId(), r.name(), r.scope(), version, txn.amountUsd(),
                        "规则 " + best.ruleId() + " 与 " + r.ruleId() + " 同时适用且精度相同，无法确定优先级", usage);
            }
        }
        if (best == null)
            return failed(REASON_MISSING, null, null, null, version, txn.amountUsd(),
                    "合作方 " + txn.providerCode() + " 没有适用于 " + describe(txn) + " 的限额规则，请在 C6 交易限额页面配置并发布", usage);
        final Rule selected = best;
        Mandatory m = mandatory(best.condition());
        List<ConditionResult> conditions = new ArrayList<>();
        collectLeaves(best.condition(), "0", (path, leaf) -> {
            Boolean passed;
            try {
                passed = leafTruth(leaf, selected.ruleId() + ":" + path, vars, context, cacheKey);
            } catch (RuntimeException ex) {
                throw new IllegalStateException("条件 " + path + "（" + leaf.path("field").asText("") + "）求值失败：" + ex.getMessage(), ex);
            }
            String code = failureCode(leaf);
            conditions.add(new ConditionResult(path, leaf.path("field").asText(""), leaf.path("operator").asText(), leaf.path("value").asText(""), passed, code.isEmpty() ? REASON_CONDITION : code, actual(leaf, txn, usage), operands(leaf, txn, usage)));
        });
        boolean treePassed = expressions.evaluate(compileCached(best.condition(), cacheKey, best.ruleId() + ":tree"), vars, context, "C6 交易限额").matched();
        // 原因码：强制条件各自对应 LIMIT_PER_PAYMENT / LIMIT_DAILY（固定，不取页面填写值）；其它条件取节点上的 failureCode，缺省 LIMIT_CONDITION
        String amountPath = pathOf(best.condition(), m.amountLeaf()), dailyPath = pathOf(best.condition(), m.dailyLeaf());
        // 强制条件不能被 OR 绕过：只要强制条件本身不成立就判不通过，与它在条件树里所处的 AND / OR 位置无关
        boolean amountFailed = false, dailyFailed = false;
        for (ConditionResult c : conditions) {
            if (Boolean.TRUE.equals(c.passed())) continue;
            if (Objects.equals(amountPath, c.path())) amountFailed = true;
            else if (Objects.equals(dailyPath, c.path())) dailyFailed = true;
        }
        boolean passedTree = treePassed && !amountFailed && !dailyFailed;
        List<String> reasons = new ArrayList<>();
        if (!passedTree) for (ConditionResult c : conditions) {
            if (Boolean.TRUE.equals(c.passed())) continue;
            if (Objects.equals(amountPath, c.path())) reasons.add(REASON_PER_PAYMENT);
            else if (Objects.equals(dailyPath, c.path())) reasons.add(REASON_DAILY);
            else if (!treePassed) reasons.add(c.failureCode());
        }
        if (!passedTree && reasons.isEmpty()) reasons.add(REASON_CONDITION);
        reasons = new ArrayList<>(new LinkedHashSet<>(reasons));
        reasons.sort(Comparator.comparing(r -> REASON_PER_PAYMENT.equals(r) ? 0 : REASON_DAILY.equals(r) ? 1 : 2));
        BigDecimal today = usage.todayUsedUsd(), projected = today.add(txn.amountUsd(), MathContext.DECIMAL128);
        String note = "规则 " + best.name() + "（" + best.ruleId() + "，v" + version.version() + "，精度 " + bestScore + "）；当日累计来源：" + usage.source();
        return new Outcome(reasons.isEmpty() ? STATUS_PASS : STATUS_FAIL, reasons.isEmpty(), List.copyOf(reasons), best.ruleId(), best.name(), best.scope(), version.version(),
                txn.amountUsd(), today, projected, m.perPaymentUsd(), m.dailyUsd(), List.copyOf(conditions), usage,
                reasons.isEmpty() ? note : note + "；" + String.join("、", reasons));
    }

    private boolean leafTruth(JsonNode node, String path, Map<String, Object> vars, RuleExecutionContext context, String cacheKey) {
        return expressions.evaluate(compileCached(node, cacheKey, path), vars, context, "C6 交易限额").matched();
    }

    private static boolean hasScopeLeaf(JsonNode root) {
        boolean[] found = {false};
        walk(root, n -> { if (isScopeLeaf(n)) found[0] = true; });
        return found[0];
    }

    private static boolean isScopeLeaf(JsonNode node) {
        return !node.path("children").isArray() && C6LimitFieldResolver.SCOPE_FIELDS.contains(node.path("field").asText(""));
    }

    /**
     * 只保留范围条件的子树（用来判断规则是否适用）：没有范围条件的组整组去掉，只剩一个成员的组退化为该成员；
     * 整棵树没有范围条件时返回 null（规则对这些要素不限）。
     */
    static JsonNode applicability(JsonNode node) {
        if (!node.path("children").isArray()) return isScopeLeaf(node) ? node.deepCopy() : null;
        ArrayNode kept = new ArrayNode(JsonNodeFactory.instance);
        for (JsonNode child : node.path("children")) {
            JsonNode part = applicability(child);
            if (part != null) kept.add(part);
        }
        if (kept.isEmpty()) return null;
        if (kept.size() == 1) return kept.get(0);
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("type", "GROUP").put("logic", node.path("logic").asText("AND"));
        out.set("children", kept);
        return out;
    }

    /** 规则的匹配精度：规则属性（旧形态）+ 条件树里的范围条件，按字段各计一次。 */
    private static int totalSpecificity(Rule r) {
        return r.scope().specificity() + specificity(applicability(r.condition()));
    }

    /** 范围子树的匹配精度：每个范围字段计一次（地区 8 / 国家 4 / BIC 2 / 币种 1，扣费方式不计分）。 */
    static int specificity(JsonNode applicable) {
        if (applicable == null) return 0;
        Set<String> fields = new HashSet<>();
        walk(applicable, n -> { if (!n.path("children").isArray()) fields.add(n.path("field").asText("")); });
        return fields.stream().mapToInt(f -> SCOPE_WEIGHT.getOrDefault(f, 0)).sum();
    }

    private static String pathOf(JsonNode root, JsonNode target) {
        String[] found = {null};
        collectLeaves(root, "0", (path, leaf) -> { if (leaf == target && found[0] == null) found[0] = path; });
        return found[0];
    }

    /** 条件左侧的实际取值（展示用）：加法条件为两字段相加结果；本笔金额来自输入，累计字段按解析器同一口径计算。 */
    private String actual(JsonNode leaf, Txn txn, CommercialMtdService.Snapshot.DailyUsage usage) {
        if (isAdd(leaf)) {
            List<String> operands = addOperands(leaf);
            BigDecimal a = fieldValue(operands.get(0), txn, usage), b = fieldValue(operands.get(1), txn, usage);
            return a == null || b == null ? null : a.add(b, MathContext.DECIMAL128).toPlainString();
        }
        String field = leaf.path("field").asText("");
        if (C6LimitFieldResolver.SCOPE_FIELDS.contains(field)) return C6LimitFieldResolver.scopeValue(field, contextFor(txn));
        if (AMOUNT_FIELDS.contains(field)) return txn.amountUsd().toPlainString();
        if (usage == null || usage.todayUsedUsd() == null) return null;
        return C6LimitFieldResolver.FIELD_TODAY_USED.equals(field) ? usage.todayUsedUsd().toPlainString()
                : usage.todayUsedUsd().add(txn.amountUsd(), MathContext.DECIMAL128).toPlainString();
    }

    /** 单个字段的原始取值：与解析器同一口径（同一笔决策用同一份交易金额与累计快照；当日累计不含本笔，不会重复相加）。 */
    private BigDecimal fieldValue(String field, Txn txn, CommercialMtdService.Snapshot.DailyUsage usage) {
        if (AMOUNT_FIELDS.contains(field)) return txn.amountUsd();
        if (C6LimitFieldResolver.FIELD_TODAY_USED.equals(field)) return usage == null ? null : usage.todayUsedUsd();
        if (C6LimitFieldResolver.FIELD_PROJECTED.equals(field)) return usage == null || usage.todayUsedUsd() == null ? null : usage.todayUsedUsd().add(txn.amountUsd(), MathContext.DECIMAL128);
        return null;
    }

    /** 加法条件的操作数原始值（展示用）；普通条件为空表。 */
    private List<OperandValue> operands(JsonNode leaf, Txn txn, CommercialMtdService.Snapshot.DailyUsage usage) {
        if (!isAdd(leaf)) return List.of();
        List<OperandValue> out = new ArrayList<>();
        for (String field : addOperands(leaf)) {
            BigDecimal value = fieldValue(field, txn, usage);
            out.add(new OperandValue(field, value == null ? null : value.toPlainString(), fieldLabel(field)));
        }
        return out;
    }

    /** 展示范围条件实际取值用的最小上下文（只有交易要素，不需要当日累计）。 */
    private RuleExecutionContext contextFor(Txn txn) {
        Map<String, Object> values = new HashMap<>();
        values.put("transaction.paymentCurrency", txn.paymentCurrency());
        values.put("transaction.beneficiaryBankCountry", txn.beneficiaryBankCountry());
        values.put("transaction.beneficiaryRegion", txn.beneficiaryRegion());
        values.put("transaction.beneficiaryBankBic", txn.beneficiaryBankBic());
        values.put("transaction.chargeOption", txn.chargeOption());
        return RuleExecutionContext.c6(values, LocalDateTime.now(clock));
    }

    private String fieldLabel(String field) {
        try { return expressions.field(field) == null ? field : expressions.field(field).fieldName; } catch (RuntimeException ex) { return field; }
    }

    private interface LeafVisitor {
        void leaf(String path, JsonNode leaf);
    }

    /** 按出现顺序列出全部叶子条件，路径为根下的下标链（0.1.2）。 */
    private static void collectLeaves(JsonNode node, String path, LeafVisitor visitor) {
        int i = 0;
        for (JsonNode child : node.path("children")) {
            String childPath = path + "." + i++;
            if (child.path("children").isArray()) collectLeaves(child, childPath, visitor);
            else visitor.leaf(childPath, child);
        }
    }

    private static List<Criterion> match(Scope s, Txn t) {
        String bic8 = t.beneficiaryBankBic() == null ? "" : t.beneficiaryBankBic().length() >= 8 ? t.beneficiaryBankBic().substring(0, 8) : t.beneficiaryBankBic();
        String region = t.beneficiaryRegion() == null ? "" : t.beneficiaryRegion(), country = t.beneficiaryBankCountry() == null ? "" : t.beneficiaryBankCountry();
        String charge = t.chargeOption() == null ? "" : t.chargeOption();
        return List.of(
                new Criterion("currency", "ALL".equals(s.currency()) || s.currency().equals(t.paymentCurrency()), s.currency(), t.paymentCurrency()),
                new Criterion("country", "ALL".equals(s.country()) || s.country().equals(country), s.country(), country),
                new Criterion("region", "ALL".equals(s.region()) || s.region().equals(region), s.region(), region),
                new Criterion("bankScope", s.bics().isEmpty() || s.bics().contains(bic8), s.bics().isEmpty() ? "ALL" : String.join(",", s.bics()), bic8),
                new Criterion("chargeOption", s.charges().isEmpty() || s.charges().contains(charge), s.charges().isEmpty() ? "ALL" : String.join(",", s.charges()), charge));
    }

    private static String describe(Txn t) {
        return t.paymentCurrency() + " / " + (t.beneficiaryBankCountry() == null ? "—" : t.beneficiaryBankCountry()) + " / " + (t.beneficiaryRegion() == null ? "—" : t.beneficiaryRegion());
    }

    private static Outcome failed(String status, String ruleId, String ruleName, Scope scope, PublishedView v, BigDecimal amount, String note,
                                  CommercialMtdService.Snapshot.DailyUsage usage) {
        return new Outcome(status, false, List.of(status), ruleId, ruleName, scope, v == null ? null : v.version(), amount, null, null, null, null, List.of(), usage, note);
    }

    // ---------- 模拟试算 ----------

    public record SimInput(String providerCode, String paymentCurrency, BigDecimal amount, BigDecimal amountUsd, String beneficiaryBankCountry,
                           String beneficiaryRegion, String beneficiaryBankBic, String chargeOption, BigDecimal todayUsedUsd, ZonedDateTime at, Integer version) {
    }

    public record Simulation(String status, boolean passed, List<String> reasons, Outcome outcome, Integer version, LocalDateTime effectiveFrom,
                             boolean todayUsedSimulated, String todayUsedSource, String note) {
    }

    /**
     * 模拟试算：todayUsedUsd 给了就用它（标明为模拟值，不写台账、不预占额度）；否则按决策时间读取台账的真实当日累计。
     * version 指定时用该版本（历史回放），否则用决策时间生效的版本。没有任何已发布版本时拒绝（模拟不代表旧覆盖行限额）。
     */
    public Simulation simulate(SimInput in) {
        if (in == null || in.providerCode() == null || in.providerCode().isBlank()) throw new IllegalArgumentException("合作方必填");
        if (in.paymentCurrency() == null || !in.paymentCurrency().matches("[A-Z]{3}")) throw new IllegalArgumentException("交易币种须为三位大写编码");
        ZonedDateTime at = in.at() == null ? now().atZone(CommercialMtdService.HKT) : in.at().withZoneSameInstant(CommercialMtdService.HKT);
        PublishedView v = in.version() != null ? version(in.version()) : effectiveAt(at.toLocalDateTime());
        if (v == null) throw new IllegalArgumentException("C6 限额规则尚未发布，没有可试算的版本");
        BigDecimal usd = in.amountUsd();
        if (usd == null) {
            if (in.amount() == null || in.amount().signum() <= 0) throw new IllegalArgumentException("本笔金额必填且须大于 0");
            usd = toUsd(in.amount(), in.paymentCurrency());
        }
        if (usd.signum() <= 0) throw new IllegalArgumentException("本笔美元等价金额须大于 0");
        CommercialMtdService.Snapshot.DailyUsage usage;
        boolean simulated = in.todayUsedUsd() != null;
        if (simulated) {
            if (in.todayUsedUsd().signum() < 0) throw new IllegalArgumentException("当日累计不能为负数");
            usage = new CommercialMtdService.Snapshot.DailyUsage(in.providerCode(), at.toLocalDate(), in.todayUsedUsd(), 0, at, "模拟输入（未写入台账、不预占额度）");
        } else {
            try {
                usage = mtd.snapshot(at).dayToDate(in.providerCode(), at.toLocalDate(), at, null);
            } catch (RuntimeException ex) {
                // 台账读取失败：按评估失败阻断，不把读取失败当成 0
                return new Simulation(REASON_ERROR, false, List.of(REASON_ERROR),
                        failed(REASON_ERROR, null, null, null, v, usd, "当日累计读取失败：" + ex.getMessage(), null),
                        v.version(), v.effectiveFrom(), false, "路由决策台账（读取失败）", "当日累计读取失败：" + ex.getMessage() + "；模拟试算不改变正式交易累计与额度占用");
            }
        }
        Txn txn = new Txn(in.providerCode(), in.paymentCurrency(), in.beneficiaryBankCountry(), in.beneficiaryRegion(), in.beneficiaryBankBic(), in.chargeOption(), usd);
        Outcome o = evaluate(v, txn, usage, at.toLocalDateTime());
        return new Simulation(o.status(), o.passed(), o.reasons(), o, v.version(), v.effectiveFrom(), simulated, usage.source(),
                (C6RuleService.REASON_ERROR.equals(o.status()) ? o.note() + "；" : "") + "模拟试算不改变正式交易累计与额度占用；version=" + v.version()
                        + (in.version() == null ? "（决策时间生效的版本）" : "（指定版本回放）"));
    }

    /** 按路由配置里的汇率折算美元等价金额（本笔＝交易金额×HSG 中间汇率÷USD 汇率）；缺汇率时报错，不按原币当美元。 */
    private BigDecimal toUsd(BigDecimal amount, String currency) {
        Map<String, BigDecimal> rates = routing.config().config().hkdRates();
        BigDecimal toHkd = rates.get(currency), usd = rates.get("USD");
        if (toHkd == null || toHkd.signum() <= 0 || usd == null || usd.signum() <= 0)
            throw new IllegalArgumentException("USD 换算失败：缺少 " + currency + " 或 USD 的汇率配置");
        return amount.multiply(toHkd, MathContext.DECIMAL128).divide(usd, MathContext.DECIMAL128);
    }

    // ---------- 旧限额迁移 ----------

    public record MigrationRule(String ruleId, String name, String provider, int reachIndex, Scope scope, BigDecimal perPaymentUsd, BigDecimal dailyUsd, boolean enabled) {
    }

    public record MigrationReport(boolean applicable, String status, String detail, int migrated, int duplicates, int skipped,
                                  List<MigrationRule> rules, List<String> messages, LocalDateTime ranAt) {
    }

    /**
     * 把旧 C6 限额（C3 覆盖行上的 perPaymentUsd / dailyUsd）转换成新规则的草稿。幂等：范围指纹相同的覆盖行只建一条规则；
     * 人工修改过的草稿（draftMigrated = false）、已发布版本都不覆盖；迁移只写草稿，发布由操作员在页面确认后受控进行。
     */
    @Transactional
    public MigrationReport migrate() {
        List<RoutingConfig.Reach> reaches = routing.config().config().reaches();
        C6RuleConfig config = configs.findById(RULE_CODE).orElse(null);
        if (hasPublished())
            return new MigrationReport(false, "SKIPPED_PUBLISHED", "C6 限额规则已发布，旧覆盖行限额不再使用；迁移只生成草稿，不会改动已发布版本", 0, 0, 0, List.of(), List.of(), now());
        if (config != null && config.draftJson != null && !config.draftMigrated)
            return new MigrationReport(false, "SKIPPED_DRAFT_MODIFIED", "C6 草稿已被人工修改，迁移不覆盖；如需重新迁移请先清空草稿", 0, 0, 0, List.of(), List.of(), now());
        List<Rule> rules = new ArrayList<>();
        List<MigrationRule> reportRules = new ArrayList<>();
        List<String> messages = new ArrayList<>();
        Set<String> fingerprints = new LinkedHashSet<>();
        int duplicates = 0, skipped = 0;
        for (int i = 0; i < reaches.size(); i++) {
            RoutingConfig.Reach r = reaches.get(i);
            if (r.perPaymentUsd() == null && r.dailyUsd() == null) { skipped++; continue; }
            if (r.perPaymentUsd() == null || r.dailyUsd() == null || r.perPaymentUsd().signum() < 0 || r.dailyUsd().signum() < 0) {
                skipped++;
                messages.add("覆盖行 #" + i + "（" + r.provider() + " " + r.currency() + "/" + r.country() + "/" + r.region() + "）单笔或每日限额缺失 / 为负，未迁移：" + r.perPaymentUsd() + " / " + r.dailyUsd());
                continue;
            }
            Scope full = new Scope(List.of(r.provider()), "ALL".equals(r.currency()) ? "ALL" : r.currency(), r.country(), r.region(), r.bics(), r.charges());
            String fingerprint = full.fingerprint();
            // 币种 / 国家 / 地区 / 银行 / 扣费方式写进条件树（范围条件），规则属性只留合作方
            Scope scope = new Scope(full.providers(), "ALL", "ALL", "ALL", List.of(), List.of());
            if (!fingerprints.add(fingerprint)) {
                duplicates++;
                messages.add("覆盖行 #" + i + " 与更早的一条覆盖行匹配范围相同（" + r.provider() + " " + r.currency() + "/" + r.country() + "/" + r.region() + "）；旧规则按行号取先出现者，本行不另建规则");
                continue;
            }
            String ruleId = "C6-" + r.provider() + "-" + r.currency() + "-" + r.country() + "-" + r.region() + "-" + fingerprint.substring(0, 6);
            String name = r.provider() + " " + r.currency() + "/" + r.country() + "/" + r.region() + " 限额";
            ObjectNode condition = json.createObjectNode();
            condition.put("type", "GROUP").put("logic", "AND");
            ArrayNode children = condition.putArray("children");
            scopeLeaves(full).forEach(children::add);
            children.add(limitLeaf(C6LimitFieldResolver.FIELD_TXN_AMOUNT, r.perPaymentUsd(), REASON_PER_PAYMENT));
            children.add(addLeaf(C6LimitFieldResolver.FIELD_TODAY_USED, C6LimitFieldResolver.FIELD_TXN_AMOUNT, r.dailyUsd(), REASON_DAILY));
            ObjectNode source = json.createObjectNode();
            source.put("type", REACH_SOURCE).put("reachIndex", i).put("fingerprint", fingerprint);
            source.set("snapshot", json.valueToTree(r));
            rules.add(new Rule(ruleId, name, r.active(), scope, condition, source));
            reportRules.add(new MigrationRule(ruleId, name, r.provider(), i, full, r.perPaymentUsd(), r.dailyUsd(), r.active()));
            if (migrations.findByFingerprint(fingerprint).isEmpty())
                migrations.save(new C6LimitMigration(fingerprint, ruleId, i, r.provider(), write(r), now(), "MIGRATED"));
            else {
                C6LimitMigration existing = migrations.findByFingerprint(fingerprint).orElseThrow();
                existing.ruleId = ruleId;
                existing.reachIndex = i;
                migrations.save(existing);
            }
        }
        RuleSet set = new RuleSet(RULE_CODE, RULE_TYPE, rules);
        CheckResult check = structure(set, false);
        if (!check.ok()) messages.add("迁移草稿结构校验有问题（请人工核对）：" + String.join("；", check.errors()));
        if (config == null) config = new C6RuleConfig(RULE_CODE);
        String before = config.draftJson;
        config.draftJson = write(set);
        config.draftUpdatedBy = "system";
        config.draftUpdatedAt = now();
        config.draftMigrated = true;
        config.draftVersion++;
        configs.save(config);
        audit.save(new RuleAudit(AUDIT_TYPE, RULE_CODE, "MIGRATE", "system", before, config.draftJson));
        String detail = "已从 " + reaches.size() + " 条覆盖行迁出 " + rules.size() + " 条限额规则（重复 " + duplicates + "，无限额 " + skipped + "）到草稿；旧数据未删除；发布需在页面确认";
        return new MigrationReport(true, "MIGRATED", detail, rules.size(), duplicates, skipped, reportRules, messages, now());
    }

    /**
     * 旧规则属性里的币种 / 国家 / 地区 / 银行 / 扣费方式 → 范围条件叶子（ALL / 空的不生成；多个 BIC、扣费方式用 IN）。
     */
    static List<ObjectNode> scopeLeaves(Scope scope) {
        List<ObjectNode> out = new ArrayList<>();
        if (!"ALL".equals(scope.currency())) out.add(scopeLeaf(C6LimitFieldResolver.FIELD_CURRENCY, "EQ", scope.currency()));
        if (!"ALL".equals(scope.country())) out.add(scopeLeaf(C6LimitFieldResolver.FIELD_COUNTRY, "EQ", scope.country()));
        if (!"ALL".equals(scope.region())) out.add(scopeLeaf(C6LimitFieldResolver.FIELD_REGION, "EQ", scope.region()));
        if (!scope.bics().isEmpty()) out.add(scopeLeaf(C6LimitFieldResolver.FIELD_BIC8, scope.bics().size() == 1 ? "EQ" : "IN", String.join(",", scope.bics())));
        if (!scope.charges().isEmpty()) out.add(scopeLeaf(C6LimitFieldResolver.FIELD_CHARGE, scope.charges().size() == 1 ? "EQ" : "IN", String.join(",", scope.charges())));
        return out;
    }

    private static ObjectNode scopeLeaf(String field, String operator, String value) {
        ObjectNode leaf = JsonNodeFactory.instance.objectNode();
        leaf.put("type", "FIELD").put("field", field).put("operator", operator).put("value", value).put("failureCode", REASON_CONDITION);
        return leaf;
    }

    private ObjectNode limitLeaf(String field, BigDecimal limit, String failureCode) {
        ObjectNode leaf = json.createObjectNode();
        leaf.put("type", "FIELD").put("field", field).put("operator", "LTE").put("value", limit.toPlainString()).put("failureCode", failureCode);
        return leaf;
    }

    /**
     * 把草稿里的旧版写法升级为当前的受控形态（只改草稿、不改已发布版本，改动写审计并递增草稿版本号，页面上持有旧草稿版本的保存会被拒绝）：
     * <ol>
     *   <li>每日限额条件 providerProjectedDailyUsedUsd ≤ 限额 → 加法条件「合作方当日累计 + 本笔交易金额 ≤ 限额」（语义完全相同）；</li>
     *   <li>条件组第一个条件误用了 providerTodayUsedUsd（当日累计）充当单笔限额、且组里没有「本笔金额 ≤ 限额」条件时，
     *       把该条件改为本笔金额单笔限额，并紧随其后补一条同限额的每日加法条件（组里已有每日条件则不补）；
     *   <li>旧规则属性（scope）里的币种 / 国家 / 地区 / 银行 / 扣费方式 → 条件树开头的范围条件（规则属性只留合作方；已发布版本不改，执行时照旧识别）。</li>
     * </ol>
     *
     * @return 被改写的规则数（0 = 草稿已是当前形态，什么都没动）
     */
    @Transactional
    public int upgradeDraft() {
        C6RuleConfig config = configs.findById(RULE_CODE).orElse(null);
        if (config == null || config.draftJson == null) return 0;
        RuleSet set = normalize(read(config.draftJson));
        List<Rule> upgraded = new ArrayList<>();
        int changed = 0;
        for (Rule r : set.rules()) {
            JsonNode condition = r.condition();
            if (condition == null || !condition.path("children").isArray()) { upgraded.add(r); continue; }
            ArrayNode children = (ArrayNode) condition.get("children");
            ObjectNode copy = condition.deepCopy();
            ArrayNode out = copy.putArray("children");
            Mandatory before = mandatory(condition);
            boolean hasPerPayment = before.amountLeaf() != null, hasDaily = before.dailyLeaf() != null;
            // 旧规则属性里的币种 / 国家 / 地区 / 银行 / 扣费方式 → 条件树开头的范围条件（条件树里已有范围条件时不重复转换）
            boolean legacyScope = !scopeLeaves(r.scope()).isEmpty() && !hasScopeLeaf(condition);
            boolean firstToday = !children.isEmpty() && !isAdd(children.get(0)) && C6LimitFieldResolver.FIELD_TODAY_USED.equals(children.get(0).path("field").asText());
            boolean touched = false;
            for (JsonNode leaf : children) {
                String field = leaf.path("field").asText("");
                if (!isAdd(leaf) && C6LimitFieldResolver.FIELD_PROJECTED.equals(field)) {
                    out.add(addLeaf(C6LimitFieldResolver.FIELD_TODAY_USED, C6LimitFieldResolver.FIELD_TXN_AMOUNT, decimal(leaf), failureCode(leaf).isEmpty() ? REASON_DAILY : failureCode(leaf)));
                    touched = true;
                    continue;
                }
                if (leaf == children.get(0) && firstToday && !hasPerPayment) {
                    // 第一个条件误用了当日累计字段充当单笔限额：改成本笔金额单笔限额，并补每日加法条件
                    ObjectNode perPayment = limitLeaf(C6LimitFieldResolver.FIELD_TXN_AMOUNT, decimal(leaf), REASON_PER_PAYMENT);
                    out.add(perPayment);
                    if (!hasDaily) out.add(addLeaf(C6LimitFieldResolver.FIELD_TODAY_USED, C6LimitFieldResolver.FIELD_TXN_AMOUNT, decimal(leaf), REASON_DAILY));
                    touched = true;
                    continue;
                }
                out.add(leaf.deepCopy());
            }
            if (legacyScope) {
                ArrayNode withScope = copy.putArray("children");
                scopeLeaves(r.scope()).forEach(withScope::add);
                for (JsonNode leaf : out) withScope.add(leaf);
                out = withScope;
                touched = true;
            }
            if (touched) changed++;
            upgraded.add(touched ? new Rule(r.ruleId(), r.name(), r.enabled(), legacyScope ? new Scope(r.scope().providers(), "ALL", "ALL", "ALL", List.of(), List.of()) : r.scope(), copy, r.source()) : r);
        }
        if (changed == 0) return 0;
        RuleSet next = new RuleSet(RULE_CODE, RULE_TYPE, upgraded);
        String beforeJson = config.draftJson;
        config.draftJson = write(next);
        config.draftUpdatedBy = "system";
        config.draftUpdatedAt = now();
        config.draftVersion++;
        configs.save(config);
        audit.save(new RuleAudit(AUDIT_TYPE, RULE_CODE, "UPGRADE_DRAFT", "system", beforeJson, config.draftJson));
        return changed;
    }

    /** 迁移映射清单（旧覆盖行 → 规则 ID），页面展示用。 */
    public List<Map<String, Object>> migrationMappings() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (C6LimitMigration m : migrations.findAllByOrderByReachIndexAscIdAsc())
            out.add(mapOf("fingerprint", m.fingerprint, "ruleId", m.ruleId, "provider", m.provider, "reachIndex", m.reachIndex,
                    "outcome", m.outcome, "migratedAt", m.migratedAt, "snapshot", readTree(m.snapshotJson)));
        return out;
    }

    /** 页面用的迁移状态：映射清单（旧覆盖行 → 规则 ID）、是否已发布、草稿是否为迁移生成、旧覆盖行里还有多少条带限额（只读不删）。 */
    public Map<String, Object> migrationReport() {
        C6RuleConfig config = configs.findById(RULE_CODE).orElse(null);
        long legacy = routing.config().config().reaches().stream().filter(r -> r.perPaymentUsd() != null || r.dailyUsd() != null).count();
        return mapOf("mappings", migrationMappings(), "published", hasPublished(), "draftMigrated", config != null && config.draftMigrated,
                "draftRules", config == null || config.draftJson == null ? 0 : read(config.draftJson).rules().size(),
                "legacyReachLimits", legacy,
                "note", hasPublished() ? "C6 限额规则已发布：路由只用已发布的 C6 规则，旧覆盖行上的限额不再参与判定（数据保留，仅供追溯）"
                        : "C6 限额规则尚未发布：路由仍按旧覆盖行限额判定；迁移只生成草稿，确认后在页面发布才会切换");
    }

    private JsonNode readTree(String text) {
        try { return json.readTree(text); } catch (Exception ex) { throw new IllegalStateException("迁移快照不可读", ex); }
    }

    // ---------- 工具 ----------

    private boolean same(RuleSet a, RuleSet b) {
        return write(a).equals(write(b));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("C6 限额规则序列化失败", ex);
        }
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String requireText(String value, String message) {
        if (value == null || value.isBlank() || value.trim().length() > 64) throw new IllegalArgumentException(message);
        return value.trim();
    }
}
