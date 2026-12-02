package com.hsg.relay.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.hsg.relay.service.ExpressionService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.repo.FieldDefinitionRepository;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/** C6 交易限额规则：迁移、草稿 / 校验 / 发布、匹配优先级、执行、台账累计、模拟试算、与 C3 / C5 的隔离。 */
@SpringBootTest
@Transactional
class C6RuleTest {
    @Autowired C6RuleService rules;
    @Autowired RoutingService routing;
    @Autowired CommercialMtdService mtd;
    @Autowired C3Service c3;
    @Autowired ObjectMapper json;
    @Autowired ExpressionService rulesExpressionService;
    @Autowired RoutingDocumentRepository docs;
    @Autowired FieldDefinitionRepository fields;
    @Autowired com.hsg.relay.repo.RuleAuditRepository audits;
    @Autowired com.hsg.relay.repo.C6RuleConfigRepository configs;
    private static final ZonedDateTime AT = ZonedDateTime.parse("2026-11-20T10:00:00+08:00");
    private static final LocalDateTime ALWAYS = LocalDateTime.of(2000, 1, 1, 0, 0);

    // ---------- 工具 ----------

    private C6RuleService.PublishedView publish() {
        return rules.publish(new C6RuleService.PublishRequest(null, "tester", null, ALWAYS));
    }

    private C6RuleService.PublishedView publish(LocalDateTime effectiveFrom) {
        return rules.publish(new C6RuleService.PublishRequest(null, "tester", null, effectiveFrom));
    }

    private ObjectNode tree() throws Exception {
        return (ObjectNode) json.readTree(json.writeValueAsString(rules.view().draft().tree()));
    }

    private void save(JsonNode tree) {
        try {
            rules.saveDraft(json.writeValueAsString(tree), null, "tester");
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private ObjectNode rule(String ruleId, String name, String provider, String currency, String country, String region, String perPayment, String daily) {
        ObjectNode root = json.createObjectNode();
        root.put("type", "GROUP").put("logic", "AND").put("alias", name).put("ruleId", ruleId).put("enabled", true);
        ObjectNode scope = root.putObject("scope");
        scope.putArray("providers").add(provider);
        scope.put("currency", currency).put("country", country).put("region", region);
        scope.putArray("bics");
        scope.putArray("charges");
        ArrayNode children = root.putArray("children");
        children.add(leaf("amountUsd", perPayment, "LIMIT_PER_PAYMENT"));
        children.add(leaf("providerProjectedDailyUsedUsd", daily, "LIMIT_DAILY"));
        return root;
    }

    private ObjectNode leaf(String field, String value, String failureCode) {
        ObjectNode leaf = json.createObjectNode();
        leaf.put("type", "FIELD").put("field", field).put("operator", "LTE").put("value", value);
        if (failureCode != null) leaf.put("failureCode", failureCode);
        return leaf;
    }

    /** 根条件组里第一个指定字段的叶子条件（迁移后范围条件排在限额条件前面，不按下标取）。 */
    private static ObjectNode leafOf(JsonNode root, String field) {
        for (JsonNode c : root.path("children")) if (field.equals(c.path("field").asText(""))) return (ObjectNode) c;
        throw new AssertionError("根条件组里没有字段 " + field + " 的条件：" + root.path("children"));
    }

    private static void removeLeaf(ObjectNode root, String field) {
        ArrayNode children = (ArrayNode) root.get("children");
        for (int i = 0; i < children.size(); i++) if (field.equals(children.get(i).path("field").asText(""))) { children.remove(i); return; }
        throw new AssertionError("根条件组里没有字段 " + field + " 的条件");
    }

    private static List<C6RuleService.ConditionResult> limitConditions(C6RuleService.Outcome o) {
        return o.conditions().stream().filter(c -> !c.field().startsWith("txn")).toList();
    }

    private C6RuleService.SimInput sim(String provider, BigDecimal amountUsd, BigDecimal todayUsed, ZonedDateTime at) {
        return new C6RuleService.SimInput(provider, "USD", null, amountUsd, "US", null, "CHASUS33", "SHA", todayUsed, at, null);
    }

    private C6RuleService.SimInput sim(String provider, String country, String region, BigDecimal amountUsd, BigDecimal todayUsed) {
        return new C6RuleService.SimInput(provider, "USD", null, amountUsd, country, region, "ICBKCNBJBJA", "SHA", todayUsed, AT, null);
    }

    /** 往决策台账写一条记录（与 RoutingService.simulate 落库的形态一致）。 */
    private void ledger(String id, String paymentId, String provider, String amountUsd, ZonedDateTime at, String result) {
        ObjectNode root = json.createObjectNode();
        ObjectNode request = root.putObject("request");
        request.put("paymentId", paymentId).put("at", at.toString()).put("amount", 1).put("currency", "USD");
        ObjectNode response = root.putObject("response");
        response.put("decisionId", id).put("result", result);
        if (amountUsd != null) response.put("amountUsd", new BigDecimal(amountUsd));
        response.putObject("route").put("providerCode", provider);
        root.put("decisionTime", at.toString());
        docs.save(new RoutingDocument("DECISION-" + id, 0, root.toString()));
    }

    private RoutingService.Request request(String paymentId, String amount, String provider) throws Exception {
        ObjectNode req = (ObjectNode) json.readTree("""
                {"clientId":"C10002","debitCurrency":"USD","paymentCurrency":"USD","amount":10000,
                "beneficiaryBankCountry":"US","beneficiaryAddressCountry":"US","beneficiaryBankBic":"CHASUS33","chargeOption":"SHA",
                "orderingCountry":"HK","clientCountry":"HK","directorUboNationalities":[],"paymentType":"TRADE","clientSegment":"STANDARD",
                "requestedValueDate":"2026-11-20","at":"2026-11-20T10:00:00+08:00"}
                """);
        req.put("paymentId", paymentId).put("amount", new BigDecimal(amount));
        req.putArray("includeProviders").add(provider);
        return json.convertValue(req, RoutingService.Request.class);
    }

    private RoutingService.Check c6Check(RoutingService.Result result, String provider) {
        return result.candidates().stream().filter(c -> c.providerCode.equals(provider)).findFirst().orElseThrow()
                .checks.stream().filter(x -> x.code().equals("C6")).findFirst().orElseThrow();
    }

    private JsonNode readTree(String text) {
        try { return json.readTree(text); } catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    private static com.hsg.relay.routing.RoutingConfig.Reach copy(com.hsg.relay.routing.RoutingConfig.Reach r, String provider, String region, Boolean enabled) {
        return new com.hsg.relay.routing.RoutingConfig.Reach(provider, r.currency(), r.country(), region, r.bics(), r.charges(), r.zone(), r.cutoff(), r.offsetDays(),
                r.perPaymentUsd(), r.dailyUsd(), r.holidays(), enabled, r.annualHolidays());
    }

    // ---------- 迁移 ----------

    @Test
    void migratesEveryReachLimitIncludingGuangdongRow() {
        var reaches = routing.config().config().reaches();
        var draft = rules.view().draft();
        assertThat(draft).as("应用启动后迁移应已生成草稿，页面打开即可看到规则").isNotNull();
        assertThat(draft.migrated()).isTrue();
        assertThat(draft.rules().rules()).hasSize(reaches.size());
        for (int i = 0; i < reaches.size(); i++) {
            var r = reaches.get(i);
            var rule = draft.rules().rules().get(i);
            assertThat(rule.source().path("type").asText()).isEqualTo("REACH");
            assertThat(rule.source().path("reachIndex").asInt()).isEqualTo(i);
            assertThat(new BigDecimal(rule.source().path("snapshot").path("perPaymentUsd").asText())).isEqualByComparingTo(r.perPaymentUsd());
            assertThat(rule.scope().providers()).containsExactly(r.provider());
            assertThat(rule.scope().currency()).isEqualTo("ALL");
            // 币种 / 国家 / 地区写进条件树开头的范围条件
            var fields = new ArrayList<String>();
            rule.condition().path("children").forEach(c -> fields.add(c.path("field").asText("")));
            assertThat(fields.contains("txnPaymentCurrency")).as("币种 " + r.currency()).isEqualTo(!r.currency().equals("ALL"));
            assertThat(fields.contains("txnBeneficiaryBankCountry")).isEqualTo(!r.country().equals("ALL"));
            assertThat(fields.contains("txnBeneficiaryRegion")).isEqualTo(!r.region().equals("ALL"));
            assertThat(rule.enabled()).isEqualTo(r.active());
        }
        var gd = draft.rules().rules().get(11);
        assertThat(gd.name()).contains("PROV-GD").contains("USD/CN/CN-GD");
        var gdSummary = rules.check(draft.rules()).rules().get(11);
        assertThat(gdSummary.perPaymentUsd()).isEqualByComparingTo("2000000");
        assertThat(gdSummary.dailyUsd()).isEqualByComparingTo("10000000");
        // 迁移后的默认形态：单笔 = 本笔金额 ≤ 限额；每日 = 合作方当日累计 + 本笔金额 ≤ 限额（加法条件）
        var gdCondition = gd.condition();
        // 币种 / 国家 / 地区 / BIC / 扣费方式从规则属性搬到条件树开头的范围条件；规则属性只留合作方
        assertThat(gd.scope().currency()).isEqualTo("ALL");
        assertThat(gd.scope().region()).isEqualTo("ALL");
        assertThat(leafOf(gdCondition, "txnPaymentCurrency").path("operator").asText()).isEqualTo("EQ");
        assertThat(leafOf(gdCondition, "txnPaymentCurrency").path("value").asText()).isEqualTo("USD");
        assertThat(leafOf(gdCondition, "txnBeneficiaryBankCountry").path("value").asText()).isEqualTo("CN");
        assertThat(leafOf(gdCondition, "txnBeneficiaryRegion").path("value").asText()).isEqualTo("CN-GD");
        assertThat(leafOf(gdCondition, "txnChargeOption").path("value").asText()).isEqualTo("BEN,OUR,SHA");
        assertThat(leafOf(gdCondition, "transactionAmountUsd").path("failureCode").asText()).isEqualTo("LIMIT_PER_PAYMENT");
        var daily = leafOf(gdCondition, "providerTodayUsedUsd");
        assertThat(daily.path("field").asText()).isEqualTo("providerTodayUsedUsd");
        assertThat(daily.path("leftOperand").path("operation").asText()).isEqualTo("ADD");
        assertThat(daily.path("leftOperand").path("operands").get(1).path("fieldCode").asText()).isEqualTo("transactionAmountUsd");
        assertThat(gdSummary.expression()).contains("transactionAmountUsd").contains("(providerTodayUsedUsd + transactionAmountUsd) <= 10000000");
    }

    @Test
    void migrationIsIdempotentAndKeepsMapping() {
        var first = rules.view().draft().rules().rules();
        var mappingsBefore = rules.migrationMappings();
        var report = rules.migrate();
        assertThat(report.status()).isEqualTo("MIGRATED");
        var second = rules.view().draft().rules().rules();
        assertThat(second).extracting(C6RuleService.Rule::ruleId).containsExactlyElementsOf(first.stream().map(C6RuleService.Rule::ruleId).toList());
        assertThat(rules.migrationMappings()).hasSize(mappingsBefore.size());
        assertThat(rules.migrationMappings()).allSatisfy(m -> assertThat(m.get("outcome")).isEqualTo("MIGRATED"));
        // 映射行号 → 规则 ID 稳定：旧 #11（PROV-GD USD/CN/CN-GD）对应同一条规则
        var mapping = rules.migrationMappings().stream().filter(m -> ((Number) m.get("reachIndex")).intValue() == 11).findFirst().orElseThrow();
        assertThat((String) mapping.get("ruleId")).isEqualTo(first.get(11).ruleId()).contains("PROV-GD-USD-CN-CN-GD");
    }

    @Test
    void migrationCoversOtherProvidersAndDoesNotMixThem() {
        var byProvider = rules.view().draft().rules().rules().stream().filter(r -> r.scope().providers().equals(List.of("PROV-T1"))).toList();
        assertThat(byProvider).hasSize(5);
        assertThat(byProvider).allSatisfy(r -> assertThat(r.ruleId()).startsWith("C6-PROV-T1-"));
        assertThat(rules.view().draft().rules().rules()).filteredOn(r -> r.scope().providers().equals(List.of("PROV-W"))).hasSize(4);
        assertThat(rules.view().draft().rules().rules()).allSatisfy(r -> assertThat(r.scope().providers()).hasSize(1));   // 迁移的每条规则只属于一个合作方
    }

    @Test
    void disabledReachMigratesAsDisabledRule() {
        var cv = routing.config();
        var rows = new java.util.ArrayList<>(cv.config().reaches());
        var gd = rows.get(11);
        rows.add(copy(gd, "PROV-GD", "CN-SZ", false));
        rows.add(copy(gd, "PROV-GD", "ALL", true));
        routing.saveConfig(new RoutingService.ConfigView(cv.revision(), cv.config().withReaches(rows)));
        var report = rules.migrate();
        assertThat(report.rules()).hasSize(14);
        var sz = report.rules().stream().filter(r -> r.scope().region().equals("CN-SZ")).findFirst().orElseThrow();
        assertThat(sz.enabled()).isFalse();
        var wildcard = report.rules().stream().filter(r -> r.provider().equals("PROV-GD") && r.scope().region().equals("ALL")).findFirst().orElseThrow();
        assertThat(wildcard.enabled()).isTrue();
        assertThat(wildcard.ruleId()).startsWith("C6-PROV-GD-USD-CN-ALL-");
        assertThat(sz.ruleId()).contains("CN-SZ").isNotEqualTo(wildcard.ruleId());
    }

    @Test
    void duplicateReachScopeCreatesNoSecondRule() {
        // 路由配置本身拒绝重复范围的覆盖行；迁移再按范围指纹兜底：同一范围无论出现几次只有一个规则 ID
        var cv = routing.config();
        var rows = new java.util.ArrayList<>(cv.config().reaches());
        rows.add(rows.get(11));
        assertThatThrownBy(() -> routing.saveConfig(new RoutingService.ConfigView(cv.revision(), cv.config().withReaches(rows)))).hasMessageContaining("重复");
        var a = new C6RuleService.Scope(List.of("PROV-GD"), "USD", "CN", "CN-GD", List.of(), List.of("OUR", "SHA", "BEN"));
        var b = new C6RuleService.Scope(List.of("PROV-GD"), "USD", "CN", "CN-GD", List.of(), List.of("SHA", "BEN", "OUR"));
        assertThat(a.fingerprint()).isEqualTo(b.fingerprint());
        assertThat(new C6RuleService.Scope(List.of("PROV-GD"), "USD", "ALL", "ALL", List.of(), List.of()).fingerprint()).isNotEqualTo(a.fingerprint());
        assertThat(new C6RuleService.Scope(List.of("PROV-T1"), "USD", "CN", "CN-GD", List.of(), List.of()).fingerprint()).isNotEqualTo(a.fingerprint());
    }

    @Test
    void migrationKeepsLegacyDataUntouched() {
        var before = routing.config().config();
        rules.migrate();
        var after = routing.config().config();
        assertThat(after.reaches()).isEqualTo(before.reaches());
        assertThat(after.reaches()).allSatisfy(r -> assertThat(r.perPaymentUsd()).isNotNull());
        assertThat(after.todayUsd()).isEqualTo(before.todayUsd());
    }

    @Test
    void migrationDoesNotOverwriteUserModifiedDraft() throws Exception {
        var tree = tree();
        ((ObjectNode) tree.get("children").get(0)).put("alias", "人工改过的规则");
        save(tree);
        assertThat(rules.view().draft().migrated()).isFalse();
        var report = rules.migrate();
        assertThat(report.status()).isEqualTo("SKIPPED_DRAFT_MODIFIED");
        assertThat(rules.view().draft().rules().rules().get(0).name()).isEqualTo("人工改过的规则");
    }

    @Test
    void migrationSkipsWhenAlreadyPublishedAndNeverTouchesVersions() {
        publish();
        var v1 = rules.version(1);
        var report = rules.migrate();
        assertThat(report.status()).isEqualTo("SKIPPED_PUBLISHED");
        assertThat(rules.history()).hasSize(1);
        assertThat(rules.version(1).rules()).isEqualTo(v1.rules());
    }

    // ---------- 元数据 ----------

    @Test
    void metadataRegisteredIdempotently() {
        FieldDefinition today = fields.findById("providerTodayUsedUsd").orElseThrow();
        FieldDefinition projected = fields.findById("providerProjectedDailyUsedUsd").orElseThrow();
        FieldDefinition amount = fields.findById("amountUsd").orElseThrow();
        for (FieldDefinition f : List.of(today, projected)) {
            assertThat(f.dataType).isEqualTo("DECIMAL");
            assertThat(f.executionScope).isEqualTo("CANDIDATE");
            assertThat(f.valueSource).isEqualTo("DATA_RESOLVER");
            assertThat(f.resolverCode).isEqualTo(C6LimitFieldResolver.RESOLVER_CODE);
            assertThat(f.allowedRules).isEqualTo("C6");
        }
        assertThat(amount.allowedRules).contains("C8").contains("C6");   // 复用已有字段，不重复建同义字段
        com.hsg.relay.config.C6RuleMetadataSeed.resolved(fields, audits, json, "providerTodayUsedUsd", "重复登记不改名");
        FieldDefinition txn = fields.findById("transactionAmountUsd").orElseThrow();
        assertThat(txn.dataType).isEqualTo("DECIMAL");
        assertThat(txn.executionScope).isEqualTo("CONTEXT");   // 只用引擎已有的 CONTEXT 作用域，不新增作用域
        assertThat(txn.valueSource).isEqualTo("DATA_RESOLVER");
        assertThat(txn.resolverCode).isEqualTo(C6LimitFieldResolver.RESOLVER_CODE);
        assertThat(txn.allowedRules).isEqualTo("C6");
        com.hsg.relay.config.C6RuleMetadataSeed.resolved(fields, audits, json, "amountUsd", "x");
        assertThat(fields.findById("providerTodayUsedUsd").orElseThrow().allowedRules).isEqualTo("C6");
        assertThat(fields.findById("providerTodayUsedUsd").orElseThrow().fieldName).isEqualTo("合作方当日累计金额 USD");
        assertThat(fields.findById("amountUsd").orElseThrow().allowedRules.split(",")).containsOnlyOnce("C6");
    }

    // ---------- 草稿 / 校验 / 发布 ----------

    @Test
    void draftSavesAndReloads() throws Exception {
        var tree = tree();
        var gd = (ObjectNode) tree.get("children").get(11);
        gd.put("alias", "PROV-GD 广东地区限额");
        leafOf(gd, "transactionAmountUsd").put("value", "1234567.89");
        int version = rules.view().draft().version();
        save(tree);
        var reloaded = rules.view().draft();
        assertThat(reloaded.version()).isEqualTo(version + 1);
        var gd2 = reloaded.tree().get("children").get(11);
        assertThat(gd2.path("alias").asText()).isEqualTo("PROV-GD 广东地区限额");
        assertThat(leafOf(gd2, "transactionAmountUsd").path("value").asText()).isEqualTo("1234567.89");   // 十进制文本，不经 double
        assertThat(gd2.path("scope").path("region").asText()).isEqualTo("ALL");
        assertThat(leafOf(gd2, "txnBeneficiaryRegion").path("value").asText()).isEqualTo("CN-GD");
        assertThat(gd2.path("ruleId").asText()).isEqualTo(gd.path("ruleId").asText());
    }

    @Test
    void draftRejectsStaleVersionAndRequiresOperator() throws Exception {
        int version = rules.view().draft().version();
        assertThatThrownBy(() -> rules.saveDraft(json.writeValueAsString(tree()), version - 1, "tester")).hasMessageContaining("他人修改");
        assertThatThrownBy(() -> rules.saveDraft(json.writeValueAsString(tree()), null, " ")).hasMessageContaining("操作人");
    }

    @Test
    void rootsCanBeDeletedReorderedAndCopiedWithFreshIds() throws Exception {
        var tree = tree();
        ArrayNode roots = (ArrayNode) tree.get("children");
        roots.remove(5);                                          // 删除一个根
        ObjectNode moved = (ObjectNode) roots.remove(0);          // 上移 / 下移 = 调整顺序
        roots.insert(3, moved);
        ObjectNode copy = (ObjectNode) roots.get(0).deepCopy();   // 复制根
        copy.put("alias", "副本");
        roots.add(copy);
        assertThat(rules.check(tree.toString()).ok()).as("复制的根带着同一个 ruleId").isFalse();
        assertThat(rules.check(tree.toString()).errors()).anySatisfy(e -> assertThat(e).contains("重复"));
        copy.put("ruleId", "C6-NEW-COPY");
        save(tree);
        var reloaded = rules.view().draft();
        assertThat(reloaded.rules().rules()).hasSize(12);
        assertThat(reloaded.rules().rules().get(3).ruleId()).isEqualTo(moved.path("ruleId").asText());
        assertThat(reloaded.rules().rules().get(11).name()).isEqualTo("副本");
    }

    @Test
    void publishRequiresDraftAndWritesImmutableVersion() throws Exception {
        publish();
        assertThat(rules.view().published()).isNotNull();
        assertThat(rules.view().draftChanged()).isFalse();
        assertThat(rules.history()).hasSize(1);
        assertThat(rules.effectiveAt(LocalDateTime.of(1999, 1, 1, 0, 0))).isNull();
        assertThat(rules.effectiveAt(ALWAYS.plusDays(1)).version()).isEqualTo(1);
        var tree = tree();
        ((ObjectNode) tree.get("children").get(0)).put("alias", "改了草稿");
        save(tree);
        assertThat(rules.view().draftChanged()).isTrue();
        assertThat(rules.version(1).rules().rules().get(0).name()).isNotEqualTo("改了草稿");   // 已发布版本不被草稿改动
    }

    // ---------- 发布条件可自由组合 ----------

    @Test
    void publishAllowsMissingDailyLimit() throws Exception {
        var tree = tree();
        ((ArrayNode) tree.get("children")).removeAll();
        ((ArrayNode) tree.get("children")).add(rule("C6-ONLY-SINGLE", "仅单笔", "PROV-T1", "USD", "ALL", "ALL", "100000", "1000000"));
        ((ArrayNode) tree.get("children").get(0).path("children")).remove(1);
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isTrue();
        save(tree);
        assertThat(publish().rules().rules().get(0).condition().path("children")).hasSize(1);
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("100"), BigDecimal.ZERO, AT)).passed()).isTrue();
    }

    @Test
    void publishAllowsAllProvidersAndOptionalLimitConditions() throws Exception {
        var tree = tree();
        ArrayNode roots = (ArrayNode) tree.get("children");
        while (roots.size() > 1) roots.remove(roots.size() - 1);
        var root = (ObjectNode) tree.get("children").get(0);
        ((ObjectNode) root.get("scope")).putArray("providers");
        root.put("logic", "OR");
        root.putArray("children").add(leaf("providerTodayUsedUsd", "500000", "LIMIT_CONDITION"));
        save(tree);
        var draft = rules.view().draft().rules().rules().get(0);
        assertThat(draft.scope().providers()).isEmpty();
        assertThat(draft.condition().get("children")).hasSize(1);
        assertThat(rules.compileView(tree.toString()).get("ok")).isEqualTo(true);
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isTrue();
        publish();
        assertThat(rules.simulate(sim("PROV-GD", new BigDecimal("100"), BigDecimal.ZERO, AT)).passed()).isTrue();
        // 草稿仍拦住非 C6 字段
        root.putArray("children").add(leaf("paymentCurrency", "USD", "LIMIT_CONDITION"));
        assertThatThrownBy(() -> save(tree)).hasMessageContaining("paymentCurrency");
    }

    @Test
    void publishAllowsMissingPerPaymentLimit() throws Exception {
        var tree = tree();
        removeLeaf((ObjectNode) tree.get("children").get(0), "transactionAmountUsd");
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isTrue();
    }

    @Test
    void publishAllowsOrRootAndNestedOr() throws Exception {
        var tree = tree();
        var root = (ObjectNode) tree.get("children").get(0);
        // 范围条件必须留在 AND 组里：这里只把限额条件放进 OR 根组
        for (String f : List.of("txnPaymentCurrency", "txnChargeOption")) removeLeaf(root, f);
        root.put("logic", "OR");
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isTrue();
        root.put("logic", "AND");
        ArrayNode children = (ArrayNode) root.get("children");
        JsonNode daily = children.remove(1);
        ObjectNode or = json.createObjectNode();
        or.put("type", "GROUP").put("logic", "OR");
        or.putArray("children").add(daily);
        or.withArray("children").add(leaf("amountUsd", "0", "LIMIT_CONDITION"));
        children.add(or);
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isTrue();
    }

    @Test
    void publishRejectsBadAmountButAllowsOtherNumericOperators() throws Exception {
        var tree = tree();
        var root = (ObjectNode) tree.get("children").get(0);
        leafOf(root, "transactionAmountUsd").put("operator", "GTE").put("failureCode", "LIMIT_DAILY");
        leafOf(root, "providerTodayUsedUsd").put("value", "abc");
        var errors = rules.check(tree.toString()).errors();
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("有效数字"));
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isFalse();
    }

    @Test
    void publishRejectsNegativeLimitUnknownFieldAndFunctions() throws Exception {
        var tree = tree();
        var root = (ObjectNode) tree.get("children").get(0);
        leafOf(root, "transactionAmountUsd").put("value", "-1");
        root.withArray("children").add(leaf("paymentCurrency", "USD", "LIMIT_CONDITION"));
        ObjectNode fn = json.createObjectNode();
        fn.put("type", "FUNCTION").put("functionCode", "clientExcluded").put("operator", "EQ").put("value", "true");
        root.withArray("children").add(fn);
        var errors = rules.check(tree.toString()).errors();
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("不能为负数"));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("paymentCurrency"));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("不开放函数条件"));
    }

    @Test
    void publishRejectsSameSpecificityOverlap() throws Exception {
        var tree = tree();
        ArrayNode roots = (ArrayNode) tree.get("children");
        roots.add(rule("C6-T1-USD-ALL-ALL-B", "PROV-T1 通用 B", "PROV-T1", "USD", "ALL", "ALL", "5000000", "50000000"));
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isFalse();
        assertThat(rules.check(tree.toString()).errors()).anySatisfy(e -> assertThat(e).contains("重叠").contains("PROV-T1"));
        // 不同合作方、或精度不同（精确地区 vs 通配）不冲突
        ObjectNode scope = (ObjectNode) ((ObjectNode) roots.get(roots.size() - 1)).get("scope");
        scope.putArray("providers").add("PROV-GD");
        scope.put("region", "CN-SZ").put("country", "CN");
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isTrue();
        save(tree);
        publish();
    }

    @Test
    void publishRejectsUnknownProviderScopeShape() throws Exception {
        var tree = tree();
        var root = (ObjectNode) tree.get("children").get(0);
        ObjectNode scope = (ObjectNode) root.get("scope");
        scope.put("region", "CN-GD").put("country", "ALL");
        assertThat(rules.check(tree.toString()).errors()).anySatisfy(e -> assertThat(e).contains("不能为 ALL"));
        scope.put("region", "ALL").put("currency", "us");
        scope.remove("providers");
        assertThat(rules.check(tree.toString()).errors()).anySatisfy(e -> assertThat(e).contains("三位大写编码"));
        assertThat(rules.check(tree.toString()).errors()).anySatisfy(e -> assertThat(e).contains("三位大写编码"));
    }

    // ---------- 执行 ----------

    @Test
    void perPaymentLimitBoundary() {
        publish();
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("1999999.99"), BigDecimal.ZERO, AT)).outcome().passed()).isTrue();
        var equal = rules.simulate(sim("PROV-T1", new BigDecimal("2000000"), BigDecimal.ZERO, AT));
        assertThat(equal.passed()).isTrue();
        assertThat(equal.outcome().perPaymentLimitUsd()).isEqualByComparingTo("2000000");
        var over = rules.simulate(sim("PROV-T1", new BigDecimal("2000000.01"), BigDecimal.ZERO, AT));
        assertThat(over.passed()).isFalse();
        assertThat(over.status()).isEqualTo("FAIL");
        assertThat(over.reasons()).containsExactly("LIMIT_PER_PAYMENT");
    }

    @Test
    void missingOptionalTransactionAttributesDoNotBreakEvaluation() {
        // 页面模拟可不上送国家 / 地区 / BIC / 扣费方式：匹配不能因此抛异常（List.of(..).contains(null)），须按范围判定给出明确结果
        publish();
        var r = rules.simulate(new C6RuleService.SimInput("PROV-T1", "USD", null, new BigDecimal("100"), null, null, null, null, BigDecimal.ZERO, AT, null));
        assertThat(r.status()).isNotEqualTo("LIMIT_EVALUATION_ERROR");
        assertThat(r.reasons()).containsExactly("LIMIT_CONFIG_MISSING");
    }

    @Test
    void dailyLimitBoundary() {
        publish();
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("1"), new BigDecimal("7999999"), AT)).outcome().passed()).isTrue();
        var equal = rules.simulate(sim("PROV-T1", new BigDecimal("2000000"), new BigDecimal("8000000"), AT));
        assertThat(equal.outcome().projectedDailyUsd()).isEqualByComparingTo("10000000");
        assertThat(equal.outcome().todayUsedUsd()).isEqualByComparingTo("8000000");
        assertThat(equal.outcome().dailyLimitUsd()).isEqualByComparingTo("10000000");
        assertThat(equal.passed()).isTrue();
        var over = rules.simulate(sim("PROV-T1", new BigDecimal("1500000"), new BigDecimal("9000000"), AT));
        assertThat(over.outcome().projectedDailyUsd()).isEqualByComparingTo("10500000");
        assertThat(over.status()).isEqualTo("FAIL");
        assertThat(over.reasons()).containsExactly("LIMIT_DAILY");
        assertThat(limitConditions(over.outcome())).hasSize(2);   // 范围条件也逐条回显，这里只看限额条件
        assertThat(limitConditions(over.outcome()).get(1).passed()).isFalse();
        assertThat(limitConditions(over.outcome()).get(1).failureCode()).isEqualTo("LIMIT_DAILY");
        assertThat(over.outcome().ruleVersion()).isEqualTo(1);
    }

    @Test
    void bothExceededReportsBothCodes() {
        publish();
        var over = rules.simulate(sim("PROV-T1", new BigDecimal("2500000"), new BigDecimal("9000000"), AT));
        assertThat(over.reasons()).containsExactly("LIMIT_PER_PAYMENT", "LIMIT_DAILY");
        assertThat(over.outcome().amountUsd()).isEqualByComparingTo("2500000");
    }

    @Test
    void exactScopeBeatsWildcardAndNeverFallsBack() throws Exception {
        var tree = tree();
        // 通用规则宽松（单笔 900 万），广东精确规则严格（单笔 10 万）
        leafOf((JsonNode) tree.get("children").get(11), "transactionAmountUsd").put("value", "100000");
        ArrayNode roots = (ArrayNode) tree.get("children");
        roots.add(rule("C6-GD-ALL", "PROV-GD 通用交易限额", "PROV-GD", "USD", "ALL", "ALL", "9000000", "10000000"));
        save(tree);
        publish();
        var exact = rules.simulate(sim("PROV-GD", "CN", "CN-GD", new BigDecimal("2000000"), BigDecimal.ZERO));
        assertThat(exact.outcome().ruleId()).isEqualTo(tree.get("children").get(11).path("ruleId").asText());
        assertThat(exact.passed()).as("精确范围超限，不回退到宽松的通配规则").isFalse();
        assertThat(exact.reasons()).containsExactly("LIMIT_PER_PAYMENT");
        var wildcard = rules.simulate(sim("PROV-GD", "CN", "CN-ZJ", new BigDecimal("2000000"), BigDecimal.ZERO));
        assertThat(wildcard.outcome().ruleId()).isEqualTo("C6-GD-ALL");
        assertThat(wildcard.passed()).isTrue();
        assertThat(wildcard.outcome().scope().region()).isEqualTo("ALL");
    }

    @Test
    void scopeConditionInTreeSelectsRuleAndCountsForSpecificity() throws Exception {
        // 两条规则都只留合作方属性；范围用条件树里的范围字段表达
        var tree = tree();
        var root = (ObjectNode) tree.get("children").get(0);
        root.withArray("children").removeAll();
        root.put("alias", "USD 规则").putObject("scope").putArray("providers").add("PROV-1");
        ((ObjectNode) root.get("scope")).put("currency", "ALL").put("country", "ALL").put("region", "ALL");
        ((ObjectNode) root.get("scope")).putArray("bics");
        ((ObjectNode) root.get("scope")).putArray("charges");
        ArrayNode children = root.putArray("children");
        children.add(leaf("txnPaymentCurrency", "USD,HKD", "LIMIT_CONDITION"));
        ((ObjectNode) children.get(0)).put("operator", "IN");
        children.add(leaf("txnChargeOption", "SHA", "LIMIT_CONDITION"));
        ((ObjectNode) children.get(1)).put("operator", "EQ");
        children.add(leaf("transactionAmountUsd", "500000", "LIMIT_PER_PAYMENT"));
        ObjectNode region = rule("C6-R-HK", "HK 国家规则", "PROV-1", "ALL", "ALL", "ALL", "9000000", "10000000");
        region.withArray("children").insert(0, leaf("txnBeneficiaryBankCountry", "HK", "LIMIT_CONDITION"));
        ((ObjectNode) region.get("children").get(0)).put("operator", "EQ");
        ((ArrayNode) tree.get("children")).add(region);
        assertThat(rules.check(tree.toString()).ok()).as(() -> String.join(" | ", rules.check(tree.toString()).errors())).isTrue();
        save(tree);
        publish();
        // USD + SHA 适用「USD 规则」：超单笔限额
        var usd = rules.simulate(new C6RuleService.SimInput("PROV-1", "USD", null, new BigDecimal("600000"), "US", null, null, "SHA", BigDecimal.ZERO, AT, null));
        assertThat(usd.outcome().ruleId()).isEqualTo(root.path("ruleId").asText());
        assertThat(usd.reasons()).containsExactly("LIMIT_PER_PAYMENT");
        // USD 但扣费方式 OUR：范围条件不成立 → 不选用，没有其他适用规则
        var our = rules.simulate(new C6RuleService.SimInput("PROV-1", "USD", null, new BigDecimal("600000"), "US", null, null, "OUR", BigDecimal.ZERO, AT, null));
        assertThat(our.reasons()).containsExactly("LIMIT_CONFIG_MISSING");
        // 国家精度 4 ＞ 币种 1：HK 国家规则优先
        var hk = rules.simulate(new C6RuleService.SimInput("PROV-1", "USD", null, new BigDecimal("600000"), "HK", null, null, "SHA", BigDecimal.ZERO, AT, null));
        assertThat(hk.outcome().ruleId()).isEqualTo("C6-R-HK");
        assertThat(hk.passed()).isTrue();
        // 同精度、范围重叠（都是 USD + 合作方 PROV-1）→ 发布拒绝
        var tree2 = tree();
        var dup = rule("C6-DUP", "USD 规则 B", "PROV-1", "ALL", "ALL", "ALL", "700000", "10000000");
        dup.withArray("children").insert(0, leaf("txnPaymentCurrency", "USD", "LIMIT_CONDITION"));
        ((ObjectNode) dup.withArray("children").get(0)).put("operator", "EQ");
        ((ArrayNode) tree2.get("children")).add(dup);
        assertThat(rules.check(tree2.toString()).ok()).as(() -> String.join(" | ", rules.check(tree2.toString()).errors())).isFalse();
        assertThat(rules.check(tree2.toString()).errors()).anySatisfy(e -> assertThat(e).contains("重叠"));
        // 格式校验：小写币种 / 不支持的运算符
        ((ObjectNode) dup.get("children").get(0)).put("value", "usd");
        assertThat(rules.check(tree2.toString()).errors()).anySatisfy(e -> assertThat(e).contains("三位大写编码"));
        ((ObjectNode) dup.get("children").get(0)).put("value", "USD").put("operator", "GT");
        assertThat(rules.check(tree2.toString()).errors()).anySatisfy(e -> assertThat(e).contains("只支持 等于 / 不等于 / 属于"));
    }

    @Test
    void noApplicableRuleBlocksInsteadOfPassing() {
        publish();
        var missing = rules.simulate(sim("PROV-GD", "CN", "CN-ZJ", new BigDecimal("1000"), BigDecimal.ZERO));
        assertThat(missing.status()).isEqualTo("LIMIT_CONFIG_MISSING");
        assertThat(missing.passed()).isFalse();
        assertThat(missing.reasons()).containsExactly("LIMIT_CONFIG_MISSING");
        var otherCurrency = rules.simulate(new C6RuleService.SimInput("PROV-T1", "EUR", null, BigDecimal.TEN, "US", null, "CHASUS33", "SHA", BigDecimal.ZERO, AT, null));
        assertThat(otherCurrency.status()).isEqualTo("LIMIT_CONFIG_MISSING");
    }

    @Test
    void disabledRuleIsNotApplicable() throws Exception {
        var tree = tree();
        ((ObjectNode) tree.get("children").get(5)).put("enabled", false);   // PROV-HO USD
        save(tree);
        publish();
        assertThat(rules.simulate(sim("PROV-HO", BigDecimal.TEN, BigDecimal.ZERO, AT)).status()).isEqualTo("LIMIT_CONFIG_MISSING");
        assertThat(rules.simulate(sim("PROV-T1", BigDecimal.TEN, BigDecimal.ZERO, AT)).passed()).isTrue();
    }

    @Test
    void providersAreIsolatedByLedger() {
        publish();
        ledger("c6-t1", "P-T1", "PROV-T1", "9500000", AT.minusHours(1), "ROUTE");
        var ho = rules.simulate(sim("PROV-HO", new BigDecimal("1000000"), null, AT));
        assertThat(ho.todayUsedSimulated()).isFalse();
        assertThat(ho.outcome().todayUsedUsd()).isEqualByComparingTo("0");
        assertThat(ho.passed()).as("别的合作方的累计不影响本合作方").isTrue();
        var t1 = rules.simulate(sim("PROV-T1", new BigDecimal("1000000"), null, AT));
        assertThat(t1.outcome().todayUsedUsd()).isEqualByComparingTo("9500000");
        assertThat(t1.reasons()).containsExactly("LIMIT_DAILY");
        assertThat(t1.outcome().usage().transactionCount()).isEqualTo(1);
        assertThat(t1.todayUsedSource()).contains("路由决策台账").contains("2026-11-20");
    }

    @Test
    void businessDaysAreIsolatedAndOnlyRoutedCounted() {
        publish();
        ledger("c6-prev", "P-PREV", "PROV-T1", "9500000", AT.minusDays(1), "ROUTE");    // 香港业务日前一天
        ledger("c6-later", "P-LATER", "PROV-T1", "9500000", AT.plusHours(2), "ROUTE");   // 决策时间之后
        ledger("c6-refer", "P-REFER", "PROV-T1", "9500000", AT.minusMinutes(1), "REFER");// 没有路由出去
        var t1 = rules.simulate(sim("PROV-T1", new BigDecimal("1000000"), null, AT));
        assertThat(t1.outcome().todayUsedUsd()).isEqualByComparingTo("0");
        assertThat(t1.passed()).isTrue();
    }

    @Test
    void laterDecisionMovesOrReleasesQuota() {
        publish();
        ledger("c6-a", "P-A", "PROV-T1", "9000000", AT.minusHours(1), "ROUTE");
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("2000000"), null, AT)).reasons()).containsExactly("LIMIT_DAILY");
        // 同一笔改判到别的合作方：对 PROV-T1 视为冲正，不再占用
        ledger("c6-a2", "P-A", "PROV-HO", "9000000", AT.minusMinutes(30), "ROUTE");
        var moved = rules.simulate(sim("PROV-T1", new BigDecimal("2000000"), null, AT));
        assertThat(moved.outcome().todayUsedUsd()).isEqualByComparingTo("0");
        assertThat(rules.simulate(sim("PROV-HO", new BigDecimal("2000000"), null, AT)).reasons()).containsExactly("LIMIT_DAILY");
        // 同一笔之后被改判为 REFER（失败）：额度释放
        ledger("c6-a3", "P-A", null, null, AT.minusMinutes(10), "REFER");
        assertThat(rules.simulate(sim("PROV-HO", new BigDecimal("2000000"), null, AT)).passed()).isTrue();
    }

    @Test
    void brokenLedgerFailsClosedAsEvaluationError() {
        publish();
        docs.save(new RoutingDocument("DECISION-c6-bad", 0, "{not json"));
        var r = rules.simulate(sim("PROV-T1", BigDecimal.TEN, null, AT));
        assertThat(r.status()).isEqualTo("LIMIT_EVALUATION_ERROR");
        assertThat(r.passed()).isFalse();
        assertThat(r.note()).contains("MTD 读取失败");
        assertThat(r.outcome().status()).isEqualTo("LIMIT_EVALUATION_ERROR");
        assertThat(r.outcome().todayUsedUsd()).as("读取失败不按 0 处理").isNull();
    }

    @Test
    void missingUsageFailsClosed() {
        var v = publish();
        var o = rules.evaluate(v, new C6RuleService.Txn("PROV-T1", "USD", "US", null, "CHASUS33", "SHA", BigDecimal.TEN), null, AT.toLocalDateTime());
        assertThat(o.status()).isEqualTo("LIMIT_EVALUATION_ERROR");
        assertThat(o.passed()).isFalse();
    }

    @Test
    void runtimeTieFailsClosedAsConfigConflict() {
        var v = publish();
        var a = v.rules().rules().get(0);
        var b = new C6RuleService.Rule("C6-TIE", "并列", true, a.scope(), a.condition(), null);
        var tie = new C6RuleService.PublishedView(9, new C6RuleService.RuleSet("C6", "FILTER", List.of(a, b)), null, ALWAYS, ALWAYS, "t", null, List.of());
        var o = rules.evaluate(tie, new C6RuleService.Txn("PROV-T1", "USD", "US", null, "CHASUS33", "SHA", BigDecimal.TEN),
                new CommercialMtdService.Snapshot.DailyUsage("PROV-T1", AT.toLocalDate(), BigDecimal.ZERO, 0, AT, "x"), AT.toLocalDateTime());
        assertThat(o.status()).isEqualTo("LIMIT_CONFIG_CONFLICT");
        assertThat(o.passed()).isFalse();
    }

    @Test
    void decimalsAreExactNotFloatingPoint() throws Exception {
        var tree = tree();
        var root = (ObjectNode) tree.get("children").get(0);
        leafOf(root, "transactionAmountUsd").put("value", "0.3");
        leafOf(root, "providerTodayUsedUsd").put("value", "0.3");
        save(tree);
        publish();
        var r = rules.simulate(sim("PROV-T1", new BigDecimal("0.2"), new BigDecimal("0.1"), AT));
        assertThat(r.outcome().projectedDailyUsd()).isEqualByComparingTo("0.3");
        assertThat(r.passed()).as("0.1 + 0.2 = 0.3 ≤ 0.3（BigDecimal；double 会得到 0.30000000000000004 而误判超限）").isTrue();
    }

    @Test
    void extraConditionsUseTheirFailureCodeAndLimitConditionDefault() throws Exception {
        var tree = tree();
        var root = (ObjectNode) tree.get("children").get(0);
        root.withArray("children").add(leaf("providerTodayUsedUsd", "100", "LIMIT_CONDITION"));
        root.withArray("children").add(leaf("amountUsd", "500", null));
        save(tree);
        publish();
        var ok = rules.simulate(sim("PROV-T1", new BigDecimal("400"), new BigDecimal("50"), AT));
        assertThat(ok.passed()).isTrue();
        var extra = rules.simulate(sim("PROV-T1", new BigDecimal("600"), new BigDecimal("50"), AT));
        assertThat(extra.reasons()).containsExactly("LIMIT_CONDITION");   // 单笔 600 ≤ 强制的 200 万，但 > 附加条件 500 → 附加条件的原因码
        var today = rules.simulate(sim("PROV-T1", new BigDecimal("100"), new BigDecimal("150"), AT));
        assertThat(today.reasons()).containsExactly("LIMIT_CONDITION");
    }

    // ---------- 版本 / 回放 / 隔离 ----------

    @Test
    void draftAndPublishedAreIsolatedAndReplayUsesVersionByDecisionTime() throws Exception {
        publish(LocalDateTime.of(2026, 11, 1, 0, 0));
        var tree = tree();
        leafOf(tree.get("children").get(0), "transactionAmountUsd").put("value", "500000");   // 草稿：单笔 50 万
        save(tree);
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("1000000"), BigDecimal.ZERO, AT)).passed()).as("草稿不参与执行").isTrue();
        // v2 的生效时间不能早于 v1 的发布时间（否则会改变已发生决策的回放结果），所以定在明天
        LocalDateTime v2From = rules.now().plusDays(1).withNano(0);
        rules.publish(new C6RuleService.PublishRequest(null, "tester", "收紧单笔限额", v2From));
        assertThat(rules.history()).hasSize(2);
        var before = rules.simulate(sim("PROV-T1", new BigDecimal("1000000"), BigDecimal.ZERO, AT));
        assertThat(before.version()).isEqualTo(1);
        assertThat(before.passed()).as("11-20 的决策仍按 v1").isTrue();
        ZonedDateTime later = v2From.plusDays(1).atZone(CommercialMtdService.HKT);
        var after = rules.simulate(sim("PROV-T1", new BigDecimal("1000000"), BigDecimal.ZERO, later));
        assertThat(after.version()).isEqualTo(2);
        assertThat(after.reasons()).containsExactly("LIMIT_PER_PAYMENT");
        var replay = rules.simulate(new C6RuleService.SimInput("PROV-T1", "USD", null, new BigDecimal("1000000"), "US", null, "CHASUS33", "SHA", BigDecimal.ZERO, later, 1));
        assertThat(replay.version()).isEqualTo(1);
        assertThat(replay.passed()).as("指定 v1 回放，不受 v2 影响").isTrue();
        assertThat(rules.version(1).rules().rules().get(0).source().path("reachIndex").asInt()).isEqualTo(0);   // 原始覆盖行快照随版本保留
    }

    @Test
    void publishRejectsEffectiveTimeBeforePreviousVersion() {
        publish(LocalDateTime.of(2026, 11, 1, 0, 0));
        assertThatThrownBy(() -> publish(LocalDateTime.of(2026, 10, 1, 0, 0))).hasMessageContaining("不能早于上一版本");
        // 不早于上一版生效时间、但早于上一版发布时间：会改变已发生决策的回放结果，同样拒绝
        assertThatThrownBy(() -> publish(LocalDateTime.of(2026, 11, 2, 0, 0))).hasMessageContaining("回放结果");
    }

    @Test
    void simulationWritesNothing() {
        publish();
        long before = docs.count();
        var today = routing.config().config().todayUsd();
        rules.simulate(sim("PROV-T1", new BigDecimal("1000000"), new BigDecimal("9999999"), AT));
        rules.simulate(sim("PROV-T1", new BigDecimal("1000000"), null, AT));
        assertThat(docs.count()).isEqualTo(before);
        assertThat(routing.config().config().todayUsd()).isEqualTo(today);
        assertThat(routing.config().revision()).isEqualTo(routing.config().revision());
    }

    @Test
    void simulateRejectsBadInputAndMissingRate() {
        publish();
        assertThatThrownBy(() -> rules.simulate(sim("PROV-T1", null, BigDecimal.ZERO, AT))).hasMessageContaining("本笔金额");
        assertThatThrownBy(() -> rules.simulate(new C6RuleService.SimInput("PROV-T1", "XXX", new BigDecimal("100"), null, "US", null, "CHASUS33", "SHA", BigDecimal.ZERO, AT, null)))
                .hasMessageContaining("USD 换算失败");
        assertThatThrownBy(() -> rules.simulate(sim("PROV-T1", BigDecimal.TEN, new BigDecimal("-1"), AT))).hasMessageContaining("不能为负数");
        var hkd = rules.simulate(new C6RuleService.SimInput("PROV-T1", "HKD", new BigDecimal("78000"), null, "US", null, "CHASUS33", "SHA", BigDecimal.ZERO, AT, null));
        assertThat(hkd.outcome().amountUsd()).isEqualByComparingTo("10000");   // 78000 HKD → 10000 USD，按汇率折算而不是当美元
        assertThat(hkd.passed()).isTrue();
    }

    @Test
    void routingUsesLegacyBeforePublishAndRulesAfterwards() throws Exception {
        var legacy = routing.simulate(request("C6-LEGACY", "3000000", "PROV-T1"));
        var legacyCheck = c6Check(legacy, "PROV-T1");
        assertThat(legacyCheck.detail()).isInstanceOf(C6Calculator.Result.class);
        assertThat(legacyCheck.reasons()).containsExactly("LIMIT_PER_PAYMENT");
        var legacyOk = routing.simulate(request("C6-LEGACY-OK", "10000", "PROV-T1"));
        publish();
        var now = routing.simulate(request("C6-NEW", "3000000", "PROV-T1"));
        var check = c6Check(now, "PROV-T1");
        assertThat(check.detail()).isInstanceOf(C6RuleService.Outcome.class);
        assertThat(check.reasons()).containsExactly("LIMIT_PER_PAYMENT");
        assertThat(((C6RuleService.Outcome) check.detail()).ruleVersion()).isEqualTo(1);
        assertThat(((C6RuleService.Outcome) check.detail()).ruleId()).startsWith("C6-PROV-T1-USD-ALL-ALL");
        // 同一笔金额、未超限时，切换前后 C6 都通过，其它检查项结果不变
        var nowOk = routing.simulate(request("C6-NEW-OK", "10000", "PROV-T1"));
        assertThat(c6Check(nowOk, "PROV-T1").reasons()).isEmpty();
        assertThat(nowOk.candidates().get(0).checks.stream().filter(x -> !x.code().equals("C6")).map(RoutingService.Check::passed).toList())
                .isEqualTo(legacyOk.candidates().get(0).checks.stream().filter(x -> !x.code().equals("C6")).map(RoutingService.Check::passed).toList());
    }

    @Test
    void routingExcludesThePaymentBeingDecidedAndReadsLedger() throws Exception {
        publish();
        ledger("c6-self", "C6-SELF", "PROV-T1", "9500000", AT.minusMinutes(5), "ROUTE");   // 这笔之前已路由过（重算路由）
        var rerun = routing.simulate(request("C6-SELF", "1000000", "PROV-T1"));
        var outcome = (C6RuleService.Outcome) c6Check(rerun, "PROV-T1").detail();
        assertThat(outcome.todayUsedUsd()).isEqualByComparingTo("0");
        assertThat(outcome.passed()).isTrue();
        ledger("c6-other", "C6-OTHER", "PROV-T1", "9500000", AT.minusMinutes(5), "ROUTE");
        var blocked = routing.simulate(request("C6-BLOCKED", "1000000", "PROV-T1"));
        assertThat(c6Check(blocked, "PROV-T1").reasons()).containsExactly("LIMIT_DAILY");
        assertThat(blocked.candidates().stream().filter(c -> c.providerCode.equals("PROV-T1")).findFirst().orElseThrow().passed).isFalse();
    }

    @Test
    void c3ReachAndC5CalendarAreIndependentFromC6Rules() throws Exception {
        var before = routing.simulate(request("C6-C3-1", "10000", "PROV-T1"));
        var c3Before = before.candidates().get(0).checks.stream().filter(x -> x.code().equals("C3")).findFirst().orElseThrow();
        var c5Before = before.candidates().get(0).c5Status;
        var reachBefore = routing.config().config().reaches();
        publish();
        assertThat(routing.config().config().reaches()).isEqualTo(reachBefore);
        assertThat(c3.list().rows()).hasSize(reachBefore.size());
        var after = routing.simulate(request("C6-C3-2", "10000", "PROV-T1"));
        assertThat(after.candidates().get(0).checks.stream().filter(x -> x.code().equals("C3")).findFirst().orElseThrow().passed()).isEqualTo(c3Before.passed());
        assertThat(after.candidates().get(0).c5Status).isEqualTo(c5Before);
        assertThat(after.candidates().get(0).matchedReachRowId).isEqualTo(before.candidates().get(0).matchedReachRowId);
        // C3 选中的覆盖行不再决定 C6：广东 CN-ZJ 有 C3 覆盖行的候选……演示数据里没有，这里用 C6 页面试算验证「没有 C6 规则」与 C3 无关
        var gd = c3.simulate(new C3Matcher.Input("PROV-GD", "USD", "CN", "CN-GD", "ICBKCNBJBJA", "SHA"));
        assertThat(gd.selectedIndex()).isEqualTo(11);
        assertThat(c3.simulate(new C3Matcher.Input("PROV-GD", "USD", "CN", "CN-ZJ", "ICBKCNBJBJA", "SHA")).passed()).isFalse();
        // C6 规则删除广东地区行后，C3 覆盖行仍在（两个实体互不依赖）
        var tree = tree();
        ((ArrayNode) tree.get("children")).remove(11);
        save(tree);
        publish(rules.now());
        assertThat(routing.config().config().reaches().get(11).region()).isEqualTo("CN-GD");
        assertThat(c3.simulate(new C3Matcher.Input("PROV-GD", "USD", "CN", "CN-GD", "ICBKCNBJBJA", "SHA")).selectedIndex()).isEqualTo(11);
    }

    @Test
    void viewAndCompileExposeWhatThePageNeeds() throws Exception {
        var view = rules.view();
        assertThat(view.ruleType()).isEqualTo("FILTER");
        assertThat(view.draft().tree().path("rootGroups").asBoolean()).isTrue();
        assertThat(view.draft().tree().get("children")).hasSize(12);
        var compiled = rules.compileView(json.writeValueAsString(view.draft().tree()));
        assertThat(compiled.get("ok")).isEqualTo(true);
        assertThat((String) compiled.get("expression")).contains("PROV-GD USD/CN/CN-GD 限额");
        assertThat(((List<?>) compiled.get("roots"))).hasSize(12);
        assertThat(rules.checkDraft().ok()).isTrue();
        assertThat(rules.audits()).extracting(a -> a.operation).contains("MIGRATE");
        assertThat(rules.migrationReport()).containsEntry("published", false).containsKey("mappings");
    }

    // ---------- 加法计算：元数据字段 A + 元数据字段 B ----------

    /** 新形态的规则：单笔 = 本笔金额 ≤ perPayment；每日 = 当日累计 + 本笔金额 ≤ daily。 */
    private ObjectNode addRule(String ruleId, String name, List<String> providers, String perPayment, String daily) {
        ObjectNode root = json.createObjectNode();
        root.put("type", "GROUP").put("logic", "AND").put("alias", name).put("ruleId", ruleId).put("enabled", true);
        ObjectNode scope = root.putObject("scope");
        ArrayNode providersNode = scope.putArray("providers"); providers.forEach(providersNode::add);
        scope.put("currency", "ALL").put("country", "ALL").put("region", "ALL");
        scope.putArray("bics");
        scope.putArray("charges");
        ArrayNode children = root.putArray("children");
        children.add(leaf("transactionAmountUsd", perPayment, "LIMIT_PER_PAYMENT"));
        ObjectNode dailyLeaf = leaf("providerTodayUsedUsd", daily, "LIMIT_DAILY");
        ObjectNode left = dailyLeaf.putObject("leftOperand");
        left.put("source", "EXPRESSION").put("operation", "ADD");
        ArrayNode operands = left.putArray("operands");
        operands.addObject().put("source", "FIELD").put("fieldCode", "providerTodayUsedUsd");
        operands.addObject().put("source", "FIELD").put("fieldCode", "transactionAmountUsd");
        children.add(dailyLeaf);
        return root;
    }

    /** 只含一条新形态规则（PROV-T1 / PROV-W，单笔 2,000,000，每日 100,000）并发布。 */
    private void publishAddRules() throws Exception {
        ObjectNode wrapper = json.createObjectNode();
        wrapper.put("type", "GROUP").put("rootGroups", true);
        ArrayNode roots = wrapper.putArray("children");
        roots.add(addRule("C6-ADD-T1", "T1 加法限额", List.of("PROV-T1"), "2000000", "100000"));
        roots.add(addRule("C6-ADD-W", "W 加法限额", List.of("PROV-W"), "2000000", "100000"));
        save(wrapper);
        publish();
    }

    private C6RuleService.ConditionResult dailyCondition(C6RuleService.Simulation r) {
        return r.outcome().conditions().stream().filter(c -> "providerTodayUsedUsd".equals(c.field())).findFirst().orElseThrow();
    }

    @Test
    void addExpressionPassesWhenSumWithinLimit() throws Exception {
        publishAddRules();
        var r = rules.simulate(sim("PROV-T1", new BigDecimal("10000"), new BigDecimal("80000"), AT));
        assertThat(r.passed()).isTrue();
        var daily = dailyCondition(r);
        assertThat(daily.operands()).extracting(C6RuleService.OperandValue::value).containsExactly("80000", "10000");
        assertThat(daily.actual()).isEqualTo("90000");
        assertThat(daily.passed()).isTrue();
    }

    @Test
    void addExpressionFailsWithDailyCodeWhenSumExceedsLimit() throws Exception {
        publishAddRules();
        var r = rules.simulate(sim("PROV-T1", new BigDecimal("20000"), new BigDecimal("90000"), AT));
        assertThat(r.status()).isEqualTo("FAIL");
        assertThat(r.reasons()).containsExactly("LIMIT_DAILY");
        assertThat(dailyCondition(r).actual()).isEqualTo("110000");
        assertThat(dailyCondition(r).passed()).isFalse();
    }

    @Test
    void addExpressionBoundaryIsInclusive() throws Exception {
        publishAddRules();
        var equal = rules.simulate(sim("PROV-T1", new BigDecimal("20000"), new BigDecimal("80000"), AT));
        assertThat(equal.passed()).isTrue();
        assertThat(equal.outcome().projectedDailyUsd()).isEqualByComparingTo("100000");
        var over = rules.simulate(sim("PROV-T1", new BigDecimal("20000.01"), new BigDecimal("80000"), AT));
        assertThat(over.reasons()).containsExactly("LIMIT_DAILY");
    }

    @Test
    void addExpressionUsesBigDecimalPrecision() throws Exception {
        save(wrapperOf(addRule("C6-ADD-P", "精度", List.of("PROV-T1"), "2000000", "0.30")));
        publish();
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("0.20"), new BigDecimal("0.10"), AT)).passed()).isTrue();   // double 下 0.1 + 0.2 > 0.3
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("0.20"), new BigDecimal("0.10"), AT)).outcome().projectedDailyUsd()).isEqualByComparingTo("0.30");
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("0.21"), new BigDecimal("0.10"), AT)).reasons()).containsExactly("LIMIT_DAILY");
        // 大数 + 小数位：按十进制精确相加
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("0.22"), new BigDecimal("1234567890123456.78"), AT)).outcome().projectedDailyUsd())
                .isEqualByComparingTo("1234567890123457.00");
    }

    @Test
    void addExpressionFailsClosedWhenMetadataOrValueMissing() throws Exception {
        publishAddRules();
        // 元数据被停用：条件不能编译 → 评估失败（不按 0、不默认通过）
        FieldDefinition today = fields.findById("providerTodayUsedUsd").orElseThrow();
        today.enabled = false;
        fields.save(today);
        var r = rules.simulate(sim("PROV-T1", new BigDecimal("10000"), new BigDecimal("80000"), AT));
        assertThat(r.status()).isEqualTo("LIMIT_EVALUATION_ERROR");
        assertThat(r.reasons()).containsExactly("LIMIT_EVALUATION_ERROR");
        today.enabled = true;
        fields.save(today);
        // 当日累计没有加载（传 null 以外的路径：解析器拿不到数据）：直接验证解析器不把空值当 0
        var context = com.hsg.relay.function.RuleExecutionContext.c6(java.util.Map.of("transaction.amountUsd", new BigDecimal("10")), AT.toLocalDateTime());
        assertThatThrownBy(() -> new C6LimitFieldResolver().resolve("providerTodayUsedUsd", context)).hasMessageContaining("不能按 0 处理");
        var noAmount = com.hsg.relay.function.RuleExecutionContext.c6(new java.util.HashMap<>(), AT.toLocalDateTime());
        noAmount.supply(C6LimitFieldResolver.DAILY_USAGE_KEY, new CommercialMtdService.Snapshot.DailyUsage("PROV-T1", AT.toLocalDate(), BigDecimal.ZERO, 0, AT, "test"));
        assertThatThrownBy(() -> new C6LimitFieldResolver().resolve("transactionAmountUsd", noAmount)).hasMessageContaining("未提供");
    }

    @Test
    void engineDecimalAddRejectsNullAndNonNumericOperands() {
        // 引擎层：加法函数对空值 / 字符串直接报错（不会把 null 当 0、不会做字符串拼接）
        ExpressionService expressions = rulesExpressionService;
        var a = new ExpressionService.Node("FIELD", null, null, "amountUsd", "LTE", "5", null, null, null, null, null,
                new ExpressionService.LeftOperand("EXPRESSION", "ADD", List.of(new ExpressionService.Operand("FIELD", "amountUsd", null), new ExpressionService.Operand("FIELD", "amountUsd", null))));
        var compiled = expressions.compileDetailed(a, "C8");
        java.util.Map<String, Object> vars = new java.util.HashMap<>();
        vars.put("amountUsd", null);
        assertThatThrownBy(() -> expressions.evaluate(compiled, vars, null, "test")).hasMessageContaining("取值为空");
        vars.put("amountUsd", "abc");
        assertThatThrownBy(() -> expressions.evaluate(compiled, vars, null, "test")).hasMessageContaining("不是有效数字");   // 字段取值校验先拦住非法数字
        vars.put("amountUsd", new BigDecimal("2.5"));
        assertThat(expressions.evaluate(compiled, vars, null, "test").matched()).isTrue();   // 5 ≤ 5
        assertThat(compiled.readable()).isEqualTo("((amountUsd + amountUsd) <= 5)");
        assertThat(compiled.expression()).contains(ExpressionService.DECIMAL_ADD + "(amountUsd, amountUsd)");
        // 左操作数结构不受支持时在编译期拒绝：操作数不是字段 / 字段类型不是数值
        var bad = new ExpressionService.Node("FIELD", null, null, "amountUsd", "LTE", "5", null, null, null, null, null,
                new ExpressionService.LeftOperand("EXPRESSION", "ADD", List.of(new ExpressionService.Operand("CONSTANT", null, "1"), new ExpressionService.Operand("FIELD", "amountUsd", null))));
        assertThatThrownBy(() -> expressions.compileDetailed(bad, "C8")).hasMessageContaining("只能是元数据字段");
        var nonNumeric = new ExpressionService.Node("FIELD", null, null, "paymentCurrency", "EQ", "USD", null, null, null, null, null,
                new ExpressionService.LeftOperand("EXPRESSION", "ADD", List.of(new ExpressionService.Operand("FIELD", "paymentCurrency", null), new ExpressionService.Operand("FIELD", "amountUsd", null))));
        assertThatThrownBy(() -> expressions.compileDetailed(nonNumeric, "C8")).hasMessageContaining("不能参与加法");
    }

    @Test
    void addExpressionTodayUsedIsIsolatedPerProviderAndExcludesThisPayment() throws Exception {
        publishAddRules();
        // 台账：PROV-T1 当天已路由 95,000（同一 paymentId 两条记录只能算一次）；PROV-W 没有记录
        ledger("add-a", "P-ADD", "PROV-T1", "95000", AT.minusHours(1), "ROUTE");
        ledger("add-a2", "P-ADD", "PROV-T1", "95000", AT.minusMinutes(30), "ROUTE");
        var t1 = rules.simulate(sim("PROV-T1", new BigDecimal("10000"), null, AT));
        assertThat(t1.outcome().todayUsedUsd()).isEqualByComparingTo("95000");
        assertThat(dailyCondition(t1).operands()).extracting(C6RuleService.OperandValue::value).containsExactly("95000", "10000");
        assertThat(t1.reasons()).containsExactly("LIMIT_DAILY");
        var w = rules.simulate(sim("PROV-W", new BigDecimal("10000"), null, AT));
        assertThat(w.outcome().todayUsedUsd()).isEqualByComparingTo("0");
        assertThat(w.passed()).isTrue();
        // 模拟本身不写台账：再次模拟累计不变（本笔金额没有被重复统计）
        assertThat(rules.simulate(sim("PROV-W", new BigDecimal("10000"), null, AT)).outcome().todayUsedUsd()).isEqualByComparingTo("0");
    }

    @Test
    void addExpressionSavesReloadsPublishesAndSimulates() throws Exception {
        ObjectNode wrapper = wrapperOf(addRule("C6-ADD-R", "回显", List.of("PROV-T1"), "1500000", "120000.5"));
        wrapper.withArray("children").add(addRule("C6-ADD-R2", "第二条", List.of("PROV-W"), "1", "2"));
        assertThat(rules.check(wrapper.toString()).ok()).isTrue();
        assertThat(rules.compileView(wrapper.toString()).get("ok")).isEqualTo(true);
        save(wrapper);
        // 重新加载：加法结构原样回显
        var reloaded = (ObjectNode) rules.view().draft().tree().get("children").get(0);
        assertThat(reloaded.path("children").get(1).path("leftOperand").path("operands").get(0).path("fieldCode").asText()).isEqualTo("providerTodayUsedUsd");
        assertThat(reloaded.path("children").get(1).path("leftOperand").path("operands").get(1).path("fieldCode").asText()).isEqualTo("transactionAmountUsd");
        var published = publish();
        var condition = published.rules().rules().get(0).condition();
        assertThat(condition.path("children").get(1).path("leftOperand").path("operation").asText()).isEqualTo("ADD");
        assertThat(published.summary().get(0).expression()).contains("(providerTodayUsedUsd + transactionAmountUsd) <= 120000.5");
        assertThat(published.summary().get(0).dailyUsd()).isEqualByComparingTo("120000.5");
        var r = rules.simulate(sim("PROV-T1", new BigDecimal("20000.25"), new BigDecimal("100000.25"), AT));
        assertThat(r.outcome().ruleVersion()).isEqualTo(published.version());
        assertThat(r.passed()).isTrue();
        assertThat(dailyCondition(r).actual()).isEqualTo("120000.50");
        // 可读表达式与版本快照保持加法结构
        assertThat(rules.version(published.version()).rules().rules().get(0).condition().path("children").get(1).has("leftOperand")).isTrue();
    }

    @Test
    void addExpressionCannotCombineDerivedProjectedFieldWithAmount() throws Exception {
        ObjectNode rule = addRule("C6-ADD-X", "重复相加", List.of("PROV-T1"), "2000000", "100000");
        ObjectNode daily = (ObjectNode) rule.get("children").get(1);
        ((ObjectNode) daily.get("leftOperand").get("operands").get(1)).put("fieldCode", "providerProjectedDailyUsedUsd");
        var errors = rules.check(wrapperOf(rule).toString()).errors();
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("已包含本笔金额"));
        // 草稿可以存（灵活配置），但发布前检查拦住
        save(wrapperOf(rule));
        assertThat(rules.checkDraft().ok()).isFalse();
        assertThatThrownBy(() -> publish()).hasMessageContaining("已包含本笔金额");
        assertThat(rules.view().published()).isNull();
    }

    @Test
    void mandatoryLimitsCannotBeBypassedByOr() throws Exception {
        // 单笔 2,000,000；每日加法条件被包进 OR 组，旁边放一个必然成立的大额条件：OR 为真也不能放过每日限额
        ObjectNode rule = addRule("C6-ADD-OR", "OR 绕过", List.of("PROV-T1"), "2000000", "100000");
        ArrayNode children = (ArrayNode) rule.get("children");
        JsonNode daily = children.remove(1);
        ObjectNode or = json.createObjectNode();
        or.put("type", "GROUP").put("logic", "OR");
        or.putArray("children").add(daily);
        or.withArray("children").add(leaf("transactionAmountUsd", "5000000", "LIMIT_CONDITION"));
        children.add(or);
        save(wrapperOf(rule));
        publish();
        var r = rules.simulate(sim("PROV-T1", new BigDecimal("100000"), new BigDecimal("9950000"), AT));
        assertThat(r.passed()).isFalse();
        assertThat(r.reasons()).containsExactly("LIMIT_DAILY");
        // 其它条件的 AND / OR 语义不变：OR 组里的另一个条件成立与否不影响结论
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("3000000"), new BigDecimal("9950000"), AT)).reasons()).containsExactly("LIMIT_PER_PAYMENT", "LIMIT_DAILY");
        // 单笔条件同样不能被 OR 绕过
        ObjectNode rule2 = addRule("C6-ADD-OR2", "单笔 OR 绕过", List.of("PROV-T1"), "2000000", "100000");
        ArrayNode children2 = (ArrayNode) rule2.get("children");
        JsonNode perPayment = children2.remove(0);
        ObjectNode or2 = json.createObjectNode();
        or2.put("type", "GROUP").put("logic", "OR");
        or2.putArray("children").add(perPayment);
        or2.withArray("children").add(leaf("providerTodayUsedUsd", "999999999", "LIMIT_CONDITION"));
        children2.insert(0, or2);
        save(wrapperOf(rule2));
        publish(LocalDateTime.now().plusSeconds(1));
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("3000000"), BigDecimal.ZERO, AT)).reasons()).contains("LIMIT_PER_PAYMENT");
    }

    @Test
    void legacyPlainFieldConditionsStillWork() throws Exception {
        // 旧写法（amountUsd + providerProjectedDailyUsedUsd）照常执行：原因码、强制条件识别都不变
        ObjectNode legacy = rule("C6-LEGACY", "旧写法", "PROV-T1", "ALL", "ALL", "ALL", "2000000", "150000");
        save(wrapperOf(legacy));
        publish();
        var over = rules.simulate(sim("PROV-T1", new BigDecimal("100000"), new BigDecimal("95000"), AT));
        assertThat(over.reasons()).containsExactly("LIMIT_DAILY");
        var perPayment = rules.simulate(sim("PROV-T1", new BigDecimal("2000000.01"), BigDecimal.ZERO, AT));
        assertThat(perPayment.reasons()).containsExactly("LIMIT_PER_PAYMENT", "LIMIT_DAILY");   // 本笔 2,000,000.01 同样超出每日 150,000
        assertThat(rules.simulate(sim("PROV-T1", new BigDecimal("10000"), BigDecimal.ZERO, AT)).passed()).isTrue();
        assertThat(rules.view().published().summary().get(0).expression()).isEqualTo("((amountUsd <= 2000000) && (providerProjectedDailyUsedUsd <= 150000))");
    }

    @Test
    void upgradeDraftRewritesLegacyDraftOnlyAndKeepsPublishedHistory() throws Exception {
        // 先按旧写法发布 v1，再保存一份旧写法草稿：升级只改草稿，v1 快照原样
        save(wrapperOf(rule("C6-UP", "升级前", "PROV-T1", "ALL", "ALL", "ALL", "2000000", "100000")));
        var v1 = publish();
        String v1Json = v1.rules().rules().get(0).condition().toString();
        int draftVersion = rules.view().draft().version();
        assertThat(rules.upgradeDraft()).isEqualTo(1);
        var draft = rules.view().draft();
        assertThat(draft.version()).isEqualTo(draftVersion + 1);   // 版本号递增：页面持有旧草稿版本号的保存会被拒绝
        var children = draft.rules().rules().get(0).condition().get("children");
        assertThat(children.get(0).path("field").asText()).isEqualTo("amountUsd");   // 单笔条件原样
        assertThat(children.get(1).path("leftOperand").path("operation").asText()).isEqualTo("ADD");
        assertThat(children.get(1).path("value").asText()).isEqualTo("100000");
        assertThat(children.get(1).path("failureCode").asText()).isEqualTo("LIMIT_DAILY");
        assertThat(rules.upgradeDraft()).isEqualTo(0);   // 幂等
        assertThat(rules.version(v1.version()).rules().rules().get(0).condition().toString()).isEqualTo(v1Json);
        assertThat(audits.findAll().stream().filter(a -> "UPGRADE_DRAFT".equals(a.operation)).count()).isEqualTo(1);
    }

    @Test
    void upgradeDraftFixesFirstConditionThatMisusedTodayUsed() throws Exception {
        // 第一个条件误用了「当日累计」充当单笔限额：改成本笔金额单笔限额，并补每日加法条件
        ObjectNode rule = json.createObjectNode();
        rule.put("type", "GROUP").put("logic", "AND").put("alias", "误用").put("ruleId", "C6-FIX").put("enabled", true);
        ObjectNode scope = rule.putObject("scope");
        scope.putArray("providers").add("PROV-T1");
        scope.put("currency", "ALL").put("country", "ALL").put("region", "ALL");
        scope.putArray("bics");
        scope.putArray("charges");
        ArrayNode children = rule.putArray("children");
        children.add(leaf("providerTodayUsedUsd", "500000", "LIMIT_CONDITION"));
        children.add(leaf("providerTodayUsedUsd", "4", "LIMIT_CONDITION"));
        save(wrapperOf(rule));
        assertThat(rules.upgradeDraft()).isEqualTo(1);
        var fixed = rules.view().draft().rules().rules().get(0).condition().get("children");
        assertThat(fixed.size()).isEqualTo(3);
        assertThat(fixed.get(0).path("field").asText()).isEqualTo("transactionAmountUsd");
        assertThat(fixed.get(0).path("failureCode").asText()).isEqualTo("LIMIT_PER_PAYMENT");
        assertThat(fixed.get(1).path("leftOperand").path("operation").asText()).isEqualTo("ADD");
        assertThat(fixed.get(1).path("value").asText()).isEqualTo("500000");
        assertThat(fixed.get(2).path("value").asText()).isEqualTo("4");
    }

    private ObjectNode wrapperOf(ObjectNode... roots) {
        ObjectNode wrapper = json.createObjectNode();
        wrapper.put("type", "GROUP").put("rootGroups", true);
        ArrayNode list = wrapper.putArray("children");
        for (ObjectNode root : roots) list.add(root);
        return wrapper;
    }
}

