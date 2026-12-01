package com.hsg.relay.nostro;

import com.hsg.relay.repo.ProviderRepository;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.repo.RuleAuditRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

@Service
public class NostroSyncService {
    private final NostroSyncConfigRepository configs;
    private final NostroSnapshotRepository snapshots;
    private final NostroSyncLogRepository logs;
    private final NostroSnapshotHistoryRepository history;
    private final ProviderRepository providers;
    private final RuleAuditRepository audit;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    private final Map<String, NostroBalanceAdapter> adapters;
    private final ExecutorService executor = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), new ThreadPoolExecutor.AbortPolicy());
    private final boolean dispatchEnabled;

    public NostroSyncService(NostroSyncConfigRepository configs, NostroSnapshotRepository snapshots,
                             NostroSyncLogRepository logs,NostroSnapshotHistoryRepository history, ProviderRepository providers, RuleAuditRepository audit,
                             List<NostroBalanceAdapter> adapters,
                             org.springframework.transaction.PlatformTransactionManager transactionManager,
                             @Value("${hsg.nostro.dispatch-enabled:true}") boolean dispatchEnabled) {
        this.configs=configs; this.snapshots=snapshots; this.logs=logs; this.history=history; this.providers=providers; this.audit=audit;
        Map<String,NostroBalanceAdapter> index=new HashMap<>();
        for (NostroBalanceAdapter adapter:adapters)
            if (index.putIfAbsent(adapter.adapterCode(),adapter)!=null) throw new IllegalStateException("重复头寸适配器 " + adapter.adapterCode());
        this.adapters=Map.copyOf(index); this.dispatchEnabled=dispatchEnabled;
        this.transactions=new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    public NostroSyncConfig config(String code) {
        if (!providers.existsById(code)) throw new IllegalArgumentException("合作方不存在");
        return configs.findById(code).orElseGet(() -> new NostroSyncConfig(code));
    }

    public record ConfigUpdate(boolean syncEnabled, String syncMode, String adapterCode,
                               int syncIntervalSeconds, int maxSnapshotAgeSeconds, int timeoutSeconds) {}

    @Transactional
    public NostroSyncConfig update(String code, ConfigUpdate input) {
        if (input==null) throw new IllegalArgumentException("同步配置必填");
        if (!Set.of("API","SFTP","MANUAL").contains(input.syncMode())) throw new IllegalArgumentException("同步方式无效");
        String adapterCode="MANUAL".equals(input.syncMode())?null:input.adapterCode();
        if (input.syncIntervalSeconds()<10 || input.maxSnapshotAgeSeconds()<1 || input.timeoutSeconds()<1 || input.timeoutSeconds()>120)
            throw new IllegalArgumentException("同步周期、最大延迟或超时时间无效");
        if (input.syncEnabled() && ("MANUAL".equals(input.syncMode()) || !adapters.containsKey(adapterCode)))
            throw new IllegalArgumentException("启用自动同步前必须选择已注册的 API/SFTP 适配器");
        if ("DEMO_ROUTING_CONFIG".equals(adapterCode) && !"API".equals(input.syncMode()))
            throw new IllegalArgumentException("演示适配器须选择 API 模式，并明确标注数据来源为 DEMO");
        NostroSyncConfig row=config(code);
        String before=row.syncEnabled+"/"+row.syncMode+"/"+row.adapterCode;
        row.syncEnabled=input.syncEnabled(); row.syncMode=input.syncMode(); row.adapterCode=adapterCode;
        row.syncIntervalSeconds=input.syncIntervalSeconds(); row.maxSnapshotAgeSeconds=input.maxSnapshotAgeSeconds(); row.timeoutSeconds=input.timeoutSeconds();
        configs.save(row);
        audit.save(new RuleAudit("NOSTRO_SYNC_CONFIG", code, "UPDATE", "operator", before,
                row.syncEnabled+"/"+row.syncMode+"/"+row.adapterCode));
        return row;
    }

    @Scheduled(fixedDelayString="${hsg.nostro.dispatch-interval-ms:30000}")
    public void dispatch() {
        if (!dispatchEnabled) return;
        OffsetDateTime now=OffsetDateTime.now();
        for (NostroSyncConfig row:configs.findAll()) {
            if (!row.syncEnabled || row.adapterCode==null || "MANUAL".equals(row.syncMode)) continue;
            if (row.lastSyncAt!=null && row.lastSyncAt.plusSeconds(row.syncIntervalSeconds).isAfter(now)) continue;
            try { sync(row.providerCode); } catch (Exception ignored) { /* sync records failure and retains prior snapshot */ }
        }
    }

    public NostroSyncLog sync(String code) {
        NostroSyncConfig config=config(code);
        if (config.adapterCode==null || !adapters.containsKey(config.adapterCode)) throw new IllegalArgumentException("合作方未配置可用的头寸适配器");
        String owner=UUID.randomUUID().toString();
        OffsetDateTime start=OffsetDateTime.now();
        if (configs.acquire(code,owner,start,start.plusSeconds(Math.max(10,config.timeoutSeconds*3L)))!=1)
            throw new IllegalStateException("该合作方头寸同步正在执行");
        try {
            // Reload after acquiring the database lease. A failed fetch never deletes or zeroes a snapshot.
            config=configs.findById(code).orElseThrow();
            NostroBalanceAdapter adapter=adapters.get(config.adapterCode);
            int count=0;
            String status="SUCCESS", error=null;
            for (int attempt=0; attempt<2; attempt++) {
                Future<List<NostroBalanceAdapter.BalanceResult>> future=null;
                try {
                    int timeout=config.timeoutSeconds;
                    future=executor.submit(() -> adapter.fetchBalances(new NostroBalanceAdapter.SyncContext(code,timeout)));
                    List<NostroBalanceAdapter.BalanceResult> rows=future.get(timeout,TimeUnit.SECONDS);
                    if (rows==null || rows.isEmpty()) throw new IllegalStateException("适配器未返回余额");
                    Set<String> keys=new HashSet<>();
                    for (var row:rows) {
                        validate(row,code);
                        if (!keys.add(row.nostroAccountId()+"/"+row.currency())) throw new IllegalArgumentException("适配器返回重复账户币种");
                    }
                    for (var row:rows) if (saveIfNewer(row,config.syncMode)) count++;
                    break;
                } catch (Exception ex) {
                    if (future!=null) future.cancel(true);
                    if (attempt==1) { status="ERROR"; error=ex.getClass().getSimpleName()+": "+String.valueOf(ex.getMessage()); }
                }
            }
            OffsetDateTime end=OffsetDateTime.now();
            NostroSyncLog log=logs.save(new NostroSyncLog(code,start,end,status,count,error));
            config=configs.findById(code).orElseThrow();
            config.lastSyncAt=end; config.lastSyncStatus=status; config.lastSyncError=error;
            config.lastDurationMs=log.durationMs; config.lastRowCount=count;
            configs.save(config);
            return log;
        } finally { configs.release(code,owner); }
    }

    private static void validate(NostroBalanceAdapter.BalanceResult row,String code) {
        if (row==null || !code.equals(row.providerCode()) || row.nostroAccountId()==null || row.nostroAccountId().isBlank()
                || row.currency()==null || !row.currency().matches("[A-Z]{3}")
                || !Set.of("BOOKED","AVAILABLE").contains(row.balanceType())
                || row.accountBalance()==null || row.accountBalance().signum()<0 || row.balanceAsOf()==null
                || row.balanceAsOf().isAfter(OffsetDateTime.now().plusMinutes(1)))
            throw new IllegalArgumentException("头寸适配器返回了不完整或异常的余额数据");
    }

    public boolean saveIfNewer(NostroBalanceAdapter.BalanceResult row,String sourceMode) {
        return Boolean.TRUE.equals(transactions.execute(status -> saveSnapshot(row,sourceMode)));
    }

    private boolean saveSnapshot(NostroBalanceAdapter.BalanceResult row,String sourceMode) {
        validate(row,row == null ? null : row.providerCode());
        if (!providers.existsById(row.providerCode())) throw new IllegalArgumentException("合作方不存在");
        NostroSnapshot snapshot=snapshots.findByProviderCodeAndNostroAccountIdAndCurrency(row.providerCode(),row.nostroAccountId(),row.currency())
                .orElseGet(() -> new NostroSnapshot(row.providerCode(),row.nostroAccountId(),row.currency()));
        if (snapshot.balanceAsOf!=null && !row.balanceAsOf().isAfter(snapshot.balanceAsOf)) return false;
        snapshot.balanceType=row.balanceType(); snapshot.accountBalance=row.accountBalance(); snapshot.balanceAsOf=row.balanceAsOf();
        snapshot.syncedAt=OffsetDateTime.now(); snapshot.sourceReference=row.sourceReference();
        snapshot.syncStatus="DEMO_ROUTING_CONFIG".equals(row.sourceReference())?"DEMO":"SUCCESS";
        snapshot.sourceMode=sourceMode;
        snapshots.save(snapshot);
        history.save(new NostroSnapshotHistory(snapshot));
        return true;
    }

    public List<NostroSyncLog> logs(String code) { return logs.findTop20ByProviderCodeOrderByIdDesc(code); }
    public List<NostroSnapshotHistory> history(String code) { return history.findTop20ByProviderCodeOrderByIdDesc(code); }
    public List<NostroSnapshot> snapshots(String code) { return snapshots.findByProviderCodeOrderByCurrencyAsc(code); }
    public List<NostroSnapshot> snapshots() { return snapshots.findAll(); }

    public boolean saveManual(NostroBalanceAdapter.BalanceResult row) {
        if (row==null || row.sourceReference()==null || row.sourceReference().isBlank())
            throw new IllegalArgumentException("人工维护必须填写余额来源参考号");
        return saveIfNewer(row,"MANUAL");
    }
}
