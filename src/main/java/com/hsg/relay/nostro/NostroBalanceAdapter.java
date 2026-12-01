package com.hsg.relay.nostro;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/** Contract for a bank or file adapter. Implementations must declare the balance basis explicitly. */
public interface NostroBalanceAdapter {
    String adapterCode();
    List<BalanceResult> fetchBalances(SyncContext context) throws Exception;

    record SyncContext(String providerCode, int timeoutSeconds) {}
    record BalanceResult(String providerCode, String nostroAccountId, String currency,
                         String balanceType, BigDecimal accountBalance, OffsetDateTime balanceAsOf,
                         String sourceReference) {}
}
