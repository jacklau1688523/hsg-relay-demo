package com.hsg.relay.domain;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * 旧 C6 限额（C3 覆盖行上的 perPaymentUsd / dailyUsd）→ 新 C6 限额规则的映射：一行一条，幂等。
 * <p>fingerprint 是覆盖行匹配范围（合作方 / 币种 / 国家 / 地区 / BIC / 扣费方式）的稳定指纹，与覆盖行在列表里的位置无关；
 * ruleId 由它派生，所以同一条限额无论迁移几次都得到同一个规则 ID。原覆盖行数据不删除、不修改。
 */
@Entity
@Table(name = "relay_c6_limit_migration", uniqueConstraints = @UniqueConstraint(columnNames = {"fingerprint"}))
public class C6LimitMigration {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(nullable = false, length = 80)
    public String fingerprint;
    @Column(nullable = false, length = 64)
    public String ruleId;
    /** 迁移时覆盖行在路由配置里的位置（只做记录；之后以 fingerprint 为准）。 */
    public int reachIndex;
    @Column(nullable = false, length = 16)
    public String provider;
    /** 迁移时覆盖行的原始快照（JSON），供回放与审计。 */
    @Lob
    @Column(nullable = false)
    public String snapshotJson;
    public LocalDateTime migratedAt;
    /** MIGRATED 正常迁移；DUPLICATE 同范围的覆盖行已有一条规则（旧规则按行号取先出现者，后者记录为重复，不另建规则）。 */
    @Column(nullable = false, length = 16)
    public String outcome;

    protected C6LimitMigration() {
    }

    public C6LimitMigration(String fingerprint, String ruleId, int reachIndex, String provider, String snapshotJson, LocalDateTime migratedAt, String outcome) {
        this.fingerprint = fingerprint;
        this.ruleId = ruleId;
        this.reachIndex = reachIndex;
        this.provider = provider;
        this.snapshotJson = snapshotJson;
        this.migratedAt = migratedAt;
        this.outcome = outcome;
    }
}
