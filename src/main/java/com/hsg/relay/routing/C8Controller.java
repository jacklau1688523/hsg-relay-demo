package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.service.ScoreRuleEngine;
import com.hsg.relay.service.ScoreRuleService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * C8 偏好评分（SCORE / SUM_MATCH）的接口。
 * <ul>
 *   <li>{@code /api/c8/score-rule/**}：评分组的草稿与已发布版本、校验、保存草稿、发布、历史版本、回放、审计、模拟试算——与 C5 同一套评分组存储；</li>
 *   <li>{@code /api/c8/rules}：旧的合作方偏好配置（RoutingConfig.preferences）只读查询，供核对迁移结果；
 *       新增 / 修改 / 删除已停用（合作方详情的「偏好规则」页签同时移除），偏好统一在 {@code c8.html} 维护，避免新旧两份配置同时生效。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/c8")
public class C8Controller {
    private static final String RETIRED = "合作方详情里的偏好规则维护已停用：偏好评分统一在 C8 偏好规则页（c8.html）配置评分组并发布。旧配置只读保留，已迁移为 C8 评分规则。";
    private final C8Service legacy;
    private final ScoreRuleService rules;
    private final C8ScoreService scoring;
    private final ObjectMapper json;

    public C8Controller(C8Service legacy, ScoreRuleService rules, C8ScoreService scoring, ObjectMapper json) {
        this.legacy = legacy;
        this.rules = rules;
        this.scoring = scoring;
        this.json = json;
    }

    // ---------- 旧偏好配置：只读 ----------

    @GetMapping("/rules")
    public C8Service.Listing rules() {
        return legacy.rules();
    }

    @PutMapping("/rules")
    public ResponseEntity<?> save(@RequestBody Object in) {
        return retired();
    }

    @PostMapping("/rules/delete")
    public ResponseEntity<?> delete(@RequestBody Object in) {
        return retired();
    }

    /** 旧口径的试算（按旧偏好配置逐条判断七个条件），保留作迁移前后的对照；不写任何数据。 */
    @PostMapping("/simulate")
    public C8Service.Simulation simulate(@RequestBody C8Service.Input in) {
        return legacy.simulate(in);
    }

    private ResponseEntity<?> retired() {
        return ResponseEntity.badRequest().body(Map.of("error", RETIRED, "redirect", "/c8.html"));
    }

    // ---------- 评分组：草稿 / 发布 / 历史 / 试算 ----------

    @GetMapping("/score-rule")
    public ScoreRuleService.View view() {
        return rules.view(C8ScoreService.RULE_CODE);
    }

    public record DraftRequest(JsonNode rule, Integer expectedDraftVersion, String operator) {
    }

    /** 校验规则：与发布同一套检查，不落库。 */
    @PostMapping("/score-rule/validate")
    public ScoreRuleEngine.PublishCheck validate(@RequestBody JsonNode rule) {
        C8ScoreService.requireSumMatch(rule);
        return scoring.check(rule);
    }

    @PutMapping("/score-rule/draft")
    public ScoreRuleService.View saveDraft(@RequestBody DraftRequest request) {
        if (request == null) throw new IllegalArgumentException("请求不能为空");
        C8ScoreService.requireSumMatch(request.rule());
        return rules.saveDraft(C8ScoreService.RULE_CODE, request.rule(), request.expectedDraftVersion(), request.operator(), C8ScoreService.INPUT_FIELDS);
    }

    /** 发布草稿为新的不可变版本。校验不通过返回 400，已发布版本保持不变。 */
    @PostMapping("/score-rule/publish")
    public Map<String, Object> publish(@RequestBody ScoreRuleService.PublishRequest request) {
        var published = rules.publish(C8ScoreService.RULE_CODE, request, C8ScoreService.INPUT_FIELDS, C8ScoreService.PROBE_DOMAIN, scoring.providerCodes());
        return Map.of("published", published, "view", rules.view(C8ScoreService.RULE_CODE));
    }

    public record DraftSimulation(JsonNode rule, C8ScoreService.Input input) {
    }

    /** 用页面上的草稿试算：不写任何数据，正式评分只认已发布版本。 */
    @PostMapping("/score-rule/simulate")
    public C8ScoreService.Simulation simulate(@RequestBody DraftSimulation request) {
        if (request == null) throw new IllegalArgumentException("请求不能为空");
        return scoring.simulateDraft(C8ScoreService.validate(request.input()), request.rule());
    }

    @GetMapping("/score-rule/versions")
    public List<ScoreRuleService.VersionSummary> versions() {
        return rules.history(C8ScoreService.RULE_CODE);
    }

    @GetMapping("/score-rule/versions/{version}")
    public ScoreRuleService.PublishedView version(@PathVariable int version) {
        return rules.version(C8ScoreService.RULE_CODE, version);
    }

    /** 用指定的已发布版本重放一次试算（不改变当前生效版本，也不写任何数据）。 */
    @PostMapping("/score-rule/versions/{version}/replay")
    public C8ScoreService.Simulation replay(@PathVariable int version, @RequestBody C8ScoreService.Input input) {
        return scoring.replay(C8ScoreService.validate(input), version);
    }

    @GetMapping("/score-rule/audits")
    public List<Map<String, Object>> audits() {
        return rules.audits(C8ScoreService.RULE_CODE).stream().<Map<String, Object>>map(a -> Map.of("id", a.id, "operation", a.operation,
                "operator", a.operatorName, "operatedAt", a.operatedAt.toString(), "version", versionOf(a))).toList();
    }

    private String versionOf(RuleAudit a) {
        try {
            return "PUBLISH".equals(a.operation) ? "v" + json.readTree(a.afterJson).path("groups").path(0).path("version").asText() : "草稿";
        } catch (Exception ex) {
            return "草稿";
        }
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<?> invalid(Exception ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
