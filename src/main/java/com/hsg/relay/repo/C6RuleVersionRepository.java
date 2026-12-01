package com.hsg.relay.repo;

import com.hsg.relay.domain.C6RuleVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface C6RuleVersionRepository extends JpaRepository<C6RuleVersion, Long> {
    /** 某一时刻生效的版本：生效时间不晚于 at 的最高版本（没有则为空）。 */
    Optional<C6RuleVersion> findTopByRuleCodeAndEffectiveFromLessThanEqualOrderByEffectiveFromDescVersionDesc(String ruleCode, LocalDateTime at);
    Optional<C6RuleVersion> findByRuleCodeAndVersion(String ruleCode, int version);
    List<C6RuleVersion> findByRuleCodeOrderByVersionDesc(String ruleCode);
    Optional<C6RuleVersion> findTopByRuleCodeOrderByVersionDesc(String ruleCode);
}
