package com.hsg.relay.c2;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/c2")
public class C2Controller {
    private final C2Service service;
    private final C2FieldCatalog catalog;
    private final C2ConditionConfigRepository conditions;
    private final com.hsg.relay.service.ExpressionService expressions;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    private final com.hsg.relay.repo.ProviderRepository providers;

    public C2Controller(C2Service service, C2FieldCatalog catalog, C2ConditionConfigRepository conditions,
                        com.hsg.relay.service.ExpressionService expressions, com.fasterxml.jackson.databind.ObjectMapper mapper,
                        com.hsg.relay.repo.ProviderRepository providers) {
        this.service = service;
        this.catalog = catalog;
        this.conditions = conditions;
        this.expressions = expressions;
        this.mapper = mapper;
        this.providers = providers;
    }

    public record GlobalConditionInput(com.hsg.relay.service.ExpressionService.Node tree, Integer versionNo) {}

    @GetMapping("/condition")
    public C2ConditionConfig condition() {
        return conditions.findById(1L).orElseGet(C2ConditionConfig::new);
    }

    @PostMapping("/condition/compile")
    public Map<String, String> compileCondition(@RequestBody GlobalConditionInput input) {
        validateProviderScopes(input == null ? null : input.tree());
        return Map.of("expression", expressions.compile(input.tree(), "C2"));
    }

    @PutMapping("/condition")
    public C2ConditionConfig saveCondition(@RequestBody GlobalConditionInput input) throws com.fasterxml.jackson.core.JsonProcessingException {
        if (input == null || input.tree() == null) throw new IllegalArgumentException("条件树不能为空");
        validateProviderScopes(input.tree());
        expressions.compile(input.tree(), "C2");
        String json = mapper.writeValueAsString(input.tree());
        if (json.length() > 12000) throw new IllegalArgumentException("C2 条件树过长");
        C2ConditionConfig row = conditions.findById(1L).orElseGet(C2ConditionConfig::new);
        if (input.versionNo() != null && input.versionNo() != row.versionNo)
            throw new IllegalArgumentException("条件配置已更新，请刷新后重试");
        row.conditionJson = json;
        row.versionNo++;
        return conditions.save(row);
    }

    private void validateProviderScopes(com.hsg.relay.service.ExpressionService.Node tree) {
        if (tree == null) throw new IllegalArgumentException("条件树不能为空");
        List<com.hsg.relay.service.ExpressionService.Node> roots = tree.isWrapper() ? tree.children() : List.of(tree);
        Set<String> known = providers.findAll().stream().map(provider -> provider.code).collect(java.util.stream.Collectors.toSet());
        for (int i = 0; i < roots.size(); i++) {
            var root = roots.get(i);
            String scope = root.providerScope() == null ? "ALL" : root.providerScope();
            if (!Set.of("ALL", "SELECTED").contains(scope))
                throw new IllegalArgumentException("根条件组 " + (i + 1) + " 的适用合作方类型不合法");
            List<String> codes = root.providerCodes() == null ? List.of() : root.providerCodes();
            if ("SELECTED".equals(scope) && codes.isEmpty())
                throw new IllegalArgumentException("根条件组 " + (i + 1) + " 选择了指定合作方，至少要选择一个合作方");
            if ("SELECTED".equals(scope)) {
                if (codes.size() != new HashSet<>(codes).size())
                    throw new IllegalArgumentException("根条件组 " + (i + 1) + " 的合作方不能重复");
                List<String> unknown = codes.stream().filter(code -> !known.contains(code)).toList();
                if (!unknown.isEmpty())
                    throw new IllegalArgumentException("根条件组 " + (i + 1) + " 含不存在的合作方：" + String.join("、", unknown));
            }
        }
    }

    @GetMapping("/fields")
    public List<C2FieldCatalog.Field> fields() {
        return catalog.all();
    }

    @GetMapping("/capability-tags")
    public List<CapabilityTag> tags() {
        return service.capabilityTags();
    }

    @GetMapping("/regulatory-rules")
    public List<C2Service.RegulatoryView> rules() {
        return service.regulations();
    }

    /** 监管规则表单的下拉项：币种（字段库「交易币种」可选值）、受益行国家（ALL + ISO 3166-1）、能力标签。 */
    @GetMapping("/regulatory-rules/options")
    public C2Service.RegulatoryOptions regulatoryOptions() {
        return service.regulatoryOptions();
    }

    /** 单条监管规则（新增 / 编辑页按编码载入）；不存在时返回 400 + error。 */
    @GetMapping("/regulatory-rules/{id}")
    public C2Service.RegulatoryView rule(@PathVariable String id) {
        return service.regulation(id);
    }

    /** 新增或更新监管规则（按 ruleId）。 */
    @PostMapping("/regulatory-rules")
    public C2Service.RegulatoryView save(@RequestBody C2Service.RegulatoryInput rule) {
        return service.saveRegulatory(rule);
    }

    @PostMapping("/regulatory-rules/{id}/toggle")
    public C2Service.RegulatoryView toggle(@PathVariable String id) {
        return service.toggleRegulatory(id);
    }

    @DeleteMapping("/regulatory-rules/{id}")
    public void delete(@PathVariable String id, @RequestParam Integer versionNo) {
        service.deleteRegulatory(id, versionNo);
    }

    @GetMapping("/restrictions")
    public List<ProviderRestriction> restrictions() {
        return service.restrictions();
    }

    @PostMapping("/restrictions")
    public ProviderRestriction restriction(@RequestBody C2Service.RestrictionInput body) {
        return service.saveRestriction(body);
    }

    @PostMapping("/restrictions/{id}/toggle")
    public ProviderRestriction toggleRestriction(@PathVariable Long id) {
        return service.toggleRestriction(id);
    }

    @GetMapping("/providers/{code}/capabilities")
    public List<String> capabilities(@PathVariable String code) {
        return service.providerCapabilities(code);
    }

    @PutMapping("/providers/{code}/capabilities")
    public List<String> saveCapabilities(@PathVariable String code, @RequestBody C2Service.CapabilitiesInput body) {
        return service.setProviderCapabilities(code, body);
    }

    @PostMapping("/simulate")
    public C2Service.Result simulate(@RequestBody C2Service.Simulation req) {
        return service.simulate(req);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
