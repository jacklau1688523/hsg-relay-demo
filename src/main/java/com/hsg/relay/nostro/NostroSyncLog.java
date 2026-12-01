package com.hsg.relay.nostro;

import jakarta.persistence.*;
import java.time.OffsetDateTime;

@Entity
@Table(name = "relay_nostro_sync_log")
public class NostroSyncLog {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(nullable = false, length = 32) public String providerCode;
    @Column(nullable = false) public OffsetDateTime startedAt;
    @Column(nullable = false) public OffsetDateTime completedAt;
    @Column(nullable = false, length = 16) public String status;
    public int rowCount;
    public long durationMs;
    @Column(length = 1000) public String error;

    protected NostroSyncLog() {}
    public NostroSyncLog(String code, OffsetDateTime start, OffsetDateTime end, String status, int count, String error) {
        this.providerCode=code; this.startedAt=start; this.completedAt=end; this.status=status;
        this.rowCount=count; this.durationMs=java.time.Duration.between(start,end).toMillis(); this.error=error;
    }
}
