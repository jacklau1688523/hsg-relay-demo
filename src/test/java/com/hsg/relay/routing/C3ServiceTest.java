package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.repo.RuleAuditRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static com.hsg.relay.routing.RoutingConfig.Reach;

@SpringBootTest
@Transactional
class C3ServiceTest {
    @Autowired
    C3Service c3;
    @Autowired
    RoutingService routing;
    @Autowired
    ObjectMapper json;
    @Autowired
    RuleAuditRepository audit;
    @Autowired
    C5Service c5;

    Reach row(String provider, String country, String region, List<String> bics) {
        return new Reach(provider, "USD", country, region, bics, List.of("SHA"), "Asia/Hong_Kong", LocalTime.of(16, 0), 2, BigDecimal.valueOf(5000), BigDecimal.valueOf(50000), List.of(), true);
    }

    // 合作方详情「截单与工作日日历」编辑：整行更新到原位置，不新增行，其它行和当日 / 当月累计不变，审计只追加
    @Test
    void fullEditOfScheduleRowUpdatesItInPlace() throws Exception {
        var before = c3.list();
        var target = before.rows().get(0).reach();
        var others = before.rows().stream().filter(r -> r.index() != 0).map(C3Service.RowView::reach).toList();
        var configBefore = routing.config();
        long audits = audit.count();

        // 前端提交的限额是字符串（不走浮点），由 JSON 按 BigDecimal 解析
        var body = json.readTree("""
                {"index":0,"bankScope":"LIST","reach":{"provider":"%s","currency":"HKD","country":"CN","region":"CN-GD",
                 "bics":["ICBKCNBJ","BKCHCNBJ"],"charges":["OUR","BEN"],"zone":"Asia/Shanghai","cutoff":"16:30",
                 "offsetDays":3,"perPaymentUsd":"3000000.50","dailyUsd":"20000000",
                 "holidays":["2026-01-01"],"annualHolidays":["05-01"],"enabled":true}}
                """.formatted(target.provider()));
        ((com.fasterxml.jackson.databind.node.ObjectNode) body).put("revision", before.revision());
        var out = c3.save(json.treeToValue(body, C3Service.Save.class));

        var saved = out.rows().get(0).reach();
        assertThat(out.rows()).hasSize(before.rows().size());
        assertThat(out.revision()).isEqualTo(before.revision() + 1);
        assertThat(saved.currency()).isEqualTo("HKD");
        assertThat(saved.country()).isEqualTo("CN");
        assertThat(saved.region()).isEqualTo("CN-GD");
        assertThat(saved.bics()).containsExactly("ICBKCNBJ", "BKCHCNBJ");
        assertThat(saved.charges()).containsExactly("OUR", "BEN");
        assertThat(saved.zone()).isEqualTo("Asia/Shanghai");
        assertThat(saved.cutoff()).isEqualTo(LocalTime.of(16, 30));
        assertThat(saved.offsetDays()).isEqualTo(3);
        assertThat(saved.perPaymentUsd()).isEqualByComparingTo("3000000.50");
        assertThat(saved.dailyUsd()).isEqualByComparingTo("20000000");
        assertThat(saved.holidays()).containsExactly(LocalDate.parse("2026-01-01"));
        assertThat(saved.annualHolidays()).containsExactly("05-01");
        assertThat(saved.enabled()).isTrue();
        assertThat(out.rows().stream().filter(r -> r.index() != 0).map(C3Service.RowView::reach).toList())
                .usingRecursiveFieldByFieldElementComparator().containsExactlyElementsOf(others);
        var configAfter = routing.config().config();
        assertThat(configAfter.todayUsd()).isEqualTo(configBefore.config().todayUsd());
        assertThat(configAfter.monthUsd()).isEqualTo(configBefore.config().monthUsd());
        assertThat(configAfter.monthCount()).isEqualTo(configBefore.config().monthCount());
        assertThat(configAfter.balances()).isEqualTo(configBefore.config().balances());
        assertThat(configAfter.fees()).isEqualTo(configBefore.config().fees());
        assertThat(audit.count()).isEqualTo(audits + 1);
        assertThat(c5ReadsEditedRow(saved)).isTrue();
    }

    @Test
    void editCanMoveCoverageToAnotherProviderWithoutLosingScheduleOrLimits() {
        var before = c3.list();
        var original = before.rows().get(0).reach();
        String targetProvider = original.provider().equals("PROV-GD") ? "PROV-T1" : "PROV-GD";
        var moved = new Reach(targetProvider, original.currency(), "CA", "CA-ON", List.of("ABCDCA12"),
                original.charges(), original.zone(), original.cutoff(), original.offsetDays(),
                original.perPaymentUsd(), original.dailyUsd(), original.holidays(), original.enabled(), original.annualHolidays());
        var after = c3.save(new C3Service.Save(before.revision(), 0, "LIST", moved));
        assertThat(after.rows()).hasSize(before.rows().size());
        assertThat(after.rows().get(0).reach()).isEqualTo(moved);
        assertThat(c5.list().rows().get(0).reach()).isEqualTo(moved);
    }

    // 编辑冲突或不合法：明确报错，配置和审计都不变（没有部分更新）
    @Test
    void invalidEditIsRejectedWithoutPartialUpdate() {
        var before = c3.list();
        var target = before.rows().get(0).reach();
        long audits = audit.count();
        var moved = new Reach("PROV-OTHER", target.currency(), target.country(), target.region(), target.bics(), target.charges(),
                target.zone(), target.cutoff(), target.offsetDays(), target.perPaymentUsd(), target.dailyUsd(), target.holidays(), true, target.annualHolidays());
        assertThatThrownBy(() -> c3.save(new C3Service.Save(before.revision(), 0, target.bics().isEmpty() ? "ALL" : "LIST", moved)))
                .hasMessageContaining("合作方");
        assertThatThrownBy(() -> c3.save(new C3Service.Save(before.revision() - 1, 0, "ALL", row(target.provider(), "US", "ALL", List.of()))))
                .hasMessageContaining("更新");
        var copy = before.rows().get(1).reach();
        assertThatThrownBy(() -> c3.save(new C3Service.Save(before.revision(), 0, copy.bics().isEmpty() ? "ALL" : "LIST", copy)))
                .hasMessageContaining("重复");
        assertThatThrownBy(() -> c3.save(new C3Service.Save(before.revision(), 0, "ALL",
                new Reach(target.provider(), "USD", "CN", "US-CA", List.of(), target.charges(), target.zone(), target.cutoff(), 0,
                        BigDecimal.ONE, BigDecimal.TEN, List.of(), true, List.of()))))
                .hasMessageContaining("地区");
        assertThat(c3.list().rows()).usingRecursiveFieldByFieldElementComparator().containsExactlyElementsOf(before.rows());
        assertThat(routing.config().revision()).isEqualTo(before.revision());
        assertThat(audit.count()).isEqualTo(audits);
    }

    private boolean c5ReadsEditedRow(Reach saved) {
        var schedule = c5.list().rows().get(0).reach();
        return schedule.equals(saved) && c5.simulate(new C5Service.Input(saved.provider(), saved.currency(), saved.country(), "CN-GD",
                "ICBKCNBJ", "OUR", null, ZonedDateTime.parse("2026-01-01T10:00:00+08:00"))).calculation().currentBusinessDay() == false;
    }

    @Test
    void savesEditsAndTogglesWithoutReplacingOtherConfig() {
        var before = routing.config();
        long audits = audit.count();
        var r = row("PROV-T1", "US", "ALL", List.of("CHASUS33"));
        var saved = c3.save(new C3Service.Save(before.revision(), null, "LIST", r));
        assertThat(saved.revision()).isEqualTo(before.revision() + 1);
        int index = saved.rows().size() - 1;
        assertThat(routing.config().config().balances()).isEqualTo(before.config().balances());
        assertThat(routing.config().config().fees()).isEqualTo(before.config().fees());
        var off = c3.toggle(index, new C3Service.Toggle(saved.revision()));
        assertThat(off.rows().get(index).reach().active()).isFalse();
        var edited = c3.save(new C3Service.Save(off.revision(), index, "ALL", row("PROV-T1", "US", "ALL", List.of())));
        assertThat(edited.rows()).hasSize(saved.rows().size());
        assertThat(edited.rows().get(index).reach().bics()).isEmpty();
        assertThat(audit.count()).isEqualTo(audits + 3);
    }

    @Test
    void staleSaveCannotOverwriteLatestConfig() {
        var before = c3.list();
        c3.save(new C3Service.Save(before.revision(), null, "ALL", row("PROV-T1", "US", "ALL", List.of())));
        assertThatThrownBy(() -> c3.save(new C3Service.Save(before.revision(), null, "ALL", row("PROV-T1", "GB", "ALL", List.of())))).hasMessageContaining("更新");
    }

    @Test
    void deletesCoverageWithRevisionCheckAndKeepsOtherRows() {
        var before = c3.list();
        var saved = c3.save(new C3Service.Save(before.revision(), null, "ALL", row("PROV-T1", "US", "ALL", List.of())));
        int index = saved.rows().size() - 1;
        assertThatThrownBy(() -> c3.delete(index, new C3Service.Toggle(before.revision()))).hasMessageContaining("更新");
        var deleted = c3.delete(index, new C3Service.Toggle(saved.revision()));
        assertThat(deleted.rows()).hasSize(before.rows().size());
        assertThat(deleted.rows()).extracting(C3Service.RowView::reach).containsExactlyElementsOf(before.rows().stream().map(C3Service.RowView::reach).toList());
    }

    @Test
    void emptyListAndInvalidChargesAreRejected() {
        long rev = c3.list().revision();
        assertThatThrownBy(() -> c3.save(new C3Service.Save(rev, null, "LIST", row("PROV-T1", "US", "ALL", List.of())))).hasMessageContaining("LIST");
        var r = row("PROV-T1", "US", "ALL", List.of());
        var invalid = new Reach(r.provider(), r.currency(), r.country(), r.region(), List.of(), List.of(), r.zone(), r.cutoff(), r.offsetDays(), r.perPaymentUsd(), r.dailyUsd(), List.of(), true);
        assertThatThrownBy(() -> c3.save(new C3Service.Save(rev, null, "ALL", invalid))).hasMessageContaining("扣费");
    }

    @Test
    void duplicateBicOrderDoesNotCreateDuplicateCoverage() {
        var before = c3.list();
        var one = c3.save(new C3Service.Save(before.revision(), null, "LIST", row("PROV-T1", "US", "ALL", List.of("CHASUS33", "CITIUS33"))));
        assertThatThrownBy(() -> c3.save(new C3Service.Save(one.revision(), null, "LIST", row("PROV-T1", "US", "ALL", List.of("CITIUS33", "CHASUS33"))))).hasMessageContaining("重复");
    }

    // 币种 ALL 的覆盖行：保存不要求汇率（ALL 没有汇率）；任何交易币种都能命中，指定币种的行优先；可选币种清单仍只有具体币种
    @Test
    void allCurrencyCoverageSavesWithoutRateAndMatchesEveryCurrency() {
        var before = c3.list();
        assertThat(before.currencies()).doesNotContain("ALL");
        Reach all = new Reach("PROV-T1", "ALL", "US", "ALL", List.of(), List.of("SHA"), "Asia/Hong_Kong", LocalTime.of(16, 0), 2,
                BigDecimal.valueOf(5000), BigDecimal.valueOf(50000), List.of(), true);
        var saved = c3.save(new C3Service.Save(before.revision(), null, "ALL", all));
        int index = saved.rows().size() - 1;
        assertThat(saved.rows().get(index).reach()).isEqualTo(all);
        assertThat(saved.currencies()).isEqualTo(before.currencies());
        for (String currency : List.of("EUR", "HKD", "KGS")) {
            var sim = c3.simulate(new C3Matcher.Input("PROV-T1", currency, "US", null, "CHASUS33XXX", "SHA"));
            assertThat(sim.passed()).as(currency).isTrue();
            assertThat(sim.selectedIndex()).as(currency).isEqualTo(index);
            assertThat(sim.selectedReach().currency()).as(currency).isEqualTo("ALL");
        }
        // 同一范围另有 USD 行时：USD 交易选中 USD 行，其它币种仍选中 ALL 行
        var specific = c3.save(new C3Service.Save(saved.revision(), null, "ALL", row("PROV-T1", "US", "ALL", List.of())));
        int usdIndex = specific.rows().size() - 1;
        assertThat(c3.simulate(new C3Matcher.Input("PROV-T1", "USD", "US", null, "CHASUS33XXX", "SHA")).selectedIndex()).isEqualTo(usdIndex);
        assertThat(c3.simulate(new C3Matcher.Input("PROV-T1", "EUR", "US", null, "CHASUS33XXX", "SHA")).selectedIndex()).isEqualTo(index);
        // 没有汇率的编码仍被拒绝，配置不变
        assertThatThrownBy(() -> c3.save(new C3Service.Save(specific.revision(), null, "ALL", new Reach("PROV-T1", "XXX", "US", "ALL", List.of(), List.of("SHA"),
                "Asia/Hong_Kong", LocalTime.of(16, 0), 2, BigDecimal.valueOf(5000), BigDecimal.valueOf(50000), List.of(), true)))).hasMessageContaining("缺少汇率");
        assertThat(c3.list().rows()).hasSize(specific.rows().size());
        // 交易币种不能是 ALL
        assertThatThrownBy(() -> c3.simulate(new C3Matcher.Input("PROV-T1", "ALL", "US", null, "CHASUS33XXX", "SHA"))).hasMessageContaining("不能为 ALL");
    }

    @Test
    void simulationAndRoutingUseSameSpecificRowForC5C6() throws Exception {
        var r = row("PROV-T1", "CN", "CN-GD", List.of("ICBKCNBJ"));
        var saved = c3.save(new C3Service.Save(c3.list().revision(), null, "LIST", r));
        var in = new C3Matcher.Input("PROV-T1", "USD", "CN", "CN-GD", "ICBKCNBJXXX", "SHA");
        var sim = c3.simulate(in);
        assertThat(sim.passed()).isTrue();
        assertThat(sim.selectedIndex()).isEqualTo(saved.rows().size() - 1);
        assertThat(sim.selectedReach()).isEqualTo(r);
        var request = json.readValue("""
                {"paymentId":"C3-INTEGRATION","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                 "beneficiaryBankCountry":"CN","beneficiaryAddressCountry":"CN","beneficiaryRegion":"CN-GD","beneficiaryBankBic":"ICBKCNBJXXX","chargeOption":"SHA",
                 "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                 "requestedValueDate":"2026-11-20","at":"2026-11-20T10:00:00+08:00"}
                """, RoutingService.Request.class);
        var candidate = routing.simulate(request).candidates().stream().filter(c -> c.providerCode.equals("PROV-T1")).findFirst().orElseThrow();
        assertThat(candidate.valueDate.toString()).isEqualTo("2026-11-24");
        assertThat(candidate.checks.stream().filter(c -> c.code().equals("C3")).findFirst().orElseThrow().detail()).isEqualTo(r);
        assertThat(candidate.checks.stream().filter(c -> c.code().equals("C6")).findFirst().orElseThrow().reasons()).contains("LIMIT_PER_PAYMENT");
        c3.toggle(sim.selectedIndex(), new C3Service.Toggle(saved.revision()));
        assertThat(c3.simulate(in).selectedReach()).isNotEqualTo(r);
    }
}
