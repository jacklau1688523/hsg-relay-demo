package com.hsg.relay.domain;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * C6 交易限额规则（ruleType = FILTER）当前配置：草稿与「最新已发布版本」的指针。每个规则编码一行（目前只有 C6）。
 * <p>草稿可以反复保存，不参与执行；执行只用 {@link C6RuleVersion} 里已发布的版本。发布版本只增不改。
 * payload 是 C6 专用 JSON（根条件组带适用范围与失败原因码），不套用 {@code ExpressionService.Node}（它会丢弃扩展属性）。
 */
@Entity
@Table(name = "relay_c6_rule")
public class C6RuleConfig {
    @Id
    @Column(length = 16)
    public String ruleCode;
    @Column(nullable = false, length = 20)
    public String ruleType = "FILTER";
    /** 草稿版本号：每次保存草稿 +1；保存时带上它做并发校验。 */
    @Column(nullable = false)
    public int draftVersion = 1;
    @Lob
    public String draftJson;
    @Column(length = 64)
    public String draftUpdatedBy;
    public LocalDateTime draftUpdatedAt;
    /** 草稿是否只是系统迁移写入、尚未被人工修改：true 时再次迁移可以安全地重新生成草稿。 */
    @Column(nullable = false)
    public boolean draftMigrated = false;
    /** 最新已发布版本号；从未发布时为空。 */
    public Integer publishedVersion;
    public LocalDateTime publishedAt;
    @Column(length = 64)
    public String publishedBy;

    protected C6RuleConfig() {
    }

    public C6RuleConfig(String ruleCode) {
        this.ruleCode = ruleCode;
    }
}
