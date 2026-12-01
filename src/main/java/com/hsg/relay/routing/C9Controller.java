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
 * C9 商业协议履约评分的接口。
 * <ul>
 *   <li>{@code /api/c9/agreements**}、{@code /api/c9/target-metric}：合作方商业协议（月度目标、目标类型、C9 评分指标），合作方详情维护；</li>
 *   <li>{@code /api/c9/mtd**}：旧的手动回填 MTD 已停用（返回 400）；MTD 由路由决策台账自动统计；</li>
 *   <li>{@code /api/c9/score-rule/**}：评分组的草稿与已发布版本、校验、保存草稿、发布、历史版本、回放、审计、模拟试算——与 C5 同一套评分组存储；</li>
 *   <li>{@code /api/c9/progress}：按合作方 + 决策时间查询履约元数据（目标、MTD、应完成进度、来源），只读。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/c9")
public class C9Controller {
    private final C9Service service;
    private final ScoreRuleService rules;
    private final C9ScoreService scoring;
    private final ObjectMapper json;

    public C9Controller(C9Service s, ScoreRuleService rules, C9ScoreService scoring, ObjectMapper json) {
        service = s;
        this.rules = rules;
        this.scoring = scoring;
        this.json = json;
    }

    // ---------- 商业协议 ----------

    @GetMapping("/agreements")
    public C9Service.Listing list() {
        return service.list();
    }

    @PutMapping("/agreements")
    public C9Service.Listing save(@RequestBody C9Service.Save in) {
        return service.save(in);
    }

    @PostMapping("/agreements/delete")
    public C9Service.Listing delete(@RequestBody C9Service.Delete in) {
        return service.delete(in);
    }

    @PutMapping("/target-metric")
    public C9Service.Listing select(@RequestBody C9Service.Select in) {
        return service.select(in);
    }

    @PutMapping("/mtd")
    public ResponseEntity<?> mtd(@RequestBody Object in) {
        return ResponseEntity.badRequest().body(Map.of("error", C9Service.RETIRED_MTD));
    }

    @PostMapping("/mtd/delete")
    public ResponseEntity<?> deleteMtd(@RequestBody Object in) {
        return ResponseEntity.badRequest().body(Map.of("error", C9Service.RETIRED_MTD));
    }

    /** 旧口径的试算（按配置里旧的手动 MTD 字段逐条判断），保留作改造前后的对照；不写任何数据。 */
    @PostMapping("/simulate")
    public C9Service.Simulation simulate(@RequestBody C9Service.Input in) {
        return service.simulate(in);
    }

    /** 只读查询：合作方在某决策时间的履约元数据（真实目标与 MTD，不带覆盖）。 */
    @PostMapping("/progress")
    public C9ScoreService.Simulation progress(@RequestBody C9ScoreService.Input in) {
        return scoring.simulate(C9ScoreService.validate(in), service.currentConfig());
    }

    // ---------- 评分组：草稿 / 发布 / 历史 / 试算 ----------

    @GetMapping("/score-rule")
    public ScoreRuleService.View view() {
        return rules.view(C9ScoreService.RULE_CODE);
    }

    public record DraftRequest(JsonNode rule, Integer expectedDraftVersion, String operator) {
    }

    /** 校验规则：与发布同一套检查，不落库。 */
    @PostMapping("/score-rule/validate")
    public ScoreRuleEngine.PublishCheck validate(@RequestBody JsonNode rule) {
        C9ScoreService.requireFirstMatch(rule);
        return scoring.check(rule);
    }

    @PutMapping("/score-rule/draft")
    public ScoreRuleService.View saveDraft(@RequestBody DraftRequest request) {
        if (request == null) throw new IllegalArgumentException("请求不能为空");
        C9ScoreService.requireFirstMatch(request.rule());
        return rules.saveDraft(C9ScoreService.RULE_CODE, request.rule(), request.expectedDraftVersion(), request.operator(), C9ScoreService.INPUT_FIELDS);
    }

    /** 发布草稿为新的不可变版本。校验不通过返回 400，已发布版本保持不变。 */
    @PostMapping("/score-rule/publish")
    public Map<String, Object> publish(@RequestBody ScoreRuleService.PublishRequest request) {
        var published = rules.publish(C9ScoreService.RULE_CODE, request, C9ScoreService.INPUT_FIELDS, C9ScoreService.PROBE_DOMAIN, scoring.providerCodes());
        return Map.of("published", published, "view", rules.view(C9ScoreService.RULE_CODE));
    }

    public record DraftSimulation(JsonNode rule, C9ScoreService.Input input) {
    }

    /** 用页面上的草稿试算：不写任何数据，正式评分只认已发布版本。input 里的目标 / MTD 覆盖只在本次试算内有效。 */
    @PostMapping("/score-rule/simulate")
    public C9ScoreService.Simulation simulate(@RequestBody DraftSimulation request) {
        if (request == null) throw new IllegalArgumentException("请求不能为空");
        return scoring.simulateDraft(C9ScoreService.validate(request.input()), request.rule(), service.currentConfig());
    }

    @GetMapping("/score-rule/versions")
    public List<ScoreRuleService.VersionSummary> versions() {
        return rules.history(C9ScoreService.RULE_CODE);
    }

    @GetMapping("/score-rule/versions/{version}")
    public ScoreRuleService.PublishedView version(@PathVariable int version) {
        return rules.version(C9ScoreService.RULE_CODE, version);
    }

    /** 用指定的已发布版本重放一次试算（不改变当前生效版本，也不写任何数据）。 */
    @PostMapping("/score-rule/versions/{version}/replay")
    public C9ScoreService.Simulation replay(@PathVariable int version, @RequestBody C9ScoreService.Input input) {
        return scoring.replay(C9ScoreService.validate(input), version, service.currentConfig());
    }

    @GetMapping("/score-rule/audits")
    public List<Map<String, Object>> audits() {
        return rules.audits(C9ScoreService.RULE_CODE).stream().<Map<String, Object>>map(a -> Map.of("id", a.id, "operation", a.operation,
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
