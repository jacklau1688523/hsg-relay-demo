package com.hsg.relay.nostro;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Entity
@Table(name="relay_nostro_snapshot_history")
public class NostroSnapshotHistory {
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY) public Long id;
    @Column(nullable=false,length=32) public String providerCode;
    @Column(nullable=false,length=64) public String nostroAccountId;
    @Column(nullable=false,length=3) public String currency;
    @Column(nullable=false,length=16) public String balanceType;
    @Column(nullable=false,precision=24,scale=6) public BigDecimal accountBalance;
    @Column(nullable=false) public OffsetDateTime balanceAsOf;
    @Column(nullable=false) public OffsetDateTime syncedAt;
    @Column(length=128) public String sourceReference;
    @Column(length=16) public String sourceMode;
    protected NostroSnapshotHistory() {}
    public NostroSnapshotHistory(NostroSnapshot snapshot) {
        providerCode=snapshot.providerCode;nostroAccountId=snapshot.nostroAccountId;currency=snapshot.currency;
        balanceType=snapshot.balanceType;accountBalance=snapshot.accountBalance;balanceAsOf=snapshot.balanceAsOf;
        syncedAt=snapshot.syncedAt;sourceReference=snapshot.sourceReference;sourceMode=snapshot.sourceMode;
    }
}
