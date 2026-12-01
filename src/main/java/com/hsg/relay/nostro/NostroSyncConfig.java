package com.hsg.relay.nostro;

import jakarta.persistence.*;
import java.time.OffsetDateTime;

@Entity
@Table(name = "relay_nostro_sync_config")
public class NostroSyncConfig {
    @Id @Column(length = 32) public String providerCode;
    public boolean syncEnabled;
    @Column(length = 16) public String syncMode = "MANUAL";
    @Column(length = 64) public String adapterCode;
    public int syncIntervalSeconds = 60;
    public int maxSnapshotAgeSeconds = 180;
    public int timeoutSeconds = 15;
    public OffsetDateTime lastSyncAt;
    @Column(length = 16) public String lastSyncStatus = "NEVER";
    @Column(length = 1000) public String lastSyncError;
    public Long lastDurationMs;
    public Integer lastRowCount;
    public OffsetDateTime leaseUntil;
    @Column(length = 64) public String leaseOwner;
    @Version public long version;

    protected NostroSyncConfig() {}
    public NostroSyncConfig(String providerCode) { this.providerCode = providerCode; }
}
