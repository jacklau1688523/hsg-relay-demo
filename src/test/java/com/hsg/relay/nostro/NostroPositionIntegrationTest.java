package com.hsg.relay.nostro;

import com.hsg.relay.repo.ProviderRepository;
import com.hsg.relay.routing.RoutingConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties="hsg.nostro.allow-demo-source=true")
@Transactional
class NostroPositionIntegrationTest {
    @Autowired NostroPositionService positions;
    @Autowired ProviderRepository providers;
    @Autowired NostroReservationService reservations;
    @Autowired NostroSyncService sync;
    @Autowired NostroSnapshotRepository snapshots;
    @Autowired NostroSnapshotHistoryRepository history;
    @Autowired NostroSyncConfigRepository syncConfigs;
    @Autowired TestAdapter adapter;
    @Autowired C4DecisionService decisions;
    @Autowired com.hsg.relay.service.CheckSwitchService switches;
    @Autowired com.hsg.relay.repo.FieldDefinitionRepository fields;

    private NostroSnapshot snapshot(String provider,String account,String currency,String type,String amount,OffsetDateTime asOf) {
        NostroSnapshot row=new NostroSnapshot(provider,account,currency);
        row.balanceType=type;row.accountBalance=new BigDecimal(amount);row.balanceAsOf=asOf;
        row.syncedAt=OffsetDateTime.now();row.syncStatus="SUCCESS";row.sourceMode="API";
        return row;
    }
    private NostroPositionService.Position position(String provider,String account,String currency,BigDecimal required,
                                                   List<NostroSnapshot> rows,List<RoutingConfig.Balance> legacy,OffsetDateTime at) {
        return positions.position(providers.findById(provider).orElseThrow(),account,currency,required,rows,legacy,at);
    }

    @Test void isolatesProviderCurrencyAndAccountAndUsesBigDecimal() {
        OffsetDateTime now=OffsetDateTime.now();
        var rows=List.of(snapshot("PROV-GD","GD-USD-1","USD","BOOKED","50000000.52",now.minusSeconds(30)),
                snapshot("PROV-GD","GD-USD-2","USD","BOOKED","100.00",now.minusSeconds(30)),
                snapshot("PROV-GD","GD-EUR","EUR","BOOKED","200.00",now.minusSeconds(30)),
                snapshot("PROV-W","W-USD","USD","BOOKED","300.00",now.minusSeconds(30)));
        var legacy=List.of(new RoutingConfig.Balance("PROV-GD","USD",BigDecimal.ONE,BigDecimal.ZERO));
        var gd=position("PROV-GD","GD-USD-1","USD",new BigDecimal("1000000.00"),rows,legacy,now);
        assertThat(gd.accountBalance()).isEqualByComparingTo("50000000.52");
        assertThat(gd.availableBalance()).isEqualByComparingTo("50000000.52");
        assertThat(position("PROV-W",null,"USD",BigDecimal.ONE,rows,legacy,now).accountBalance()).isEqualByComparingTo("300");
        assertThat(position("PROV-GD",null,"EUR",BigDecimal.ONE,rows,legacy,now).accountBalance()).isEqualByComparingTo("200");
        assertThatThrownBy(() -> position("PROV-GD",null,"USD",BigDecimal.ONE,rows,legacy,now))
                .isInstanceOf(NostroPositionService.PositionException.class).hasMessageContaining("多个");
    }

    @Test void bookedSubtractsOnlyActiveAndAvailableDoesNotDoubleSubtractLegacy() {
        OffsetDateTime now=OffsetDateTime.now();
        var row=snapshot("PROV-GD","ACC-1","USD","BOOKED","50000000.52",now.minusSeconds(5));
        var legacy=List.of(new RoutingConfig.Balance("PROV-GD","USD",BigDecimal.ONE,new BigDecimal("65565.00")));
        var booked=position("PROV-GD","ACC-1","USD",new BigDecimal("1000000"),List.of(row),legacy,now);
        assertThat(booked.availableBalance()).isEqualByComparingTo("49934435.52");
        var provider=providers.findById("PROV-GD").orElseThrow();
        provider.fundingCheckEnabled=true;
        assertThat(decisions.check(provider,"ACC-1","USD",new BigDecimal("1000000.00"),
                new NostroPositionService.DecisionView(List.of(row),List.of()),legacy,now).status()).isEqualTo("PASS");
        var held=reservations.reserve("PAY-1","PROV-GD","ACC-1","USD",new BigDecimal("10.25"));
        assertThat(reservations.reserve("PAY-1","PROV-GD","ACC-1","USD",new BigDecimal("10.25")).id).isEqualTo(held.id);
        assertThat(position("PROV-GD","ACC-1","USD",BigDecimal.ONE,List.of(row),legacy,now).availableBalance())
                .isEqualByComparingTo("49934425.27");
        row.balanceType="AVAILABLE";
        assertThat(position("PROV-GD","ACC-1","USD",BigDecimal.ONE,List.of(row),legacy,now).availableBalance())
                .isEqualByComparingTo("49999990.27");
        reservations.transition(held.id,"BOOKED",false);
        assertThat(position("PROV-GD","ACC-1","USD",BigDecimal.ONE,List.of(row),legacy,now).availableBalance())
                .isEqualByComparingTo("49999990.27");
        reservations.transition(held.id,"BOOKED",true);
        assertThat(position("PROV-GD","ACC-1","USD",BigDecimal.ONE,List.of(row),legacy,now).availableBalance())
                .isEqualByComparingTo("50000000.52");
    }

    @Test void missingStaleAndRequiredAmountFailClosed() {
        OffsetDateTime now=OffsetDateTime.now();
        var old=snapshot("PROV-GD","ACC-1","USD","BOOKED","100",now.minusSeconds(300));
        assertThatThrownBy(() -> position("PROV-GD",null,"USD",BigDecimal.ONE,List.of(),List.of(),now))
                .extracting(e -> ((NostroPositionService.PositionException)e).code).isEqualTo("C4_SNAPSHOT_MISSING");
        assertThatThrownBy(() -> position("PROV-GD",null,"USD",BigDecimal.ONE,List.of(old),List.of(),now))
                .extracting(e -> ((NostroPositionService.PositionException)e).code).isEqualTo("C4_SNAPSHOT_STALE");
        assertThatThrownBy(() -> position("PROV-GD",null,"USD",null,List.of(old),List.of(),now))
                .extracting(e -> ((NostroPositionService.PositionException)e).code).isEqualTo("C4_REQUIRED_AMOUNT_MISSING");
    }

    @Test void olderAndDuplicateSyncCannotOverwriteLatest() {
        OffsetDateTime now=OffsetDateTime.now();
        String account="GD-TEST-NEW";
        var fresh=new NostroBalanceAdapter.BalanceResult("PROV-GD",account,"USD","BOOKED",new BigDecimal("123.45"),now,"REF-1");
        var older=new NostroBalanceAdapter.BalanceResult("PROV-GD",account,"USD","BOOKED",BigDecimal.ONE,now.minusSeconds(10),"REF-OLD");
        assertThat(sync.saveManual(fresh)).isTrue();
        assertThat(sync.saveManual(older)).isFalse();
        assertThat(sync.saveManual(fresh)).isFalse();
        assertThat(snapshots.findByProviderCodeAndNostroAccountIdAndCurrency("PROV-GD",account,"USD").orElseThrow().accountBalance)
                .isEqualByComparingTo("123.45");
        assertThat(history.findTop20ByProviderCodeOrderByIdDesc("PROV-GD").stream()
                .filter(row -> account.equals(row.nostroAccountId)).toList())
                .singleElement().satisfies(row -> assertThat(row.sourceReference).isEqualTo("REF-1"));
    }

    @Test void c4UsesCandidateMetadataAndReportsPassFailSkippedAndError() {
        var provider=providers.findById("PROV-GD").orElseThrow();
        provider.fundingCheckEnabled=true;
        providers.save(provider);
        OffsetDateTime now=OffsetDateTime.now();
        var row=snapshot("PROV-GD","GD-USD-TEST","USD","BOOKED","100.00",now.minusSeconds(2));
        var view=new NostroPositionService.DecisionView(List.of(row),List.of());
        var pass=decisions.check(provider,null,"USD",new BigDecimal("99.99"),view,List.of(),now);
        assertThat(pass.status()).isEqualTo("PASS");
        assertThat(pass.fieldResolutions()).extracting(com.hsg.relay.function.field.FieldValueService.Resolution::fieldCode)
                .containsExactly("nostroAvailableBalance","requiredNostroAmount");
        assertThat(fields.findById("nostroAvailableBalance").orElseThrow().executionScope).isEqualTo("CANDIDATE");
        assertThat(decisions.check(provider,null,"USD",new BigDecimal("100.01"),view,List.of(),now).reasonCode())
                .isEqualTo("FUNDING_SHORTFALL");
        assertThat(decisions.check(provider,null,"USD",BigDecimal.ONE,
                new NostroPositionService.DecisionView(List.of(),List.of()),List.of(),now).status()).isEqualTo("ERROR");
        provider.fundingCheckEnabled=false;
        assertThat(decisions.check(provider,null,"USD",BigDecimal.ONE,view,List.of(),now).status()).isEqualTo("SKIPPED");
        provider.fundingCheckEnabled=true;
        switches.save("C4",false);
        assertThat(decisions.check(provider,null,"USD",BigDecimal.ONE,view,List.of(),now).status()).isEqualTo("SKIPPED");
    }

    @Test void syncFailureRetainsLastSnapshotAndDatabaseLeasePreventsDuplicateWork() {
        sync.update("PROV-GD",new NostroSyncService.ConfigUpdate(true,"API","TEST_NOSTRO_ADAPTER",60,180,5));
        adapter.fail=false;
        var ok=sync.sync("PROV-GD");
        assertThat(ok.status).isEqualTo("SUCCESS");
        var original=snapshots.findByProviderCodeAndNostroAccountIdAndCurrency("PROV-GD","GD-ADAPTER-USD","USD").orElseThrow();
        assertThat(original.accountBalance).isEqualByComparingTo("250.00");
        adapter.fail=true;
        var failed=sync.sync("PROV-GD");
        assertThat(failed.status).isEqualTo("ERROR");
        assertThat(sync.config("PROV-GD").lastSyncError).contains("test failure");
        assertThat(snapshots.findByProviderCodeAndNostroAccountIdAndCurrency("PROV-GD","GD-ADAPTER-USD","USD").orElseThrow().accountBalance)
                .isEqualByComparingTo("250.00");
        var now=OffsetDateTime.now();
        assertThat(syncConfigs.acquire("PROV-GD","other-instance",now,now.plusSeconds(30))).isEqualTo(1);
        assertThatThrownBy(() -> sync.sync("PROV-GD")).hasMessageContaining("正在执行");
        syncConfigs.release("PROV-GD","other-instance");
    }

    @org.springframework.boot.test.context.TestConfiguration
    static class AdapterConfig {
        @org.springframework.context.annotation.Bean TestAdapter testNostroAdapter() { return new TestAdapter(); }
    }
    static class TestAdapter implements NostroBalanceAdapter {
        volatile boolean fail;
        public String adapterCode() { return "TEST_NOSTRO_ADAPTER"; }
        public List<BalanceResult> fetchBalances(SyncContext context) {
            if (fail) throw new IllegalStateException("test failure");
            return List.of(new BalanceResult(context.providerCode(),"GD-ADAPTER-USD","USD","BOOKED",
                    new BigDecimal("250.00"),OffsetDateTime.now(),"TEST-ADAPTER"));
        }
    }
}
