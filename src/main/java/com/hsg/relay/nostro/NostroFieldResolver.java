package com.hsg.relay.nostro;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueResolver;
import org.springframework.stereotype.Component;

@Component
public class NostroFieldResolver implements FieldValueResolver {
    public static final String CODE="nostroPositionResolver";
    public String resolverCode() { return CODE; }
    public Object resolve(String fieldCode,RuleExecutionContext context) {
        if ("providerLiquidityEnabled".equals(fieldCode)) {
            Object enabled=context.data("nostro.fundingEnabled");
            if (!(enabled instanceof Boolean)) throw new IllegalStateException("C4 CONTEXT 缺少合作方资金开关");
            return enabled;
        }
        Object supplied=context.data("nostro.position");
        if (!(supplied instanceof NostroPositionService.Position p)) throw new IllegalStateException("C4 CONTEXT 缺少已冻结的 Nostro 头寸快照");
        if (!p.providerCode().equals(context.value("candidate.providerCode"))) throw new IllegalStateException("C4 头寸快照与候选合作方不一致");
        return switch (fieldCode) {
            case "candidateNostroCurrency" -> p.currency();
            case "candidateNostroAccountId" -> p.accountId();
            case "nostroAccountBalance" -> p.accountBalance();
            case "nostroPendingReserved" -> p.pendingReserved();
            case "nostroAvailableBalance" -> p.availableBalance();
            case "requiredNostroAmount" -> p.requiredAmount();
            case "nostroSnapshotAgeSeconds" -> p.snapshotAgeSeconds();
            case "nostroSnapshotStatus" -> p.snapshotStatus();
            default -> throw new IllegalArgumentException("不支持 C4 字段 " + fieldCode);
        };
    }
}
