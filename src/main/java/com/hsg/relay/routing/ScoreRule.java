package com.hsg.relay.routing;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.hsg.relay.service.ExpressionService;

import java.util.List;

/**
 * 评分规则配置（ruleType = SCORE）。持久化 JSON 就是这个结构，字段名与接口一致。
 * <p>评分组的条件 condition 直接复用条件树的 {@link ExpressionService.Node}（FIELD / FUNCTION / GROUP + AND/OR），不另建一套 AST。
 * group.operator 沿用字段库里已有的运算符编码（EQ / NE / GT / GTE / LT / LTE），不另造 GE / LE。
 */
public record ScoreRule(String ruleCode, String ruleType, String matchMode, ScoreRange scoreRange,
                        List<Group> groups, Boolean enabled) {
    @JsonCreator
    public ScoreRule {
        if (ruleCode == null) ruleCode = "C5";
        if (ruleType == null) ruleType = "SCORE";
        if (matchMode == null) matchMode = "FIRST_MATCH";
        if (scoreRange == null) scoreRange = new ScoreRange(0, 100);
        if (enabled == null) enabled = Boolean.TRUE;
        groups = groups == null ? List.of() : groups;
    }

    /** 分数合法范围（含两端）；C5 固定 0–100。 */
    public record ScoreRange(Integer min, Integer max) {
    }

    public static final String SCOPE_ALL = "ALL", SCOPE_SELECTED = "SELECTED";

    /**
     * 一个根评分组：按 priority 升序逐个判断 condition，首个命中的组给出 score。
     * version 是该组所在发布版本的版本号（发布时写入；草稿里为空）。
     * <p>providerScope / providerCodes 是评分组的适用合作方：ALL 适用全部合作方；SELECTED 只适用 providerCodes 里的合作方，
     * 当前候选的合作方不在其中时该评分组被跳过（NOT_APPLICABLE，不是未命中），继续看下一个评分组。
     * 旧配置没有这两个字段：读取时按 ALL 处理，行为与改造前一致。
     */
    public record Group(String groupCode, String name, Integer priority, ExpressionService.Node condition,
                        Result result, Boolean enabled, Integer version, String providerScope, List<String> providerCodes) {
        @JsonCreator
        public Group {
            if (enabled == null) enabled = Boolean.TRUE;
            providerScope = providerScope == null || providerScope.isBlank() ? SCOPE_ALL : providerScope.trim();
            providerCodes = providerCodes == null ? List.of() : providerCodes;
        }

        /** 兼容改造前的写法：没有适用合作方信息，即适用全部合作方。 */
        public Group(String groupCode, String name, Integer priority, ExpressionService.Node condition,
                     Result result, Boolean enabled, Integer version) {
            this(groupCode, name, priority, condition, result, enabled, version, SCOPE_ALL, List.of());
        }

        /** 适用全部合作方的评分组。 */
        public boolean appliesToAll() {
            return SCOPE_ALL.equals(providerScope);
        }

        /** 候选的合作方是否在该评分组的适用范围内（只看范围，不看条件）。 */
        public boolean appliesTo(String candidateProviderCode) {
            return appliesToAll() || (candidateProviderCode != null && providerCodes.contains(candidateProviderCode));
        }

        /** 展示用：全部合作方，或编码清单。 */
        public String providerText() {
            return appliesToAll() ? "全部合作方" : String.join("、", providerCodes);
        }
    }

    /** 命中后的返回。目前只有 SCORE（给出分数）。 */
    public record Result(String type, Integer score) {
    }
}
