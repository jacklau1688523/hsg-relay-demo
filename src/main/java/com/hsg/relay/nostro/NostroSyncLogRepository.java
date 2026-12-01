package com.hsg.relay.nostro;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

public interface NostroSyncLogRepository extends JpaRepository<NostroSyncLog,Long> {
    List<NostroSyncLog> findTop20ByProviderCodeOrderByIdDesc(String providerCode);
}
