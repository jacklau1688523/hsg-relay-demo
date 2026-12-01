package com.hsg.relay.nostro;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** Formal payment processing can call this after selecting a route. Simulations never call it. */
@Service
public class NostroReservationService {
    private final NostroReservationRepository rows;
    public NostroReservationService(NostroReservationRepository rows) { this.rows=rows; }

    public BigDecimal pending(String provider,String account,String currency) {
        return rows.findByProviderCodeAndNostroAccountIdAndCurrencyAndStatusInAndReflectedInBankBalanceFalse(provider,account,currency,java.util.List.of("ACTIVE","BOOKED"))
                .stream().map(r -> r.amount).reduce(BigDecimal.ZERO,BigDecimal::add);
    }

    public java.util.List<NostroReservation> decisionReservations() { return java.util.List.copyOf(rows.findAll()); }

    @Transactional
    public NostroReservation reserve(String paymentId,String provider,String account,String currency,BigDecimal amount) {
        if (paymentId==null || paymentId.isBlank() || provider==null || provider.isBlank() || account==null || account.isBlank()
                || currency==null || !currency.matches("[A-Z]{3}") || amount==null || amount.signum()<=0)
            throw new IllegalArgumentException("资金预留参数缺失或无效");
        var existing=rows.findByPaymentIdAndProviderCodeAndNostroAccountIdAndCurrency(paymentId,provider,account,currency);
        if (existing.isPresent()) {
            NostroReservation row=existing.get();
            if (!row.amount.equals(amount) || !"ACTIVE".equals(row.status)) throw new IllegalStateException("同一支付编号的预留状态或金额冲突");
            return row;
        }
        // The formal payment executor must lock/check the funding pool before calling reserve.
        return rows.save(new NostroReservation(paymentId,provider,account,currency,amount));
    }

    @Transactional
    public NostroReservation transition(long id,String status,boolean reflected) {
        if (!java.util.Set.of("ACTIVE","RELEASED","BOOKED").contains(status)) throw new IllegalArgumentException("占用状态无效");
        NostroReservation row=rows.findById(id).orElseThrow(() -> new IllegalArgumentException("资金占用不存在"));
        if ("RELEASED".equals(row.status) && !"RELEASED".equals(status)) throw new IllegalStateException("已释放的资金占用不能恢复");
        row.status=status;row.reflectedInBankBalance=reflected;row.updatedAt=OffsetDateTime.now();
        return rows.save(row);
    }
}
