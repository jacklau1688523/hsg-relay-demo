package com.hsg.relay.api;

import com.hsg.relay.domain.C1ConditionConfig;
import com.hsg.relay.service.C1ConditionService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/c1/condition")
public class C1ConditionController {
    private final C1ConditionService conditions;

    public C1ConditionController(C1ConditionService conditions) { this.conditions = conditions; }

    @GetMapping
    public C1ConditionConfig get() { return conditions.get(); }

    /** expression 是整体表达式（多个根条件组时逐组一行），roots 是各根条件组各自的表达式（仅在多个根条件组且未配置合并方式时返回）。 */
    @PostMapping("/compile")
    public Map<String, Object> compile(@RequestBody C1ConditionService.Input input) {
        if (input == null || input.tree() == null) throw new IllegalArgumentException("C1 过滤条件树不能为空");
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("expression", conditions.compile(input));
        if (C1ConditionService.separate(input.tree())) out.put("roots", conditions.rootExpressions(input.tree()));
        return out;
    }

    @PutMapping
    public C1ConditionConfig save(@RequestBody C1ConditionService.Input input) { return conditions.save(input); }
}
