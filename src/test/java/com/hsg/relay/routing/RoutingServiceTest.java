package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsg.relay.api.FieldMetadataController;
import com.hsg.relay.repo.*;
import com.hsg.relay.service.C1Service;
import com.hsg.relay.service.CheckSwitchService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@Transactional
class RoutingServiceTest {
    @Autowired
    RoutingService service;
    @Autowired
    ObjectMapper json;
    @Autowired
    ProviderRepository providers;
    @Autowired
    AppetiteRepository appetites;
    @Autowired
    FieldMetadataController metadata;
    @Autowired
    CheckSwitchService checkSwitches;
    ObjectNode req;

    @BeforeEach
    void setup() throws Exception {
        req = (ObjectNode) json.readTree("""
                {"paymentId":"TEST-1","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                "requestedValueDate":"2026-11-20","at":"2026-11-20T10:00:00+08:00"}
                """);
    }

    RoutingService.Result run() {
        return service.simulate(json.convertValue(req, RoutingService.Request.class));
    }

    RoutingService.Candidate candidate(RoutingService.Result r, String p) {
        return r.candidates().stream().filter(c -> c.providerCode.equals(p)).findFirst().orElseThrow();
    }

    ObjectNode config() {
        return json.valueToTree(service.config().config());
    }

    void save(ObjectNode cfg) {
        service.saveConfig(new RoutingService.ConfigView(service.config().revision(), json.convertValue(cfg, RoutingConfig.class)));
    }

    @Test
    void defaultConfigIsValid() {
        service.validateConfig(service.config().config());
    }

    @Test
    void routesAndPersistsWithoutReserving() {
        var before = service.config();
        var r = run();
        assertThat(r.result()).isEqualTo("ROUTE");
        assertThat(r.route().rank).isEqualTo(1);
        assertThat(r.alternatives()).hasSize(1);
        assertThat(r.candidates()).hasSize(4);
        assertThat(service.decision(r.decisionId()).toString()).contains("TEST-1");
        assertThat(service.config()).isEqualTo(before);
    }

    @Test
    void persistedDecisionIsAvailableFromCheckResultHistory() {
        var result = run();
        assertThat(service.checkResults(200)).anySatisfy(row -> {
            assertThat(row.decisionId()).isEqualTo(result.decisionId());
            assertThat(row.paymentId()).isEqualTo("TEST-1");
            assertThat(row.clientId()).isEqualTo("C10002");
            assertThat(row.result()).isEqualTo(result.result());
            assertThat(row.candidateCount()).isEqualTo(result.candidates().size());
        });
        assertThat(service.decision(result.decisionId()).toString())
                .contains("\"request\"")
                .contains("\"response\"")
                .contains("\"candidates\"")
                .contains("\"checks\"");
    }

    @Test
    void allFiltersRunEvenAfterC1Failure() {
        var c = candidate(run(), "PROV-GD");
        assertThat(c.checks).extracting(RoutingService.Check::code).containsExactly("C1", "C2", "C3", "C4", "C6", "C10");
        assertThat(c.checks).filteredOn(x -> !x.passed()).extracting(RoutingService.Check::code).contains("C1", "C3");
    }

    @Test
    void stageSwitchesSkipOnlyTheirOwnFilters() {
        assertThat(checkSwitches.get("C1").enabled()).isTrue();
        for (String code : List.of("C1", "C2", "C3", "C4", "C6", "C10"))
            checkSwitches.save(code, false);

        var candidate = candidate(run(), "PROV-GD");
        assertThat(candidate.checks).allSatisfy(check -> {
            assertThat(check.passed()).isTrue();
            assertThat(check.reasons()).isEmpty();
        });
        assertThat(candidate.checks.get(0).detail().toString()).contains("SKIPPED");
        assertThat(candidate.checks.get(2).detail().toString()).contains("SKIPPED");
        assertThat(checkSwitches.get("C4").enabled()).isFalse();
        checkSwitches.save("C3", true);
        assertThat(candidate(run(), "PROV-GD").checks).filteredOn(check -> check.code().equals("C3"))
                .allSatisfy(check -> assertThat(check.reasons()).contains("NO_REACH"));
    }

    @Test
    void invalidRequestHasNoCandidates() {
        req.put("amount", -1);
        assertThat(run().reasonCode()).isEqualTo("INVALID_REQUEST");
        assertThat(run().candidates()).isEmpty();
    }

    @Test
    void requestFlowCategoryDrivesC1InsteadOfClientProfile() {
        // C10002 档案流转类别 STANDARD：没有上送时按档案判断，PROV-T1 的 STANDARD 规则是 ACCEPT
        var fromProfile = candidate(run(), "PROV-T1").checks.get(0);
        assertThat(fromProfile.code()).isEqualTo("C1");
        assertThat(fromProfile.passed()).isTrue();
        assertThat(fromProfile.detail().toString()).contains("4. 规则匹配 STANDARD").contains("流转类别读取客户档案");

        // 上送 PSP：C1 按 PSP 判断（PROV-T1 的 PSP 规则是 EXCLUDE、PROV-W 没有 PSP 规则），页面上的「流转类别」不再被忽略
        req.put("flowCategory", "PSP");
        var r = run();
        var psp = candidate(r, "PROV-T1").checks.get(0);
        assertThat(psp.code()).isEqualTo("C1");
        assertThat(psp.passed()).isFalse();
        assertThat(psp.reasons()).containsExactly("APPETITE_EXCLUDED");
        assertThat(psp.detail().toString()).contains("流转类别取自本次请求：PSP").contains("4. 规则匹配 PSP");
        assertThat(candidate(r, "PROV-W").checks.get(0).reasons()).containsExactly("APPETITE_NOT_SET");
        assertThat(r.messages()).anySatisfy(m -> assertThat(m).contains("流转类别 PSP 取自请求"));
        // 上送 WEB3（C10002 档案里没有这一类）：同样以请求为准
        req.put("flowCategory", "WEB3");
        assertThat(candidate(run(), "PROV-T1").checks.get(0).reasons()).containsExactly("APPETITE_EXCLUDED");
    }

    @Test
    void invalidRequestFlowCategoryIsRejected() {
        req.put("flowCategory", "CRYPTO");
        var r = run();
        assertThat(r.reasonCode()).isEqualTo("INVALID_REQUEST");
        assertThat(r.candidates()).isEmpty();
        assertThat(r.messages()).anySatisfy(m -> assertThat(m).contains("流转类别无效"));
    }

    @Test
    void incompleteClassificationIsHandledByConfiguredC1Rules() {
        req.put("clientId", "C10003");
        assertThat(run().reasonCode()).isNotEqualTo("CLIENT_NOT_CLASSIFIED");
    }

    @Test
    void unsupportedFxPairHasNoCandidates() {
        req.put("debitCurrency", "HKD");
        req.put("paymentCurrency", "EUR");
        assertThat(run().reasonCode()).isEqualTo("NO_FX_VENUE");
    }

    @Test
    void closedWeekendFxIncludesNextWindow() {
        req.put("debitCurrency", "HKD");
        req.put("at", "2026-11-21T10:00:00+08:00");
        var r = run();
        assertThat(r.reasonCode()).isEqualTo("FX_WINDOW_CLOSED");
        assertThat(r.nextFxWindow().toString()).startsWith("2026-11-23T09:00");
    }

    @Test
    void fundingOnlyFailureRefers() {
        var cfg = config();
        cfg.withArray("balances").forEach(b -> ((ObjectNode) b).put("balance", 0));
        save(cfg);
        var p = providers.findById("PROV-W").orElseThrow();
        p.status = "NOT_LIVE";
        providers.save(p);
        assertThat(run().reasonCode()).isEqualTo("FUNDING_SHORTFALL");
    }

    @Test
    void monthlyAcceptanceFailureRefers() {
        req.put("clientId", "C10001");
        assertThat(run().reasonCode()).isEqualTo("NO_PROVIDER_ACCEPTS");
    }

    @Test
    void zeroCostScores100() {
        var cfg = config();
        cfg.withArray("fees").forEach(f -> {
            for (String key : List.of("fixed", "cable", "intermediary")) ((ObjectNode) f).put(key, 0);
        });
        save(cfg);
        var r = run();
        assertThat(r.route().scores.get("C7")).isEqualByComparingTo("100");
        assertThat(r.route().estimatedCostHkd).isEqualByComparingTo("0");
    }

    @Test
    void futureValueDateGetsFullSpeed() {
        req.put("requestedValueDate", "2026-12-01");
        var c = candidate(run(), "PROV-T1");
        assertThat(c.valueDate.toString()).isEqualTo("2026-12-01");
        assertThat(c.scores.get("C5")).isEqualByComparingTo("100");
    }

    @Test
    void dailyAndTicketLimitsAreBothTraced() {
        req.put("amount", 3000000);
        var c = candidate(run(), "PROV-T1");
        assertThat(c.checks).filteredOn(x -> x.code().equals("C6")).allSatisfy(x -> assertThat(x.reasons()).contains("LIMIT_PER_PAYMENT"));
    }

    @Test
    void rejectsBadWeightAndStaleRevision() {
        var cfg = config();
        ((ObjectNode) cfg.withArray("weights").get(0)).put("cost", 99);
        assertThatThrownBy(() -> save(cfg)).isInstanceOf(IllegalArgumentException.class);
        var current = service.config();
        save(config());
        assertThatThrownBy(() -> service.saveConfig(current)).hasMessageContaining("已更新");
    }

    @Test
    void treasuryUsesPaymentCurrencyBalance() {
        req.put("debitCurrency", "HKD");
        var c = candidate(run(), "PROV-T1");
        var funding = c.checks.stream().filter(x -> x.code().equals("C4")).findFirst().orElseThrow();
        assertThat(funding.detail()).isInstanceOfSatisfying(C4Calculator.Result.class, d -> {
            assertThat(d.accountCurrency()).isEqualTo("USD");
            assertThat(d.rate()).isEqualByComparingTo("1");
            assertThat(d.required()).isEqualByComparingTo("10000");
        });
        assertThat(c.fxVenue).isEqualTo("TREASURY");
    }

    @Test
    void c1ConditionOnUnavailableFieldSkipsRuleInsteadOfFailingCheck() {
        // Check 表单不提供 C1 附加条件字段的取值：引用了这类字段的规则按不命中处理，整笔 Check 照常完成
        metadata.create(new FieldMetadataController.Input("checkRiskFlag", "高风险标记", "ENUM", "EQ,NE", "C1", "YES,NO", true));
        var rule = appetites.findAll().stream().filter(x -> x.providerCode.equals("PROV-T1") && x.flowCategory.equals("STANDARD")).findFirst().orElseThrow();
        rule.conditionJson = "{\"logic\":\"AND\",\"children\":[{\"field\":\"checkRiskFlag\",\"operator\":\"EQ\",\"value\":\"NO\"}]}";
        appetites.save(rule);
        var c1 = candidate(run(), "PROV-T1").checks.stream().filter(x -> x.code().equals("C1")).findFirst().orElseThrow();
        assertThat(c1.passed()).isFalse();
        assertThat(c1.reasons()).containsExactly("APPETITE_NOT_SET");
        assertThat(c1Trace("PROV-T1")).anySatisfy(text -> assertThat(text).contains("checkRiskFlag").contains("没有提供取值"));
        // 字段之后在元数据中心被停用：规则同样按不命中处理并提示重新保存，Check 不报错
        metadata.toggle("checkRiskFlag");
        assertThat(c1Trace("PROV-T1")).anySatisfy(text -> assertThat(text).contains("checkRiskFlag").contains("已失效"));
    }

    private List<String> c1Trace(String provider) {
        var c1 = candidate(run(), provider).checks.stream().filter(x -> x.code().equals("C1")).findFirst().orElseThrow();
        return ((C1Service.Result) c1.detail()).steps().stream().map(C1Service.Trace::detail).toList();
    }

    private void wiseAud() {
        var a = appetites.findAll().stream().filter(x -> x.providerCode.equals("PROV-W")).findFirst().orElseThrow();
        var copy = json.convertValue(json.valueToTree(a), com.hsg.relay.domain.Appetite.class);
        copy.id = null;
        copy.currency = "AUD";
        appetites.save(copy);
        req.put("paymentCurrency", "AUD");
    }

    @Test
    void providerFxUsesDebitCurrencyAndSpread() {
        wiseAud();
        var r = run();
        assertThat(r.result()).isEqualTo("ROUTE");
        assertThat(r.route().providerCode).isEqualTo("PROV-W");
        assertThat(r.route().fxVenue).isEqualTo("PROVIDER");
        assertThat(r.route().estimatedCostHkd).isEqualByComparingTo("278.50");
        assertThat(r.route().checks.stream().filter(x -> x.code().equals("C4")).findFirst().orElseThrow().detail()).isInstanceOfSatisfying(C4Calculator.Result.class, d -> {
            assertThat(d.accountCurrency()).isEqualTo("USD");
            assertThat(d.enabled()).isFalse();
            assertThat(d.required().doubleValue()).isCloseTo(6538.4615, within(0.0001));
        });
    }

    @Test
    void providerFxTicketLimitRetainsTrace() {
        wiseAud();
        req.put("amount", 1000000);
        var r = run();
        assertThat(r.result()).isEqualTo("REFER");
        assertThat(r.reasonCode()).isEqualTo("FX_WINDOW_CLOSED");
        assertThat(r.candidates().get(0).checks.stream().filter(x -> x.code().equals("C10")).findFirst().orElseThrow().reasons()).contains("FX_TICKET_LIMIT");
        assertThat(r.nextFxWindow()).isNull();
    }
}
