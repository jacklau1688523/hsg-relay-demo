package com.hsg.relay.domain;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * C6 限额规则的一个已发布版本：只插入、不更新、不删除（回放和审计都读这里）。
 * effectiveFrom 是该版本的生效时间；某一决策时间生效的版本是「生效时间不晚于它」的最高版本。
 */
@Entity
@Table(name = "relay_c6_rule_version", uniqueConstraints = @UniqueConstraint(columnNames = {"ruleCode", "version"}))
public class C6RuleVersion {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(nullable = false, length = 16)
    public String ruleCode;
    @Column(nullable = false)
    public int version;
    @Column(nullable = false, length = 20)
    public String ruleType;
    @Lob
    @Column(nullable = false)
    public String payloadJson;
    @Column(nullable = false)
    public LocalDateTime effectiveFrom;
    @Column(nullable = false)
    public LocalDateTime publishedAt;
    @Column(nullable = false, length = 64)
    public String publishedBy;
    @Column(length = 500)
    public String note;

    protected C6RuleVersion() {
    }

    public C6RuleVersion(String ruleCode, int version, String ruleType, String payloadJson,
                         LocalDateTime effectiveFrom, LocalDateTime publishedAt, String publishedBy, String note) {
        this.ruleCode = ruleCode;
        this.version = version;
        this.ruleType = ruleType;
        this.payloadJson = payloadJson;
        this.effectiveFrom = effectiveFrom;
        this.publishedAt = publishedAt;
        this.publishedBy = publishedBy;
        this.note = note;
    }
}
