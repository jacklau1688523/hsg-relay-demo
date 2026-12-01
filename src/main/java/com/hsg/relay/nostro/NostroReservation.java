package com.hsg.relay.nostro;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Entity
@Table(name="relay_nostro_reservation",uniqueConstraints=@UniqueConstraint(columnNames={"payment_id","provider_code","nostro_account_id","currency"}))
public class NostroReservation {
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY) public Long id;
    @Column(name="payment_id",nullable=false,length=64) public String paymentId;
    @Column(name="provider_code",nullable=false,length=32) public String providerCode;
    @Column(name="nostro_account_id",nullable=false,length=64) public String nostroAccountId;
    @Column(nullable=false,length=3) public String currency;
    @Column(nullable=false,precision=24,scale=6) public BigDecimal amount;
    @Column(nullable=false,length=16) public String status="ACTIVE";
    /** True after the bank's reported balance already includes this debit. */
    public boolean reflectedInBankBalance;
    @Column(nullable=false) public OffsetDateTime createdAt=OffsetDateTime.now();
    public OffsetDateTime updatedAt;
    @Version public long version;
    protected NostroReservation() {}
    public NostroReservation(String paymentId,String providerCode,String accountId,String currency,BigDecimal amount) {
        this.paymentId=paymentId;this.providerCode=providerCode;this.nostroAccountId=accountId;this.currency=currency;this.amount=amount;
    }
}
