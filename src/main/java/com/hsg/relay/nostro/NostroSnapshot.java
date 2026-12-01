package com.hsg.relay.nostro;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Entity
@Table(name = "relay_nostro_snapshot", uniqueConstraints = @UniqueConstraint(columnNames = {"provider_code", "nostro_account_id", "currency"}))
public class NostroSnapshot {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "provider_code", nullable = false, length = 32) public String providerCode;
    @Column(name = "nostro_account_id", nullable = false, length = 64) public String nostroAccountId;
    @Column(nullable = false, length = 3) public String currency;
    @Column(nullable = false, length = 16) public String balanceType;
    @Column(nullable = false, precision = 24, scale = 6) public BigDecimal accountBalance;
    @Column(nullable = false) public OffsetDateTime balanceAsOf;
    @Column(nullable = false) public OffsetDateTime syncedAt;
    @Column(length = 128) public String sourceReference;
    @Column(nullable = false, length = 16) public String syncStatus = "SUCCESS";
    @Column(length = 16) public String sourceMode;
    @Version public long version;

    protected NostroSnapshot() {}
    public NostroSnapshot(String providerCode, String accountId, String currency) {
        this.providerCode = providerCode; this.nostroAccountId = accountId; this.currency = currency;
    }
}
