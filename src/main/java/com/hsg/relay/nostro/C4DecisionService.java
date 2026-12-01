package com.hsg.relay.nostro;

import com.hsg.relay.domain.Provider;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueService;
import com.hsg.relay.routing.RoutingConfig;
import com.hsg.relay.service.CheckSwitchService;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

@Service
public class C4DecisionService {
    private final NostroPositionService positions;
    private final FieldValueService fields;
    private final CheckSwitchService switches;
    public C4DecisionService(NostroPositionService positions,FieldValueService fields,CheckSwitchService switches) {
        this.positions=positions; this.fields=fields; this.switches=switches;
    }
    public record Decision(String status,String reasonCode,String message,NostroPositionService.Position position,
                           List<FieldValueService.Resolution> fieldResolutions) {
        public boolean passed() { return !"FAIL".equals(status) && !"ERROR".equals(status); }
    }

    public Decision check(Provider provider,String accountId,String debitCurrency,BigDecimal requiredAmount,
                          NostroPositionService.DecisionView frozen,List<RoutingConfig.Balance> reservations,OffsetDateTime at) {
        if (!switches.enabled("C4")) return new Decision("SKIPPED",null,"C4 全局校验关闭",null,List.of());
        if (!provider.fundingCheckEnabled) return new Decision("SKIPPED",null,"合作方资金校验关闭",null,List.of());
        try {
            NostroPositionService.Position position=positions.position(provider,accountId,debitCurrency,requiredAmount,frozen,reservations,at);
            RuleExecutionContext context=RuleExecutionContext.of("C4",Map.of(
                    "candidate.providerCode",provider.code,
                    "candidate.nostroAccountId",position.accountId(),
                    "transaction.debitCurrency",debitCurrency,
                    "transaction.requiredNostroAmount",requiredAmount),at.toLocalDateTime());
            context.supply("nostro.fundingEnabled",provider.fundingCheckEnabled);
            context.supply("nostro.position",position);
            BigDecimal available=(BigDecimal) fields.value("nostroAvailableBalance",context);
            BigDecimal required=(BigDecimal) fields.value("requiredNostroAmount",context);
            boolean enough=available.compareTo(required)>=0;
            return new Decision(enough?"PASS":"FAIL",enough?null:"FUNDING_SHORTFALL",
                    enough?"可用头寸充足":"可用头寸不足",position,context.resolutions());
        } catch (NostroPositionService.PositionException ex) {
            return new Decision("ERROR",ex.code,ex.getMessage(),null,List.of());
        } catch (RuntimeException ex) {
            return new Decision("ERROR","C4_DATA_ERROR",ex.getMessage(),null,List.of());
        }
    }
}
