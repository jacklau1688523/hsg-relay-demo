package com.hsg.relay.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.domain.*;
import com.hsg.relay.function.FunctionExecutionService;
import com.hsg.relay.function.FunctionExecutionService.Call;
import com.hsg.relay.function.RequiredFunctionProvider;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.repo.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Service
public class C1Service implements RequiredFunctionProvider {
    private static final Logger log = LoggerFactory.getLogger(C1Service.class);
    /**
     * 系统必检清单（代码级，只读）：C1 执行器在代码里直接调用这些检查对应的 Java Handler，
     * 不读取函数库元数据（停用、删除、改绑定都不影响），也不看条件树里有没有对应节点；页面只读展示。
     * 键为函数编码，值为强制落实的说明。FunctionMetadataService 据此把函数标为 REQUIRED。
     */
    public static final Map<String, String> REQUIRED_FUNCTIONS = declaredRequiredFunctions();

    // 系统必检的入参：只使用受控路径
    private static final Map<String, Object> APPROVAL_ARGUMENTS = Map.of("providerCode", "$candidate.providerCode", "clientId", "$transaction.clientId", "flowCategory", "$candidate.flowCategory");
    private static final Map<String, Object> MTD_ARGUMENTS = Map.of("providerCode", "$candidate.providerCode", "flowCategory", "$candidate.flowCategory");
    private static final Map<String, Object> EXCLUSION_ARGUMENTS = Map.of("providerCode", "$candidate.providerCode", "clientId", "$transaction.clientId");
    /** 流转类别的取值范围（与准入规则、个案审批、MTD 的流转类别维度一致）。 */
    public static final Set<String> FLOW_CATEGORIES = Set.of("STANDARD", "PSP", "WEB3");

    private final ProviderRepository providers;
    private final AppetiteRepository appetites;
    private final ClientProfileRepository clients;
    private final CaseApprovalChecker approvalChecker;
    private final ProviderMtdReader mtdReader;
    private final FunctionExecutionService functions;
    private final ExpressionService expressions;
    private final C1ConditionService globalConditions;
    private final CheckSwitchService checkSwitches;
    private final ClientExclusionChecker exclusionChecker;
    private final ObjectMapper json;

    // 审批和 MTD 的查询在各自的 Handler 里（CaseApprovalChecker / ProviderMtdReader），执行器的系统必检与条件节点共用它们的调用结果
    public C1Service(ProviderRepository p, AppetiteRepository a, ClientProfileRepository c, ExpressionService expressions,
                     ObjectMapper json,
                     CaseApprovalChecker approvalChecker, ProviderMtdReader mtdReader, FunctionExecutionService functions,
                     C1ConditionService globalConditions, CheckSwitchService checkSwitches, ClientExclusionChecker exclusionChecker) {
        providers = p;
        appetites = a;
        clients = c;
        this.approvalChecker = approvalChecker;
        this.mtdReader = mtdReader;
        this.functions = functions;
        this.expressions = expressions;
        this.globalConditions = globalConditions;
        this.checkSwitches = checkSwitches;
        this.exclusionChecker = exclusionChecker;
        this.json = json;
    }

    @Override
    public String ruleCode() {
        return "C1";
    }

    @Override
    public Map<String, String> requiredFunctions() {
        return REQUIRED_FUNCTIONS;
    }

    private static Map<String, String> declaredRequiredFunctions() {
        Map<String, String> required = new LinkedHashMap<>();
        required.put("findBestAppetiteRule", "每个流转类别按四级匹配准入规则，无有效匹配默认拒绝（APPETITE_NOT_SET）");
        required.put("hasValidCaseApproval", "命中 CASE_BY_CASE 规则时须有有效个案审批（APPETITE_APPROVAL_MISSING）");
        required.put("getProviderMtd", "命中设有月度上限的 ACCEPT 规则时校验 MTD + 本笔金额（APPETITE_CAP_REACHED）");
        return Collections.unmodifiableMap(required);
    }

    /**
     * variables：附加条件字段的模拟取值（字段编码 → 值）。除下列固定交易要素外，字段库里启用的 C1 字段都从这里取值。
     * <p>flowCategory：本次请求上送的流转类别（STANDARD / PSP / WEB3）。上送时 C1 只按这一类判断——全局准入条件里的 flowCategory 字段、
     * 受控路径 transaction.flowCategory / candidate.flowCategory、合作方准入规则 / 个案审批 / MTD 的匹配都用它，不再读客户档案里的流转类别；
     * 没有上送（C1 页面等）时沿用客户档案里的流转类别，逐类判断。
     */
    public record Simulation(String clientId, String providerCode, String paymentCurrency,
                             String beneficiaryBankCountry, BigDecimal amountUsd, Map<String, Object> variables, String flowCategory) {
        public Simulation(String clientId, String providerCode, String paymentCurrency, String beneficiaryBankCountry, BigDecimal amountUsd) {
            this(clientId, providerCode, paymentCurrency, beneficiaryBankCountry, amountUsd, null, null);
        }

        public Simulation(String clientId, String providerCode, String paymentCurrency, String beneficiaryBankCountry, BigDecimal amountUsd, Map<String, Object> variables) {
            this(clientId, providerCode, paymentCurrency, beneficiaryBankCountry, amountUsd, variables, null);
        }
    }

    public record Trace(String step, String status, String detail) {
    }

    // functionCalls：本次判定里的全部业务函数调用（系统必检 + 条件节点 + 函数绑定字段），含入参、返回值、来源、耗时、复用标记
    public record Result(boolean passed, String reasonCode, Long matchedRuleId, String matchedRuleAction,
                         List<Trace> steps, List<Call> functionCalls) {
        public Result(boolean passed, String reasonCode, Long matchedRuleId, String matchedRuleAction, List<Trace> steps) {
            this(passed, reasonCode, matchedRuleId, matchedRuleAction, steps, List.of());
        }
    }

    private Result fail(String code, Long ruleId, String action, List<Trace> steps, RuleExecutionContext context, String detail) {
        steps.add(new Trace("失败原因", "FAIL", detail));
        return complete(false, code, ruleId, action, steps, context);
    }

    private Result complete(boolean passed, String code, Long ruleId, String action, List<Trace> steps, RuleExecutionContext context) {
        Result result = new Result(passed, code, ruleId, action, List.copyOf(steps), context.calls());
        if (log.isDebugEnabled()) {
            StringBuilder detail = new StringBuilder("C1 模拟计算｜客户 ").append(context.value("transaction.clientId"))
                    .append("｜候选合作方 ").append(context.value("candidate.providerCode"))
                    .append("｜交易 ").append(context.value("transaction.paymentCurrency"))
                    .append('/').append(context.value("transaction.beneficiaryBankCountry"))
                    .append("｜金额 USD ").append(context.value("transaction.amountUsd"))
                    // 请求上送了流转类别时在汇总行标明（没有上送时逐类判断，各类别见下面各步骤）
                    .append(context.value("transaction.flowCategory") == null ? "" : "｜流转类别 " + context.value("transaction.flowCategory") + "（请求）")
                    .append("｜决策时间 ").append(context.value("context.decisionTime"));
            for (Trace step : result.steps())
                detail.append("\n  [").append(step.status()).append("] ").append(step.step()).append("：").append(step.detail());
            for (Call call : result.functionCalls())
                detail.append("\n  [函数] ").append(call.functionCode()).append("｜入参 ").append(call.arguments())
                        .append("｜返回 ").append(call.value()).append("｜来源 ").append(call.dataSource())
                        .append(call.cached() ? "｜本次复用" : "｜耗时 " + call.durationMs() + "ms");
            detail.append("\n  [结果] ").append(passed ? "PASS" : "FAIL").append("｜原因码 ").append(code)
                    .append("｜准入规则 ").append(ruleId == null ? "—" : "#" + ruleId)
                    .append("｜动作 ").append(action == null ? "—" : action);
            log.debug("{}", detail);
        }
        return result;
    }

    public Result evaluate(Simulation req) {
        return evaluate(req, LocalDateTime.now(ZoneId.of("Asia/Hong_Kong")));
    }

    public Result evaluate(Simulation req, LocalDateTime now) {
        List<Trace> steps = new ArrayList<>();
        if (req == null || req.amountUsd() == null || req.amountUsd().signum() < 0 || req.clientId() == null || req.providerCode() == null || req.paymentCurrency() == null || req.beneficiaryBankCountry() == null)
            throw new IllegalArgumentException("模拟请求字段缺失或金额无效");
        String requestedFlow = requestedFlowCategory(req.flowCategory());
        Provider provider = providers.findById(req.providerCode()).orElse(null);
        if (provider == null) throw new IllegalArgumentException("合作方不存在");
        // C1 自身的判断与合作方 LIVE 过滤分开：这里只做 C1。
        // 请求级上下文：本次判定内相同函数 + 相同参数只查询一次；候选合作方、交易要素、决策时间都来自本次请求
        RuleExecutionContext context = RuleExecutionContext.c1(req.providerCode(), req.clientId(), req.paymentCurrency(), req.beneficiaryBankCountry(), req.amountUsd(), now);
        // 请求上送的流转类别是交易要素：登记为 transaction.flowCategory（没有上送时本次没有取值）
        if (requestedFlow != null) context.set("transaction.flowCategory", requestedFlow);
        if (!checkSwitches.enabled("C1")) {
            steps.add(new Trace("C1 业务准入", "SKIP", "C1 校验开关已关闭，跳过全部业务准入判断"));
            return complete(true, "SKIPPED", null, null, steps, context);
        }
        ClientProfile client = clients.findById(req.clientId()).orElse(null);
        if (client == null)
            return fail("CLIENT_NOT_FOUND", null, null, steps, context, "客户档案不存在");
        // 客户分类状态不再由执行器硬编码拦截；它作为 clientClassificationStatus 字段注入
        // C1 页面保存的全局准入条件树，由表达式结果决定是否保留候选合作方。
        // 流转类别：请求上送了（C1–C10 Check 页的「流转类别」）就只判断这一类；没有上送时沿用客户档案里的全部流转类别，逐类判断
        List<String> profileFlows = profileFlowCategories(client);
        List<String> flows = requestedFlow == null ? profileFlows : List.of(requestedFlow);
        steps.add(new Trace("1. 客户档案", "PASS", "已读取客户档案；分类状态由准入条件配置决定：" + client.classificationStatus
                + (requestedFlow == null ? "；流转类别读取客户档案：" + String.join("、", profileFlows)
                : "；流转类别取自本次请求：" + requestedFlow + "（客户档案：" + String.join("、", profileFlows) + "）")));

        // 2. 页面配置的是 C1 全局准入条件，不隶属于某一条合作方准入规则。
        // 按流转类别逐类求值（请求上送时只有这一类）；任一类别不满足即过滤该合作方。
        // 客户排除默认不由执行器强制检查：需要时在这棵条件树里加 clientExcluded 函数节点（或函数绑定字段 clientProviderExcluded），
        // 由表达式决定是否过滤；或勾选 C1 配置里的「校验客户排除记录」，由执行器在全局准入条件之后直接检查（见步骤 3）。
        // 条件树里多处用到排除记录（函数节点、函数绑定字段、集合字段）与执行器检查共用请求级缓存，不会重复查询。
        for (String flow : flows) {
            context.set("candidate.flowCategory", flow);
            Map<String, Object> variables = new HashMap<>();
            if (req.variables() != null) variables.putAll(req.variables());
            variables.put("clientClassificationStatus", client.classificationStatus);
            variables.put("candidateProviderCode", req.providerCode());
            variables.put("flowCategory", flow);
            variables.put("paymentCurrency", req.paymentCurrency());
            variables.put("beneficiaryBankCountry", req.beneficiaryBankCountry());
            variables.put("amountUsd", req.amountUsd());
            variables.put("appetiteCurrencyEnabled", appetites.findAll().stream().anyMatch(a -> a.enabled
                    && req.providerCode().equals(a.providerCode) && flow.equals(a.flowCategory)
                    && active(a.effectiveFrom, a.effectiveTo, now) && scopeMatch(a.currency, req.paymentCurrency())));
            variables.put("appetiteCountryEnabled", appetites.findAll().stream().anyMatch(a -> a.enabled
                    && req.providerCode().equals(a.providerCode) && flow.equals(a.flowCategory)
                    && active(a.effectiveFrom, a.effectiveTo, now) && scopeMatch(a.bankCountry, req.beneficiaryBankCountry())));
           C1ConditionService.Outcome trigger = globalConditions.evaluate(variables, context);
            if (trigger.configured()) {
                // 多个根条件组且未配置合并方式：每个根条件组各自一条 PASS / FAIL，再给出 C1 准入条件的汇总
                for (C1ConditionService.RootResult root : trigger.roots())
                    steps.add(new Trace("2. C1 准入条件 " + flow + " · 根条件组 " + (root.index() + 1)
                                    + (root.alias() == null || root.alias().isBlank() ? "" : "（" + root.alias() + "）"),
                            root.matched() ? "PASS" : "FAIL", root.note() + "；表达式 " + root.expression()));
                steps.add(new Trace("2. C1 准入条件 " + flow, trigger.matched() ? "PASS" : "FAIL",
                        trigger.note() + "；表达式 " + trigger.expression()));
                if (!trigger.matched())
                    return fail("C1_CONDITION_NOT_MATCHED", null, null, steps, context,
                            flow + " 不满足 C1 全局准入条件，候选合作方被过滤");
            }
        }
        // 3. 客户排除记录：合作方详情「客户排除管理」里当前有效的「客户 + 合作方」记录（已到生效时间、未到失效时间、未解除）
        if (globalConditions.exclusionCheckEnabled()) {
            Call excluded = functions.execute(exclusionChecker, "clientExcluded", EXCLUSION_ARGUMENTS, context);
            if (Boolean.TRUE.equals(excluded.value()))
                return fail("CLIENT_EXCLUDED", null, null, steps, context,
                        "客户在该合作方的有效排除记录中" + (excluded.recordId() == null ? "" : "（排除记录 #" + excluded.recordId() + "）") + "，候选合作方被过滤");
            steps.add(new Trace("3. 客户排除记录", "PASS", "客户不在该合作方当前有效的排除记录中"));
        } else steps.add(new Trace("3. 客户排除记录", "SKIP", "C1 配置未开启客户排除记录校验；如需过滤请在全局准入条件里使用 clientExcluded，或开启该选项"));
        if (!globalConditions.appetiteCheckEnabled()) {
            steps.add(new Trace("4. 合作方准入规则", "SKIP", "C1 配置已关闭合作方准入规则校验；跳过规则匹配、个案审批和 MTD 校验"));
            steps.add(new Trace("6. C1 汇总", "PASS", "全局准入条件通过；合作方准入规则校验已关闭"));
            return complete(true, "PASS", null, null, steps, context);
        }
        Long lastId = null;
        String lastAction = null;
        for (String flow : flows) {
            context.set("candidate.flowCategory", flow);
            List<String> skipped = new ArrayList<>();
            Optional<Appetite> match = appetites.findAll().stream().filter(a -> a.enabled && req.providerCode().equals(a.providerCode) && flow.equals(a.flowCategory) && active(a.effectiveFrom, a.effectiveTo, now) && scopeMatch(a.currency, req.paymentCurrency()) && scopeMatch(a.bankCountry, req.beneficiaryBankCountry()) && conditionMatches(a, req, client, flow, skipped, context)).max(Comparator.comparingInt(a -> specificity(a, req)));
            skipped.forEach(detail -> steps.add(new Trace("4. 规则匹配 " + flow, "SKIP", detail)));
            if (match.isEmpty()) return fail("APPETITE_NOT_SET", null, null, steps, context, flow + " 无有效准入配置（默认拒绝）");
            Appetite a = match.get();
            lastId = a.id;
            lastAction = a.action;
            steps.add(new Trace("4. 规则匹配 " + flow, "PASS", "命中 #" + a.id + "，" + a.currency + "/" + a.bankCountry + "，动作 " + a.action + "，版本 " + a.versionNo));
            if ("EXCLUDE".equals(a.action))
                return fail("APPETITE_EXCLUDED", a.id, a.action, steps, context, flow + " 被合作方禁止");
            if ("CASE_BY_CASE".equals(a.action)) {
                // 系统必检：命中 CASE_BY_CASE 即检查有效审批，与条件树里有没有 hasValidCaseApproval 节点无关
                Call approval = functions.execute(approvalChecker, "hasValidCaseApproval", APPROVAL_ARGUMENTS, context);
                if (!Boolean.TRUE.equals(approval.value()))
                    return fail("APPETITE_APPROVAL_MISSING", a.id, a.action, steps, context, "没有有效的合作方-客户-流转类别审批");
                steps.add(new Trace("5. 个案审批 " + flow, "PASS", "找到有效审批" + (approval.recordId() == null ? "" : " #" + approval.recordId())));
            } else if ("ACCEPT".equals(a.action)) {
                if (a.monthlyCapUsd != null) {
                    // 系统必检：设有月度上限即校验 MTD + 本笔金额
                    BigDecimal mtd = (BigDecimal) functions.execute(mtdReader, "getProviderMtd", MTD_ARGUMENTS, context).value();
                    BigDecimal total = mtd.add(req.amountUsd());
                    if (total.compareTo(a.monthlyCapUsd) > 0)
                        return fail("APPETITE_CAP_REACHED", a.id, a.action, steps, context, "MTD " + mtd + " + 本笔 " + req.amountUsd() + " > 月上限 " + a.monthlyCapUsd);
                    steps.add(new Trace("5. MTD " + flow, "PASS", "MTD " + mtd + " + " + req.amountUsd() + " <= " + a.monthlyCapUsd));
                } else steps.add(new Trace("5. MTD " + flow, "PASS", "ACCEPT 未设置月度上限"));
            } else throw new IllegalStateException("未知准入动作 " + a.action);
        }
        steps.add(new Trace("6. C1 汇总", "PASS", (requestedFlow == null ? "全部流转类别通过" : "流转类别 " + requestedFlow + " 通过") + "；模拟不占用 MTD"));
        return complete(true, "PASS", lastId, lastAction, steps, context);
    }

    /**
     * 请求上送的流转类别：去掉首尾空白；没有上送（空白）时为 null，由调用方沿用客户档案里的流转类别。
     * 上送了但不属于 STANDARD / PSP / WEB3 的直接报错，不猜测、不回落到客户档案。路由与 C8 评分共用同一口径。
     */
    public static String requestedFlowCategory(String flowCategory) {
        String value = flowCategory == null || flowCategory.isBlank() ? null : flowCategory.trim();
        if (value != null && !FLOW_CATEGORIES.contains(value))
            throw new IllegalArgumentException("流转类别无效：" + flowCategory + "（须为 STANDARD / PSP / WEB3）");
        return value;
    }

    /** 客户档案里的流转类别（逗号分隔、去重）；档案没有维护时按 STANDARD。 */
    private static List<String> profileFlowCategories(ClientProfile client) {
        List<String> flows = client.flowCategories == null ? List.of() : Arrays.stream(client.flowCategories.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        return flows.isEmpty() ? List.of("STANDARD") : flows;
    }

    private boolean active(LocalDateTime start, LocalDateTime end, LocalDateTime now) {
        return start != null && !now.isBefore(start) && (end == null || now.isBefore(end));
    }

    private boolean scopeMatch(String configured, String actual) {
        return "ALL".equals(configured) || configured.equalsIgnoreCase(actual);
    }

    private int specificity(Appetite a, Simulation r) {
        return (a.currency.equalsIgnoreCase(r.paymentCurrency()) ? 2 : 0) + (a.bankCountry.equalsIgnoreCase(r.beneficiaryBankCountry()) ? 1 : 0);
    }

    /**
     * 兼容合作方准入规则历史上保存的附加参与条件；C1 页面新配置使用全局过滤条件。
     * clientProviderExcluded 与其它字段一样按元数据里配置的取值来源取值（函数绑定 / 请求输入），执行器不再单独计算并注入。
     */
    private boolean conditionMatches(Appetite rule, Simulation req, ClientProfile client, String flow, List<String> skipped, RuleExecutionContext context) {
        if (rule.conditionJson == null || rule.conditionJson.isBlank()) return true;
        try {
            var tree = json.readValue(rule.conditionJson, ExpressionService.Node.class);
            ExpressionService.Compiled compiled;
            try { compiled = expressions.compileDetailed(tree, "C1"); }
            catch (IllegalArgumentException ex) {
                skipped.add("规则 #" + rule.id + " 的附加条件已失效（" + ex.getMessage() + "），按不命中处理，请在 C1 业务准入页核对后重新保存");
                return false;
            }
            Map<String, Object> variables = new HashMap<>();
            if (req.variables() != null) variables.putAll(req.variables());
            variables.put("clientClassificationStatus", client.classificationStatus);
            variables.put("candidateProviderCode", req.providerCode());
            variables.put("flowCategory", flow);
            variables.put("paymentCurrency", req.paymentCurrency());
            variables.put("beneficiaryBankCountry", req.beneficiaryBankCountry());
            variables.put("amountUsd", req.amountUsd());
            List<String> missing = expressions.referencedFields(tree).stream()
                    .filter(expressions::requiresInput)
                    .filter(field -> variables.get(field) == null || variables.get(field).toString().isBlank()).toList();
            if (!missing.isEmpty()) {
                skipped.add("规则 #" + rule.id + " 的附加条件引用了字段 " + String.join("、", missing) + "，本次没有提供取值，按不命中处理");
                return false;
            }
            return expressions.evaluate(compiled, variables, context).matched();
        } catch (Exception ex) {
            throw new IllegalStateException("C1 规则 #" + rule.id + " 条件执行失败: " + ex.getMessage(), ex);
        }
    }

}
