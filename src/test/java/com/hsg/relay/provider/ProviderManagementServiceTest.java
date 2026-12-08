package com.hsg.relay.provider;

import com.hsg.relay.c2.C2ConditionConfig;
import com.hsg.relay.c2.C2ConditionConfigRepository;
import com.hsg.relay.c2.C2Service;
import com.hsg.relay.c2.ProviderCapabilityRepository;
import com.hsg.relay.c2.ProviderRestrictionRepository;
import com.hsg.relay.c2.RegulatoryRule;
import com.hsg.relay.c2.RegulatoryRuleRepository;
import com.hsg.relay.domain.*;
import com.hsg.relay.nostro.*;
import com.hsg.relay.repo.*;
import com.hsg.relay.routing.C3ConditionConfig;
import com.hsg.relay.routing.C3ConditionConfigRepository;
import com.hsg.relay.routing.C4Service;
import com.hsg.relay.routing.RoutingConfig;
import com.hsg.relay.routing.RoutingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@Transactional
class ProviderManagementServiceTest {
    @Autowired
    ProviderManagementService service;
    @Autowired
    ProviderRepository providers;
    @Autowired
    RoutingService routing;
    @Autowired
    C2Service c2;
    @Autowired
    RuleAuditRepository audit;
    @Autowired
    AppetiteRepository appetites;
    @Autowired
    ProviderUsageRepository usages;
    @Autowired
    ProviderCapabilityRepository capabilities;
    @Autowired
    C4Service c4;
    @Autowired
    ClientExclusionRepository exclusions;
    @Autowired
    CaseApprovalRepository approvals;
    @Autowired
    ObjectMapper json;
    private static final ZoneId HK = ZoneId.of("Asia/Hong_Kong");

    ProviderManagementService.Input input(String code, String status, String channel, String bic, Integer priority, List<String> tags, Long version) {
        return input(code, status, channel, bic, true, priority, tags, version);
    }

    ProviderManagementService.Input input(String code, String status, String channel, String bic, boolean fundingCheckEnabled, Integer priority, List<String> tags, Long version) {
        return new ProviderManagementService.Input(code, "测试合作方", "OTHER_BANK", status, channel, fundingCheckEnabled, priority, bic, "HSG-NOSTRO", "GL-001", "ops.owner", LocalDate.now(ZoneId.of("Asia/Hong_Kong")).plusDays(20), tags, version);
    }

    private static ProviderManagementService.Check check(ProviderManagementService.View v, String key) {
        return v.checks().stream().filter(c -> c.key().equals(key)).findFirst().orElseThrow();
    }

    // 去掉路由配置里某合作方的全部余额行（「往来账余额与占用」）
    private void removeBalanceRowsOf(String code) {
        var cv = routing.config();
        routing.saveConfig(new RoutingService.ConfigView(cv.revision(),
                cv.config().withBalances(cv.config().balances().stream().filter(b -> !code.equals(b.provider())).toList())));
    }

    @Test
    void createsDraftAndSynchronizesC2TagsWithAudit() {
        var v = service.create(input("PROV-NEW", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), null));
        assertThat(v.provider().code).isEqualTo("PROV-NEW");
        assertThat(v.ready()).isFalse();
        assertThat(c2.providerCapabilities("PROV-NEW")).containsExactly("LOCAL_CLEARING");
        assertThat(service.history("PROV-NEW")).extracting(a -> a.objectType).contains("PROVIDER", "PROVIDER_CAPABILITY");
        assertThat(v.reviewStatus()).isEqualTo("DUE_SOON");
    }

    @Test
    void blocksLiveBeforeReferencesExist() {
        assertThatThrownBy(() -> service.create(input("PROV-NEW", "LIVE", "API", null, 20, List.of(), null))).hasMessageContaining("上线条件").hasMessageContaining("业务覆盖").hasMessageContaining("手续费").hasMessageContaining("业务准入").hasMessageContaining("头寸资金");
    }

    @Test
    void fundingCheckNeedsABalanceRowOnlyWhenTheFundingSwitchIsOn() {
        // 种子数据：PROV-W 的资金校验开关是关的，有 USD / AUD / SGD / KRW 四条余额行
        assertThat(check(service.get("PROV-W"), "funding").passed()).isTrue();
        removeBalanceRowsOf("PROV-W");
        var v = service.get("PROV-W");
        assertThat(v.checks()).extracting(ProviderManagementService.Check::label)
                .containsExactly("业务覆盖", "手续费", "业务准入", "头寸资金", "nostro 账号", "SWIFT BIC");
        assertThat(check(v, "funding").passed()).isTrue();
        // 打开资金校验开关：没有余额行就不齐备
        v = service.update("PROV-W", input("PROV-W", "NOT_LIVE", "API", null, true, 20, v.capabilityTags(), v.provider().version));
        assertThat(check(v, "funding").passed()).isFalse();
        // 在「往来账余额与占用」里补一条余额行后齐备
        c4.save(new C4Service.Save(routing.config().revision(), null, new RoutingConfig.Balance("PROV-W", "USD", new BigDecimal("1000"), BigDecimal.ZERO)));
        assertThat(check(service.get("PROV-W"), "funding").passed()).isTrue();
    }

    @Test
    void liveRequiresFundingPositionWhenTheFundingSwitchIsOn() {
        removeBalanceRowsOf("PROV-W");
        var v = service.get("PROV-W");
        // 其它条件齐备、只缺余额行：资金校验开启时拒绝保存为 LIVE，原因只列出「头寸资金」
        assertThatThrownBy(() -> service.update("PROV-W", input("PROV-W", "LIVE", "API", null, true, 20, v.capabilityTags(), v.provider().version)))
                .hasMessage("上线条件未齐备：头寸资金");
        // 资金校验关闭时不要求余额行
        var saved = service.update("PROV-W", input("PROV-W", "LIVE", "API", null, false, 20, v.capabilityTags(), v.provider().version));
        assertThat(check(saved, "funding").passed()).isTrue();
    }

    @Test
    void swiftBicRequiredAndFormatValidated() {
        assertThatThrownBy(() -> service.create(input("PROV-NEW", "NOT_LIVE", "SWIFT", null, 20, List.of(), null))).hasMessageContaining("BIC");
    }

    @Test
    void rejectsInvalidPriority() {
        assertThatThrownBy(() -> service.create(input("PROV-NEW", "NOT_LIVE", "API", null, 100, List.of(), null))).hasMessageContaining("1–99");
    }

    @Test
    void rejectsUnknownCapabilityTags() {
        assertThatThrownBy(() -> service.create(input("PROV-NEW", "NOT_LIVE", "API", null, 20, List.of("UNKNOWN"), null))).hasMessageContaining("标签无效");
    }

    @Test
    void liveReadyProviderSavesAndRecordsBeforeAfter() {
        var before = service.get("PROV-T1");
        long oldVersion = before.provider().version;
        var updated = service.update("PROV-T1", input("PROV-T1", "LIVE", "SWIFT", "CHASUS33", 12, before.capabilityTags(), before.provider().version));
        assertThat(updated.ready()).isTrue();
        assertThat(updated.provider().priority).isEqualTo(12);
        assertThat(updated.provider().version).isGreaterThan(oldVersion);
        var log = service.history("PROV-T1").get(0);
        assertThat(log.beforeJson).contains("T1 Bank");
        assertThat(log.afterJson).contains("测试合作方");
    }

    @Test
    void rejectsStaleVersion() {
        var v = service.create(input("PROV-NEW", "NOT_LIVE", "API", null, 20, List.of(), null));
        long original = v.provider().version;
        service.update("PROV-NEW", input("PROV-NEW", "NOT_LIVE", "API", null, 21, List.of(), original));
        assertThatThrownBy(() -> service.update("PROV-NEW", input("PROV-NEW", "NOT_LIVE", "API", null, 22, List.of(), original))).hasMessageContaining("版本");
    }

    // ---------- 改编码：引用这家合作方的配置全部同步到新编码 ----------

    @Autowired
    ProviderRestrictionRepository restrictions;
    @Autowired
    RegulatoryRuleRepository regulatory;
    @Autowired
    ScoreRuleConfigRepository scoreConfigs;
    @Autowired
    ScoreRuleVersionRepository scoreVersions;
    @Autowired
    C6RuleConfigRepository c6Configs;
    @Autowired
    C6RuleVersionRepository c6Versions;
    @Autowired
    C1ConditionConfigRepository c1Conditions;
    @Autowired
    C2ConditionConfigRepository c2Conditions;
    @Autowired
    C3ConditionConfigRepository c3Conditions;
    @Autowired
    NostroSyncConfigRepository syncConfigs;
    @Autowired
    NostroSnapshotRepository snapshots;
    @Autowired
    NostroSnapshotHistoryRepository snapshotHistory;
    @Autowired
    NostroSyncLogRepository syncLogs;
    @Autowired
    NostroReservationRepository reservations;
    @Autowired
    PlatformTransactionManager txManager;

    private Appetite appetite(String code, String doc, String conditionJson) {
        Appetite appetite = new Appetite();
        appetite.providerCode = code;
        appetite.flowCategory = "STANDARD";
        appetite.action = "ACCEPT";
        appetite.evidenceDocNo = doc;
        appetite.nextReviewDate = LocalDate.now(HK).plusYears(1);
        appetite.effectiveFrom = LocalDateTime.now(HK).minusDays(1);
        appetite.conditionJson = conditionJson;
        return appetites.save(appetite);
    }

    private static <T> List<T> append(List<T> rows, T row) {
        List<T> out = new ArrayList<>(rows);
        out.add(row);
        return out;
    }

    private static <V> Map<String, V> with(Map<String, V> rows, String key, V value) {
        Map<String, V> out = new LinkedHashMap<>(rows);
        out.put(key, value);
        return out;
    }

    // 新建一家合作方 PROV-REN，把每一类引用都挂上：数据库行、往来账、路由配置文档、评分 / C6 规则的草稿和已发布版本、各类条件树
    private long referenceEverywhere() {
        var created = service.create(input("PROV-REN", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), null));
        appetite("PROV-REN", "APP-REN-001", """
                {"logic":"AND","children":[{"field":"candidateProviderCode","operator":"IN","value":"PROV-REN,PROV-T1"},
                 {"type":"FUNCTION","functionCode":"providerApproved","operator":"EQ","value":true,
                  "arguments":{"providerCode":{"source":"CONSTANT","value":"PROV-REN"},"clientId":{"source":"TRANSACTION","fieldCode":"clientId"},
                               "rules":{"source":"PREDICATE","condition":{"type":"GROUP","logic":"AND","children":[{"type":"ELEMENT","field":"provider","operator":"EQ","value":"PROV-REN"}]}}}},
                 {"type":"FUNCTION","functionCode":"providerMtd","operator":"GT","value":0,"arguments":{"providerCode":"PROV-REN","flowCategory":"STANDARD"}}]}
                """);
        appetite("PROV-REN", "APP-REN-002", null);
        c2.saveRestriction(new C2Service.RestrictionInput(null, "PROV-REN", "CURRENCY", "KGS", true, null, LocalDateTime.now(HK).minusDays(1), null, "测试"));
        usages.save(new ProviderUsage("PROV-REN", "STANDARD", "2026-11", new BigDecimal("125.50")));
        LocalDateTime now = LocalDateTime.now(HK);
        exclusions.save(new ClientExclusion("C10002", "PROV-REN", "测试", now, null));
        approvals.save(new CaseApproval("C10002", "PROV-REN", "PSP", "APR-REN-001", now, now.plusMonths(1)));
        NostroSyncConfig syncConfig = new NostroSyncConfig("PROV-REN");
        syncConfig.syncEnabled = true;
        syncConfig.adapterCode = "DEMO_ROUTING_CONFIG";
        syncConfig.lastSyncStatus = "SUCCESS";
        syncConfigs.save(syncConfig);
        NostroSnapshot snapshot = new NostroSnapshot("PROV-REN", "ACC-REN", "USD");
        snapshot.balanceType = "AVAILABLE";
        snapshot.accountBalance = new BigDecimal("1000");
        snapshot.balanceAsOf = OffsetDateTime.now();
        snapshot.syncedAt = OffsetDateTime.now();
        snapshots.save(snapshot);
        snapshotHistory.save(new NostroSnapshotHistory(snapshot));
        syncLogs.save(new NostroSyncLog("PROV-REN", OffsetDateTime.now(), OffsetDateTime.now(), "SUCCESS", 1, null));
        reservations.save(new NostroReservation("PAY-REN-1", "PROV-REN", "ACC-REN", "USD", BigDecimal.ONE));
        var before = routing.config();
        RoutingConfig c = before.config();
        routing.saveConfig(new RoutingService.ConfigView(before.revision(), new RoutingConfig(c.hkdRates(),
                append(c.reaches(), new RoutingConfig.Reach("PROV-REN", "USD", "ALL", "ALL", List.of(), List.of("SHA"), "Asia/Hong_Kong", LocalTime.of(17, 0), 1,
                        BigDecimal.TEN, BigDecimal.TEN, List.of(), true)),
                append(c.balances(), new RoutingConfig.Balance("PROV-REN", "USD", new BigDecimal("1000"), BigDecimal.ZERO)),
                append(c.fees(), new RoutingConfig.Fee("PROV-REN", "USD", "SHA", "USD", new BigDecimal("10"), new BigDecimal("0.001"), new BigDecimal("10"),
                        new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO)),
                append(c.fxWindows(), new RoutingConfig.FxWindow("PROV-REN", "USD", "HKD", List.of("MON"), LocalTime.of(9, 0), LocalTime.of(17, 0), BigDecimal.ONE, BigDecimal.ONE, null)),
                append(c.preferences(), new RoutingConfig.Preference("PROV-REN", "ALL", "ALL", "ALL", null, null, "TRADE", "STANDARD", 10)),
                append(c.agreements(), new RoutingConfig.Agreement("PROV-REN", "AMOUNT", new BigDecimal("100000"))),
                c.weights(), with(c.todayUsd(), "PROV-REN", new BigDecimal("500")), with(c.monthUsd(), "PROV-REN", new BigDecimal("9000")),
                with(c.monthCount(), "PROV-REN", 3L), c.hongKongHolidays(), with(c.c9TargetMetrics(), "PROV-REN", "AMOUNT"))));
        // 评分规则：草稿和已发布版本各一份（适用合作方清单 + 条件叶子 + 嵌套条件）；名称里的编码整词替换，不是整词的不动
        ScoreRuleConfig score = new ScoreRuleConfig("C5-REN");
        score.draftJson = """
                {"ruleCode":"C5-REN","ruleType":"SCORE","matchMode":"FIRST_MATCH","scoreRange":{"min":0,"max":100},"groups":[
                 {"groupCode":"G1","name":"PROV-REN 专属","priority":1,"enabled":true,"providerScope":"SELECTED","providerCodes":["PROV-REN","PROV-T1"],
                  "condition":{"type":"FIELD","field":"candidateProviderCode","operator":"EQ","value":"PROV-REN"}},
                 {"groupCode":"G2","name":"其它","priority":2,"enabled":true,
                  "condition":{"type":"GROUP","logic":"OR","alias":"PROV-REN 大额","children":[{"type":"FIELD","field":"candidateProviderCode","operator":"IN","value":["PROV-REN"]},
                                                                         {"type":"FIELD","field":"transaction.paymentCurrency","operator":"EQ","value":"USD"}]}},
                 {"groupCode":"G3","name":"PROV-REN2 备用","priority":3,"enabled":true,
                  "condition":{"type":"FIELD","field":"amountUsd","operator":"GT","value":10000}}]}
                """;
        score.draftVersion = 3;
        scoreConfigs.save(score);
        String published = """
                {"ruleCode":"C5-REN","ruleType":"SCORE","matchMode":"FIRST_MATCH","groups":[
                 {"groupCode":"G1","name":"PROV-REN 专属","priority":1,"enabled":true,"providerCodes":["PROV-REN"],"condition":{"field":"candidateProviderCode","operator":"EQ","value":"PROV-REN"}}]}
                """;
        scoreVersions.save(new ScoreRuleVersion("C5-REN", 1, "SCORE", "FIRST_MATCH", published, LocalDateTime.now(HK).minusDays(1), LocalDateTime.now(HK).minusDays(1), "tester", "首次发布"));
        // C6 限额规则：范围里的合作方清单；ruleId / 名称 / 迁移来源快照不改
        C6RuleConfig c6 = new C6RuleConfig("C6-REN");
        c6.draftJson = """
                {"ruleCode":"C6-REN","ruleType":"FILTER","rules":[{"type":"GROUP","logic":"AND","alias":"PROV-REN 限额","ruleId":"C6-PROV-REN-USD-ALL-ALL","enabled":true,
                 "scope":{"providers":["PROV-REN"],"currency":"ALL","country":"ALL","region":"ALL","bics":[],"charges":[]},
                 "children":[{"type":"FIELD","field":"transactionAmountUsd","operator":"LTE","value":1000}],
                 "source":{"type":"REACH_ROW","reachIndex":0,"fingerprint":"ABCDEF","snapshot":{"provider":"PROV-REN","currency":"USD"}}}]}
                """;
        c6Configs.save(c6);
        c6Versions.save(new C6RuleVersion("C6-REN", 1, "FILTER", c6.draftJson, LocalDateTime.now(HK).minusDays(1), LocalDateTime.now(HK).minusDays(1), "tester", "发布"));
        // C1 / C2 / C3 全局条件、监管规则的条件和触发条件
        C1ConditionConfig c1Row = c1Conditions.findById(1L).orElseGet(C1ConditionConfig::new);
        c1Row.conditionJson = """
                {"type":"GROUP","logic":"AND","children":[{"type":"FIELD","field":"candidateProviderCode","operator":"EQ","value":"PROV-REN"}]}
                """;
        c1Conditions.save(c1Row);
        C2ConditionConfig c2Row = c2Conditions.findById(1L).orElseGet(C2ConditionConfig::new);
        c2Row.conditionJson = """
                {"logic":"OR","children":[{"field":"candidateProviderCode","operator":"NE","value":"PROV-REN"}]}
                """;
        c2Conditions.save(c2Row);
        C3ConditionConfig c3Row = c3Conditions.findById(1L).orElseGet(C3ConditionConfig::new);
        c3Row.conditionJson = """
                {"logic":"AND","children":[{"field":"ruleRow.provider","operator":"EQ","value":"PROV-REN"}]}
                """;
        c3Conditions.save(c3Row);
        // 监管规则：现行页面保存的是「币种 + 受益行国家」范围；旧版页面保存的自由条件树（和已下线的触发条件列）里可以有合作方编码
        c2.saveRegulatory(new C2Service.RegulatoryInput("REG-REN-001", "改编码测试规则", "C2", "GLOBAL", "USD", "US",
                new C2Service.Requirement("PROVIDER_CAPABILITY", List.of("LOCAL_CLEARING")), new C2Service.FailureAction("REG_RULE_NOT_MET"),
                true, null, LocalDateTime.now(HK).minusDays(1), null, "测试"));
        RegulatoryRule rule = regulatory.findById("REG-REN-001").orElseThrow();
        rule.conditionJson = """
                {"field":"candidateProviderCode","operator":"EQ","value":"PROV-REN"}
                """;
        rule.triggerConditionJson = """
                {"field":"candidateProviderCode","operator":"IN","value":"PROV-REN,PROV-HO"}
                """;
        regulatory.save(rule);
        return created.provider().version;
    }

    @Test
    void renamingAProviderMovesEveryReferenceToTheNewCode() throws Exception {
        long version = referenceEverywhere();
        long revision = routing.config().revision();
        // 保存前的预估：逐类计数，和实际同步的条数一致
        var impact = service.renameImpact("PROV-REN", "PROV-REN2");
        assertThat(impact).isEqualTo(new ProviderRenameService.Synced(1, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 4, 2, 2, 6));
        assertThat(impact.total()).isEqualTo(32);
        // 预估不改数据
        assertThat(providers.existsById("PROV-REN2")).isFalse();
        assertThat(routing.config().revision()).isEqualTo(revision);

        var renamed = service.update("PROV-REN", input("PROV-REN2", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), version));

        // 合作方行：旧编码没了，新编码接着旧版本号往下走
        assertThat(renamed.provider().code).isEqualTo("PROV-REN2");
        assertThat(renamed.provider().version).isEqualTo(version + 1);
        assertThat(renamed.provider().glCode).isNull();
        assertThat(renamed.ready()).isTrue();
        assertThat(providers.existsById("PROV-REN")).isFalse();
        assertThat(providers.findById("PROV-REN2").orElseThrow().version).isEqualTo(version + 1);
        // 数据库行全部改键
        assertThat(renamed.capabilityTags()).containsExactly("LOCAL_CLEARING");
        assertThat(capabilities.findByProviderCode("PROV-REN")).isEmpty();
        assertThat(appetites.findByProviderCode("PROV-REN")).isEmpty();
        assertThat(appetites.findByProviderCode("PROV-REN2")).hasSize(2);
        assertThat(c2.restrictions()).noneMatch(r -> r.providerCode.equals("PROV-REN"));
        assertThat(c2.restrictions()).filteredOn(r -> r.providerCode.equals("PROV-REN2")).hasSize(1);
        assertThat(usages.findByProviderCode("PROV-REN2")).extracting(u -> u.amountUsd).containsExactly(new BigDecimal("125.50"));
        assertThat(usages.findByProviderCode("PROV-REN")).isEmpty();
        assertThat(exclusions.findAll()).filteredOn(x -> x.providerCode.equals("PROV-REN2")).hasSize(1);
        assertThat(approvals.findAll()).filteredOn(x -> x.providerCode.equals("PROV-REN2")).extracting(x -> x.approvalReference).containsExactly("APR-REN-001");
        assertThat(reservations.findByPaymentIdAndProviderCodeAndNostroAccountIdAndCurrency("PAY-REN-1", "PROV-REN2", "ACC-REN", "USD")).isPresent();
        assertThat(reservations.findByPaymentIdAndProviderCodeAndNostroAccountIdAndCurrency("PAY-REN-1", "PROV-REN", "ACC-REN", "USD")).isEmpty();
        assertThat(snapshots.findByProviderCodeOrderByCurrencyAsc("PROV-REN2")).hasSize(1);
        assertThat(snapshots.findByProviderCodeOrderByCurrencyAsc("PROV-REN")).isEmpty();
        assertThat(snapshotHistory.findTop20ByProviderCodeOrderByIdDesc("PROV-REN2")).hasSize(1);
        assertThat(syncLogs.findTop20ByProviderCodeOrderByIdDesc("PROV-REN2")).hasSize(1);
        assertThat(syncConfigs.existsById("PROV-REN")).isFalse();
        NostroSyncConfig movedSyncConfig = syncConfigs.findById("PROV-REN2").orElseThrow();
        assertThat(movedSyncConfig.syncEnabled).isTrue();
        assertThat(movedSyncConfig.adapterCode).isEqualTo("DEMO_ROUTING_CONFIG");
        assertThat(movedSyncConfig.lastSyncStatus).isEqualTo("SUCCESS");
        // 路由配置文档：行改到新编码名下，其余行不变；以编码为键的累计和评分指标选择换了键；整体版本号 +1 且仍然合法
        var after = routing.config();
        assertThat(after.revision()).isEqualTo(revision + 1);
        RoutingConfig c = after.config();
        assertThat(c.reaches()).extracting(RoutingConfig.Reach::provider).filteredOn("PROV-REN"::equals).isEmpty();
        assertThat(c.reaches()).filteredOn(r -> r.provider().equals("PROV-REN2")).hasSize(1);
        assertThat(c.balances()).filteredOn(b -> b.provider().equals("PROV-REN2")).extracting(RoutingConfig.Balance::currency).containsExactly("USD");
        assertThat(c.fees()).filteredOn(f -> f.provider().equals("PROV-REN2")).hasSize(1);
        assertThat(c.fxWindows()).filteredOn(w -> w.provider().equals("PROV-REN2")).hasSize(1);
        assertThat(c.preferences()).filteredOn(p -> p.provider().equals("PROV-REN2")).extracting(RoutingConfig.Preference::points).containsExactly(10);
        assertThat(c.agreements()).filteredOn(a -> a.provider().equals("PROV-REN2")).hasSize(1);
        assertThat(c.todayUsd()).containsEntry("PROV-REN2", new BigDecimal("500")).doesNotContainKey("PROV-REN");
        assertThat(c.monthUsd()).containsKey("PROV-REN2");
        assertThat(c.monthCount()).containsEntry("PROV-REN2", 3L);
        assertThat(c.c9TargetMetrics()).containsEntry("PROV-REN2", "AMOUNT").doesNotContainKey("PROV-REN");
        routing.validateConfig(c);
        assertThat(json.writeValueAsString(c)).doesNotContain("\"PROV-REN\"");
        // 评分规则：草稿递增草稿版本号，已发布版本在备注里留痕；清单、条件叶子、嵌套条件、数组值都改了；
        // 名称里的编码整词替换（条件组别名同理），「PROV-REN2 备用」里的 PROV-REN 后面跟着数字、不是整词，不动
        ScoreRuleConfig score = scoreConfigs.findById("C5-REN").orElseThrow();
        var groups = json.readTree(score.draftJson).path("groups");
        assertThat(groups.get(0).path("name").asText()).isEqualTo("PROV-REN2 专属");
        assertThat(groups.get(0).path("groupCode").asText()).isEqualTo("G1");
        assertThat(groups.get(0).path("providerCodes")).extracting(JsonNode::asText).containsExactly("PROV-REN2", "PROV-T1");
        assertThat(groups.get(0).path("condition").path("value").asText()).isEqualTo("PROV-REN2");
        assertThat(groups.get(1).path("condition").path("alias").asText()).isEqualTo("PROV-REN2 大额");
        assertThat(groups.get(1).path("condition").path("children").get(0).path("value").get(0).asText()).isEqualTo("PROV-REN2");
        assertThat(groups.get(1).path("condition").path("children").get(1).path("value").asText()).isEqualTo("USD");
        assertThat(groups.get(2).path("name").asText()).isEqualTo("PROV-REN2 备用");
        assertThat(groups.get(2).path("condition").path("value").asInt()).isEqualTo(10000);
        assertThat(score.draftVersion).isEqualTo(4);
        assertThat(score.draftUpdatedBy).isEqualTo("system");
        ScoreRuleVersion published = scoreVersions.findByRuleCodeAndVersion("C5-REN", 1).orElseThrow();
        assertThat(published.payloadJson).contains("\"PROV-REN2 专属\"").contains("\"PROV-REN2\"").doesNotContain("\"PROV-REN\"");
        assertThat(published.note).isEqualTo("首次发布；系统同步：合作方编码 PROV-REN → PROV-REN2");
        // C6 限额规则：范围清单和名称改了；规则 ID（标识符）和迁移来源快照（历史）保留
        C6RuleConfig c6 = c6Configs.findById("C6-REN").orElseThrow();
        assertThat(c6.draftVersion).isEqualTo(2);
        var c6Rule = json.readTree(c6.draftJson).path("rules").get(0);
        assertThat(c6Rule.path("scope").path("providers").get(0).asText()).isEqualTo("PROV-REN2");
        assertThat(c6Rule.path("alias").asText()).isEqualTo("PROV-REN2 限额");
        assertThat(c6Rule.path("ruleId").asText()).isEqualTo("C6-PROV-REN-USD-ALL-ALL");
        assertThat(c6Rule.path("source").path("snapshot").path("provider").asText()).isEqualTo("PROV-REN");
        assertThat(c6Versions.findByRuleCodeAndVersion("C6-REN", 1).orElseThrow().note).isEqualTo("发布；系统同步：合作方编码 PROV-REN → PROV-REN2");
        // 条件树：全局条件递增版本号；准入规则附加条件里的叶子、函数常量参数（映射写法和直接写字面量）、集合谓词都改了，路径参数不改
        assertThat(c1Conditions.findById(1L).orElseThrow().conditionJson).contains("\"value\":\"PROV-REN2\"");
        assertThat(c1Conditions.findById(1L).orElseThrow().versionNo).isEqualTo(2);
        assertThat(c2Conditions.findById(1L).orElseThrow().conditionJson).contains("\"value\":\"PROV-REN2\"");
        assertThat(c3Conditions.findById(1L).orElseThrow().conditionJson).contains("\"value\":\"PROV-REN2\"");
        Appetite conditioned = appetites.findByProviderCode("PROV-REN2").stream().filter(a -> a.evidenceDocNo.equals("APP-REN-001")).findFirst().orElseThrow();
        assertThat(conditioned.versionNo).isEqualTo(2);
        var leaves = json.readTree(conditioned.conditionJson).path("children");
        assertThat(leaves.get(0).path("value").asText()).isEqualTo("PROV-REN2,PROV-T1");
        assertThat(leaves.get(1).path("arguments").path("providerCode").path("value").asText()).isEqualTo("PROV-REN2");
        assertThat(leaves.get(1).path("arguments").path("clientId").path("fieldCode").asText()).isEqualTo("clientId");
        assertThat(leaves.get(1).path("arguments").path("rules").path("condition").path("children").get(0).path("value").asText()).isEqualTo("PROV-REN2");
        assertThat(leaves.get(2).path("arguments").path("providerCode").asText()).isEqualTo("PROV-REN2");
        assertThat(leaves.get(2).path("arguments").path("flowCategory").asText()).isEqualTo("STANDARD");
        assertThat(appetites.findByProviderCode("PROV-REN2").stream().filter(a -> a.evidenceDocNo.equals("APP-REN-002")).findFirst().orElseThrow().versionNo).isEqualTo(1);
        RegulatoryRule rule = regulatory.findById("REG-REN-001").orElseThrow();
        assertThat(rule.conditionJson).contains("\"PROV-REN2\"");
        assertThat(rule.triggerConditionJson).contains("\"value\":\"PROV-REN2,PROV-HO\"");
        assertThat(rule.versionNo).isEqualTo(2);
        // 审计：RENAME（变更前是旧编码的视图）+ RENAME_SYNC（同步了什么）+ 每份被改写的规则各一条 PROVIDER_RENAME；旧编码留在审计里
        var rename = audit.findAll().stream().filter(a -> a.objectType.equals("PROVIDER") && a.operation.equals("RENAME")).toList();
        assertThat(rename).hasSize(1);
        assertThat(rename.get(0).objectId).isEqualTo("PROV-REN2");
        assertThat(rename.get(0).beforeJson).contains("\"code\":\"PROV-REN\"").doesNotContain("\"code\":\"PROV-REN2\"");
        assertThat(rename.get(0).afterJson).contains("\"code\":\"PROV-REN2\"").doesNotContain("\"code\":\"PROV-REN\"");
        var sync = audit.findAll().stream().filter(a -> a.objectType.equals("PROVIDER") && a.operation.equals("RENAME_SYNC")).toList();
        assertThat(sync).hasSize(1);
        assertThat(sync.get(0).operatorName).isEqualTo("system");
        assertThat(sync.get(0).afterJson).contains("\"from\":\"PROV-REN\"").contains("\"to\":\"PROV-REN2\"").contains("\"scoreRules\":2").contains("\"conditions\":6");
        assertThat(audit.findAll().stream().filter(a -> a.operation.equals("PROVIDER_RENAME")).toList())
                .extracting(a -> a.objectType + ":" + a.objectId)
                .containsExactlyInAnyOrder("SCORE_RULE:C5-REN", "SCORE_RULE:C5-REN", "C6_RULE:C6-REN", "C6_RULE:C6-REN", "APPETITE:" + conditioned.id, "REGULATORY:REG-REN-001");
    }

    @Test
    void renamingIsRepeatableAndHistoryFollowsTheRenameChain() {
        long version = referenceEverywhere();
        service.update("PROV-REN", input("PROV-REN2", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), version));
        long second = providers.findById("PROV-REN2").orElseThrow().version;
        // 再改一次：所有引用跟着从第二个编码改到第三个
        var renamed = service.update("PROV-REN2", input("PROV-REN3", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), second));
        assertThat(renamed.provider().version).isEqualTo(second + 1);
        assertThat(providers.existsById("PROV-REN2")).isFalse();
        assertThat(capabilities.findByProviderCode("PROV-REN3")).hasSize(1);
        assertThat(appetites.findByProviderCode("PROV-REN3")).hasSize(2);
        assertThat(routing.config().config().reaches()).noneMatch(r -> r.provider().equals("PROV-REN2"));
        assertThat(routing.config().config().todayUsd()).containsKey("PROV-REN3").doesNotContainKey("PROV-REN2");
        assertThat(scoreConfigs.findById("C5-REN").orElseThrow().draftVersion).isEqualTo(5);
        assertThat(scoreVersions.findByRuleCodeAndVersion("C5-REN", 1).orElseThrow().payloadJson).contains("\"PROV-REN3\"");
        assertThat(syncConfigs.existsById("PROV-REN3")).isTrue();
        // 历史从当前编码往前接：两次改编码都在，建立时的记录也都在；旧编码不再是合作方
        assertThat(service.history("PROV-REN3")).extracting(a -> a.objectType + ":" + a.operation)
                .contains("PROVIDER:RENAME", "PROVIDER:RENAME_SYNC", "PROVIDER:CREATE", "PROVIDER_CAPABILITY:UPDATE");
        assertThat(service.history("PROV-REN3").stream().filter(a -> a.objectType.equals("PROVIDER")).map(a -> a.objectId + " " + a.operation).toList())
                .containsExactly("PROV-REN3 RENAME_SYNC", "PROV-REN3 RENAME", "PROV-REN2 RENAME_SYNC", "PROV-REN2 RENAME", "PROV-REN CREATE");
        assertThatThrownBy(() -> service.history("PROV-REN2")).hasMessageContaining("不存在");
        // 没有其它改编码的合作方，历史里不会混进别人的记录
        assertThat(service.history("PROV-T1")).noneMatch(a -> a.operation.equals("RENAME"));
    }

    @Test
    void renameIsRejectedForUsedReservedOrInvalidCodesAndChangesNothing() {
        var v = service.get("PROV-T1");
        long version = v.provider().version, revision = routing.config().revision();
        assertThatThrownBy(() -> service.update("PROV-T1", input("PROV-HO", "LIVE", "SWIFT", "CHASUS33", 12, v.capabilityTags(), version))).hasMessageContaining("已存在");
        assertThatThrownBy(() -> service.update("PROV-T1", input("TREASURY", "LIVE", "SWIFT", "CHASUS33", 12, v.capabilityTags(), version))).hasMessageContaining("TREASURY");
        assertThatThrownBy(() -> service.update("PROV-T1", input("prov-new", "LIVE", "SWIFT", "CHASUS33", 12, v.capabilityTags(), version))).hasMessageContaining("1–16位");
        assertThatThrownBy(() -> service.update("PROV-T1", input("PROV-T1X", "LIVE", "SWIFT", "CHASUS33", 12, v.capabilityTags(), version + 1))).hasMessageContaining("版本");
        assertThatThrownBy(() -> service.renameImpact("PROV-T1", "PROV-HO")).hasMessageContaining("已存在");
        assertThatThrownBy(() -> service.renameImpact("PROV-T1", "TREASURY")).hasMessageContaining("TREASURY");
        assertThatThrownBy(() -> service.renameImpact("PROV-T1", "PROV T1")).hasMessageContaining("1–16位");
        assertThatThrownBy(() -> service.renameImpact("PROV-MISSING", "PROV-T1X")).hasMessageContaining("不存在");
        assertThat(providers.existsById("PROV-T1")).isTrue();
        assertThat(providers.existsById("PROV-T1X")).isFalse();
        assertThat(capabilities.findByProviderCode("PROV-T1")).hasSize(v.capabilityTags().size());
        assertThat(routing.config().revision()).isEqualTo(revision);
        assertThat(audit.findAll()).noneMatch(a -> a.operation.equals("RENAME"));
    }

    // 编码最长 16 位：新增和改编码同一口径；16 位编码在每一类引用里都放得下
    @Test
    void codeMayBeUpTo16CharactersForCreateAndRename() throws Exception {
        String sixteen = "PROV-12345678901", target = "PROV-ABCDEFGHIJK", seventeen = "PROV-123456789012";
        assertThat(sixteen).hasSize(16);
        assertThat(target).hasSize(16);
        assertThat(seventeen).hasSize(17);
        // 新增：16 位可以建立，能力标签行按新编码落库；17 位拒绝
        var v = service.create(input(sixteen, "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), null));
        assertThat(v.provider().code).isEqualTo(sixteen);
        assertThat(capabilities.findByProviderCode(sixteen)).hasSize(1);
        assertThat(service.history(sixteen).stream().filter(a -> a.objectType.equals("PROVIDER")).map(a -> a.objectId + " " + a.operation).toList())
                .containsExactly(sixteen + " CREATE");
        assertThatThrownBy(() -> service.create(input(seventeen, "NOT_LIVE", "API", null, 20, List.of(), null))).hasMessageContaining("1–16位");
        assertThat(providers.existsById(seventeen)).isFalse();
        // 改编码：挂满引用的合作方改成 16 位编码，每一类引用都改到新编码名下（列宽不够会在这里报错）
        long version = referenceEverywhere();
        assertThat(service.renameImpact("PROV-REN", target)).isEqualTo(new ProviderRenameService.Synced(1, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 4, 2, 2, 6));
        var renamed = service.update("PROV-REN", input(target, "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), version));
        assertThat(renamed.provider().code).isEqualTo(target);
        assertThat(providers.existsById("PROV-REN")).isFalse();
        assertThat(capabilities.findByProviderCode(target)).hasSize(1);
        assertThat(appetites.findByProviderCode(target)).hasSize(2);
        assertThat(restrictions.findByProviderCode(target)).hasSize(1);
        assertThat(usages.findByProviderCode(target)).hasSize(1);
        assertThat(exclusions.findAll()).filteredOn(x -> x.providerCode.equals(target)).hasSize(1);
        assertThat(approvals.findAll()).filteredOn(x -> x.providerCode.equals(target)).hasSize(1);
        assertThat(syncConfigs.existsById(target)).isTrue();
        assertThat(snapshots.findByProviderCodeOrderByCurrencyAsc(target)).hasSize(1);
        assertThat(snapshotHistory.findTop20ByProviderCodeOrderByIdDesc(target)).hasSize(1);
        assertThat(syncLogs.findTop20ByProviderCodeOrderByIdDesc(target)).hasSize(1);
        assertThat(reservations.findByPaymentIdAndProviderCodeAndNostroAccountIdAndCurrency("PAY-REN-1", target, "ACC-REN", "USD")).isPresent();
        var c = routing.config().config();
        assertThat(c.reaches()).filteredOn(r -> r.provider().equals(target)).hasSize(1);
        assertThat(c.todayUsd()).containsKey(target);
        assertThat(json.writeValueAsString(c)).doesNotContain("\"PROV-REN\"");
        assertThat(scoreVersions.findByRuleCodeAndVersion("C5-REN", 1).orElseThrow().payloadJson).contains("\"" + target + "\"").doesNotContain("\"PROV-REN\"");
        assertThat(c6Configs.findById("C6-REN").orElseThrow().draftJson).contains("\"providers\":[\"" + target + "\"]");
        assertThat(service.history(target).stream().filter(a -> a.objectType.equals("PROVIDER")).map(a -> a.objectId + " " + a.operation).toList())
                .containsExactly(target + " RENAME_SYNC", target + " RENAME", "PROV-REN CREATE");
        // 17 位：预估和保存两处都拒绝，编码和配置不变
        assertThatThrownBy(() -> service.renameImpact(target, seventeen)).hasMessageContaining("1–16位");
        assertThatThrownBy(() -> service.update(target, input(seventeen, "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), renamed.provider().version)))
                .hasMessageContaining("1–16位");
        assertThat(providers.existsById(target)).isTrue();
        assertThat(providers.existsById(seventeen)).isFalse();
        assertThat(capabilities.findByProviderCode(target)).hasSize(1);
    }

    @Test
    void failedRenameRollsBackEverything() {
        // 改编码是一个事务：上线检查在迁移引用之后才做，它不通过时新编码行、改键的子表行、改写过的配置文档和规则全部回滚
        long version = providers.findById("PROV-T1").orElseThrow().version;
        long revision = routing.config().revision();
        int c6Version = c6Configs.findById("C6").map(c -> c.draftVersion).orElse(0);
        var tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // LIVE 但没有 nostro 账号：上线条件不齐备
        assertThatThrownBy(() -> tx.execute(status -> service.update("PROV-T1", new ProviderManagementService.Input("PROV-T1X", "T1 Bank", "TIER1_BANK",
                "LIVE", "SWIFT", true, 12, "CHASUS33", null, null, null, null, c2.providerCapabilities("PROV-T1"), version))))
                .hasMessageContaining("上线条件").hasMessageContaining("nostro");
        assertThat(providers.existsById("PROV-T1")).isTrue();
        assertThat(providers.existsById("PROV-T1X")).isFalse();
        assertThat(providers.findById("PROV-T1").orElseThrow().version).isEqualTo(version);
        assertThat(appetites.findByProviderCode("PROV-T1")).hasSize(3);
        assertThat(appetites.findByProviderCode("PROV-T1X")).isEmpty();
        assertThat(capabilities.findByProviderCode("PROV-T1X")).isEmpty();
        assertThat(routing.config().revision()).isEqualTo(revision);
        assertThat(c6Configs.findById("C6").orElseThrow().draftVersion).isEqualTo(c6Version);
        assertThat(audit.findAll()).noneMatch(a -> a.objectId.equals("PROV-T1X"));
    }

    @Test
    void renameWaitsForARunningNostroSync() {
        long version = referenceEverywhere();
        // 同步租约未过期：同步结束时会把旧编码的配置行写回来，所以拒绝改编码，且不动任何数据
        NostroSyncConfig config = syncConfigs.findById("PROV-REN").orElseThrow();
        config.leaseUntil = OffsetDateTime.now().plusMinutes(5);
        config.leaseOwner = "sync-job";
        syncConfigs.saveAndFlush(config);
        assertThatThrownBy(() -> service.renameImpact("PROV-REN", "PROV-REN2")).hasMessageContaining("同步正在执行");
        assertThatThrownBy(() -> service.update("PROV-REN", input("PROV-REN2", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), version)))
                .hasMessageContaining("同步正在执行");
        assertThat(providers.existsById("PROV-REN")).isTrue();
        assertThat(providers.existsById("PROV-REN2")).isFalse();
        assertThat(routing.config().config().reaches()).anyMatch(r -> r.provider().equals("PROV-REN"));
        // 租约过期后可以改：配置行迁到新编码，运行状态字段原样带过去
        config = syncConfigs.findById("PROV-REN").orElseThrow();
        config.leaseUntil = OffsetDateTime.now().minusMinutes(5);
        syncConfigs.saveAndFlush(config);
        service.update("PROV-REN", input("PROV-REN2", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), version));
        assertThat(syncConfigs.findById("PROV-REN2").orElseThrow().leaseOwner).isEqualTo("sync-job");
    }

    @Test
    void renamingASeededProviderKeepsRoutingAndMigratedRulesConsistent() throws Exception {
        var before = service.get("PROV-T1");
        long revision = routing.config().revision();
        int c6Version = c6Configs.findById("C6").orElseThrow().draftVersion;
        var impact = service.renameImpact("PROV-T1", "PROV-AA1");
        // 种子数据：2 项能力标签、3 条准入、1 条 MTD；覆盖 / 余额 / 手续费各 5 行、偏好 1 行、履约协议 1 行、三项累计；C8 评分规则（草稿 + 已发布 v1）
        // 里从偏好迁来的评分组，和启动时从覆盖行迁出的 C6 草稿
        assertThat(impact).isEqualTo(new ProviderRenameService.Synced(2, 3, 0, 1, 0, 0, 0, 0, 0, 0, 0, 5, 5, 5, 0, 1, 1, 3, 2, 1, 0));

        var renamed = service.update("PROV-T1", input("PROV-AA1", "LIVE", "SWIFT", "CHASUS33", 12, before.capabilityTags(), before.provider().version));

        assertThat(renamed.provider().code).isEqualTo("PROV-AA1");
        assertThat(renamed.ready()).isTrue();
        var c = routing.config().config();
        assertThat(routing.config().revision()).isEqualTo(revision + 1);
        assertThat(json.writeValueAsString(c)).doesNotContain("\"PROV-T1\"");
        // 迁移生成的 C6 草稿：范围清单和名称换成新编码，仍是「迁移生成」（再次迁移时从改过编码的覆盖行重新生成，结果一致）；
        // 规则 ID（标识符）和迁移来源快照（历史）保留旧编码
        C6RuleConfig c6 = c6Configs.findById("C6").orElseThrow();
        assertThat(c6.draftJson).contains("\"providers\":[\"PROV-AA1\"]", "\"name\":\"PROV-AA1 USD/ALL/ALL 限额\"")
                .doesNotContain("\"providers\":[\"PROV-T1\"]", "\"PROV-T1 USD/ALL/ALL 限额\"");
        assertThat(c6.draftJson).contains("\"ruleId\":\"C6-PROV-T1-USD-ALL-ALL-");
        assertThat(c6.draftVersion).isEqualTo(c6Version + 1);
        assertThat(c6.draftMigrated).isTrue();
        // C8 评分规则：从偏好迁来的评分组，名称和适用合作方换成新编码，评分组编码不变；已发布 v1 的备注留痕
        ScoreRuleConfig c8 = scoreConfigs.findById("C8").orElseThrow();
        assertThat(c8.draftJson).contains("\"name\":\"PROV-AA1 偏好 #1（自合作方偏好迁移）\"", "\"groupCode\":\"C8-LEGACY-1\"")
                .doesNotContain("\"PROV-T1\"");
        var c8v1 = scoreVersions.findByRuleCodeAndVersion("C8", 1).orElseThrow();
        assertThat(c8v1.payloadJson).contains("\"PROV-AA1 偏好 #1（自合作方偏好迁移）\"").doesNotContain("\"PROV-T1\"");
        assertThat(c8v1.note).endsWith("系统同步：合作方编码 PROV-T1 → PROV-AA1");
        // 路由照常：候选里是新编码
        var candidates = routing.simulate(standardRequest()).candidates();
        assertThat(candidates).extracting(c2 -> c2.providerCode).contains("PROV-AA1").doesNotContain("PROV-T1");
        assertThat(c2.providerCapabilities("PROV-AA1")).isEqualTo(before.capabilityTags());
        assertThat(service.history("PROV-AA1").get(0).operation).isEqualTo("RENAME_SYNC");
    }

    @Test
    void notLiveProviderExcludedAndIncludeProvidersLimitsSimulationToThoseProviders() throws Exception {
        var p = providers.findById("PROV-W").orElseThrow();
        var v = service.update("PROV-W", input("PROV-W", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), p.version));
        ObjectNode req = (ObjectNode) json.readTree("""
                {"paymentId":"PROVIDER-TEST","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                 "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                 "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                 "requestedValueDate":"2026-11-20","at":"2026-11-20T10:00:00+08:00"}
                """);
        assertThat(routing.simulate(json.convertValue(req, RoutingService.Request.class)).candidates()).extracting(c -> c.providerCode).doesNotContain("PROV-W");
        // includeProviders 有值：只校验这些合作方（未上线也参与），其他合作方全部忽略
        req.putArray("includeProviders").add("PROV-W");
        assertThat(routing.simulate(json.convertValue(req, RoutingService.Request.class)).candidates()).extracting(c -> c.providerCode)
                .isNotEmpty().containsExactly("PROV-W");
    }

    @Test
    void deletingASeededProviderRemovesItsRoutingRowsAndLeavesTheRestOfTheConfigIntact() throws Exception {
        String code = "PROV-T1";
        var before = routing.config();
        var impact = service.impact(code);
        assertThat(impact.reaches()).isEqualTo(before.config().reaches().stream().filter(r -> r.provider().equals(code)).count());
        assertThat(impact.fees()).isEqualTo(before.config().fees().stream().filter(f -> f.provider().equals(code)).count());
        assertThat(impact.appetites()).isEqualTo(3);
        assertThat(impact.usages()).isEqualTo(1);

        service.delete(code, providers.findById(code).orElseThrow().version);

        assertThat(providers.existsById(code)).isFalse();
        var after = routing.config();
        assertThat(after.revision()).isEqualTo(before.revision() + 1);
        assertThat(after.config().reaches()).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(otherProviders(before.config().reaches(), RoutingConfig.Reach::provider, code));
        assertThat(after.config().balances()).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(otherProviders(before.config().balances(), RoutingConfig.Balance::provider, code));
        assertThat(after.config().fees()).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(otherProviders(before.config().fees(), RoutingConfig.Fee::provider, code));
        assertThat(after.config().fxWindows()).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(otherProviders(before.config().fxWindows(), RoutingConfig.FxWindow::provider, code));
        assertThat(after.config().preferences()).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(otherProviders(before.config().preferences(), RoutingConfig.Preference::provider, code));
        assertThat(after.config().agreements()).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(otherProviders(before.config().agreements(), RoutingConfig.Agreement::provider, code));
        assertThat(after.config().todayUsd().keySet()).containsExactlyInAnyOrderElementsOf(otherKeys(before.config().todayUsd(), code));
        assertThat(after.config().monthUsd().keySet()).containsExactlyInAnyOrderElementsOf(otherKeys(before.config().monthUsd(), code));
        assertThat(after.config().monthCount().keySet()).containsExactlyInAnyOrderElementsOf(otherKeys(before.config().monthCount(), code));
        // 剩余配置仍然合法：各路由配置页照常保存；试算不再出现该合作方
        routing.validateConfig(after.config());
        assertThat(routing.simulate(standardRequest()).candidates()).extracting(c -> c.providerCode).doesNotContain(code);
    }

    @Test
    void deleteCascadesOwnedRowsKeepsClientRecordsAndSnapshotsWhatWasRemoved() {
        var created = service.create(input("PROV-DEL", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), null));
        Appetite appetite = new Appetite();
        appetite.providerCode = "PROV-DEL";
        appetite.flowCategory = "STANDARD";
        appetite.action = "ACCEPT";
        appetite.evidenceDocNo = "APP-DEL-001";
        appetite.nextReviewDate = LocalDate.now(HK).plusYears(1);
        appetite.effectiveFrom = LocalDateTime.now(HK).minusDays(1);
        appetites.save(appetite);
        c2.saveRestriction(new C2Service.RestrictionInput(null, "PROV-DEL", "CURRENCY", "KGS", true, null, LocalDateTime.now(HK).minusDays(1), null, "测试"));
        usages.save(new ProviderUsage("PROV-DEL", "STANDARD", "2026-11", new BigDecimal("125.50")));
        LocalDateTime now = LocalDateTime.now(HK);
        var exclusion = exclusions.save(new ClientExclusion("C10002", "PROV-DEL", "测试", now, null));
        var approval = approvals.save(new CaseApproval("C10002", "PROV-DEL", "PSP", "APR-DEL-001", now, now.plusMonths(1)));
        long revision = routing.config().revision();

        assertThat(service.impact("PROV-DEL")).isEqualTo(new ProviderManagementService.Impact(1, 1, 1, 1, 0, 0, 0, 0, 0, 0));

        service.delete("PROV-DEL", created.provider().version);

        assertThat(providers.existsById("PROV-DEL")).isFalse();
        assertThat(appetites.findByProviderCode("PROV-DEL")).isEmpty();
        assertThat(capabilities.findByProviderCode("PROV-DEL")).isEmpty();
        assertThat(usages.findByProviderCode("PROV-DEL")).isEmpty();
        assertThat(c2.restrictions()).noneMatch(r -> r.providerCode.equals("PROV-DEL"));
        assertThat(routing.config().revision()).isEqualTo(revision);
        assertThat(exclusions.existsById(exclusion.id)).isTrue();
        assertThat(approvals.existsById(approval.id)).isTrue();
        var log = audit.findAll().stream().filter(a -> a.objectType.equals("PROVIDER") && a.objectId.equals("PROV-DEL") && a.operation.equals("DELETE")).toList();
        assertThat(log).hasSize(1);
        assertThat(log.get(0).beforeJson).contains("PROV-DEL").contains("LOCAL_CLEARING").contains("APP-DEL-001").contains("KGS").contains("125.50");
        assertThat(log.get(0).afterJson).isNull();
        assertThatThrownBy(() -> service.history("PROV-DEL")).hasMessageContaining("不存在");
    }

    @Test
    void deleteRequiresTheCurrentVersionAndRemovesNothingOtherwise() {
        var created = service.create(input("PROV-DEL", "NOT_LIVE", "API", null, 20, List.of("LOCAL_CLEARING"), null));
        assertThatThrownBy(() -> service.delete("PROV-DEL", null)).hasMessageContaining("版本");
        assertThatThrownBy(() -> service.delete("PROV-DEL", created.provider().version + 1)).hasMessageContaining("版本");
        assertThat(providers.existsById("PROV-DEL")).isTrue();
        assertThat(capabilities.findByProviderCode("PROV-DEL")).hasSize(1);
        assertThatThrownBy(() -> service.delete("PROV-MISSING", 0L)).hasMessageContaining("不存在");
        assertThatThrownBy(() -> service.impact("PROV-MISSING")).hasMessageContaining("不存在");

        service.delete("PROV-DEL", created.provider().version);

        assertThat(providers.existsById("PROV-DEL")).isFalse();
        assertThat(capabilities.findByProviderCode("PROV-DEL")).isEmpty();
    }

    private RoutingService.Request standardRequest() throws Exception {
        return json.convertValue(json.readTree("""
                {"paymentId":"PROVIDER-TEST","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                 "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                 "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                 "requestedValueDate":"2026-11-20","at":"2026-11-20T10:00:00+08:00"}
                """), RoutingService.Request.class);
    }

    private static <T> List<T> otherProviders(List<T> rows, Function<T, String> provider, String code) {
        return rows.stream().filter(r -> !code.equals(provider.apply(r))).toList();
    }

    private static Set<String> otherKeys(Map<String, ?> rows, String code) {
        return rows.keySet().stream().filter(k -> !code.equals(k)).collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void overdueReviewIsFlagged() {
        var p = providers.findById("PROV-W").orElseThrow();
        p.appetiteReviewDate = LocalDate.now(ZoneId.of("Asia/Hong_Kong")).minusDays(1);
        providers.saveAndFlush(p);
        assertThat(service.get("PROV-W").reviewStatus()).isEqualTo("OVERDUE");
    }
}
