package com.hsg.relay.service;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.routing.ScoreResult;
import com.hsg.relay.routing.ScoreRule;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 评分规则引擎（ruleType = SCORE）。只做三件事：编译校验、发布前检查、求值。
 * <ul>
 *   <li>评分组的条件就是现有条件树 {@link ExpressionService.Node}（FIELD / FUNCTION / GROUP + AND/OR），
 *       由 {@link ExpressionService} 编译和求值，这里不另写一套解析；</li>
 *   <li>FIRST_MATCH（C5）：按 priority 升序逐个判断已启用的评分组，第一个命中的组给出分数，后面的不再判断；</li>
 *   <li>SUM_MATCH（C8）：遍历全部适用且已启用的评分组，命中的奖励分累加后封顶（scoreRange.max），一个都没命中得 0 分（仍是 SCORED）；</li>
 *   <li>FIRST_MATCH 没有任何评分组命中时返回 NOT_MATCHED（score 为 null），不默认满分、也不给任意分数。</li>
 * </ul>
 * 引擎本身不感知 C5：可用的条件输入字段、发布前探测用的取值范围都由调用方传入。
 */
@Service
public class ScoreRuleEngine {
    public static final String RULE_TYPE = "SCORE";
    public static final String MATCH_MODE = "FIRST_MATCH";
    /** 累计匹配：全部适用且启用的评分组都判断，命中的奖励分累加后封顶（C8）。 */
    public static final String SUM_MATCH = "SUM_MATCH";
    public static final int MAX_GROUPS = 50;
    public static final int MAX_PROVIDERS_PER_GROUP = 500;
    private static final int MIN_SCORE = 0, MAX_SCORE = 100;

    public static boolean isSumMatch(ScoreRule rule) {
        return rule != null && SUM_MATCH.equals(rule.matchMode());
    }

    private final ExpressionService expressions;

    public ScoreRuleEngine(ExpressionService expressions) {
        this.expressions = expressions;
    }

    /** 已编译的评分组。 */
    public record PreparedGroup(ScoreRule.Group group, ExpressionService.Compiled condition) {
        public String code() {
            return group.groupCode();
        }
    }

    /** 已编译的评分规则：enabled 是已启用评分组按 priority 升序排列的清单。版本号只在发布快照里有意义（草稿为 0）。 */
    public record Prepared(ScoreRule rule, int version, List<PreparedGroup> enabled) {
        public boolean enabledRule() {
            return Boolean.TRUE.equals(rule.enabled());
        }
    }

    /**
     * 结构校验并编译：规则类型 / 匹配方式、分数范围、评分组编码与优先级唯一、分数为范围内的整数、条件可编译，
     * 条件引用的字段必须在 allowedInputs 里。草稿保存和发布都走这里；不满足抛参数错误（消息可直接展示）。
     */
    public Prepared compile(ScoreRule rule, int version, Set<String> allowedInputs) {
        if (rule == null) throw new IllegalArgumentException("评分规则不能为空");
        if (!RULE_TYPE.equals(rule.ruleType())) throw new IllegalArgumentException("评分规则的规则类型必须为 " + RULE_TYPE);
        boolean sum = isSumMatch(rule);
        if (!MATCH_MODE.equals(rule.matchMode()) && !sum)
            throw new IllegalArgumentException("评分规则的匹配方式必须为 " + MATCH_MODE + " 或 " + SUM_MATCH);
        ScoreRule.ScoreRange range = rule.scoreRange();
        if (range == null || range.min() == null || range.max() == null || range.min() < MIN_SCORE || range.max() > MAX_SCORE || range.min() >= range.max())
            throw new IllegalArgumentException("分数范围必须在 " + MIN_SCORE + "–" + MAX_SCORE + " 之间，且最小值小于最大值");
        if (rule.groups() == null || rule.groups().size() > MAX_GROUPS)
            throw new IllegalArgumentException("评分组最多 " + MAX_GROUPS + " 个");
        Set<String> codes = new HashSet<>();
        Set<Integer> priorities = new HashSet<>();
        List<PreparedGroup> enabled = new ArrayList<>();
        for (ScoreRule.Group g : rule.groups()) {
            String where = "评分组 " + (g == null || g.groupCode() == null ? "（未命名）" : g.groupCode());
            if (g == null || g.groupCode() == null || !g.groupCode().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}"))
                throw new IllegalArgumentException(where + "：评分组 ID 须以字母或数字开头，仅含字母、数字、下划线、点、横线，最多64位");
            if (g.name() == null || g.name().isBlank() || g.name().length() > 80)
                throw new IllegalArgumentException(where + "：评分组名称必填，最多80位");
            if (!codes.add(g.groupCode())) throw new IllegalArgumentException("评分组 ID 重复：" + g.groupCode());
            if (g.priority() == null) throw new IllegalArgumentException(where + "：优先级必填");
            if (!priorities.add(g.priority()))
                throw new IllegalArgumentException("优先级重复：" + g.priority() + "（" + where + "）；每个评分组的优先级必须唯一，才有确定的命中顺序");
            if (g.result() == null || !"SCORE".equals(g.result().type()) || g.result().score() == null)
                throw new IllegalArgumentException(where + "：必须设置命中后的分数");
            Integer score = g.result().score();
            if (score < range.min() || score > range.max())
                throw new IllegalArgumentException(where + "：分数 " + score + " 超出合法范围 " + range.min() + "–" + range.max() + "，不能发布");
            // 累计模式下允许没有条件（＝对适用合作方的全部交易加分，发布前检查会提示）；首个命中模式下条件必填
            if (g.condition() == null && !sum) throw new IllegalArgumentException(where + "：条件不能为空");
            // 适用合作方：ALL 不维护清单；SELECTED 至少一个、不重复、不为空串
            if (!ScoreRule.SCOPE_ALL.equals(g.providerScope()) && !ScoreRule.SCOPE_SELECTED.equals(g.providerScope()))
                throw new IllegalArgumentException(where + "：适用合作方（providerScope）须为 ALL 或 SELECTED");
            if (!g.appliesToAll()) {
                if (g.providerCodes().isEmpty())
                    throw new IllegalArgumentException(where + "：适用合作方选择了「指定合作方」，至少要选择一个合作方");
                Set<String> seenCodes = new HashSet<>();
                for (String code : g.providerCodes())
                    if (code == null || code.isBlank() || !seenCodes.add(code))
                        throw new IllegalArgumentException(where + "：适用合作方里有空编码或重复的合作方编码 " + code);
                if (g.providerCodes().size() > MAX_PROVIDERS_PER_GROUP)
                    throw new IllegalArgumentException(where + "：一个评分组最多绑定 " + MAX_PROVIDERS_PER_GROUP + " 个合作方");
            }
            if (g.condition() == null) {
                if (Boolean.TRUE.equals(g.enabled())) enabled.add(new PreparedGroup(g, null));
                continue;
            }
            String error = null;
            ExpressionService.Compiled compiled = null;
            try {
                compiled = expressions.compileDetailed(g.condition(), rule.ruleCode());
            } catch (IllegalArgumentException ex) {
                error = ex.getMessage();
            }
            if (compiled == null) throw new IllegalArgumentException(where + "：条件无效 — " + error);
            for (String field : expressions.referencedFields(g.condition()))
                if (allowedInputs != null && !allowedInputs.contains(field))
                    throw new IllegalArgumentException(where + "：条件引用了字段 " + field + "，" + rule.ruleCode()
                            + " 评分条件只能使用 " + String.join("、", allowedInputs) + "；评分结果不能作为评分条件");
            if (Boolean.TRUE.equals(g.enabled())) enabled.add(new PreparedGroup(g, compiled));
        }
        enabled.sort(Comparator.comparingInt(g -> g.group().priority()));
        return new Prepared(rule, version, List.copyOf(enabled));
    }

    /**
     * 求值：按优先级逐个判断已启用的评分组，第一个命中的组给出分数；未启用或未轮到的组不判断。
     * 条件求值出错（如函数执行失败）时异常原样向上抛出，由调用方决定如何记录，不会当成未命中。
     */
    public ScoreResult evaluate(Prepared prepared, Map<String, Object> variables, RuleExecutionContext context) {
        return evaluate(prepared, variables, context, null);
    }

    public static final String NOT_APPLICABLE = "NOT_APPLICABLE";

    /**
     * 求值，并先按 applicable 判断评分组是否适用当前候选（如合作方是否在评分组的适用范围内；传 null 表示全部适用）。
     * 不适用的评分组被跳过：记为 NOT_APPLICABLE（matched 为 null，条件不判断），继续看下一个评分组——这是「不适用」，不是未命中，更不是出错。
     * 命中之后的评分组不在结果清单里。
     */
    public ScoreResult evaluate(Prepared prepared, Map<String, Object> variables, RuleExecutionContext context,
                                java.util.function.Predicate<ScoreRule.Group> applicable) {
        String ruleCode = prepared.rule().ruleCode();
        if (!prepared.enabledRule())
            return new ScoreResult(ruleCode, "RULE_DISABLED", null, null, prepared.version(), List.of(),
                    "评分规则 " + ruleCode + " 已停用，不参与评分", Map.of());
        if (isSumMatch(prepared.rule())) return evaluateSum(prepared, variables, context, applicable);
        List<ScoreResult.GroupOutcome> outcomes = new ArrayList<>();
        int skipped = 0;
        for (PreparedGroup g : prepared.enabled()) {
            ScoreRule.Group group = g.group();
            boolean inScope = applicable == null || applicable.test(group);
            if (!inScope) {
                skipped++;
                outcomes.add(new ScoreResult.GroupOutcome(g.code(), group.name(), group.priority(), group.result().score(), null,
                        g.condition().readable(), NOT_APPLICABLE + "：当前合作方不在该评分组的适用范围内（" + group.providerText() + "），跳过",
                        group.providerScope(), group.providerCodes(), false));
                continue;
            }
            boolean matched = expressions.evaluate(g.condition(), variables, context, ruleCode + " 评分组 " + g.code()).matched();
            outcomes.add(new ScoreResult.GroupOutcome(g.code(), group.name(), group.priority(), group.result().score(), matched,
                    g.condition().readable(), matched ? "命中，返回 " + group.result().score() + " 分" : "未命中",
                    group.providerScope(), group.providerCodes(), true));
            if (matched)
                return new ScoreResult(ruleCode, "SCORED", group.result().score(), g.code(), prepared.version(), List.copyOf(outcomes),
                        "命中评分组 " + g.code() + "（" + group.name() + "），得分 " + group.result().score(), Map.of());
        }
        if (outcomes.isEmpty())
            return new ScoreResult(ruleCode, "NOT_MATCHED", null, null, prepared.version(), List.of(),
                    "评分规则 " + ruleCode + " 没有任何已启用的评分组，没有分数", Map.of());
        String skippedNote = skipped == 0 ? "" : "；其中 " + skipped + " 个评分组因合作方不适用被跳过（" + NOT_APPLICABLE + "）";
        return new ScoreResult(ruleCode, "NOT_MATCHED", null, null, prepared.version(), List.copyOf(outcomes),
                "评分规则 " + ruleCode + "（v" + prepared.version() + "）没有评分组命中" + skippedNote + "：这是配置异常，未给出分数（不默认满分）", Map.of());
    }

    public static final String DETAILS_RAW_SUM = "rawSum", DETAILS_HIT_COUNT = "hitCount", DETAILS_CAPPED = "capped";

    /**
     * 累计匹配（SUM_MATCH）：遍历全部已启用的评分组——不适用的跳过（NOT_APPLICABLE），适用的执行条件，命中的奖励分累加。
     * 每个评分组最多计一次；顺序不影响结果；全部判断完后按 scoreRange.max 封顶。一个都没命中也是 SCORED、得 0 分（这不是过滤规则）。
     * 全部评分组都在结果清单里（命中的、未命中的、不适用的），命中的奖励明细不因封顶而丢弃。
     * 条件求值出错时异常原样向上抛出，由调用方决定如何记录，不会当成未命中。
     */
    ScoreResult evaluateSum(Prepared prepared, Map<String, Object> variables, RuleExecutionContext context,
                            java.util.function.Predicate<ScoreRule.Group> applicable) {
        String ruleCode = prepared.rule().ruleCode();
        List<ScoreResult.GroupOutcome> outcomes = new ArrayList<>();
        int total = 0, hits = 0, skipped = 0;
        String firstHit = null;
        for (PreparedGroup g : prepared.enabled()) {
            ScoreRule.Group group = g.group();
            String readable = g.condition() == null ? "（无条件）" : g.condition().readable();
            if (applicable != null && !applicable.test(group)) {
                skipped++;
                outcomes.add(new ScoreResult.GroupOutcome(g.code(), group.name(), group.priority(), group.result().score(), null,
                        readable, NOT_APPLICABLE + "：当前合作方不在该评分组的适用范围内（" + group.providerText() + "），跳过",
                        group.providerScope(), group.providerCodes(), false));
                continue;
            }
            // 没有条件 ＝ 对适用合作方的全部交易加分（发布前检查已提示过这是无条件奖励）
            boolean matched = g.condition() == null || expressions.evaluate(g.condition(), variables, context, ruleCode + " 评分组 " + g.code()).matched();
            if (matched) {
                total += group.result().score();
                hits++;
                if (firstHit == null) firstHit = g.code();
            }
            outcomes.add(new ScoreResult.GroupOutcome(g.code(), group.name(), group.priority(), group.result().score(), matched,
                    readable, matched ? "命中，累加 " + group.result().score() + " 分" : "未命中",
                    group.providerScope(), group.providerCodes(), true));
        }
        int cap = prepared.rule().scoreRange().max();
        int score = Math.min(cap, total);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put(DETAILS_RAW_SUM, total);
        details.put(DETAILS_HIT_COUNT, hits);
        details.put(DETAILS_CAPPED, total > cap);
        details.put("cap", cap);
        String message = hits == 0 ? "评分规则 " + ruleCode + "（v" + prepared.version() + "）没有评分组命中，得分 0" + (skipped == 0 ? "" : "；" + skipped + " 个评分组因合作方不适用被跳过")
                : "命中 " + hits + " 个评分组，累计 " + total + " 分" + (total > cap ? "，封顶后 " + score + " 分" : "");
        return new ScoreResult(ruleCode, "SCORED", score, firstHit, prepared.version(), List.copyOf(outcomes), message, details);
    }

    /** 发布前检查的结果：errors 任一条存在就不能发布；warnings 需要发布人明确确认。 */
    public record PublishCheck(List<String> errors, List<String> warnings, Map<String, Object> summary) {
        @com.fasterxml.jackson.annotation.JsonProperty("ok")
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    /**
     * 发布前检查：冲突（条件完全相同的评分组、永不命中的评分组）与覆盖范围（有取值没有任何评分组命中）。
     * <p>覆盖检查用 probeDomain 做穷举：key 是可枚举的条件输入字段，value 是探测取值（字符串）。引用的字段全部可枚举、
     * 且不含函数节点的评分组是「可验证」的；其余（引用日期字段、函数条件）无法穷举，只能作为提示。
     * 探测范围内所有可验证评分组都没命中的取值：没有任何不可验证评分组时算「覆盖缺口」（错误），否则算「可能缺口」（提示）。
     */
    public PublishCheck checkForPublish(Prepared prepared, Map<String, List<Object>> probeDomain) {
        return checkForPublish(prepared, probeDomain, null);
    }

    /**
     * 发布前检查（含适用合作方）。knownProviders 是当前全部合作方编码（传 null 表示不做合作方相关的检查）：
     * <ul>
     *   <li>错误：指定合作方里有不存在的合作方编码；条件相同且适用范围被更高优先级评分组完全盖住的评分组（永远不会命中）；</li>
     *   <li>提示：适用全部合作方的评分组排在指定合作方的评分组之前（可能先命中）；没有任何适用评分组的合作方（只提示，不自动补评分组或默认分数）。</li>
     * </ul>
     * 同一个合作方绑定多个评分组是正常用法（如延迟 0 / 1 / ≥2 各一组），不算冲突。
     */
    public PublishCheck checkForPublish(Prepared prepared, Map<String, List<Object>> probeDomain, java.util.Set<String> knownProviders) {
        if (isSumMatch(prepared.rule())) return checkSumForPublish(prepared, probeDomain, knownProviders);
        List<String> errors = new ArrayList<>(), warnings = new ArrayList<>();
        if (prepared.enabled().isEmpty())
            errors.add("没有已启用的评分组：发布后所有候选都得不到分数");
        List<String> providersWithoutGroup = checkProviderScopes(prepared.enabled(), knownProviders, errors, warnings);
        Map<String, List<Object>> domain = probeDomain == null ? Map.of() : probeDomain;
        Map<String, Boolean> verifiable = new LinkedHashMap<>();
        for (PreparedGroup g : prepared.enabled()) {
            Set<String> fields = expressions.referencedFields(g.group().condition());
            boolean ok = g.condition().functions().isEmpty() && domain.keySet().containsAll(fields);
            verifiable.put(g.code(), ok);
        }
        // 有「指定合作方」的评分组时，覆盖范围按合作方分别穷举：每个合作方只看它适用的评分组。
        // 没有任何适用评分组的合作方已经在上面提示过，这里不再穷举（否则它的全部取值都会被当成缺口）
        List<String> probeProviders = new ArrayList<>();
        probeProviders.add(null);                                                                   // null = 不区分合作方（全部适用）
        boolean scoped = knownProviders != null && prepared.enabled().stream().anyMatch(g -> !g.group().appliesToAll());
        if (scoped) {
            probeProviders.clear();
            for (String provider : new TreeSet<>(knownProviders))
                if (prepared.enabled().stream().anyMatch(g -> g.group().appliesTo(provider))) probeProviders.add(provider);
        }
        // 有评分组无法穷举时，覆盖缺口只能降级为提示（它可能在真实数据上命中）
        boolean anyUnverifiable = verifiable.values().stream().anyMatch(x -> !x);
        // 冲突：条件完全相同的两个评分组，后者永远不会命中。适用合作方不同的评分组各算各的（同一个合作方绑定多个条件不同的评分组是正常用法）
        if (knownProviders == null) {
            Map<String, String> seen = new HashMap<>();
            for (PreparedGroup g : prepared.enabled()) {
                String previous = seen.put(g.condition().expression(), g.code());
                if (previous != null)
                    errors.add("评分组 " + g.code() + " 与 " + previous + " 的条件完全相同，" + g.code() + " 永远不会命中（FIRST_MATCH 只取优先级最高的一组）");
            }
        }
        // 覆盖与永不命中：穷举可枚举字段
        // 缺口分两类：所有合作方都命不中的取值（全局缺口，与改造前相同，是错误）；只有部分合作方命不中的取值（按合作方提示）
        Map<String, Map<String, Object>> uncoveredCombos = new LinkedHashMap<>();                    // 取值（不含合作方）
        Map<String, List<String>> uncoveredProviders = new LinkedHashMap<>();                        // 取值 → 命不中的合作方
        List<Object> uncovered = new ArrayList<>();                                                   // 全局缺口
        List<Object> partial = new ArrayList<>();                                                     // 部分合作方命不中的取值 {providerCodes=…, 字段=…}
        Map<String, Long> hits = new LinkedHashMap<>();
        prepared.enabled().forEach(g -> hits.put(g.code(), 0L));
        long combinations = 0;
        for (String provider : probeProviders) {
            // 该合作方适用的可验证评分组引用的字段
            List<String> names = new ArrayList<>();
            for (PreparedGroup g : prepared.enabled())
                if (verifiable.get(g.code()) && (provider == null || g.group().appliesTo(provider)))
                    for (String field : expressions.referencedFields(g.group().condition()))
                        if (!names.contains(field)) names.add(field);
            List<Object> found = new ArrayList<>();
            combinations += enumerate(names, domain, 0, new LinkedHashMap<>(), prepared, verifiable, provider, hits, found);
            for (Object item : found) {
                @SuppressWarnings("unchecked") Map<String, Object> combo = new LinkedHashMap<>((Map<String, Object>) item);
                combo.remove("providerCode");
                String key = combo.toString();
                uncoveredCombos.putIfAbsent(key, combo);
                uncoveredProviders.computeIfAbsent(key, k -> new ArrayList<>()).add(provider == null ? "*" : provider);
            }
        }
        for (var entry : uncoveredCombos.entrySet()) {
            List<String> providers = uncoveredProviders.get(entry.getKey());
            if (providers.size() == probeProviders.size()) uncovered.add(entry.getValue());
            else {
                Map<String, Object> item = new LinkedHashMap<>(entry.getValue());
                item.put("providerCodes", String.join("、", providers));
                partial.add(item);
            }
        }
        for (PreparedGroup g : prepared.enabled())
            if (verifiable.get(g.code()) && hits.get(g.code()) == 0)
                (anyUnverifiable ? warnings : errors).add("评分组 " + g.code() + "（" + g.group().name() + "）在可枚举的取值范围内永不命中：被更高优先级的评分组完全覆盖，或条件取值超出范围");
        if (!uncovered.isEmpty()) {
            String examples = uncovered.stream().limit(5).map(String::valueOf).collect(java.util.stream.Collectors.joining("；"));
            String more = uncovered.size() > 5 ? " 等 " + uncovered.size() + " 种" : "";
            if (anyUnverifiable) warnings.add("有 " + uncovered.size() + " 种取值没有任何可验证的评分组命中，只能依赖不可验证的评分组兜底：" + examples + more);
            else errors.add("覆盖缺口：" + examples + more + " 没有任何评分组命中，命中时将得不到分数");
        }
        // 只有部分合作方命不中的取值：提示（不自动创建评分组、不补默认分数）
        if (!partial.isEmpty())
            warnings.add("部分合作方有取值没有任何适用的评分组命中（" + partial.stream().limit(5).map(String::valueOf).collect(java.util.stream.Collectors.joining("；"))
                    + (partial.size() > 5 ? " 等 " + partial.size() + " 种" : "") + "）：这些合作方在对应情况下得不到分数（NOT_MATCHED）。"
                    + "如需覆盖，请补充评分组或把相应评分组改为全部合作方；系统不会自动创建评分组或补充默认分数");
        if (anyUnverifiable)
            warnings.add("有评分组引用了日期字段或函数条件，无法穷举验证覆盖范围，请用模拟试算确认这些评分组能命中");
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("partialUncoveredExamples", partial.stream().limit(20).map(String::valueOf).toList());
        summary.put("providersWithoutGroup", providersWithoutGroup);
        summary.put("probeCombinations", combinations);
        summary.put("verifiableGroups", verifiable.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList());
        summary.put("unverifiableGroups", verifiable.entrySet().stream().filter(e -> !e.getValue()).map(Map.Entry::getKey).toList());
        summary.put("groupHits", hits);
        summary.put("uncoveredExamples", uncovered.stream().limit(20).map(String::valueOf).toList());
        return new PublishCheck(List.copyOf(errors), List.copyOf(warnings), summary);
    }

    /** 累计匹配（C8）发布前检查的辅助：把条件树里的字段条件按字段归并。 */
    private record Constraint(String field, String operator, Object value) {
    }

    /**
     * 累计匹配（SUM_MATCH）的发布前检查。与 FIRST_MATCH 不同：多个评分组同时命中是累计机制的本意，不是配置错误，
     * 所以不做覆盖缺口、遮蔽、ALL 先于 SELECTED 的检查。
     * <ul>
     *   <li>错误：没有已启用的评分组；指定合作方里有不存在的编码；同一字段的下限大于上限（含边界相等且都是开区间）；
     *       受益人地区与受益行国家不一致（地区编码须以国家编码开头）；</li>
     *   <li>提示：没有条件的评分组（＝对适用合作方的全部交易无条件加分）；条件树里用了 OR（C8 的业务口径是已配置条件全部满足，默认 AND）；
     *       条件相同且适用合作方重叠的评分组（同一笔交易会被分别累计）。</li>
     * </ul>
     * 结构、分数、字段与函数合法性已在 {@link #compile} 里检查。summary.groupHits 是可枚举取值范围内各评分组的命中次数。
     */
    PublishCheck checkSumForPublish(Prepared prepared, Map<String, List<Object>> probeDomain, java.util.Set<String> knownProviders) {
        List<String> errors = new ArrayList<>(), warnings = new ArrayList<>();
        List<PreparedGroup> enabled = prepared.enabled();
        if (enabled.isEmpty()) errors.add("没有已启用的评分组：发布后所有候选的偏好得分都是 0");
        for (PreparedGroup g : enabled) {
            ScoreRule.Group group = g.group();
            if (group.appliesToAll() || knownProviders == null) continue;
            List<String> unknown = group.providerCodes().stream().filter(code -> !knownProviders.contains(code)).toList();
            if (!unknown.isEmpty())
                errors.add("评分组 " + g.code() + "：适用合作方里有不存在的合作方编码 " + String.join("、", unknown) + "，请重新选择");
        }
        for (PreparedGroup g : enabled) {
            List<Constraint> constraints = new ArrayList<>();
            boolean[] hasOr = {false};
            collect(g.group().condition(), false, constraints, hasOr);
            if (g.group().condition() == null)
                warnings.add("评分组 " + g.code() + "（" + g.group().name() + "）没有任何限制条件：这是无条件奖励规则，适用合作方（" + g.group().providerText()
                        + "）的每笔交易都会加 " + g.group().result().score() + " 分");
            if (hasOr[0])
                warnings.add("评分组 " + g.code() + "（" + g.group().name() + "）的条件里使用了 OR：C8 的业务口径是已配置的条件全部满足（AND），"
                        + "OR 会让任一条件满足就加分，请用模拟试算确认这是预期的偏好");
            String where = "评分组 " + g.code() + "（" + g.group().name() + "）";
            Map<String, List<Constraint>> byField = new LinkedHashMap<>();
            for (Constraint c : constraints) byField.computeIfAbsent(c.field(), k -> new ArrayList<>()).add(c);
            for (var e : byField.entrySet()) checkBounds(where, e.getKey(), e.getValue(), errors);
            checkRegionCountry(where, byField.get(COUNTRY_FIELD), byField.get(REGION_FIELD), errors);
        }
        // 条件相同且适用合作方重叠：同一笔交易两个评分组都会命中并分别累计（按业务定义不算错误，提示确认）
        for (int j = 0; j < enabled.size(); j++) {
            ScoreRule.Group later = enabled.get(j).group();
            for (int i = 0; i < j; i++) {
                ScoreRule.Group earlier = enabled.get(i).group();
                String a = enabled.get(i).condition() == null ? null : enabled.get(i).condition().expression();
                String b = enabled.get(j).condition() == null ? null : enabled.get(j).condition().expression();
                if (!Objects.equals(a, b)) continue;
                List<String> overlap = earlier.appliesToAll() || later.appliesToAll() ? List.of()
                        : earlier.providerCodes().stream().filter(later.providerCodes()::contains).toList();
                if (earlier.appliesToAll() || later.appliesToAll() || !overlap.isEmpty())
                    warnings.add("评分组 " + later.groupCode() + " 与 " + earlier.groupCode() + " 的条件相同且适用合作方重叠"
                            + (overlap.isEmpty() ? "" : "（" + String.join("、", overlap) + "）") + "：同一笔交易会分别累计两者的奖励分（"
                            + earlier.result().score() + " + " + later.result().score() + "），如非有意请删除或修改其中一个");
            }
        }
        // 可枚举取值范围内各评分组的命中次数（不看适用合作方）
        Map<String, Long> hits = new LinkedHashMap<>();
        enabled.forEach(g -> hits.put(g.code(), 0L));
        List<String> names = new ArrayList<>();
        Map<String, List<Object>> domain = probeDomain == null ? Map.of() : probeDomain;
        for (PreparedGroup g : enabled) {
            if (g.condition() == null || !g.condition().functions().isEmpty()) continue;
            for (String field : expressions.referencedFields(g.group().condition()))
                if (domain.containsKey(field) && !names.contains(field)) names.add(field);
        }
        long combinations = probeHits(names, domain, 0, new LinkedHashMap<>(), enabled, hits);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("probeCombinations", combinations);
        summary.put("groupHits", hits);
        summary.put("unverifiableGroups", enabled.stream().filter(g -> g.condition() == null || !g.condition().functions().isEmpty()
                || !domain.keySet().containsAll(expressions.referencedFields(g.group().condition()))).map(PreparedGroup::code).toList());
        return new PublishCheck(List.copyOf(errors), List.copyOf(warnings), summary);
    }

    private static final String COUNTRY_FIELD = "beneficiaryBankCountry", REGION_FIELD = "beneficiaryRegion";

    /** 收集条件树里的字段条件；遇到 OR 记录 hasOr。 */
    private static void collect(ExpressionService.Node node, boolean underOr, List<Constraint> out, boolean[] hasOr) {
        if (node == null) return;
        boolean or = underOr || "OR".equals(node.logic());
        if (node.children() != null && !node.children().isEmpty()) {
            node.children().forEach(child -> collect(child, or, out, hasOr));
            return;
        }
        if (or) hasOr[0] = true;
        if (node.field() != null && node.operator() != null) out.add(new Constraint(node.field(), node.operator(), node.value()));
    }

    /** 同一字段的下限（GT/GTE）不得大于上限（LT/LTE）；上下限都按十进制数比较（金额用 BigDecimal，不用浮点）。 */
    private static void checkBounds(String where, String field, List<Constraint> list, List<String> errors) {
        java.math.BigDecimal minLower = null, maxUpper = null;
        boolean exclusive = false;
        for (Constraint c : list) {
            java.math.BigDecimal v = decimal(c.value());
            if (v == null) continue;
            if ("GTE".equals(c.operator()) || "GT".equals(c.operator())) {
                if (minLower == null || v.compareTo(minLower) < 0) minLower = v;
                exclusive |= "GT".equals(c.operator());
            } else if ("LTE".equals(c.operator()) || "LT".equals(c.operator())) {
                if (maxUpper == null || v.compareTo(maxUpper) > 0) maxUpper = v;
                exclusive |= "LT".equals(c.operator());
            }
        }
        if (minLower == null || maxUpper == null) return;
        if (minLower.compareTo(maxUpper) > 0 || minLower.compareTo(maxUpper) == 0 && exclusive)
            errors.add(where + "：字段 " + field + " 的下限 " + minLower.toPlainString() + " 大于上限 " + maxUpper.toPlainString() + "（上下限均为包含边界）");
    }

    /** 指定了受益人地区时，地区编码须以受益行国家的编码为前缀（沿用现有国家 / 地区字典的编码规则，不另造编码）。 */
    private static void checkRegionCountry(String where, List<Constraint> countries, List<Constraint> regions, List<String> errors) {
        List<String> countryValues = values(countries), regionValues = values(regions);
        if (countryValues.isEmpty() || regionValues.isEmpty()) return;
        List<String> bad = regionValues.stream().filter(region -> countryValues.stream().noneMatch(region::startsWith)).toList();
        if (!bad.isEmpty())
            errors.add(where + "：受益人地区 " + String.join("、", bad) + " 不属于受益行国家 " + String.join("、", countryValues) + "，请核对国家与地区编码");
    }

    /** EQ 的单个值 / IN 的取值清单（只取确定取值）。 */
    private static List<String> values(List<Constraint> list) {
        if (list == null) return List.of();
        List<String> out = new ArrayList<>();
        for (Constraint c : list) {
            if ("EQ".equals(c.operator()) && c.value() != null) out.add(String.valueOf(c.value()));
            else if ("IN".equals(c.operator()) && c.value() instanceof Collection<?> items) items.forEach(i -> out.add(String.valueOf(i)));
        }
        return out;
    }

    private static java.math.BigDecimal decimal(Object value) {
        try {
            return value == null ? null : new java.math.BigDecimal(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 深度优先穷举探测取值，累计每个可验证评分组的命中次数。 */
    private long probeHits(List<String> names, Map<String, List<Object>> domain, int depth, Map<String, Object> current,
                           List<PreparedGroup> enabled, Map<String, Long> hits) {
        if (depth == names.size()) {
            for (PreparedGroup g : enabled)
                if (g.condition() != null && g.condition().functions().isEmpty()
                        && domain.keySet().containsAll(expressions.referencedFields(g.group().condition()))
                        && expressions.evaluate(g.condition(), current, null, "发布校验 " + g.code()).matched())
                    hits.merge(g.code(), 1L, Long::sum);
            return 1;
        }
        long total = 0;
        for (Object option : domain.get(names.get(depth))) {
            current.put(names.get(depth), option);
            total += probeHits(names, domain, depth + 1, current, enabled, hits);
        }
        current.remove(names.get(depth));
        return total;
    }

    /** 适用合作方相关检查：编码有效性、同条件下被 ALL / 更大范围盖住的评分组、ALL 先于 SELECTED 的提示、没有任何适用评分组的合作方。 */
    static List<String> checkProviderScopes(List<PreparedGroup> enabled, java.util.Set<String> knownProviders, List<String> errors, List<String> warnings) {
        // 不存在的合作方编码
        for (PreparedGroup g : enabled) {
            ScoreRule.Group group = g.group();
            if (group.appliesToAll() || knownProviders == null) continue;
            List<String> unknown = group.providerCodes().stream().filter(code -> !knownProviders.contains(code)).toList();
            if (!unknown.isEmpty())
                errors.add("评分组 " + g.code() + "：适用合作方里有不存在的合作方编码 " + String.join("、", unknown) + "，请重新选择");
        }
        // 条件相同、优先级在后的评分组：适用范围被前面的组完全盖住 → 永远不会命中（错误）；部分盖住 → 提示
        for (int j = 0; j < enabled.size(); j++) {
            ScoreRule.Group later = enabled.get(j).group();
            for (int i = 0; i < j; i++) {
                ScoreRule.Group earlier = enabled.get(i).group();
                if (!enabled.get(i).condition().expression().equals(enabled.get(j).condition().expression())) continue;
                boolean sameScope = earlier.appliesToAll() ? later.appliesToAll() : !later.appliesToAll() && new TreeSet<>(earlier.providerCodes()).equals(new TreeSet<>(later.providerCodes()));
                if (sameScope) {
                    errors.add("评分组 " + later.groupCode() + " 与 " + earlier.groupCode() + " 的条件完全相同且适用合作方相同，" + later.groupCode() + " 永远不会命中（FIRST_MATCH 只取优先级最高的一组）");
                    continue;
                }
                if (earlier.appliesToAll() || !later.appliesToAll() && earlier.providerCodes().containsAll(later.providerCodes()))
                    errors.add("评分组 " + later.groupCode() + " 与优先级更高的 " + earlier.groupCode() + " 条件完全相同，且适用合作方被它完全覆盖，" + later.groupCode() + " 永远不会命中（FIRST_MATCH 只取优先级最高的一组）");
                else if (!later.appliesToAll())
                    warnings.add("评分组 " + later.groupCode() + " 与优先级更高的 " + earlier.groupCode() + " 条件完全相同，部分合作方（" + earlier.providerCodes().stream().filter(later.providerCodes()::contains).collect(java.util.stream.Collectors.joining("、")) + "）总是先被 " + earlier.groupCode() + " 命中，" + later.groupCode() + " 对这些合作方不会生效");
            }
        }
        if (knownProviders == null) return List.of();
        // ALL 先于 SELECTED：ALL 命中后 SELECTED 不再判断
        List<String> allBefore = new ArrayList<>(), selected = new ArrayList<>();
        boolean allSeen = false;
        for (PreparedGroup g : enabled) {
            if (g.group().appliesToAll()) { allSeen = true; allBefore.add(g.code()); }
            else if (allSeen) selected.add(g.code());
        }
        if (!selected.isEmpty())
            warnings.add("适用全部合作方的评分组（" + String.join("、", allBefore) + "）优先级高于指定合作方的评分组（" + String.join("、", selected)
                    + "）：FIRST_MATCH 下前者命中后后者不再判断，请用模拟试算确认指定合作方的评分组能命中");
        // 没有任何适用评分组的合作方：只提示，不自动创建评分组、不补默认分数
        Set<String> covered = new TreeSet<>();
        boolean anyAll = enabled.stream().anyMatch(g -> g.group().appliesToAll());
        if (!anyAll) enabled.forEach(g -> covered.addAll(g.group().providerCodes()));
        List<String> uncovered = knownProviders.stream().filter(code -> !anyAll && !covered.contains(code)).sorted().toList();
        if (!uncovered.isEmpty())
            warnings.add("合作方 " + String.join("、", uncovered) + " 没有任何适用的评分组：这些合作方的候选在 C5 得不到分数（NOT_MATCHED）。"
                    + "如需覆盖，请为它们配置评分组或把相应评分组改为全部合作方；系统不会自动创建评分组或补充默认分数");
        return uncovered;
    }

    /**
     * 深度优先穷举 names 里各字段的探测取值；每个组合判断第一个命中的可验证评分组，没有任何命中则记入 uncovered。
     * provider 为 null 时不区分合作方；否则只看适用该合作方的评分组，缺口记录里带上 providerCode。
     */
    private long enumerate(List<String> names, Map<String, List<Object>> domain, int depth, Map<String, Object> current, Prepared prepared,
                           Map<String, Boolean> verifiable, String provider, Map<String, Long> hits, List<Object> uncovered) {
        if (depth == names.size()) {
            for (PreparedGroup g : prepared.enabled()) {
                if (!verifiable.get(g.code()) || provider != null && !g.group().appliesTo(provider)) continue;
                if (expressions.evaluate(g.condition(), current, null, "发布校验 " + g.code()).matched()) {
                    hits.merge(g.code(), 1L, Long::sum);
                    return 1;
                }
            }
            Map<String, Object> gap = new LinkedHashMap<>(current);
            if (provider != null) gap.put("providerCode", provider);
            uncovered.add(gap);
            return 1;
        }
        long total = 0;
        for (Object option : domain.get(names.get(depth))) {
            current.put(names.get(depth), option);
            total += enumerate(names, domain, depth + 1, current, prepared, verifiable, provider, hits, uncovered);
        }
        current.remove(names.get(depth));
        return total;
    }
}
