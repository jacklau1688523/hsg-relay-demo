package com.hsg.relay.nostro;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

public interface NostroSnapshotHistoryRepository extends JpaRepository<NostroSnapshotHistory,Long> {
    List<NostroSnapshotHistory> findTop20ByProviderCodeOrderByIdDesc(String providerCode);
}
