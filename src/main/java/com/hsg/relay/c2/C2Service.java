package com.hsg.relay.c2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.Provider;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.ProviderRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import com.hsg.relay.service.ExpressionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class C2Service {
    private static final Logger log = LoggerFactory.getLogger(C2Service.class);
    private final RegulatoryRuleRepository regulatoryRepo;
    private final ProviderRestrictionRepository restrictionRepo;
    private final ProviderCapabilityRepository capabilityRepo;
    private final CapabilityTagRepository tagRepo;
    private final ProviderRepository providerRepo;
    private final FieldDefinitionRepository fieldRepo;
    private final RuleAuditRepository auditRepo;
    private final C2ExpressionCompiler compiler;
    private final ExpressionService expressions;
    private final ObjectMapper mapper;
    private final C2ConditionConfigRepository conditionRepo;
    private final com.hsg.relay.service.CheckSwitchService checkSwitches;

    public C2Service(RegulatoryRuleRepository regulatoryRepo, ProviderRestrictionRepository restrictionRepo,
                     ProviderCapabilityRepository capabilityRepo, CapabilityTagRepository tagRepo, ProviderRepository providerRepo,
                     FieldDefinitionRepository fieldRepo, RuleAuditRepository auditRepo, C2ExpressionCompiler compiler,
                     ExpressionService expressions, ObjectMapper mapper, C2ConditionConfigRepository conditionRepo,
                     com.hsg.relay.service.CheckSwitchService checkSwitches) {
        this.regulatoryRepo = regulatoryRepo;
        this.restrictionRepo = restrictionRepo;
        this.capabilityRepo = capabilityRepo;
        this.tagRepo = tagRepo;
        this.providerRepo = providerRepo;
        this.fieldRepo = fieldRepo;
        this.auditRepo = auditRepo;
        this.compiler = compiler;
        this.expressions = expressions;
        this.mapper = mapper;
        this.conditionRepo = conditionRepo;
        this.checkSwitches = checkSwitches;
    }

    public record Requirement(String type, List<String> requiredTags) {
    }

    public record FailureAction(String reasonCode) {
    }

    /**
     * 监管规则表单的保存请求。新增 / 编辑页（/c2-regulatory-edit.html）把范围、能力标签和备注放在同一个表单里，一次提交。
     * 监管规则不再有附加触发条件（相关判断已挪到 C1 配置）：交易落在「交易币种 + 受益行国家」范围内规则即触发。
     */
    public record RegulatoryInput(String ruleId, String ruleName, String ruleCode, String scope, String currency, String bankCountry,
                                  Requirement requirement, FailureAction onFailure, Boolean enabled, Integer versionNo,
                                  LocalDateTime effectiveFrom,
                                  LocalDateTime effectiveTo, String remark) {
    }

    /**
     * legacy=true 表示这条规则仍带着旧版页面保存的自由条件树：照原条件执行，但无法用「币种 + 受益行国家」表达，
     * 在页面重新保存后转为标准形态。
     */
    public record RegulatoryView(String ruleId, String ruleName, String ruleCode, String scope, String currency, String bankCountry,
                                 boolean legacy, String conditionText, JsonNode condition,
                                 Requirement requirement, FailureAction onFailure, boolean enabled, int versionNo,
                                 LocalDateTime effectiveFrom, LocalDateTime effectiveTo, String remark) {
    }

    public record RegulatoryOptions(List<String> currencies, List<RegulatoryScope.Country> countries, List<CapabilityTag> tags) {
    }

    public record RestrictionInput(Long id, String providerCode, String restrictionType, String blockedValues,
                                   Boolean enabled, Integer versionNo, LocalDateTime effectiveFrom,
                                   LocalDateTime effectiveTo, String remark) {
    }

    public record CapabilitiesInput(List<String> tags) {
    }

    /**
     * variables：全局附加条件引用字段的取值（字段编码 → 值）。九个固定交易要素以同名字段为准，不接受 variables 覆盖。
     * directorNationalities / uboNationalities：董事、UBO 国籍各自的可选入参，用于分别判断「客户董事国籍命中屏蔽」「客户 UBO 国籍命中屏蔽」；
     * 未提供（null）时该类沿用合并的 directorUboNationalities，原有调用方的判断结果不变。
     */
    public record Simulation(String providerCode, String paymentCurrency, String debitCurrency,
                             String beneficiaryBankCountry, String beneficiaryAddressCountry, String beneficiaryRegion,
                             String orderingCountry, String clientCountry, String intermediaryCountry, String purpose,
                             List<String> directorUboNationalities, Map<String, Object> variables,
                             List<String> directorNationalities, List<String> uboNationalities) {
        public Simulation(String providerCode, String paymentCurrency, String debitCurrency,
                          String beneficiaryBankCountry, String beneficiaryAddressCountry, String beneficiaryRegion,
                          String orderingCountry, String clientCountry, String intermediaryCountry, String purpose,
                          List<String> directorUboNationalities, Map<String, Object> variables) {
            this(providerCode, paymentCurrency, debitCurrency, beneficiaryBankCountry, beneficiaryAddressCountry, beneficiaryRegion,
                    orderingCountry, clientCountry, intermediaryCountry, purpose, directorUboNationalities, variables, null, null);
        }

        public Simulation(String providerCode, String paymentCurrency, String debitCurrency,
                          String beneficiaryBankCountry, String beneficiaryAddressCountry, String beneficiaryRegion,
                          String orderingCountry, String clientCountry, String intermediaryCountry, String purpose,
                          List<String> directorUboNationalities) {
            this(providerCode, paymentCurrency, debitCurrency, beneficiaryBankCountry, beneficiaryAddressCountry, beneficiaryRegion,
                    orderingCountry, clientCountry, intermediaryCountry, purpose, directorUboNationalities, null);
        }
    }

    public record RuleHit(int order, String ruleId, String restrictionType, String reasonCode, String field,
                          String detail) {
    }

    /**
     * 校验过程的一个分组，对应规则编辑器里 C2 根条件组（8 项、全部满足）下的一项：code 第 1–7 项为合作方限制类型，第 8 项为 REGULATORY。
     * passed 为组内全部叶子均为 false；reasonCode 为不满足时返回的原因码；leaves 为组内每个「字段命中屏蔽」的判断结果，顺序与规则组内一致。
     */
    public record GroupCheck(int order, String code, boolean passed, String reasonCode, List<LeafCheck> leaves) {
    }

    /**
     * 叶子「字段命中屏蔽 = false」的判断结果：hit 为该字段的取值命中本合作方当前有效的同类限制（第 8 项为监管规则触发且缺少能力标签，
     * 第 9 项为全局附加条件命中，或因字段没有取值 / 条件失效而无法判断）；ruleIds 为命中的限制记录或监管规则。响应不含字段取值，董事 / UBO 国籍尤其如此。
     */
    public record LeafCheck(String field, boolean hit, List<String> ruleIds) {
    }

    /** condition 为规则的适用范围（或旧版条件树摘要）；expression 仅旧版规则才有，是其编译后的 AviatorScript。 */
    public record RegulatoryCheck(String ruleId, boolean triggered, List<String> missingTags, String condition, String expression) {
    }

    /** groups 为按规则组返回的校验过程（结构见 GroupCheck），与 hits 的判断结果一致：任一分组不满足即 passed=false。 */
    public record Result(boolean passed, String reasonCode, List<RuleHit> hits, List<GroupCheck> groups,
                         List<RegulatoryCheck> regulatoryChecks, List<String> providerCapabilities, String note) {
    }

    private String encode(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("JSON 序列化失败", e);
        }
    }

    private JsonNode parse(String text) {
        try {
            return mapper.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException("数据库规则 JSON 不合法", e);
        }
    }

    private void audit(String type, String id, String action, String before, Object after) {
        auditRepo.save(new RuleAudit(type, id, action, "demo.operator", before, after == null ? null : encode(after)));
    }

    private void validateDates(LocalDateTime from, LocalDateTime to) {
        if (from == null || (to != null && !to.isAfter(from)))
            throw new IllegalArgumentException("生效时间必填，失效时间必须晚于生效时间");
    }

    private void validateTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) throw new IllegalArgumentException("必须选择至少一个能力标签");
        if (tags.size() > 20 || new HashSet<>(tags).size() != tags.size())
            throw new IllegalArgumentException("能力标签不可重复且不能超过20个");
        for (String tag : tags)
            if (!tagRepo.existsById(tag)) throw new IllegalArgumentException("无效能力标签: " + tag);
    }

    private void validateRegulatory(RegulatoryInput in) {
        if (in == null || in.ruleId() == null || !in.ruleId().matches("[A-Z0-9_-]{3,48}"))
            throw new IllegalArgumentException("规则编号格式错误");
        if (in.ruleName() == null || in.ruleName().isBlank() || in.ruleName().length() > 140)
            throw new IllegalArgumentException("规则名称不能为空且不能超过140字符");
        if (!"C2".equals(in.ruleCode()) || !"GLOBAL".equals(in.scope()))
            throw new IllegalArgumentException("监管规则固定为 C2 / GLOBAL");
        if (in.onFailure() == null || !"REG_RULE_NOT_MET".equals(in.onFailure().reasonCode()))
            throw new IllegalArgumentException("监管规则原因码固定为 REG_RULE_NOT_MET");
        if (in.requirement() == null || !"PROVIDER_CAPABILITY".equals(in.requirement().type()))
            throw new IllegalArgumentException("监管规则要求类型必须为 PROVIDER_CAPABILITY");
        List<String> currencies = currencies();
        String currency = normalize(in.currency());
        if (currency.isEmpty() || !currencies.contains(currency))
            throw new IllegalArgumentException("交易币种必填，且须为字段库「交易币种」的可选值：" + String.join(" / ", currencies));
        String country = normalize(in.bankCountry());
        if (country.isEmpty() || !(RegulatoryScope.ANY_COUNTRY.equals(country) || RegulatoryScope.isCountry(country)))
            throw new IllegalArgumentException("受益行国家必填，须为 ISO 3166-1 两位国家代码或 ALL");
        validateTags(in.requirement().requiredTags());
        validateDates(in.effectiveFrom(), in.effectiveTo());
    }

    /** 币种下拉与保存校验共用：元数据中心「交易币种」字段（paymentCurrency）的可选值。 */
    private List<String> currencies() {
        FieldDefinition field = fieldRepo.findById(RegulatoryScope.CURRENCY_FIELD).orElse(null);
        if (field == null || field.valueOptions == null) return List.of();
        return Arrays.stream(field.valueOptions.split(",")).map(String::trim).filter(x -> !x.isEmpty())
                .map(x -> x.toUpperCase(Locale.ROOT)).toList();
    }

    public RegulatoryOptions regulatoryOptions() {
        return new RegulatoryOptions(currencies(), RegulatoryScope.options(), capabilityTags());
    }

    public List<RegulatoryView> regulations() {
        return regulatoryRepo.findAll().stream().sorted(Comparator.comparing(x -> x.ruleId)).map(this::view).toList();
    }

    /** 单条监管规则（新增 / 编辑页按编码载入）；不存在时按参数错误处理。 */
    public RegulatoryView regulation(String id) {
        return regulatoryRepo.findById(id).map(this::view).orElseThrow(() -> new IllegalArgumentException("规则不存在"));
    }

    private RegulatoryView view(RegulatoryRule rule) {
        try {
            List<String> tags = Arrays.asList(mapper.readValue(rule.requiredTagsJson, String[].class));
            JsonNode condition = parse(rule.conditionJson);
            RegulatoryScope.Scope scope = RegulatoryScope.of(condition);
            return new RegulatoryView(rule.ruleId, rule.ruleName, rule.ruleCode, rule.scope,
                    scope == null ? null : scope.currency(), scope == null ? null : scope.bankCountry(), scope == null,
                    scope == null ? RegulatoryScope.legacyText(condition)
                            : RegulatoryScope.text(scope.currency(), scope.bankCountry()),
                    condition, new Requirement("PROVIDER_CAPABILITY", tags), new FailureAction(rule.reasonCode), rule.enabled,
                    rule.versionNo, rule.effectiveFrom, rule.effectiveTo, rule.remark);
        } catch (Exception e) {
            throw new IllegalStateException("监管规则数据无法解析: " + rule.ruleId, e);
        }
    }

    @Transactional
    public RegulatoryView saveRegulatory(RegulatoryInput in) {
        validateRegulatory(in);
        RegulatoryRule rule = regulatoryRepo.findById(in.ruleId()).orElse(null);
        String before = rule == null ? null : encode(view(rule));
        if (rule != null && in.versionNo() != null && rule.versionNo != in.versionNo())
            throw new IllegalArgumentException("规则版本已变化，请刷新后重试");
        boolean creating = rule == null;
        if (creating) rule = new RegulatoryRule();
        else rule.versionNo++;
        rule.ruleId = in.ruleId();
        rule.ruleName = in.ruleName().trim();
        rule.ruleCode = "C2";
        rule.scope = "GLOBAL";
        rule.conditionJson = encode(RegulatoryScope.tree(in.currency(), in.bankCountry(), mapper));
        rule.requiredTagsJson = encode(in.requirement().requiredTags());
        rule.reasonCode = "REG_RULE_NOT_MET";
        rule.effectiveFrom = in.effectiveFrom();
        rule.effectiveTo = in.effectiveTo();
        rule.enabled = in.enabled() == null ? true : in.enabled();
        rule.remark = in.remark();
        RegulatoryView saved = view(regulatoryRepo.save(rule));
        audit("REGULATORY", rule.ruleId, creating ? "CREATE" : "UPDATE", before, saved);
        return saved;
    }

    @Transactional
    public RegulatoryView toggleRegulatory(String id) {
        RegulatoryRule rule = regulatoryRepo.findById(id).orElseThrow(() -> new IllegalArgumentException("规则不存在"));
        String before = encode(view(rule));
        rule.enabled = !rule.enabled;
        rule.versionNo++;
        RegulatoryView updated = view(regulatoryRepo.save(rule));
        audit("REGULATORY", id, rule.enabled ? "ENABLE" : "DISABLE", before, updated);
        return updated;
    }

    @Transactional
    public void deleteRegulatory(String id, Integer versionNo) {
        RegulatoryRule rule = regulatoryRepo.findById(id).orElseThrow(() -> new IllegalArgumentException("规则不存在"));
        if (versionNo == null || rule.versionNo != versionNo)
            throw new IllegalArgumentException("规则版本已变化，请刷新后重试");
        String before = encode(view(rule));
        regulatoryRepo.delete(rule);
        audit("REGULATORY", id, "DELETE", before, null);
    }

    public static final Map<String, String> REASONS = Map.of(
            "BENEFICIARY_COUNTRY", "RESTRICTED_COUNTRY",
            "DIRECTOR_UBO_NATIONALITY", "RESTRICTED_NATIONALITY",
            "BENEFICIARY_REGION", "RESTRICTED_REGION",
            "ORDERING_COUNTRY", "RESTRICTED_COUNTRY",
            "INTERMEDIARY_COUNTRY", "RESTRICTED_COUNTRY",
            "CURRENCY", "RESTRICTED_CURRENCY",
            "PURPOSE", "RESTRICTED_PURPOSE");
    private static final Map<String, Integer> PRIORITIES = Map.of(
            "BENEFICIARY_COUNTRY", 1, "DIRECTOR_UBO_NATIONALITY", 2, "BENEFICIARY_REGION", 3,
            "ORDERING_COUNTRY", 4, "INTERMEDIARY_COUNTRY", 5, "CURRENCY", 6, "PURPOSE", 7, "REGULATORY", 8);

    /**
     * 规则编辑器为 C2 设计的条件结构：根条件组 8 项、全部满足（AND），每项是若干「字段命中屏蔽 = false」叶子的规则组，叶子之间也是 AND。
     * 第 1–7 项的键是合作方限制类型，值是组内逐个判断的请求字段（顺序即 PRIORITIES 的序号）；
     * 第 8 项 REGULATORY 的叶子是监管能力要求，在监管规则求值后得出。模拟结果的「校验过程」不按这份固定结构，而是由 groups(...) 按配置生成。
     */
    private static final List<Map.Entry<String, List<String>>> GROUPS = List.of(
            Map.entry("BENEFICIARY_COUNTRY", List.of("beneficiaryBankCountry", "beneficiaryAddressCountry")),
            Map.entry("DIRECTOR_UBO_NATIONALITY", List.of("directorNationalities", "uboNationalities")),
            Map.entry("BENEFICIARY_REGION", List.of("beneficiaryRegion")),
            Map.entry("ORDERING_COUNTRY", List.of("clientCountry", "orderingCountry")),
            Map.entry("INTERMEDIARY_COUNTRY", List.of("intermediaryCountry")),
            Map.entry("CURRENCY", List.of("debitCurrency", "paymentCurrency")),
            Map.entry("PURPOSE", List.of("purpose")));

    public List<ProviderRestriction> restrictions() {
        return restrictionRepo.findAll().stream().sorted(Comparator.comparing(x -> x.id)).toList();
    }

    @Transactional
    public ProviderRestriction saveRestriction(RestrictionInput in) {
        if (in == null || !providerRepo.existsById(in.providerCode()))
            throw new IllegalArgumentException("合作方不存在");
        if (!REASONS.containsKey(in.restrictionType())) throw new IllegalArgumentException("限制类型无效");
        validateDates(in.effectiveFrom(), in.effectiveTo());
        if (in.blockedValues() == null || in.blockedValues().isBlank())
            throw new IllegalArgumentException("屏蔽编码不能为空");
        List<String> values = Arrays.stream(in.blockedValues().split(",")).map(x -> x.trim().toUpperCase(Locale.ROOT)).distinct().toList();
        if (values.size() > 100 || values.stream().anyMatch(x -> !x.matches("[A-Z0-9_-]{2,40}")))
            throw new IllegalArgumentException("屏蔽编码格式错误，支持英文编码、下划线、短横线，数量最多100个");
        ProviderRestriction existing = in.id() == null ? null : restrictionRepo.findById(in.id()).orElseThrow(() -> new IllegalArgumentException("限制记录不存在"));
        if (existing != null && in.versionNo() != null && existing.versionNo != in.versionNo())
            throw new IllegalArgumentException("限制记录版本已变化，请刷新");
        boolean creating = existing == null;
        String before = creating ? null : encode(existing);
        ProviderRestriction r = creating ? new ProviderRestriction() : existing;
        if (!creating) r.versionNo++;
        r.providerCode = in.providerCode();
        r.restrictionType = in.restrictionType();
        r.blockedValues = String.join(",", values);
        r.effectiveFrom = in.effectiveFrom();
        r.effectiveTo = in.effectiveTo();
        r.enabled = in.enabled() == null ? true : in.enabled();
        r.remark = in.remark();
        ProviderRestriction saved = restrictionRepo.save(r);
        audit("C2_RESTRICTION", saved.id.toString(), creating ? "CREATE" : "UPDATE", before, saved);
        return saved;
    }

    @Transactional
    public ProviderRestriction toggleRestriction(Long id) {
        ProviderRestriction r = restrictionRepo.findById(id).orElseThrow(() -> new IllegalArgumentException("限制记录不存在"));
        String before = encode(r);
        r.enabled = !r.enabled;
        r.versionNo++;
        ProviderRestriction saved = restrictionRepo.save(r);
        audit("C2_RESTRICTION", id.toString(), r.enabled ? "ENABLE" : "DISABLE", before, saved);
        return saved;
    }

    public List<CapabilityTag> capabilityTags() {
        return tagRepo.findAll().stream().sorted(Comparator.comparing(x -> x.tagCode)).toList();
    }

    public List<String> providerCapabilities(String code) {
        if (!providerRepo.existsById(code)) throw new IllegalArgumentException("合作方不存在");
        return capabilityRepo.findByProviderCode(code).stream().map(c -> c.tagCode).sorted().toList();
    }

    @Transactional
    public List<String> setProviderCapabilities(String code, CapabilitiesInput body) {
        if (!providerRepo.existsById(code)) throw new IllegalArgumentException("合作方不存在");
        List<String> tags = body == null || body.tags() == null ? List.of() : body.tags();
        if (tags.size() > 20 || new HashSet<>(tags).size() != tags.size())
            throw new IllegalArgumentException("能力标签不可重复，最多20个");
        for (String tag : tags) if (!tagRepo.existsById(tag)) throw new IllegalArgumentException("无效标签: " + tag);
        List<String> before = providerCapabilities(code);
        capabilityRepo.deleteByProviderCode(code);
        capabilityRepo.flush();
        for (String tag : tags) capabilityRepo.save(new ProviderCapability(code, tag));
        audit("PROVIDER_CAPABILITY", code, "UPDATE", encode(before), tags);
        return providerCapabilities(code);
    }

    /** 限制 / 监管规则在 now 时点是否生效（C2 判定与 C2 集合字段解析器共用）。 */
    static boolean active(boolean enabled, LocalDateTime start, LocalDateTime end, LocalDateTime now) {
        return enabled && start != null && !now.isBefore(start) && (end == null || now.isBefore(end));
    }

    /** 多值字段本次交易的取值：多个非空值去重后用逗号连接，全部为空时为 null。 */
    static String joined(String... values) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (String value : values) if (!normalize(value).isEmpty()) out.add(normalize(value));
        return out.isEmpty() ? null : String.join(",", out);
    }

    /** 取值归一化：去首尾空白、转大写（C2 判定与 C2 集合字段解析器共用）。 */
    static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    /** 国籍清单归一化（去首尾空白、转大写、去空项），与限制取值的归一化一致；没有上送时保持 null。 */
    static List<String> normalized(List<String> values) {
        return values == null ? null : values.stream().map(C2Service::normalize).filter(v -> !v.isEmpty()).distinct().toList();
    }

    /**
     * 函数上下文里的国籍清单：没有上送（两个入参都为空）时保持为空值 null，引用它的集合函数会报「没有取值」，
     * 不会当成空清单；上送了空清单才是确认的空集合。
     */
    private static List<String> sent(List<String> own, List<String> merged) {
        List<String> values = own != null ? own : merged;
        return values == null ? null : normalized(values);
    }

    private static List<String> groupFields(String restrictionType) {
        return GROUPS.stream().filter(group -> group.getKey().equals(restrictionType)).map(Map.Entry::getValue).findFirst()
                .orElseThrow(() -> new IllegalStateException("未知限制类型"));
    }

    /**
     * 校验过程按配置生成（不再有固定的限制规则组）：「监管路由要求」一组，每条当前生效的监管规则一个叶子
     * （field = "rule:" + 规则编号，hit = 触发且缺少能力标签，ruleIds 为缺少的标签）；没有配置监管规则时该组没有叶子。
     */
    private static List<GroupCheck> groups(List<RegulatoryCheck> checks) {
        List<LeafCheck> leaves = new ArrayList<>();
        for (RegulatoryCheck c : checks)
            leaves.add(new LeafCheck(RULE_LEAF_PREFIX + c.ruleId(), !c.missingTags().isEmpty(), c.missingTags()));
        return List.of(new GroupCheck(1, "REGULATORY", leaves.stream().noneMatch(LeafCheck::hit), "REG_RULE_NOT_MET", List.copyOf(leaves)));
    }

    /** 监管规则叶子在 GroupCheck.leaves 里的字段前缀，后面是规则编号。 */
    public static final String RULE_LEAF_PREFIX = "rule:";

    private static LeafCheck leaf(String field, List<String> ruleIds) {
        return new LeafCheck(field, !ruleIds.isEmpty(), List.copyOf(ruleIds));
    }

    public Result simulate(Simulation req) {
        return simulate(req, LocalDateTime.now(ZoneId.of("Asia/Hong_Kong")));
    }

    public Result simulate(Simulation req, LocalDateTime now) {
        if (req == null || req.providerCode() == null || !providerRepo.existsById(req.providerCode()))
            throw new IllegalArgumentException("有效合作方必填");
        if (normalize(req.paymentCurrency()).isEmpty() || normalize(req.beneficiaryBankCountry()).isEmpty())
            throw new IllegalArgumentException("交易币种、受益行国家必填");
        if (!checkSwitches.enabled("C2")) {
            Result skipped = new Result(true, "SKIPPED", List.of(), List.of(), List.of(), List.of(), "C2 校验开关已关闭，跳过制裁及监管限制校验");
            if (log.isDebugEnabled()) log.debug("{}", debugDetail(req, now, skipped, List.of(), null));
            return skipped;
        }
        List<String> capabilities = providerCapabilities(req.providerCode());
        List<RuleHit> hits = new ArrayList<>();
        // 合作方限制（ProviderRestriction）不再参与 C2 判定：该配置已下线，库里的历史限制记录（含演示种子）一律不执行、不产生命中。
        // 七个限制规则组在校验过程里保留结构、叶子均为未命中；C2 的失败只来自监管路由要求与全局附加条件。
        Map<String, List<String>> leafHits = Map.of();
        Map<String, Object> variables = new HashMap<>();
        // 全局附加条件引用字段的取值；九个固定交易要素以模拟请求为准，不接受 variables 覆盖
        if (req.variables() != null) variables.putAll(req.variables());
        // 候选合作方是 C2 每次判定的固有上下文。条件编辑器使用扁平字段编码 candidateProviderCode，
        // 函数参数则使用受控路径 candidate.providerCode；两者必须从同一个 req.providerCode 填充。
        variables.put("candidateProviderCode", req.providerCode());
        variables.put("paymentCurrency", req.paymentCurrency());
        variables.put("debitCurrency", req.debitCurrency());
        variables.put("beneficiaryBankCountry", req.beneficiaryBankCountry());
        variables.put("beneficiaryAddressCountry", req.beneficiaryAddressCountry());
        variables.put("beneficiaryRegion", req.beneficiaryRegion());
        variables.put("orderingCountry", req.orderingCountry());
        variables.put("clientCountry", req.clientCountry());
        variables.put("intermediaryCountry", req.intermediaryCountry());
        variables.put("purpose", req.purpose());
        // 合作方限制用的普通字段（多值用逗号连接，IN / NOT_IN 按任一值判断）：受益人国家 = 受益行 + 受益人地址国家，币种 = 交易 + 扣账币种，
        // 董事 / UBO 国籍 = 全部董事与 UBO 的国籍（归一化：去空白、转大写）
        variables.put("beneficiaryCountry", joined(req.beneficiaryBankCountry(), req.beneficiaryAddressCountry()));
        variables.put("currency", joined(req.paymentCurrency(), req.debitCurrency()));
        List<String> directors = sent(req.directorNationalities(), req.directorUboNationalities());
        List<String> ubos = sent(req.uboNationalities(), req.directorUboNationalities());
        variables.put("directorUboNationality", directors == null && ubos == null ? null
                : String.join(",", java.util.stream.Stream.concat(directors == null ? java.util.stream.Stream.<String>empty() : directors.stream(),
                        ubos == null ? java.util.stream.Stream.<String>empty() : ubos.stream()).distinct().toList()));
        // 全局附加条件里函数节点 / 数据解析字段的执行上下文：九个固定交易要素以模拟请求为准（与 variables 同源，不接受 variables 覆盖），
        // 国籍清单与限制取值同样归一化（去首尾空白、转大写），没有上送时保持为空（引用它的集合函数会报「没有取值」，不会当成空清单）
        Map<String, Object> transaction = new LinkedHashMap<>();
        transaction.put("transaction.paymentCurrency", req.paymentCurrency());
        transaction.put("transaction.debitCurrency", req.debitCurrency());
        transaction.put("transaction.beneficiaryBankCountry", req.beneficiaryBankCountry());
        transaction.put("transaction.beneficiaryAddressCountry", req.beneficiaryAddressCountry());
        transaction.put("transaction.beneficiaryRegion", req.beneficiaryRegion());
        transaction.put("transaction.orderingCountry", req.orderingCountry());
        transaction.put("transaction.clientCountry", req.clientCountry());
        transaction.put("transaction.intermediaryCountry", req.intermediaryCountry());
        transaction.put("transaction.purpose", req.purpose());
        RuleExecutionContext functionContext = RuleExecutionContext.c2(req.providerCode(),
                sent(req.directorNationalities(), req.directorUboNationalities()),
                sent(req.uboNationalities(), req.directorUboNationalities()), transaction, null, now);
        List<RegulatoryCheck> checks = new ArrayList<>();
        // 触发后缺少能力标签的监管规则：校验过程里对应规则的叶子为命中
        List<String> unmetRules = new ArrayList<>();
        for (RegulatoryRule rule : regulatoryRepo.findAll()) {
            if (!active(rule.enabled, rule.effectiveFrom, rule.effectiveTo, now)) continue;
            RegulatoryView view = view(rule);
            String expression = null;
            boolean triggered;
            if (view.legacy()) {
                // 旧版自由条件树沿用原编译链路。Fail closed: invalid published rule configuration is not swallowed as a PASS.
                expression = compiler.compile(view.condition());
                triggered = compiler.evaluate(view.condition(), variables);
            } else
                triggered = RegulatoryScope.matches(view.currency(), view.bankCountry(), req.paymentCurrency(), req.beneficiaryBankCountry());
            // 监管规则不再有附加触发条件：交易落在适用范围内即触发
            List<String> missing = triggered ? view.requirement().requiredTags().stream().filter(tag -> !capabilities.contains(tag)).toList() : List.of();
            checks.add(new RegulatoryCheck(rule.ruleId, triggered, missing, view.conditionText(), expression));
            if (!missing.isEmpty()) {
                unmetRules.add(rule.ruleId);
                hits.add(new RuleHit(8, rule.ruleId, "REGULATORY", "REG_RULE_NOT_MET",
                        "providerCapabilities", "监管规则命中，缺少能力标签：" + String.join(",", missing)));
            }
        }
        // 不再提供 *Restricted / providerRestrictionEnabled 变量：全局附加条件若仍引用它们，按「字段没有取值」处理
        variables.put("providerHasSwift", capabilities.contains("SWIFT"));
        variables.put("providerHasLocalClearing", capabilities.contains("LOCAL_CLEARING"));
        variables.put("providerHasCnyOnshore", capabilities.contains("CNY_ONSHORE"));
        variables.put("providerHasCrossBorderCny", capabilities.contains("CROSS_BORDER_CNY"));
        var configured = conditionRepo.findById(1L).orElse(null);
        boolean globalPassed = true;
        if (configured != null && configured.conditionJson != null) {
            var tree = RegulatoryTrigger.forProvider(
                    RegulatoryTrigger.parse(configured.conditionJson, mapper), req.providerCode());
            // C2 全局附加条件不属于某条监管规则：上下文里没有「正在判断的监管规则」，引用它的字段会报错（按未通过处理）
            functionContext.set("context.regulatoryRuleId", null);
            var outcome = RegulatoryTrigger.evaluate(tree, variables, expressions, functionContext);
            // C2 是制裁及监管限制：全局附加条件是命中条件，交易命中即不通过，未命中才通过（没有适用当前合作方的条件也算未命中）。
            // 带 note 的结果（引用的字段没有取值、条件已失效、执行失败）无法判断是否命中，同样按未通过处理，不放宽监管要求。
            globalPassed = !outcome.matched() && outcome.note() == null;
            if (!globalPassed) hits.add(new RuleHit(9, "C2-GLOBAL-CONDITION", "GLOBAL_CONDITION",
                    "C2_CONDITION_NOT_MET", "globalCondition", outcome.note() == null ? "命中 C2 全局附加条件（制裁及监管限制）" : outcome.note()));
        }
        hits.sort(Comparator.comparingInt(RuleHit::order).thenComparing(RuleHit::ruleId));
        List<GroupCheck> allGroups = new ArrayList<>(groups(checks));
        if (configured != null && configured.conditionJson != null)
            allGroups.add(new GroupCheck(9, "GLOBAL_CONDITION", globalPassed, "C2_CONDITION_NOT_MET",
                    List.of(new LeafCheck("globalCondition", !globalPassed, globalPassed ? List.of() : List.of("C2-GLOBAL-CONDITION")))));
        Result result = new Result(hits.isEmpty(), hits.isEmpty() ? "PASS" : hits.get(0).reasonCode(), List.copyOf(hits),
                allGroups, checks, capabilities,
                "仅模拟 C2；不代表通过 C1、C3/C4/C6/C10。全局附加条件命中即不通过；未填写的可选字段按未命中处理；全局附加条件引用的字段没有取值时，按未通过处理。");
        if (log.isDebugEnabled()) {
            String globalNote = null;
            if (configured != null && configured.conditionJson != null)
                globalNote = globalPassed ? "全局附加条件未命中" : hits.stream().filter(h -> "GLOBAL_CONDITION".equals(h.restrictionType()))
                        .map(RuleHit::detail).findFirst().orElse("命中 C2 全局附加条件");
            log.debug("{}", debugDetail(req, now, result, checks, globalNote));
        }
        return result;
    }

    /**
     * DEBUG 日志（与 C1 的「C1 模拟计算」同格式）：候选、交易要素、决策时间，逐条监管规则的触发与能力标签核对结果，
     * 全局附加条件结论，以及最终结果。不打印董事 / UBO 国籍取值（只打印是否上送及数量）。
     */
    private String debugDetail(Simulation req, LocalDateTime now, Result result, List<RegulatoryCheck> checks, String globalNote) {
        StringBuilder detail = new StringBuilder("C2 模拟计算｜候选合作方 ").append(req.providerCode())
                .append("｜交易 ").append(req.paymentCurrency()).append('/').append(req.beneficiaryBankCountry())
                .append("｜扣账币种 ").append(nvl(req.debitCurrency()))
                .append("｜董事/UBO 国籍 ").append(req.directorUboNationalities() == null ? "未上送" : req.directorUboNationalities().size() + " 个")
                .append("｜决策时间 ").append(now);
        int i = 1;
        for (RegulatoryCheck check : checks) {
            detail.append("\n  [").append(check.triggered() ? (check.missingTags().isEmpty() ? "PASS" : "FAIL") : "SKIP").append("] ")
                    .append(i++).append(". 监管规则 ").append(check.ruleId()).append("：")
                    .append(check.triggered() ? "交易落在适用范围内，规则触发" : "交易不在适用范围内，未触发");
            if (check.triggered()) detail.append("；").append(check.missingTags().isEmpty() ? "能力标签已具备" : "缺少能力标签 " + String.join(",", check.missingTags()));
            if (check.expression() != null) detail.append("；表达式 ").append(check.expression());
        }
        if (checks.isEmpty()) detail.append("\n  [SKIP] 没有生效中的监管规则");
        detail.append("\n  [").append(globalNote == null ? "SKIP" : globalNote.startsWith("全局附加条件未命中") ? "PASS" : "FAIL").append("] ")
                .append(i).append(". 全局附加条件：").append(globalNote == null ? "未配置" : globalNote);
        detail.append("\n  [SKIP] ").append(i + 1).append(". 合作方限制规则：该配置已下线，不参与判定")
                .append("\n  [PASS] ").append(i + 2).append(". C2 汇总：").append(result.passed() ? "通过" : "未通过")
                .append("；合作方能力标签 ").append(result.providerCapabilities().isEmpty() ? "无" : String.join(",", result.providerCapabilities()))
                .append("\n  [结果] ").append(result.passed() ? "PASS" : "FAIL").append("｜原因码 ").append(result.reasonCode())
                .append("｜命中规则 ").append(result.hits().isEmpty() ? "—" : result.hits().stream().map(RuleHit::ruleId).collect(Collectors.joining("/")));
        return detail.toString();
    }

    private static String nvl(String value) {
        return value == null || value.isBlank() ? "—" : value;
    }
}
