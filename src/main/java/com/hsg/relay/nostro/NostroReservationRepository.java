package com.hsg.relay.nostro;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface NostroReservationRepository extends JpaRepository<NostroReservation,Long> {
    List<NostroReservation> findByProviderCodeAndNostroAccountIdAndCurrencyAndStatusInAndReflectedInBankBalanceFalse(
            String providerCode,String accountId,String currency,List<String> statuses);
    Optional<NostroReservation> findByPaymentIdAndProviderCodeAndNostroAccountIdAndCurrency(
            String paymentId,String providerCode,String accountId,String currency);
}
