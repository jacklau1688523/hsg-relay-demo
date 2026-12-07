package com.hsg.relay.routing;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static com.hsg.relay.routing.RoutingConfig.Reach;

class C3MatcherTest {
    static Reach reach(String country, String region, List<String> bics, boolean enabled) {
        return reach("USD", country, region, bics, enabled);
    }

    static Reach reach(String currency, String country, String region, List<String> bics, boolean enabled) {
        return new Reach("PROV-GD", currency, country, region, bics, List.of("SHA"), "Asia/Hong_Kong", LocalTime.of(17, 0), 0, new BigDecimal("100000"), new BigDecimal("1000000"), List.of(), enabled);
    }

    static C3Matcher.Input input(String currency, String country, String region, String bic, String charge) {
        return new C3Matcher.Input("PROV-GD", currency, country, region, bic, charge);
    }

    static C3Matcher.Input input(String country, String region, String bic, String charge) {
        return new C3Matcher.Input("PROV-GD", "USD", country, region, bic, charge);
    }

    @Test
    void guangdongRequiresAllFiveConditions() {
        var rows = List.of(reach("CN", "CN-GD", List.of(), true));
        assertThat(C3Matcher.select(rows, input("CN", "CN-GD", "ICBKCNBJXXX", "SHA"))).isPresent();
        for (var in : List.of(input("CN", null, "ICBKCNBJXXX", "SHA"), input("CN", "CN-SH", "ICBKCNBJXXX", "SHA"), input("HK", "CN-GD", "ICBKCNBJXXX", "SHA"), input("CN", "CN-GD", "ICBKCNBJXXX", "OUR"), new C3Matcher.Input("PROV-GD", "CNY", "CN", "CN-GD", "ICBKCNBJXXX", "SHA"))) {
            assertThat(C3Matcher.select(rows, in)).isEmpty();
        }
    }

    @Test
    void missingRegionMatchesOnlyAll() {
        var rows = List.of(reach("CN", "CN-GD", List.of(), true), reach("CN", "ALL", List.of(), true));
        assertThat(C3Matcher.select(rows, input("CN", null, "ICBKCNBJXXX", "SHA")).orElseThrow().index()).isEqualTo(1);
        assertThat(C3Matcher.select(rows, input("CN", "", "ICBKCNBJXXX", "SHA")).orElseThrow().index()).isEqualTo(1);
    }

    @Test
    void bankListMatchesBic8Prefix() {
        var rows = List.of(reach("CN", "ALL", List.of("ICBKCNBJ"), true));
        assertThat(C3Matcher.select(rows, input("CN", null, "ICBKCNBJXXX", "SHA"))).isPresent();
        assertThat(C3Matcher.select(rows, input("CN", null, "ICBKCNBJ", "SHA"))).isPresent();
        assertThat(C3Matcher.select(rows, input("CN", null, "BKCHCNBJXXX", "SHA"))).isEmpty();
    }

    @Test
    void regionOutranksCountryAndBankList() {
        var rows = List.of(reach("CN", "ALL", List.of("ICBKCNBJ"), true), reach("ALL", "CN-GD", List.of(), true));
        assertThat(C3Matcher.select(rows, input("CN", "CN-GD", "ICBKCNBJXXX", "SHA")).orElseThrow().index()).isEqualTo(1);
    }

    @Test
    void countryThenBankListBreakTies() {
        var in = input("CN", "CN-GD", "ICBKCNBJXXX", "SHA");
        assertThat(C3Matcher.select(List.of(reach("ALL", "ALL", List.of("ICBKCNBJ"), true), reach("CN", "ALL", List.of(), true)), in).orElseThrow().index()).isEqualTo(1);
        assertThat(C3Matcher.select(List.of(reach("CN", "ALL", List.of(), true), reach("CN", "ALL", List.of("ICBKCNBJ"), true)), in).orElseThrow().index()).isEqualTo(1);
    }

    @Test
    void disabledRowCannotMatchAndTiesUseFirstRow() {
        var in = input("CN", "CN-GD", "ICBKCNBJXXX", "SHA");
        var specific = reach("CN", "CN-GD", List.of(), false);
        assertThat(C3Matcher.select(List.of(specific, reach("ALL", "ALL", List.of(), true)), in).orElseThrow().index()).isEqualTo(1);
        var r = reach("CN", "ALL", List.of(), true);
        assertThat(C3Matcher.select(List.of(r, r), in).orElseThrow().index()).isZero();
    }

    @Test
    void reportsAllFiveConditionsOnFailure() {
        var rows = C3Matcher.rows(List.of(reach("CN", "CN-GD", List.of("ICBKCNBJ"), true)), input("HK", null, "BKCHCNBJXXX", "OUR"));
        assertThat(rows.get(0).criteria()).hasSize(5);
        assertThat(rows.get(0).criteria()).filteredOn(x -> !x.passed()).extracting(C3Matcher.Criterion::field).containsExactly("country", "region", "bankScope", "chargeOption");
    }

    @Test
    void rejectsMalformedCountryRegionAndBic() {
        assertThatThrownBy(() -> C3Matcher.validate(reach("HK", "CN-GD", List.of(), true))).hasMessageContaining("不一致");
        assertThatThrownBy(() -> C3Matcher.validate(reach("CN", "ALL", List.of("ICBKCNBJXXX"), true))).hasMessageContaining("BIC8");
        assertThatThrownBy(() -> C3Matcher.validateInput(input("CN", "ALL", "BAD", "SHA"))).isInstanceOf(IllegalArgumentException.class);
    }

    // 币种 ALL：不限交易币种，任何币种都命中；国家、银行范围、扣费方式照常判断
    @Test
    void allCurrencyMatchesEveryTransactionCurrency() {
        var rows = List.of(reach("ALL", "CN", "ALL", List.of(), true));
        for (String currency : List.of("USD", "EUR", "CNH", "KGS")) {
            var in = input(currency, "CN", "CN-GD", "ICBKCNBJXXX", "SHA");
            assertThat(C3Matcher.select(rows, in)).as(currency).isPresent();
            assertThat(C3Matcher.rows(rows, in).get(0).criteria().get(0)).isEqualTo(new C3Matcher.Criterion("currency", true, "ALL", currency));
        }
        assertThat(C3Matcher.select(rows, input("USD", "HK", null, "ICBKCNBJXXX", "SHA"))).isEmpty();
        assertThat(C3Matcher.select(rows, input("USD", "CN", null, "BKCHCNBJXXX", "OUR"))).isEmpty();
        // 指定了地区的 ALL 币种行仍只匹配该地区
        assertThat(C3Matcher.select(List.of(reach("ALL", "CN", "CN-GD", List.of(), true)), input("USD", "CN", "CN-SH", "ICBKCNBJXXX", "SHA"))).isEmpty();
        // 停用的 ALL 币种行同样不命中
        assertThat(C3Matcher.select(List.of(reach("ALL", "ALL", "ALL", List.of(), false)), input("USD", "CN", null, "ICBKCNBJXXX", "SHA"))).isEmpty();
    }

    // 指定币种的行优先于 ALL；币种是最后一项比较，仍让位于指定国家（4）和银行 LIST（2）
    @Test
    void specificCurrencyIsTheLastTiebreaker() {
        var usd = input("USD", "CN", null, "ICBKCNBJXXX", "SHA");
        assertThat(C3Matcher.select(List.of(reach("ALL", "ALL", "ALL", List.of(), true), reach("USD", "ALL", "ALL", List.of(), true)), usd).orElseThrow().index()).isEqualTo(1);
        assertThat(C3Matcher.select(List.of(reach("ALL", "ALL", "ALL", List.of("ICBKCNBJ"), true), reach("USD", "ALL", "ALL", List.of(), true)), usd).orElseThrow().index()).isZero();
        assertThat(C3Matcher.select(List.of(reach("ALL", "CN", "ALL", List.of(), true), reach("USD", "ALL", "ALL", List.of("ICBKCNBJ"), true)), usd).orElseThrow().index()).isZero();
        assertThat(C3Matcher.select(List.of(reach("ALL", "ALL", "CN-GD", List.of(), true), reach("USD", "CN", "ALL", List.of(), true)), input("USD", "CN", "CN-GD", "ICBKCNBJXXX", "SHA")).orElseThrow().index()).isZero();
        // 交易币种不是 USD 时只有 ALL 币种的行命中
        assertThat(C3Matcher.select(List.of(reach("USD", "ALL", "ALL", List.of(), true), reach("ALL", "ALL", "ALL", List.of(), true)), input("EUR", "CN", null, "ICBKCNBJXXX", "SHA")).orElseThrow().index()).isEqualTo(1);
    }

    // 匹配精度：指定地区 8、指定国家 4、银行 LIST 2、指定币种 1，ALL 不计分
    @Test
    void specificityWeightsRegionCountryBankThenCurrency() {
        var in = input("USD", "CN", "CN-GD", "ICBKCNBJXXX", "SHA");
        assertThat(C3Matcher.rows(List.of(reach("CN", "CN-GD", List.of("ICBKCNBJ"), true)), in).get(0).specificity()).isEqualTo(15);
        assertThat(C3Matcher.rows(List.of(reach("CN", "ALL", List.of(), true)), in).get(0).specificity()).isEqualTo(5);
        assertThat(C3Matcher.rows(List.of(reach("ALL", "ALL", List.of("ICBKCNBJ"), true)), in).get(0).specificity()).isEqualTo(3);
        assertThat(C3Matcher.rows(List.of(reach("USD", "ALL", "ALL", List.of(), true)), in).get(0).specificity()).isEqualTo(1);
        assertThat(C3Matcher.rows(List.of(reach("ALL", "ALL", "ALL", List.of(), true)), in).get(0).specificity()).isZero();
    }

    // 覆盖行币种可以是 ALL；交易币种是实际币种，不能是 ALL
    @Test
    void coverageCurrencyMayBeAllButTransactionCurrencyMayNot() {
        assertThatCode(() -> C3Matcher.validate(reach("ALL", "CN", "CN-GD", List.of(), true))).doesNotThrowAnyException();
        assertThatThrownBy(() -> C3Matcher.validate(reach("US", "CN", "ALL", List.of(), true))).hasMessageContaining("ALL 或三位大写编码");
        assertThatThrownBy(() -> C3Matcher.validate(reach("usd", "CN", "ALL", List.of(), true))).hasMessageContaining("ALL 或三位大写编码");
        assertThatThrownBy(() -> C3Matcher.validateInput(input("ALL", "CN", null, "ICBKCNBJXXX", "SHA"))).hasMessageContaining("不能为 ALL");
    }
}
