package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * C6 交易限额规则页面接口。旧的 /api/c6/limits、/api/c6/today、/api/c6/simulate（合作方详情按覆盖行维护限额 + 演示用的当日累计快照）
 * 已停用：限额只在 C6 页面按规则维护，当日累计来自决策台账。
 */
@RestController
@RequestMapping("/api/c6/rules")
public class C6Controller {
    private final C6RuleService service;
    private final ObjectMapper json;

    public C6Controller(C6RuleService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @GetMapping
    public C6RuleService.View view() {
        return service.view();
    }

    @GetMapping("/history")
    public List<C6RuleService.VersionSummary> history() {
        return service.history();
    }

    @GetMapping("/versions/{version}")
    public C6RuleService.PublishedView version(@PathVariable int version) {
        return service.version(version);
    }

    /** C1 编辑器「校验并生成表达式」：返回 expression（逐组一行）与 roots（各根条件组的表达式）。body 为 String：金额常量按精确十进制读取。 */
    @PostMapping("/compile")
    public Map<String, Object> compile(@RequestBody String body) {
        return service.compileView(body);
    }

    /** 页面「校验」：结构与强制限额条件检查（不落库）。 */
    @PostMapping("/check")
    public C6RuleService.CheckResult check(@RequestBody String body) {
        return service.check(body);
    }

    @PutMapping("/draft")
    public C6RuleService.View saveDraft(@RequestBody JsonNode body) {
        return service.saveDraft(json(body.path("tree")), body.path("expectedDraftVersion").isNumber() ? body.path("expectedDraftVersion").asInt() : null,
                body.path("operator").asText(null));
    }

    @PostMapping("/publish")
    public C6RuleService.PublishedView publish(@RequestBody JsonNode body) {
        return service.publish(json.convertValue(body, C6RuleService.PublishRequest.class));
    }

    /** 模拟试算（todayUsedUsd 为模拟值时不写台账、不预占额度）；version 指定时按该版本回放。 */
    @PostMapping("/simulate")
    public C6RuleService.Simulation simulate(@RequestBody JsonNode body) {
        return service.simulate(json.convertValue(body, C6RuleService.SimInput.class));
    }

    /** 旧覆盖行限额 → C6 规则草稿（幂等；已发布或草稿被人工修改时跳过）。 */
    @PostMapping("/migrate")
    public C6RuleService.MigrationReport migrate() {
        return service.migrate();
    }

    @GetMapping("/migration")
    public Map<String, Object> migration() {
        return service.migrationReport();
    }

    @GetMapping("/audit")
    public List<com.hsg.relay.domain.RuleAudit> audit() {
        return service.audits();
    }

    private String json(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.toString();
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<?> invalid(Exception ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
