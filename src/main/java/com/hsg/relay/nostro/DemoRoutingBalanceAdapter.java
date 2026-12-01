package com.hsg.relay.nostro;

import com.hsg.relay.routing.RoutingService;
import org.springframework.stereotype.Component;
import java.time.OffsetDateTime;
import java.util.List;

/** Explicitly demo-only: adapts the existing manually maintained routing balances, never calls a bank. */
@Component
public class DemoRoutingBalanceAdapter implements NostroBalanceAdapter {
    private final RoutingService routing;
    public DemoRoutingBalanceAdapter(RoutingService routing) { this.routing = routing; }
    public String adapterCode() { return "DEMO_ROUTING_CONFIG"; }
    public List<BalanceResult> fetchBalances(SyncContext context) {
        OffsetDateTime observedAt = OffsetDateTime.now();
        return routing.config().config().balances().stream()
                .filter(b -> b.provider().equals(context.providerCode()))
                .map(b -> new BalanceResult(b.provider(), "DEMO-" + b.currency(), b.currency(), "BOOKED",
                        b.balance(), observedAt, "DEMO_ROUTING_CONFIG"))
                .toList();
    }
}
