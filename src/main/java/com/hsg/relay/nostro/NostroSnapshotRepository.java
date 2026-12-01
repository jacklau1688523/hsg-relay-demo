package com.hsg.relay.nostro;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface NostroSnapshotRepository extends JpaRepository<NostroSnapshot,Long> {
    List<NostroSnapshot> findByProviderCodeAndCurrency(String providerCode, String currency);
    Optional<NostroSnapshot> findByProviderCodeAndNostroAccountIdAndCurrency(String providerCode, String accountId, String currency);
    List<NostroSnapshot> findByProviderCodeOrderByCurrencyAsc(String providerCode);
}
