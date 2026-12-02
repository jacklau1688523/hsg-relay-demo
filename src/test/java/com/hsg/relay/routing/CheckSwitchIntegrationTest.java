package com.hsg.relay.routing;

import com.hsg.relay.api.CheckSwitchController;
import com.hsg.relay.c2.C2Service;
import com.hsg.relay.service.C1Service;
import com.hsg.relay.service.CheckSwitchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class CheckSwitchIntegrationTest {
    @Autowired CheckSwitchController controller;
    @Autowired CheckSwitchService switches;
    @Autowired C1Service c1;
    @Autowired C2Service c2;
    @Autowired C3Service c3;
    @Autowired C4Service c4;
    @Autowired RoutingService routing;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;
    @Autowired C10Service c10;
    @Autowired C7Service c7;

    @Test
    void eachSavedSwitchSkipsItsStandaloneSimulation() throws Exception {
        for (String code : List.of("C1", "C2", "C3", "C4", "C5", "C6", "C7", "C8", "C9", "C10")) {
            assertThat(controller.get(code).enabled()).isTrue();
            assertThat(controller.save(code, new CheckSwitchController.Input(false)).enabled()).isFalse();
            assertThat(switches.get(code).enabled()).isFalse();
        }
        // 评分项（C5 / C7 / C8 / C9）全部关闭时综合评分没有可算的项，下面要跑路由，先恢复开启
        for (String code : List.of("C5", "C7", "C8", "C9")) controller.save(code, new CheckSwitchController.Input(true));
        assertThat(c1.evaluate(new C1Service.Simulation("C10001", "PROV-HO", "USD", "KG", BigDecimal.TEN)).reasonCode()).isEqualTo("SKIPPED");
        assertThat(c2.simulate(new C2Service.Simulation("PROV-HO", "USD", "USD", "KG", "KG", null, "HK", "HK", null, null, List.of())).reasonCode()).isEqualTo("SKIPPED");
        assertThat(c3.simulate(new C3Matcher.Input("PROV-HO", "USD", "KG", null, "CHASUS33", "SHA")).reasonCode()).isEqualTo("SKIPPED");
        assertThat(c4.simulate(new C4Service.Input("PROV-HO", "USD", "USD", BigDecimal.TEN, null)).status()).isEqualTo("SKIPPED");
        // C6 开关关闭：路由引擎跳过交易限额校验（无论走旧覆盖行限额还是已发布的 C6 规则）
        var req = json.readTree("""
                {"paymentId":"C6-SWITCH","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD"}
                """);
        var result = routing.simulate(json.convertValue(req, RoutingService.Request.class));
        assertThat(result.candidates()).allSatisfy(c -> assertThat(c.checks.stream().filter(x -> x.code().equals("C6")).findFirst().orElseThrow().reasons()).isEmpty());
        assertThat(c10.simulate(new C10Service.Input("USD", "USD", BigDecimal.TEN, null)).status()).isEqualTo("SKIPPED");
    }

    /** C7 开关关闭：路由链路不计算成本和 C7 得分（候选标记 SKIPPED），综合评分按 C5 / C8 / C9 三项折算；单合作方试算直接返回说明。 */
    @Test
    void c7SwitchSkipsCostScoringAndRanksOnTheOtherThreeScores() throws Exception {
        var req = json.readTree("""
                {"paymentId":"C7-SWITCH","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD"}
                """);
        RoutingService.Request request = json.convertValue(req, RoutingService.Request.class);
        RoutingService.Result before = routing.simulate(request);
        assertThat(before.c7()).isNotNull();
        assertThat(before.candidates()).anySatisfy(c -> assertThat(c.c7Status).isEqualTo("SCORED"));

        controller.save("C7", new CheckSwitchController.Input(false));
        RoutingService.Result after = routing.simulate(request);
        assertThat(after.c7()).isNull();
        assertThat(after.candidates()).isNotEmpty().allSatisfy(c -> {
            assertThat(c.c7Status).isEqualTo(C7Service.SKIPPED);
            assertThat(c.c7Score).isNull();
            assertThat(c.c7Cost).isNull();
            assertThat(c.scores).doesNotContainKey("C7");
        });
        // 综合评分照常给出（按 C5 / C8 / C9 折算），且不同于开启时含 C7 的总分
        assertThat(after.route()).isNotNull();
        assertThat(after.route().totalScore).isNotNull();
        assertThat(after.route().totalScore).isNotEqualTo(before.route().totalScore);
        assertThat(after.messages()).anyMatch(m -> m.contains("C7 校验开关已关闭"));
        // 单合作方试算：不计算成本，返回说明
        C7Service.Simulation sim = c7.simulate(new C7Service.Input("PROV-HO", "USD", "USD", BigDecimal.TEN, "SHA", null));
        assertThat(sim.venues()).isEmpty();
        assertThat(sim.note()).isEqualTo(C7Service.SKIPPED_NOTE);

        // 重新开启后恢复
        controller.save("C7", new CheckSwitchController.Input(true));
        assertThat(routing.simulate(request).c7()).isNotNull();
    }

    /** C5 / C8 / C9 评分开关：关闭的项不评分（候选标记 SKIPPED、无分数），综合评分按其余评分项折算；C5 关闭仍计算起息日。 */
    @Test
    void scoringSwitchesForC5C8C9SkipThoseScoresAndFoldTheTotal() throws Exception {
        var req = json.readTree("""
                {"paymentId":"C589-SWITCH","clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD"}
                """);
        RoutingService.Request request = json.convertValue(req, RoutingService.Request.class);
        controller.save("C3", new CheckSwitchController.Input(true));   // C5 评分依赖 C3 选中的覆盖行
        for (String code : List.of("C8", "C9")) {
            controller.save(code, new CheckSwitchController.Input(false));
            RoutingService.Result after = routing.simulate(request);
            assertThat(after.route()).as(code).isNotNull();
            assertThat(after.candidates()).allSatisfy(c -> {
                assertThat(score(c, code)).isNull();
                assertThat(status(c, code)).isEqualTo("SKIPPED");
                assertThat(c.scores).doesNotContainKey(code);
            });
            // 排上名的候选都有总分（按其余评分项折算）
            assertThat(after.candidates()).filteredOn(c -> c.rank != null).allSatisfy(c -> assertThat(c.totalScore).isNotNull());
            assertThat(after.messages()).anyMatch(m -> m.contains(code + " 评分开关已关闭"));
            controller.save(code, new CheckSwitchController.Input(true));
        }
        // C5 关闭：不评分，但起息日照常计算（排序需要），候选仍参与综合评分
        controller.save("C5", new CheckSwitchController.Input(false));
        RoutingService.Result c5Off = routing.simulate(request);
        assertThat(c5Off.route()).isNotNull();
        assertThat(c5Off.candidates()).filteredOn(c -> c.passed && c.c5Status != null).allSatisfy(c -> {
            assertThat(c.c5Status).isEqualTo("SKIPPED");
            assertThat(c.c5Score).isNull();
            assertThat(c.scores).doesNotContainKey("C5");
            assertThat(c.valueDate).isNotNull();
        });
        controller.save("C5", new CheckSwitchController.Input(true));
    }

    private static Integer score(RoutingService.Candidate c, String code) {
        return "C8".equals(code) ? c.c8Score : c.c9Score;
    }

    private static String status(RoutingService.Candidate c, String code) {
        return "C8".equals(code) ? c.c8Status : c.c9Status;
    }
}
