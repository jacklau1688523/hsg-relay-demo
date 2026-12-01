package com.hsg.relay.repo;

import com.hsg.relay.domain.C6LimitMigration;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface C6LimitMigrationRepository extends JpaRepository<C6LimitMigration, Long> {
    Optional<C6LimitMigration> findByFingerprint(String fingerprint);
    List<C6LimitMigration> findAllByOrderByReachIndexAscIdAsc();
}
