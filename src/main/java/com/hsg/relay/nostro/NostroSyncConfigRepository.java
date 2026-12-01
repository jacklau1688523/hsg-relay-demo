package com.hsg.relay.nostro;

import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.OffsetDateTime;

public interface NostroSyncConfigRepository extends JpaRepository<NostroSyncConfig,String> {
    @Modifying @Transactional
    @Query("update NostroSyncConfig c set c.leaseOwner=:owner, c.leaseUntil=:until where c.providerCode=:code and (c.leaseUntil is null or c.leaseUntil<:now)")
    int acquire(@Param("code") String code, @Param("owner") String owner, @Param("now") OffsetDateTime now, @Param("until") OffsetDateTime until);
    @Modifying @Transactional
    @Query("update NostroSyncConfig c set c.leaseOwner=null, c.leaseUntil=null where c.providerCode=:code and c.leaseOwner=:owner")
    int release(@Param("code") String code, @Param("owner") String owner);
}
