package com.hsg.relay.service;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.routing.ScoreResult;
import com.hsg.relay.function.field.ElementSchema;
import com.hsg.relay.function.field.FieldValueResolver;
import com.hsg.relay.function.field.RuleList;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 元数据字段 matchedPreferenceRules 的解析器：当前候选合作方在本笔交易下命中的全部 C8 偏好评分组
 * （对象集合，元素结构 PREFERENCE_RULE）。命中判断与 C8 评分一致：取决策时间生效的已发布 C8 评分规则（SUM_MATCH），
 * 适用当前合作方且条件命中的评分组各一行，points 为该组的奖励分（未封顶的合计用 collectionSumWhere 取，再接 numberMin 封顶 100）。
 * 交易要素（币种、受益行国家、地区、美元等价金额、交易类型、客户分层、流转类别）取自规则上下文，缺少时报错，不返回空集合。
 */
@Component
public class MatchedPreferenceRulesResolver implements FieldValueResolver {
    public static final String RESOLVER_CODE = "matchedPreferenceRulesResolver";
    public static final String FIELD_CODE = "matchedPreferenceRules";

    /** 命中评分组的元素结构：rowId 评分组序号、provider 合作方、条件（按字段拆开的等值 / 区间，* 表示不限）、points 奖励分。 */
    public static final ElementSchema SCHEMA = new ElementSchema("PREFERENCE_RULE", "偏好规则", List.of(
            new ElementSchema.Attribute("rowId", "评分组序号", ElementSchema.INTEGER),
            new ElementSchema.Attribute("provider", "合作方", ElementSchema.STRING),
            new ElementSchema.Attribute("currency", "币种", ElementSchema.STRING),
            new ElementSchema.Attribute("country", "受益行国家", ElementSchema.STRING),
            new ElementSchema.Attribute("region", "受益人地区", ElementSchema.STRING),
            new ElementSchema.Attribute("paymentType", "交易类型", ElementSchema.STRING),
            new ElementSchema.Attribute("segment", "客户分层", ElementSchema.STRING),
            new ElementSchema.Attribute("minUsd", "金额下限 USD", ElementSchema.DECIMAL, true),
            new ElementSchema.Attribute("maxUsd", "金额上限 USD", ElementSchema.DECIMAL, true),
            new ElementSchema.Attribute("points", "加分", ElementSchema.INTEGER)), "rowId");

    private final com.hsg.relay.routing.C8ScoreService scoring;
    private final com.hsg.relay.service.ScoreRuleService rules;

    // 字段解析器 → 评分执行器 → 评分规则管理 → 条件编译 → 字段解析服务：这里延迟取，避免循环依赖（与改造前对 RoutingService 的处理一致）
    public MatchedPreferenceRulesResolver(@Lazy com.hsg.relay.routing.C8ScoreService scoring, @Lazy com.hsg.relay.service.ScoreRuleService rules) {
        this.scoring = scoring;
        this.rules = rules;
    }

    @Override
    public String resolverCode() {
        return RESOLVER_CODE;
    }

    @Override
    public RuleList resolve(String fieldCode, RuleExecutionContext context) {
        if (!FIELD_CODE.equals(fieldCode))
            throw new IllegalArgumentException("字段解析器 " + RESOLVER_CODE + " 不支持字段 " + fieldCode);
        if (!"C8".equals(context.ruleCode()))
            throw new IllegalStateException("字段 " + FIELD_CODE + " 只能用于 C8，当前规则为 " + context.ruleCode());
        String provider = required(context, "candidate.providerCode");
        Object time = context.value("context.decisionTime");
        LocalDateTime decisionTime = time instanceof LocalDateTime t ? t : time == null ? null : LocalDateTime.parse(time.toString());
        if (decisionTime == null) throw new IllegalStateException("字段 " + FIELD_CODE + " 需要决策时间 context.decisionTime，本次没有取值");
        var rule = rules.effectiveAt("C8", decisionTime);
        if (rule == null) throw new IllegalStateException("字段 " + FIELD_CODE + "：决策时间 " + decisionTime + " 没有生效的已发布 C8 评分规则");
        ScoreResult result = scoring.evaluate(provider, required(context, "transaction.paymentCurrency"), text(context, "transaction.beneficiaryBankCountry"),
                text(context, "transaction.beneficiaryRegion"), amount(context), required(context, "transaction.paymentType"),
                required(context, "transaction.clientSegment"), text(context, "transaction.flowCategory"), decisionTime, rule);
        if (!result.scored()) throw new IllegalStateException("字段 " + FIELD_CODE + "：" + result.message());
        List<Map<String, Object>> rows = new ArrayList<>();
        java.util.Set<String> hitCodes = result.groups().stream().filter(g -> Boolean.TRUE.equals(g.matched())).map(ScoreResult.GroupOutcome::groupCode)
                .collect(java.util.stream.Collectors.toSet());
        int row = 0;
        for (com.hsg.relay.routing.ScoreRule.Group g : rule.rule().groups()) {      // 已发布版本的评分组快照：条件 AST 原样
            if (!hitCodes.contains(g.groupCode())) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("rowId", (long) ++row);
            r.put("provider", provider);
            r.put("currency", eq(g.condition(), com.hsg.relay.routing.C8ScoreService.FIELD_CURRENCY));
            r.put("country", eq(g.condition(), com.hsg.relay.routing.C8ScoreService.FIELD_COUNTRY));
            r.put("region", eq(g.condition(), com.hsg.relay.routing.C8ScoreService.FIELD_REGION));
            r.put("paymentType", eq(g.condition(), com.hsg.relay.routing.C8ScoreService.FIELD_TYPE));
            r.put("segment", eq(g.condition(), com.hsg.relay.routing.C8ScoreService.FIELD_SEGMENT));
            r.put("minUsd", bound(g.condition(), "GTE"));
            r.put("maxUsd", bound(g.condition(), "LTE"));
            r.put("points", (long) g.result().score());
            rows.add(r);
        }
        return RuleList.records("C8_SCORE_RULE", SCHEMA, rows);
    }

    /** 评分组条件树里某字段的等值取值（EQ）；没有该字段条件时为 *（不限）。 */
    private static String eq(com.hsg.relay.service.ExpressionService.Node node, String field) {
        List<Object> values = leaves(node, field, "EQ");
        return values.isEmpty() ? "*" : String.valueOf(values.get(0));
    }

    private static BigDecimal bound(com.hsg.relay.service.ExpressionService.Node node, String operator) {
        List<Object> values = leaves(node, com.hsg.relay.routing.C8ScoreService.FIELD_AMOUNT_USD, operator);
        return values.isEmpty() ? null : new BigDecimal(String.valueOf(values.get(0)));
    }

    /** 条件树里某字段、某运算符的取值（深度优先，不看 AND / OR 组合方式）。 */
    private static List<Object> leaves(com.hsg.relay.service.ExpressionService.Node node, String field, String operator) {
        List<Object> out = new ArrayList<>();
        if (node == null) return out;
        if (node.children() != null) node.children().forEach(child -> out.addAll(leaves(child, field, operator)));
        if (field.equals(node.field()) && operator.equals(node.operator()) && node.value() != null) out.add(node.value());
        return out;
    }

    private static String text(RuleExecutionContext context, String path) {
        Object value = context.value(path);
        return value == null ? "" : value.toString().trim();
    }

    private static String required(RuleExecutionContext context, String path) {
        String value = text(context, path);
        if (value.isEmpty())
            throw new IllegalStateException("字段 " + FIELD_CODE + " 需要交易要素 " + path + "，本次没有取值，无法判断偏好规则");
        return value;
    }

    private static BigDecimal amount(RuleExecutionContext context) {
        Object value = context.value("transaction.amountUsd");
        if (value instanceof BigDecimal decimal) return decimal;
        throw new IllegalStateException("字段 " + FIELD_CODE + " 需要本笔美元等价金额 transaction.amountUsd，本次没有取值");
    }
}
