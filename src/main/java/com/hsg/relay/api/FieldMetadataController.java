package com.hsg.relay.api;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.domain.RuleAudit;
import com.hsg.relay.function.FunctionMetadataService;
import com.hsg.relay.function.FunctionTypes;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.RuleList;
import com.hsg.relay.function.field.FieldResolverRegistry;
import com.hsg.relay.function.field.FieldValueService;
import com.hsg.relay.repo.FieldDefinitionRepository;
import com.hsg.relay.repo.RuleAuditRepository;
import com.hsg.relay.repo.AppetiteRepository;
import com.hsg.relay.repo.C1ConditionConfigRepository;
import com.hsg.relay.c2.RegulatoryRuleRepository;
import com.hsg.relay.c2.C2ConditionConfigRepository;
import com.hsg.relay.routing.C3ConditionConfigRepository;
import jakarta.transaction.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;

import java.util.*;

/**
 * Shared metadata catalog for the expression editor and C2 field picker.
 */
@RestController
@RequestMapping("/api/field-metadata")
public class FieldMetadataController {
    private final FieldDefinitionRepository fields;
    private final RuleAuditRepository audit;
    private final ObjectMapper json;
    private final AppetiteRepository appetites;
    private final C1ConditionConfigRepository c1Conditions;
    private final RegulatoryRuleRepository regulatoryRules;
    private final C2ConditionConfigRepository c2Conditions;
    private final C3ConditionConfigRepository c3Conditions;
    private final FunctionMetadataService functionMetadata;
    private final FieldResolverRegistry resolvers;

    public FieldMetadataController(FieldDefinitionRepository fields, RuleAuditRepository audit, ObjectMapper json,
                                   AppetiteRepository appetites, C1ConditionConfigRepository c1Conditions,
                                   RegulatoryRuleRepository regulatoryRules,
                                   C2ConditionConfigRepository c2Conditions, C3ConditionConfigRepository c3Conditions,
                                   FunctionMetadataService functionMetadata, FieldResolverRegistry resolvers) {
        this.fields = fields;
        this.audit = audit;
        this.json = json;
        this.appetites = appetites;
        this.c1Conditions = c1Conditions;
        this.regulatoryRules = regulatoryRules;
        this.c2Conditions = c2Conditions;
        this.c3Conditions = c3Conditions;
        this.functionMetadata = functionMetadata;
        this.resolvers = resolvers;
    }

    /**
     * 字段定义。valueSource：REQUEST 请求输入 / FUNCTION 由业务函数计算 / DATA_RESOLVER 由字段解析器取数；
     * 绑定函数时 functionCode 为函数编码，argumentBindings 为参数绑定 JSON 对象（参数编码 → 受控路径 "$candidate.providerCode" 或字面量）；
     * 数据解析字段带 resolverCode（字段解析器）、executionScope（执行作用域）、cachePolicy（缓存策略），
     * 集合类型（STRING_SET / STRING_LIST / NUMBER_LIST / DATE_LIST / OBJECT_LIST）另带 elementType（元素类型），
     * OBJECT_LIST 还须带 elementSchema（已登记的元素结构编码）。这些字段只能由字段解析器取数（DATA_RESOLVER）。
     * 取值来源相关的各项都没有传（升级前的页面 / 脚本）表示请求没有表达取值来源：新增字段留空，修改时保持字段已有的配置。
     */
    public record Input(String fieldCode, String fieldName, String dataType, String allowedOperators,
                        String allowedRules, String valueOptions, boolean enabled,
                        String valueSource, String functionCode, JsonNode argumentBindings,
                        String resolverCode, String elementType, String executionScope, String cachePolicy,
                         String elementSchema, String description) {
        @JsonCreator
        public Input {
        }

        /** 旧版十五参构造（不带说明）：已有调用方和测试继续使用。 */
        public Input(String fieldCode, String fieldName, String dataType, String allowedOperators, String allowedRules, String valueOptions, boolean enabled,
                     String valueSource, String functionCode, JsonNode argumentBindings,
                     String resolverCode, String elementType, String executionScope, String cachePolicy, String elementSchema) {
            this(fieldCode, fieldName, dataType, allowedOperators, allowedRules, valueOptions, enabled, valueSource, functionCode, argumentBindings,
                    resolverCode, elementType, executionScope, cachePolicy, elementSchema, null);
        }

        /** 旧版十参构造（取值来源为请求输入或函数计算），已有调用方和测试继续使用。 */
        public Input(String fieldCode, String fieldName, String dataType, String allowedOperators, String allowedRules, String valueOptions, boolean enabled,
                     String valueSource, String functionCode, JsonNode argumentBindings) {
            this(fieldCode, fieldName, dataType, allowedOperators, allowedRules, valueOptions, enabled, valueSource, functionCode, argumentBindings,
                    null, null, null, null, null, null);
        }

        /** 旧版十四参构造（不带元素结构），已有调用方和测试继续使用。 */
        public Input(String fieldCode, String fieldName, String dataType, String allowedOperators, String allowedRules, String valueOptions, boolean enabled,
                     String valueSource, String functionCode, JsonNode argumentBindings,
                     String resolverCode, String elementType, String executionScope, String cachePolicy) {
            this(fieldCode, fieldName, dataType, allowedOperators, allowedRules, valueOptions, enabled, valueSource, functionCode, argumentBindings,
                    resolverCode, elementType, executionScope, cachePolicy, null, null);
        }

        /** 旧版七参构造（取值来源为请求输入），已有调用方和测试继续使用。 */
        public Input(String fieldCode, String fieldName, String dataType, String allowedOperators, String allowedRules, String valueOptions, boolean enabled) {
            this(fieldCode, fieldName, dataType, allowedOperators, allowedRules, valueOptions, enabled, null, null, null, null, null, null, null, null, null);
        }
    }

    @GetMapping
    public List<FieldDefinition> list() {
        return fields.findAll().stream().sorted(Comparator.comparing(f -> f.fieldCode)).toList();
    }

    /** 可绑定的字段解析器：代码里已注册的 FieldValueResolver（白名单），元数据不会生成代码。 */
    @GetMapping("/resolvers")
    public List<String> resolvers() {
        return resolvers.resolverCodes();
    }

    @PostMapping
    @Transactional
    public FieldDefinition create(@RequestBody Input input) {
        FieldDefinition value = validate(input, null);
        if (fields.existsById(value.fieldCode)) throw new IllegalArgumentException("字段编码已存在");
        FieldDefinition saved = fields.save(value);
        writeAudit(saved.fieldCode, "CREATE", null, saved);
        return saved;
    }

    @PutMapping("/{code}")
    @Transactional
    public FieldDefinition update(@PathVariable String code, @RequestBody Input input) {
        FieldDefinition old = fields.findById(code).orElseThrow(() -> new IllegalArgumentException("字段不存在"));
        FieldDefinition value = validate(input, old);
        if (!code.equals(value.fieldCode))
            throw new IllegalArgumentException("字段编码不可修改；请新增字段并停用旧字段");
        String before = serialize(old);
        old.fieldName = value.fieldName;
        old.dataType = value.dataType;
        old.allowedOperators = value.allowedOperators;
        old.allowedRules = value.allowedRules;
        old.valueOptions = value.valueOptions;
        old.valueSource = value.valueSource;
        old.functionCode = value.functionCode;
        old.argumentBindings = value.argumentBindings;
        old.resolverCode = value.resolverCode;
        old.elementType = value.elementType;
        old.elementSchema = value.elementSchema;
        old.executionScope = value.executionScope;
        old.cachePolicy = value.cachePolicy;
        old.enabled = value.enabled;
        old.description = value.description;
        FieldDefinition saved = fields.save(old);
        writeAudit(code, "UPDATE", before, saved);
        return saved;
    }

    @PostMapping("/{code}/toggle")
    @Transactional
    public FieldDefinition toggle(@PathVariable String code) {
        FieldDefinition field = fields.findById(code).orElseThrow(() -> new IllegalArgumentException("字段不存在"));
        String before = serialize(field);
        field.enabled = !field.enabled;
        FieldDefinition saved = fields.save(field);
        writeAudit(code, field.enabled ? "ENABLE" : "DISABLE", before, saved);
        return saved;
    }

    @DeleteMapping("/{code}")
    @Transactional
    public Map<String, String> delete(@PathVariable String code) {
        FieldDefinition field = fields.findById(code).orElseThrow(() -> new IllegalArgumentException("字段不存在"));
        List<String> references = new ArrayList<>();
        c1Conditions.findById(1L).ifPresent(row -> {
            if (usesField(row.conditionJson, code)) references.add("C1 全局过滤条件");
        });
        appetites.findAll().forEach(row -> { if (usesField(row.conditionJson, code)) references.add("C1 准入规则 #" + row.id); });
        regulatoryRules.findAll().forEach(row -> {
            if (usesField(row.conditionJson, code))
                references.add("监管路由规则 " + row.ruleId);
        });
        c2Conditions.findById(1L).ifPresent(row -> { if (usesField(row.conditionJson, code)) references.add("C2 全局条件"); });
        c3Conditions.findById(1L).ifPresent(row -> { if (usesField(row.conditionJson, code)) references.add("C3 全局条件"); });
        if (!references.isEmpty()) throw new IllegalArgumentException("字段已被引用，不能删除：" + String.join("、", references.stream().limit(5).toList()));
        writeAudit(code, "DELETE", serialize(field), null);
        fields.delete(field);
        return Map.of("deleted", code);
    }

    private boolean usesField(String conditionJson, String code) {
        if (conditionJson == null || conditionJson.isBlank()) return false;
        try { return usesField(json.readTree(conditionJson), code); }
        catch (Exception e) { throw new IllegalStateException("已保存的规则条件无法读取，请先修复规则配置", e); }
    }

    private boolean usesField(com.fasterxml.jackson.databind.JsonNode node, String code) {
        if (node == null) return false;
        if (node.isObject()) {
            if (code.equals(node.path("field").asText())) return true;
            for (var child : node) if (usesField(child, code)) return true;
        } else if (node.isArray()) for (var child : node) if (usesField(child, code)) return true;
        return false;
    }

    /**
     * 校验字段定义并换算成实体。existing 为被修改的字段（新增时为 null）：
     * 请求没有表达取值来源时，用它保持已有的函数绑定，见 {@link FunctionMetadataService#unchanged}。
     */
    private FieldDefinition validate(Input input, FieldDefinition existing) {
        if (input == null) throw new IllegalArgumentException("字段信息不能为空");
        String code = trim(input.fieldCode()), name = trim(input.fieldName()), type = trim(input.dataType());
        if (!code.matches("[A-Za-z][A-Za-z0-9_]{0,63}"))
            throw new IllegalArgumentException("字段编码须以字母开头，仅含字母、数字、下划线，最多64位");
        if (name.isEmpty() || name.length() > 80) throw new IllegalArgumentException("字段名称为必填项，最多80位");
        if (!FunctionTypes.FIELD_TYPES.contains(type)) throw new IllegalArgumentException("不支持的数据类型");
        List<String> operators = csv(input.allowedOperators());
        List<String> rules = csv(input.allowedRules());
        // 字符串集合 / 字符串清单可以做「是否包含」；数值清单、日期清单、对象集合、分组、对象只能作为函数参数，没有可比较的运算符
        boolean stringCollection = FieldValueService.STRING_SET.equals(type) || RuleList.STRING_LIST.equals(type);
        boolean argumentOnly = FunctionTypes.isCollection(type) && !stringCollection || FunctionTypes.MAP.equals(type) || FunctionTypes.OBJECT.equals(type);
        List<String> allowed = argumentOnly ? List.of() : List.of("DECIMAL", "INTEGER", "DATE").contains(type) ? List.of("EQ", "NE", "GT", "GTE", "LT", "LTE") :
                "BOOLEAN".equals(type) ? List.of("EQ", "NE") : stringCollection ? List.of("CONTAINS", "NOT_CONTAINS") : List.of("EQ", "NE", "IN", "NOT_IN");
        if (argumentOnly ? !operators.isEmpty() : operators.isEmpty() || !allowed.containsAll(operators))
            throw new IllegalArgumentException(argumentOnly ? "类型 " + type + " 的字段只能作为函数的参数，不能直接作为条件字段比较，运算符须留空"
                    : "运算符与数据类型不匹配");
        if (rules.isEmpty() || rules.stream().anyMatch(x -> !x.matches("C([1-9]|10)")))
            throw new IllegalArgumentException("适用规则须选择 C1–C10");
        String values = trim(input.valueOptions());
        if (values.length() > 1000) throw new IllegalArgumentException("可选值长度不可超过1000位");
        if (!values.isEmpty() && !List.of("STRING", "ENUM").contains(type))
            throw new IllegalArgumentException("数字、布尔、日期和集合字段不使用枚举可选值");
        // 集合类型必须声明元素类型（由类型决定：STRING_SET / STRING_LIST → STRING，NUMBER_LIST → DECIMAL，DATE_LIST → DATE，OBJECT_LIST → OBJECT）；非集合类型不能带元素类型
        String expectedElement = elementTypeOf(type);
        String elementType = trim(input.elementType()).toUpperCase(Locale.ROOT);
        // 修改已有的数据解析字段、请求没有带元素类型时沿用已有的（须与类型一致）
        boolean retainedElement = elementType.isEmpty() && existing != null && FunctionMetadataService.SOURCE_DATA.equals(existing.valueSource)
                && expectedElement.equalsIgnoreCase(trim(existing.elementType));
        if (!retainedElement && !expectedElement.equals(elementType))
            throw new IllegalArgumentException(expectedElement.isEmpty() ? "非集合类型不能设置元素类型"
                    : "集合字段 " + code + " 的元素类型 elementType 须为 " + expectedElement);
        // 对象集合必须指定已登记的元素结构；其它类型不能带元素结构
        String elementSchema = trim(input.elementSchema());
        if (RuleList.OBJECT_LIST.equals(type)) {
            if (elementSchema.isEmpty()) throw new IllegalArgumentException("对象集合字段 " + code + " 须配置元素结构 elementSchema");
            functionMetadata.requireElementSchema(elementSchema);
        } else if (!elementSchema.isEmpty())
            throw new IllegalArgumentException("非对象集合类型不能设置元素结构 elementSchema");
        String resolverCode = trim(input.resolverCode()), scope = trim(input.executionScope()).toUpperCase(Locale.ROOT), cache = trim(input.cachePolicy()).toUpperCase(Locale.ROOT);
        FieldDefinition field = new FieldDefinition(code, name, type, String.join(",", operators), String.join(",", rules), values);
        field.enabled = input.enabled();
        // 取值来源、函数绑定与字段解析器：不绑定函数的字段按请求输入取值；绑定须通过函数库和白名单校验
        FunctionMetadataService.FieldBinding binding = functionMetadata.binding(code, type, String.join(",", rules),
                input.valueSource(), input.functionCode(), input.argumentBindings(), resolverCode, scope, cache);
        // 请求没有表达取值来源（升级前的页面 / 脚本）：新增字段留空，修改时保持已有的取值配置
        if (FunctionMetadataService.UNCHANGED.equals(binding))
            binding = functionMetadata.unchanged(existing, type, String.join(",", rules));
        field.valueSource = binding.valueSource();
        field.functionCode = binding.functionCode();
        field.argumentBindings = binding.argumentBindings();
        if (FunctionMetadataService.SOURCE_DATA.equals(binding.valueSource())) {
            boolean retained = existing != null && FunctionMetadataService.SOURCE_DATA.equals(existing.valueSource)
                    && blank(input.valueSource()) && blank(input.resolverCode());
            if (retained) {
                // 保留已有解析配置的前提下复核本次提交的类型和适用规则（例如把适用规则改成含 C4 就会被拦下）
                if (rules.isEmpty() || !RuleExecutionContext.FUNCTION_RULES.containsAll(rules))
                    throw new IllegalArgumentException("数据解析字段只能适用于 " + String.join(" / ", RuleExecutionContext.FUNCTION_RULES.stream().sorted().toList())
                            + "，请先调整适用规则");
                if (!type.equals(existing.dataType)) throw new IllegalArgumentException("修改数据解析字段的类型时，请同时填写取值来源和字段解析器");
            }
            field.resolverCode = retained ? existing.resolverCode : resolverCode;
            field.elementType = retainedElement ? existing.elementType : elementType;
            field.executionScope = retained ? existing.executionScope : scope;
            field.cachePolicy = retained ? existing.cachePolicy : cache;
            field.elementSchema = retained && elementSchema.isEmpty() ? existing.elementSchema : elementSchema;
        } else if (argumentOnly)
            throw new IllegalArgumentException("类型 " + type + " 的字段只能由字段解析器取数，请把取值来源设为数据解析（DATA_RESOLVER）并选择字段解析器");
        // 字段说明：运营填写的含义描述（请求没带时保持已有的）；系统登记的函数绑定 / 数据解析字段的说明由系统维护，不在这里改
        String description = trim(input.description());
        if (description.length() > 500) throw new IllegalArgumentException("字段说明最多500位");
        // 系统登记的说明（启动时补种的函数绑定 / 数据解析字段）不可被页面覆盖；请求没带说明的旧调用方保持已有的
        boolean systemManaged = existing != null && existing.description != null
                && (FunctionMetadataService.SOURCE_DATA.equals(existing.valueSource) || FunctionMetadataService.SOURCE_FUNCTION.equals(existing.valueSource));
        field.description = input.description() == null || systemManaged ? existing == null ? null : existing.description : description.isEmpty() ? null : description;
        return field;
    }

    /** 集合类型的元素类型（由类型决定）；非集合类型为空。 */
    public static String elementTypeOf(String dataType) {
        if (dataType == null) return "";
        return switch (dataType) {
            case FieldValueService.STRING_SET, RuleList.STRING_LIST -> "STRING";
            case RuleList.NUMBER_LIST -> "DECIMAL";
            case RuleList.DATE_LIST -> "DATE";
            case RuleList.OBJECT_LIST -> "OBJECT";
            default -> "";
        };
    }

    private List<String> csv(String value) {
        if (value == null) return List.of();
        List<String> result = Arrays.stream(value.split(",")).map(String::trim).filter(x -> !x.isEmpty()).distinct().toList();
        if (result.size() > 12) throw new IllegalArgumentException("选项数量过多");
        return result;
    }

    private String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private String serialize(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("审计序列化失败", e);
        }
    }

    private void writeAudit(String code, String action, String before, Object after) {
        audit.save(new RuleAudit("FIELD_METADATA", code, action, "demo.operator", before, serialize(after)));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("error", error.getMessage()));
    }
}
