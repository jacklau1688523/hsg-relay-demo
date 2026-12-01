package com.hsg.relay.nostro;

import com.hsg.relay.domain.Provider;
import com.hsg.relay.routing.RoutingConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Service
public class NostroPositionService {
    private final NostroSnapshotRepository snapshots;
    private final NostroSyncConfigRepository configs;
    private final NostroReservationService reservations;
    private final boolean allowDemo;
    public NostroPositionService(NostroSnapshotRepository snapshots, NostroSyncConfigRepository configs,
                                 NostroReservationService reservations,
                                 @Value("${hsg.nostro.allow-demo-source:false}") boolean allowDemo) {
        this.snapshots=snapshots; this.configs=configs; this.reservations=reservations; this.allowDemo=allowDemo;
    }

    public record Position(String providerCode,String accountId,String currency,Long snapshotId,String balanceType,
                           BigDecimal accountBalance,BigDecimal pendingReserved,BigDecimal availableBalance,
                           BigDecimal requiredAmount,OffsetDateTime balanceAsOf,OffsetDateTime syncedAt,
                           long snapshotAgeSeconds,String snapshotStatus,String sourceMode,String sourceReference,
                           long configVersion) {}

    /** Read once at the start of a decision; all candidates use the same immutable database view. */
    public List<NostroSnapshot> decisionSnapshots() { return List.copyOf(snapshots.findAll()); }
    public record DecisionView(List<NostroSnapshot> snapshots,List<NostroReservation> reservations) {}
    public DecisionView decisionView() { return new DecisionView(decisionSnapshots(),reservations.decisionReservations()); }

    public Position position(Provider provider,String explicitAccountId,String debitCurrency,BigDecimal requiredAmount,
                             List<NostroSnapshot> frozen, List<RoutingConfig.Balance> reservations,OffsetDateTime decisionTime) {
        return position(provider,explicitAccountId,debitCurrency,requiredAmount,
                new DecisionView(frozen,this.reservations.decisionReservations()),reservations,decisionTime);
    }

    public Position position(Provider provider,String explicitAccountId,String debitCurrency,BigDecimal requiredAmount,
                             DecisionView view, List<RoutingConfig.Balance> reservations,OffsetDateTime decisionTime) {
        if (provider==null) throw new PositionException("C4_PROVIDER_MISSING","合作方不存在");
        if (debitCurrency==null || !debitCurrency.matches("[A-Z]{3}")) throw new PositionException("C4_CURRENCY_MISSING","实际扣账币种缺失");
        if (requiredAmount==null || requiredAmount.signum()<=0) throw new PositionException("C4_REQUIRED_AMOUNT_MISSING","实际所需头寸金额缺失或无效");
        List<NostroSnapshot> eligible=view.snapshots().stream().filter(s -> provider.code.equals(s.providerCode) && debitCurrency.equals(s.currency)).toList();
        if (eligible.isEmpty()) throw new PositionException("C4_SNAPSHOT_MISSING","该合作方与扣账币种没有头寸快照");
        String account=explicitAccountId;
        if (account==null || account.isBlank()) {
            if (provider.nostroAccount!=null && eligible.stream().anyMatch(s -> provider.nostroAccount.equals(s.nostroAccountId))) account=provider.nostroAccount;
            else if (eligible.size()==1) account=eligible.get(0).nostroAccountId;
            else throw new PositionException("C4_ACCOUNT_AMBIGUOUS","同币种有多个 Nostro 账户，必须明确扣账账户");
        }
        String selected=account;
        NostroSnapshot snapshot=eligible.stream().filter(s -> selected.equals(s.nostroAccountId)).findFirst()
                .orElseThrow(() -> new PositionException("C4_ACCOUNT_MISSING","指定 Nostro 账户没有余额快照"));
        NostroSyncConfig config=configs.findById(provider.code).orElse(null);
        int maxAge=config==null?180:config.maxSnapshotAgeSeconds;
        if (snapshot.balanceAsOf==null) throw new PositionException("C4_SNAPSHOT_INVALID","银行余额业务时间无效");
        long age=Duration.between(snapshot.balanceAsOf,decisionTime).getSeconds();
        if (age<0) throw new PositionException("C4_SNAPSHOT_INVALID","银行余额业务时间无效");
        if (age>maxAge) throw new PositionException("C4_SNAPSHOT_STALE","银行余额快照已过期："+age+" 秒");
        if ("DEMO".equals(snapshot.syncStatus) && !allowDemo) throw new PositionException("C4_DEMO_SOURCE","演示余额不能用于正式资金校验");
        if (!Set.of("BOOKED","AVAILABLE").contains(snapshot.balanceType) || snapshot.accountBalance==null || snapshot.accountBalance.signum()<0)
            throw new PositionException("C4_SNAPSHOT_INVALID","余额口径或金额无效");
        BigDecimal legacyReserved=reservations.stream().filter(b -> provider.code.equals(b.provider()) && debitCurrency.equals(b.currency()))
                .map(RoutingConfig.Balance::reserved).reduce(BigDecimal.ZERO,BigDecimal::add);
        if (legacyReserved.signum()<0) throw new PositionException("C4_RESERVATION_INVALID","未记账占用无效");
        if (eligible.size()>1 && legacyReserved.signum()>0) throw new PositionException("C4_RESERVATION_AMBIGUOUS","多个账户时旧占用数据无法分配到账户");
        String selectedAccount=account;
        BigDecimal active=view.reservations().stream().filter(r -> provider.code.equals(r.providerCode)
                && selectedAccount.equals(r.nostroAccountId) && debitCurrency.equals(r.currency)
                && Set.of("ACTIVE","BOOKED").contains(r.status) && !r.reflectedInBankBalance)
                .map(r -> r.amount).reduce(BigDecimal.ZERO,BigDecimal::add);
        BigDecimal reserved=legacyReserved.add(active);
        // AVAILABLE already reflects bank-side holds; only local ACTIVE holds not reflected at the bank are subtracted.
        BigDecimal available="AVAILABLE".equals(snapshot.balanceType)
                ? snapshot.accountBalance.subtract(active)
                : snapshot.accountBalance.subtract(reserved);
        return new Position(provider.code,account,debitCurrency,snapshot.id,snapshot.balanceType,snapshot.accountBalance,
                reserved,available,requiredAmount,snapshot.balanceAsOf,snapshot.syncedAt,age,"FRESH",
                snapshot.sourceMode,snapshot.sourceReference,config==null?0:config.version);
    }

    public static class PositionException extends RuntimeException {
        public final String code;
        public PositionException(String code,String message) { super(message); this.code=code; }
    }
}
