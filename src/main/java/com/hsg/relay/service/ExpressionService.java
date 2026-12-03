package com.hsg.relay.service;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.googlecode.aviator.AviatorEvaluator;
import com.googlecode.aviator.AviatorEvaluatorInstance;
import com.googlecode.aviator.Expression;
import com.googlecode.aviator.runtime.function.AbstractFunction;
import com.googlecode.aviator.runtime.type.AviatorBoolean;
import com.googlecode.aviator.runtime.type.AviatorDecimal;
import com.googlecode.aviator.runtime.type.AviatorObject;
import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.function.BusinessFunction;
import com.hsg.relay.function.FieldResolver;
import com.hsg.relay.function.FunctionArgumentResolver;
import com.hsg.relay.function.FunctionArgumentResolver.Binding;
import com.hsg.relay.function.FunctionExecutionService;
import com.hsg.relay.function.FunctionMetadataService;
import com.hsg.relay.function.FunctionTypes;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueService;
import com.hsg.relay.function.field.RuleCollection;
import com.hsg.relay.function.field.RuleList;
import com.hsg.relay.function.field.RuleList;
import com.hsg.relay.repo.FieldDefinitionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class ExpressionService {
    /** FUNCTION 节点的返回值在表达式里用这个前缀的变量承载；字段编码必须以字母开头，所以不会与字段重名。 */
    private static final String FUNCTION_VARIABLE = "__fn";
    /** 一棵条件树里函数节点（含只被引用、不直接比较的节点）的数量上限。 */
    public static final int MAX_FUNCTION_NODES = 20;
    /** 编译期给函数返回值变量的临时名；拓扑排序后换成 __fnN。两侧的双下划线保证替换时不会前缀误伤。 */
    private static final String TEMP_VARIABLE = "__t";
    /** 受控加法函数：字段 A + 字段 B，BigDecimal.add，操作数为空或不是精确数值时直接报错（不按 0 处理）。 */
    public static final String DECIMAL_ADD = "__decimalAdd";
    private static final List<String> NUMERIC_TYPES = List.of("DECIMAL", "INTEGER");
    private static final MathContext MC = MathContext.DECIMAL128;
/** 求值过程日志：DEBUG 级别，每次 {@link #evaluate(Compiled, Map, RuleExecutionContext, String)} 输出一个多行块；开关见 application.yml 的 logging.level。 */
    private static final Logger log = LoggerFactory.getLogger(ExpressionService.class);

    private final FieldDefinitionRepository fields;
    private final FunctionExecutionService functions;
    private final FieldResolver fieldResolver;
    private final FieldValueService fieldValues;
    private final AviatorEvaluatorInstance engine = AviatorEvaluator.newInstance();

    public ExpressionService(FieldDefinitionRepository fields, FunctionExecutionService functions, FieldResolver fieldResolver,
                             FieldValueService fieldValues) {
        this.fields = fields;
        this.functions = functions;
        this.fieldResolver = fieldResolver;
        this.fieldValues = fieldValues;
        engine.addFunction(new DecimalAddFunction());
        engine.addFunction(new TokenInFunction());
    }

    /** 逗号分隔多值字段的成员判断（IN / NOT_IN 编译时使用）：token_in("CN,RU", "RU") 为 true；取值为空或不含该值为 false。 */
    static final String TOKEN_IN = "token_in";

    private static final class TokenInFunction extends AbstractFunction {
        @Override
        public String getName() {
            return TOKEN_IN;
        }

        @Override
        public AviatorObject call(Map<String, Object> env, AviatorObject value, AviatorObject token) {
            Object v = value == null ? null : value.getValue(env);
            Object t = token == null ? null : token.getValue(env);
            if (v == null || t == null) return AviatorBoolean.FALSE;
            for (String part : v.toString().split(",")) if (t.toString().equals(part.trim())) return AviatorBoolean.TRUE;
            return AviatorBoolean.FALSE;
        }
    }

    /** {@link #DECIMAL_ADD} 的实现：两个操作数都必须是精确数值（BigDecimal / 整数），null、浮点数、字符串一律报错。 */
    private static final class DecimalAddFunction extends AbstractFunction {
        @Override
        public String getName() {
            return DECIMAL_ADD;
        }

        @Override
        public AviatorObject call(Map<String, Object> env, AviatorObject a, AviatorObject b) {
            return AviatorDecimal.valueOf(exact(a == null ? null : a.getValue(env), "字段 A").add(exact(b == null ? null : b.getValue(env), "字段 B"), MC));
        }

        private static BigDecimal exact(Object value, String which) {
            if (value == null) throw new IllegalStateException("加法表达式的" + which + "取值为空，不能按 0 处理");
            if (value instanceof BigDecimal decimal) return decimal;
            if (value instanceof BigInteger big) return new BigDecimal(big);
            if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) return new BigDecimal(((Number) value).toString());
            throw new IllegalStateException("加法表达式的" + which + "取值不是精确数值（" + value.getClass().getSimpleName() + "），不能参与相加");
        }
    }

    /**
     * 条件树节点。三种类型：GROUP（logic + children）、FIELD（field + operator + value）、
     * FUNCTION（functionCode + arguments + operator + value）。
     * 旧版保存的 JSON 没有 type：有 children 的是条件组，否则是字段条件，照常执行。
     * <p>alias / rootGroups 只是展示元数据，不参与编译和求值：alias 是条件组别名（页面折叠、区分根条件组用）；
     * rootGroups=true 标记「多个根条件组」的外层虚拟条件组——它的 logic 是根条件组之间的 AND / OR，children 是各个根条件组。
     * 虚拟组就是一个普通 GROUP，所以编译、求值、引用统计都不需要特殊处理；单根条件树不带这两个属性，与旧版 JSON 完全一致。
     */
    public record Node(String type, String logic, List<Node> children, String field, String operator, Object value,
                       String functionCode, Map<String, Object> arguments,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String id,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String alias,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Boolean rootGroups,
                       @JsonInclude(JsonInclude.Include.NON_NULL) LeftOperand leftOperand,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String providerScope,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> providerCodes) {
        @JsonCreator
        public Node {
            if (type == null) type = children != null && !children.isEmpty() ? "GROUP" : functionCode == null ? "FIELD" : "FUNCTION";
        }

        /**
         * 是否「多个根条件组」的外层虚拟条件组。方法名不叫 isRootGroups：那样它与组件访问器 rootGroups() 属于同一个 JSON 属性 rootGroups，
         * 这里的 @JsonIgnore 会把整个属性（连同序列化）一起忽略掉。
         */
        @JsonIgnore
        public boolean isWrapper() {
            return Boolean.TRUE.equals(rootGroups) && children != null;
        }

        /** 旧版五参构造（字段条件 / 条件组），已有调用方和测试继续使用。 */
        public Node(String logic, List<Node> children, String field, String operator, Object value) {
            this(null, logic, children, field, operator, value, null, null, null);
        }

        /** 旧版八参构造（函数条件）：不带节点 id；需要被后置函数引用的函数节点须带 id。 */
        public Node(String type, String logic, List<Node> children, String field, String operator, Object value,
                    String functionCode, Map<String, Object> arguments) {
            this(type, logic, children, field, operator, value, functionCode, arguments, null, null, null);
        }

        /** 旧版九参构造（带节点 id 的函数节点）：不带别名和根条件组标记。 */
        public Node(String type, String logic, List<Node> children, String field, String operator, Object value,
                    String functionCode, Map<String, Object> arguments, String id) {
            this(type, logic, children, field, operator, value, functionCode, arguments, id, null, null);
        }

        /** 旧版十一参构造（带别名与根条件组标记）：不带左操作数表达式，已有调用方和测试继续使用。 */
        public Node(String type, String logic, List<Node> children, String field, String operator, Object value,
                    String functionCode, Map<String, Object> arguments, String id, String alias, Boolean rootGroups) {
            this(type, logic, children, field, operator, value, functionCode, arguments, id, alias, rootGroups, null);
        }

        /** 改造前的十二参构造：保留左操作数调用方兼容。 */
        public Node(String type, String logic, List<Node> children, String field, String operator, Object value,
                    String functionCode, Map<String, Object> arguments, String id, String alias, Boolean rootGroups,
                    LeftOperand leftOperand) {
            this(type, logic, children, field, operator, value, functionCode, arguments, id, alias, rootGroups,
                    leftOperand, null, List.of());
        }

        /** 仅代码判断用，不作为 JSON 属性输出（条件树 JSON 只含节点自身的字段）。 */
        @JsonIgnore
        public boolean isFunction() {
            return "FUNCTION".equals(type);
        }
    }

    /**
     * 受控左操作数（仅 FIELD 节点、可选）：目前只支持 source=EXPRESSION、operation=ADD、恰好两个 source=FIELD 的操作数，
     * 即「元数据字段 A + 元数据字段 B 运算符 常量」。页面只提交这个结构，不接受任何表达式文本；编译成引擎内置的
     * {@link #DECIMAL_ADD} 函数调用，相加与比较都在 Java 侧用 BigDecimal 完成，不经过 double。
     * 节点的 field 仍为字段 A（引用统计、校验、回显都沿用）。
     */
    public record Operand(String source, String fieldCode, Object value) {
    }

    public record LeftOperand(String source, String operation, List<Operand> operands) {
    }

    public record Preview(Node tree, Map<String, Object> variables, String ruleCode) {
    }

    public record PreviewResult(String expression, boolean matched) {
    }

    /**
     * 编译结果：expression 是可执行的受控表达式（函数返回值以 __fnN 变量承载）；readable 是页面展示用的可读形式；
     * functions 是待求值的函数节点；boundFields 是条件里引用到的函数绑定字段（已在编译期按函数库和白名单校验）；
     * ruleCode 是编译时传入的规则编码；leaves 是按出现顺序排列的叶子条件，求值日志用它逐项给出真假；
     * resolvedFields 是条件里引用到的数据解析字段（取值来自字段解析器）；nodes 是全部函数节点（含只被引用、不直接比较的节点），
     * 按执行顺序排列（被引用的前置函数在前）。
     */
    public record Compiled(String expression, String readable, List<FunctionSlot> functions,
                           Map<String, FunctionExecutionService.Validated> boundFields, String ruleCode, List<Leaf> leaves,
                           Set<String> resolvedFields, List<FunctionExecutionService.Validated> nodes) {
        public Compiled(String expression, String readable, List<FunctionSlot> functions,
                        Map<String, FunctionExecutionService.Validated> boundFields, String ruleCode, List<Leaf> leaves,
                        Set<String> resolvedFields) {
            this(expression, readable, functions, boundFields, ruleCode, leaves, resolvedFields,
                    functions.stream().map(FunctionSlot::function).toList());
        }
/** 是否需要 C1 执行上下文才能求值（含函数节点、函数绑定字段或数据解析字段）。 */
        public boolean needsContext() {
            return !functions.isEmpty() || !boundFields.isEmpty() || !resolvedFields.isEmpty();
        }
    }

    /** 叶子条件的两种写法：expression 可执行（函数返回值以 __fnN 变量承载）；readable 供展示（函数写成带参数的调用）。 */
    public record Leaf(String expression, String readable) {
    }

    public record FunctionSlot(String variable, FunctionExecutionService.Validated function) {
    }

    private record Text(String expression, String readable) {
    }

    /** 编译并校验条件树，返回可读表达式；函数节点和函数绑定字段在这里按函数库和白名单校验。 */
    public String compile(Node tree, String ruleCode) {
        return compileDetailed(tree, ruleCode).readable();
    }

    public Compiled compileDetailed(Node tree, String ruleCode) {
        if (tree == null) throw new IllegalArgumentException("条件树不能为空");
        Graph graph = new Graph(ruleCode);
        graph.index(tree);
        List<Pending> pending = new ArrayList<>();
        Map<String, FunctionExecutionService.Validated> boundFields = new LinkedHashMap<>();
        Set<String> resolvedFields = new LinkedHashSet<>();
        List<Leaf> leaves = new ArrayList<>();
        Text text = compile(tree, 0, ruleCode, pending, boundFields, resolvedFields, leaves, graph);
        return graph.finish(text, pending, leaves, boundFields, resolvedFields);
    }

    /** 编译途中登记的函数叶子：节点 id、临时变量名（拓扑排序后换成正式变量名）与校验结果。 */
    private record Pending(String nodeId, String variable, FunctionExecutionService.Validated function) {
    }

    /**
     * 条件树里的函数节点依赖图：给节点补 id、按需校验（被 FUNCTION_OUTPUT 引用的前置函数先校验）、检测循环引用，
     * 最后按拓扑顺序（被引用的在前）排出执行顺序。校验结果按节点缓存，同一个节点只校验一次。
     */
    private final class Graph implements FunctionArgumentResolver.NodeContext {
        private final String ruleCode;
        /** 节点 id → 节点，按出现顺序。 */
        private final Map<String, Node> nodes = new LinkedHashMap<>();
        /** 树里的节点对象 → 节点 id（未写 id 的节点编译时补号）。 */
        private final Map<Node, String> ids = new IdentityHashMap<>();
        /** 已校验的函数节点，按校验完成顺序（被引用的前置函数先完成）。 */
        private final Map<String, FunctionExecutionService.Validated> validated = new LinkedHashMap<>();
        /** 正在校验中的节点（循环引用检测）。 */
        private final Set<String> inProgress = new LinkedHashSet<>();
        /** 被后置函数引用过的节点 id。 */
        private final Set<String> referenced = new HashSet<>();
        private int counter;

        private Graph(String ruleCode) {
            this.ruleCode = ruleCode;
        }

        /** 登记全部函数节点并补 id；id 重复或节点过多时报错。 */
        private void index(Node node) {
            if (node == null) return;
            if (node.isFunction()) {
                counter++;
                String id = node.id() == null || node.id().isBlank() ? "fn-" + counter : node.id().trim();
                if (nodes.putIfAbsent(id, node) != null) throw new IllegalArgumentException("函数节点 id 重复：" + id);
                ids.put(node, id);
                if (nodes.size() > MAX_FUNCTION_NODES) throw new IllegalArgumentException("一棵条件树里最多允许 " + MAX_FUNCTION_NODES + " 个函数节点");
            }
            if (node.children() != null) node.children().forEach(this::index);
        }

        private String idOf(Node node) {
            String id = ids.get(node);
            if (id == null) throw new IllegalStateException("函数节点未登记");
            return id;
        }

        /** 树里正在编译的函数节点：已作为前置函数校验过的直接复用，否则在这里校验。 */
        private FunctionExecutionService.Validated function(Node node) {
            FunctionExecutionService.Validated done = validated.get(idOf(node));
            return done != null ? done : producer(idOf(node));
        }

        @Override
        public FunctionExecutionService.Validated producer(String nodeId) {
            FunctionExecutionService.Validated done = validated.get(nodeId);
            if (done != null) return done;
            Node node = nodes.get(nodeId);
            if (node == null)
                throw new IllegalArgumentException("引用的前置函数节点不存在：条件树里没有 id 为 " + nodeId + " 的函数节点");
            if (!inProgress.add(nodeId))
                throw new IllegalArgumentException("函数节点循环引用：" + String.join(" → ", inProgress) + " → " + nodeId);
            try {
                FunctionExecutionService.Validated validated = functions.validate(node.functionCode(), node.arguments(), ruleCode, this);
                // 可读的调用文本：参数=取值来源，前置函数写成它的调用
                String call = validated.functionCode() + "(" + validated.handler().parameters().stream()
                        .map(parameter -> {
                            Binding binding = validated.bindings().get(parameter.code());
                            if (binding == null) return null;
                            if (!binding.isOutput()) return parameter.label() + "=" + binding.text();
                            FunctionExecutionService.Validated producer = this.validated.get(binding.outputNodeId());
                            return parameter.label() + "=" + (producer == null ? binding.text() : producer.call());
                        }).filter(Objects::nonNull).collect(Collectors.joining(", ")) + ")";
                for (Binding binding : validated.bindings().values()) if (binding.isOutput()) referenced.add(binding.outputNodeId());
                FunctionExecutionService.Validated ready = validated.at(nodeId, call);
                this.validated.put(nodeId, ready);
                return ready;
            } finally {
                inProgress.remove(nodeId);
            }
        }

        /** 编译收尾：不可直接比较的节点必须被引用；函数叶子按拓扑顺序换成正式变量名。 */
        private Compiled finish(Text root, List<Pending> pending, List<Leaf> leaves,
                                Map<String, FunctionExecutionService.Validated> boundFields, Set<String> resolvedFields) {
            if (root == null || root.expression() == null)
                throw new IllegalArgumentException("条件树的根不能只是被引用的函数节点，须有可判断的条件");
            Map<String, Pending> byNode = new HashMap<>();
            for (Pending item : pending) byNode.put(item.nodeId(), item);
            for (FunctionExecutionService.Validated node : validated.values()) {
                Node source = nodes.get(node.nodeId());
                boolean leaf = source.operator() != null || source.value() != null;
                if ((!FunctionTypes.isComparable(node.staticType()) || !leaf) && !referenced.contains(node.nodeId()))
                    throw new IllegalArgumentException("函数节点 " + node.nodeId() + "（" + node.functionCode() + "）的输出没有被任何条件或后置函数引用，请删除该节点或引用它的输出");
            }
            // 执行清单收全部函数节点（validated 已按拓扑顺序：被引用的前置函数在前）。只被引用的节点没有变量参与表达式，
            // 但必须先执行，后置函数才能引用它的输出。
            List<FunctionSlot> slots = new ArrayList<>();
            Map<String, String> names = new HashMap<>();
            for (FunctionExecutionService.Validated node : validated.values()) {
                Pending item = byNode.get(node.nodeId());
                String variable = FUNCTION_VARIABLE + slots.size();
                if (item != null) names.put(item.variable(), variable);
                slots.add(new FunctionSlot(variable, node));
            }
            List<Leaf> ordered = leaves.stream().map(leaf -> new Leaf(rename(leaf.expression(), names), leaf.readable())).toList();
            return new Compiled(rename(root.expression(), names), root.readable(), List.copyOf(slots), Collections.unmodifiableMap(boundFields),
                    ruleCode, ordered, Set.copyOf(resolvedFields), List.copyOf(validated.values()));
        }

        private String rename(String expression, Map<String, String> names) {
            String result = expression;
            for (Map.Entry<String, String> name : names.entrySet()) result = result.replace(name.getKey(), name.getValue());
            return result;
        }
    }

    /** 条件树里叶子条件引用的全部字段编码，按出现顺序去重（函数节点不计）。 */
    public Set<String> referencedFields(Node tree) {
        Set<String> result = new LinkedHashSet<>();
        collect(tree, result);
        return result;
    }

    /** 字段定义（不存在时为 null）。 */
    public FieldDefinition field(String fieldCode) {
        return fieldCode == null ? null : fields.findById(fieldCode).orElse(null);
    }

    /** 字段是否绑定了业务函数（取值由函数计算，不需要请求提供）。 */
    public boolean isFunctionBound(String fieldCode) {
        return fieldResolver.isFunctionBound(fields.findById(fieldCode == null ? "" : fieldCode).orElse(null));
    }

    /** 字段是否由字段解析器取数（valueSource = DATA_RESOLVER，如集合字段）。 */
    public boolean isDataResolved(String fieldCode) {
        return FieldResolver.isDataResolved(fields.findById(fieldCode == null ? "" : fieldCode).orElse(null));
    }

    /**
     * 字段是否需要请求提供取值：函数绑定字段和数据解析字段的取值来自规则执行，不算缺值；
     * 执行器用它判断条件引用的字段在本次请求里是否齐全。
     */
    public boolean requiresInput(String fieldCode) {
        return !isFunctionBound(fieldCode) && !isDataResolved(fieldCode);
    }

    private void collect(Node node, Set<String> result) {
        if (node == null) return;
        if (node.children() != null && !node.children().isEmpty()) node.children().forEach(child -> collect(child, result));
        else if (node.field() != null) {
            result.add(node.field());
            if (node.leftOperand() != null && node.leftOperand().operands() != null)
                node.leftOperand().operands().stream().map(Operand::fieldCode).filter(Objects::nonNull).forEach(result::add);
        }
    }

    public PreviewResult preview(Preview req) {
        return preview(req, null);
    }

    /**
     * 求值。带 RuleExecutionContext 时（C1 执行器）可以求值 FUNCTION 节点、函数绑定字段和数据解析字段：
     * 函数返回值和字段解析结果先算好，再由同一个受控表达式完成比较。
     */
    public PreviewResult preview(Preview req, RuleExecutionContext context) {
        if (req.tree() == null || req.variables() == null) throw new IllegalArgumentException("tree / variables 必填");
        if (req.ruleCode() != null && !req.ruleCode().matches("C([1-9]|10)"))
            throw new IllegalArgumentException("无效规则范围");
        return evaluate(compileDetailed(req.tree(), req.ruleCode()), req.variables(), context);
    }

    /** 对已编译的条件求值：先执行函数节点和函数绑定字段，把返回值代入表达式。 */
    public PreviewResult evaluate(Compiled compiled, Map<String, Object> variables, RuleExecutionContext context) {
        return evaluate(compiled, variables, context, null);
    }

    /**
     * 同上。owner 说明这次求值来自哪里（如「C1 全局准入条件」「函数试算 clientExcluded」），只用于日志。
     * <p>求值过程以 DEBUG 级别输出（logger {@code com.hsg.relay.service.ExpressionService}，开关见 application.yml），每次求值一个多行块：
     * 表达式 → 上下文数据（CANDIDATE / TRANSACTION / CONTEXT 三组）→ 函数调用 → 代入表达式的变量及来源 → 每个叶子条件的真假 → 结果。
     * DEBUG 关闭时不创建记录，也不做任何额外计算。
     */
    public PreviewResult evaluate(Compiled compiled, Map<String, Object> variables, RuleExecutionContext context, String owner) {
        if (compiled.needsContext() && context == null) {
            // 两类字段都有的条件按先查到的类型报错；消息与升级前一致
            if (!compiled.boundFields().isEmpty())
                throw new IllegalArgumentException("条件引用了函数绑定字段 " + String.join("、", compiled.boundFields().keySet()) + "，只能在规则执行中取值");
            if (!compiled.resolvedFields().isEmpty())
                throw new IllegalArgumentException("条件引用了数据解析字段 " + String.join("、", compiled.resolvedFields()) + "，只能在规则执行中取值");
            throw new IllegalArgumentException("条件引用了业务函数，只能在规则执行中求值");
        }
        Expression exp = engine.compile(compiled.expression(), false);
        List<String> variableNames = exp.getVariableNames();
        Set<String> referenced = new HashSet<>(variableNames == null ? List.of() : variableNames);
        Trace trace = log.isDebugEnabled() ? new Trace(compiled, owner, context) : null;
        long start = trace == null ? 0 : System.nanoTime();
        Map<String, Object> vars = new HashMap<>();
        try {
            for (FieldDefinition field : fields.findAll()) {
                FunctionExecutionService.Validated bound = compiled.boundFields().get(field.fieldCode);
                if (bound != null) {
                    // 绑定了函数的字段取值来自函数，请求里提交的同名字段取值不采用
                    vars.put(field.fieldCode, functionValue(invoke(bound, context, trace, field.fieldCode).value()));
                } else if (FieldResolver.isDataResolved(field)) {
                    // 数据解析字段：取值来自字段解析器（本次求值内同一字段只解析一次），请求里提交的同名字段取值不采用；
                    // 只在表达式引用到时才解析
                    if (referenced.contains(field.fieldCode))
                        vars.put(field.fieldCode, setValue(fieldValues.value(field, context)));
                } else if (variables.containsKey(field.fieldCode)) {
                    vars.put(field.fieldCode, fieldResolver.variable(field, variables.get(field.fieldCode)));
                }
            }
            for (FunctionSlot slot : compiled.functions())
                vars.put(slot.variable(), functionValue(invoke(slot.function(), context, trace, slot.variable()).value()));
            Object value = exp.execute(vars);
            PreviewResult result = new PreviewResult(compiled.readable(), Boolean.TRUE.equals(value));
            if (trace != null) trace.finished(variableNames, vars, result.matched(), null);
            return result;
        } catch (RuntimeException ex) {
            if (trace != null) trace.finished(variableNames, vars, null, ex);
            throw ex;
        } finally {
            if (trace != null) trace.write(elapsedMillis(start));
        }
    }

    /** 函数返回值代入表达式前的整理：时间转成 ISO 字符串，与条件值的写法一致。 */
    private Object functionValue(Object value) {
        return value instanceof LocalDateTime time ? time.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) : value;
    }

    /**
     * 集合字段条件代入表达式的值：Aviator 的 include 按元素判断；成员查询模式（未全量加载）的集合在这里报错，不会隐式全量加载。
     * 已加载的集合（RuleCollection / RuleList）代入元素清单。
     */
    private static Object setValue(Object value) {
        if (value instanceof RuleCollection collection) return collection.elements();
        return value instanceof RuleList list ? list.elements() : value;
    }

    private Text compile(Node n, int depth, String ruleCode, List<Pending> pending,
                         Map<String, FunctionExecutionService.Validated> boundFields, Set<String> resolvedFields, List<Leaf> leaves,
                         Graph graph) {
        if (depth > 6) throw new IllegalArgumentException("最多允许 6 层条件组");
        if (n.isFunction()) {
            if (n.children() != null && !n.children().isEmpty()) throw new IllegalArgumentException("函数节点不能包含子条件");
            return compileFunction(n, ruleCode, pending, leaves, graph);
        }
if (n.children() != null && !n.children().isEmpty()) {
            if (n.children().size() > 20) throw new IllegalArgumentException("单组条件数不可超过20");
            if (!"AND".equals(n.logic()) && !"OR".equals(n.logic()))
                throw new IllegalArgumentException("条件组只允许 AND/OR");
            String delimiter = "AND".equals(n.logic()) ? " && " : " || ";
            List<Text> parts = n.children().stream().map(x -> compile(x, depth + 1, ruleCode, pending, boundFields, resolvedFields, leaves, graph))
                    .filter(x -> x.expression() != null).toList();
            // 只被引用的函数节点不参与判断；一组条件里全是这种节点时没有可判断的条件
            if (parts.isEmpty()) throw new IllegalArgumentException("条件组里只有被后置函数引用的函数节点，须至少有一个可判断的条件");
            return new Text("(" + String.join(delimiter, parts.stream().map(Text::expression).toList()) + ")",
                    "(" + String.join(delimiter, parts.stream().map(Text::readable).toList()) + ")");
        }
        FieldDefinition f = fields.findById(n.field() == null ? "" : n.field()).orElseThrow(() -> new IllegalArgumentException("非法字段: " + n.field()));
        // 字符串集合 / 字符串清单可以做「是否包含这个元素」的条件；其它集合、分组和对象类型只能作为函数的参数，不能直接比较
        boolean stringCollection = FieldValueService.STRING_SET.equals(f.dataType) || RuleList.STRING_LIST.equals(f.dataType);
        if (!stringCollection && (FunctionTypes.isCollection(f.dataType) || FunctionTypes.MAP.equals(f.dataType) || FunctionTypes.OBJECT.equals(f.dataType)))
            throw new IllegalArgumentException("字段 " + f.fieldCode + " 的类型为 " + f.dataType + "，不能直接作为条件字段比较；请添加集合函数，并把它绑定为函数的集合参数");
        if (!f.enabled || !Arrays.asList(f.allowedOperators.split(",")).contains(n.operator()) || (ruleCode != null && !Arrays.asList(f.allowedRules.split(",")).contains(ruleCode)))
            throw new IllegalArgumentException("字段 " + f.fieldCode + " 不适用于当前规则或不支持该操作符");
        if (n.value() == null) throw new IllegalArgumentException("条件值不可为空");
        // 绑定了函数的字段：保存 / 编译时校验函数与参数绑定（函数停用、绑定失效都在这里报出），运行时取值来自函数
        if (fieldResolver.isFunctionBound(f)) boundFields.putIfAbsent(f.fieldCode, boundFunction(f, ruleCode));
        // 数据解析字段：运行时取值来自字段解析器；集合类型字段的条件是「集合是否包含这个元素」（元素为条件值，写死在条件里；
        // 元素来自交易或其它字段时用函数条件 collectionContains）
        if (FieldResolver.isDataResolved(f)) resolvedFields.add(f.fieldCode);
        if (FieldValueService.isSet(f.dataType)) return compileSetLeaf(n, f, leaves);
        // 左操作数为「字段 A + 字段 B」：A 仍是上面校验过的 n.field，B 在这里做同样的校验并登记引用
        Text left = n.leftOperand() == null ? new Text(f.fieldCode, f.fieldCode) : compileLeftOperand(n, f, ruleCode, pending, boundFields, resolvedFields, leaves, graph);
        String literal = literal("字段 " + f.fieldCode, f.dataType, n.value());
        if (left != null && n.leftOperand() != null) {
            checkOption(f, n.value().toString());
            return new Text("(" + left.expression() + " " + symbol(n.operator()) + " " + literal + ")", "(" + left.readable() + " " + symbol(n.operator()) + " " + literal + ")");
        }
        if ("IN".equals(n.operator()) || "NOT_IN".equals(n.operator())) {
            // 属于 / 不属于：IN 编译成「等于任一值」，NOT_IN 是它的取反；条件值都是逗号分隔的 1~40 个值
            if (List.of("DECIMAL", "INTEGER", "BOOLEAN").contains(f.dataType))
                throw new IllegalArgumentException("该类型不支持 IN / NOT_IN");
            String[] parts = n.value().toString().split(",");
            if (parts.length == 0 || parts.length > 40) throw new IllegalArgumentException("IN / NOT_IN 只允许1~40个值");
            for (String part : parts) checkOption(f, part.trim());
            // 字段取值可以是逗号连接的多个值（如董事 / UBO 国籍 "CN,RU"）：等于整个取值，或取值拆开后包含它，都算属于
            String text = "(" + String.join(" || ", Arrays.stream(parts).map(x -> {
                String item = "'" + x.trim().replace("\\", "\\\\").replace("'", "\\'") + "'";
                return "(" + f.fieldCode + " == " + item + " || token_in(" + f.fieldCode + ", " + item + "))";
            }).toList()) + ")";
            return leaf("NOT_IN".equals(n.operator()) ? "(!" + text + ")" : text, leaves);
        }
        checkOption(f, n.value().toString());
        String text = "(" + f.fieldCode + " " + symbol(n.operator()) + " " + literal + ")";
        return leaf(text, leaves);
    }

    /**
     * 编译受控左操作数「字段 A + 字段 B」：只接受 EXPRESSION / ADD / 两个 FIELD 操作数；两个字段都须存在、启用、适用当前规则、
     * 为 DECIMAL 或 INTEGER；函数绑定字段与数据解析字段按普通字段条件一样登记，求值时由引擎取值。
     * 表达式写成 {@link #DECIMAL_ADD}(A, B)，可读形式为 (A + B)。
     */
    private Text compileLeftOperand(Node n, FieldDefinition a, String ruleCode, List<Pending> pending, Map<String, FunctionExecutionService.Validated> boundFields,
                                    Set<String> resolvedFields, List<Leaf> leaves, Graph graph) {
        LeftOperand left = n.leftOperand();
        if (!"EXPRESSION".equals(left.source()) || !"ADD".equals(left.operation()) || left.operands() == null || left.operands().size() != 2)
            throw new IllegalArgumentException("左操作数只支持「字段 + 字段」加法表达式（EXPRESSION / ADD，两个 FIELD 操作数）");
        if (!NUMERIC_TYPES.contains(a.dataType))
            throw new IllegalArgumentException("字段 " + a.fieldCode + " 的类型为 " + a.dataType + "，不能参与加法（须为 DECIMAL / INTEGER）");
        List<String> codes = new ArrayList<>();
        for (Operand operand : left.operands()) {
            if (!"FIELD".equals(operand.source()) || operand.fieldCode() == null || operand.fieldCode().isBlank())
                throw new IllegalArgumentException("加法表达式的操作数只能是元数据字段（source=FIELD）");
            FieldDefinition d = fields.findById(operand.fieldCode().trim()).orElseThrow(() -> new IllegalArgumentException("非法字段: " + operand.fieldCode()));
            if (!NUMERIC_TYPES.contains(d.dataType))
                throw new IllegalArgumentException("字段 " + d.fieldCode + " 的类型为 " + d.dataType + "，不能参与加法（须为 DECIMAL / INTEGER）");
            if (!d.enabled || (ruleCode != null && !Arrays.asList(d.allowedRules.split(",")).contains(ruleCode)))
                throw new IllegalArgumentException("字段 " + d.fieldCode + " 不适用于当前规则");
            if (fieldResolver.isFunctionBound(d)) boundFields.putIfAbsent(d.fieldCode, boundFunction(d, ruleCode));
            if (FieldResolver.isDataResolved(d)) resolvedFields.add(d.fieldCode);
            codes.add(d.fieldCode);
        }
        if (!codes.get(0).equals(a.fieldCode))
            throw new IllegalArgumentException("加法表达式的第一个字段须与条件字段一致（" + a.fieldCode + "）");
        String expression = DECIMAL_ADD + "(" + codes.get(0) + ", " + codes.get(1) + ")";
        String readable = "(" + codes.get(0) + " + " + codes.get(1) + ")";
        return new Text(expression, readable);
    }

    /** 集合字段条件：CONTAINS / NOT_CONTAINS，条件值是要判断的单个元素；用 Aviator 的 include 做成员判断，与 collectionContains 语义一致。 */
    private static Text compileSetLeaf(Node n, FieldDefinition f, List<Leaf> leaves) {
        String owner = "字段 " + f.fieldCode;
        String element = n.value() == null ? "" : n.value().toString().trim();
        if (element.isEmpty() || element.length() > 80)
            throw new IllegalArgumentException(owner + " 的条件值须为 1~80 位的集合元素");
        String call = "include(" + f.fieldCode + ", '" + element.replace("\\", "\\\\").replace("'", "\\'") + "')";
        return leaf("CONTAINS".equals(n.operator()) ? "(" + call + ")" : "(!" + call + ")", leaves);
    }

    /** 字段条件的两种写法相同；同时记入 leaves，供求值日志逐项给出真假。 */
    private static Text leaf(String text, List<Leaf> leaves) {
        leaves.add(new Leaf(text, text));
        return new Text(text, text);
    }

    /** 函数绑定字段：函数须可用，且返回类型与字段类型一致（枚举字段对应 STRING）。 */
    private FunctionExecutionService.Validated boundFunction(FieldDefinition field, String ruleCode) {
        // 先核对函数本身与返回类型，再校验参数绑定：类型不符时直接说明原因
        BusinessFunction handler = functions.handler(field.functionCode, ruleCode);
        String expected = FunctionMetadataService.expectedType(field.dataType);
        if (!expected.equals(handler.returnType()))
            throw new IllegalArgumentException("字段 " + field.fieldCode + " 绑定的函数 " + field.functionCode + " 返回类型为 "
                    + handler.returnType() + "，与字段类型 " + field.dataType + " 不一致");
        return functions.validate(field.functionCode, fieldResolver.bindings(field), ruleCode);
    }

    /**
     * FUNCTION 节点：按函数库 + 白名单校验（被 FUNCTION_OUTPUT 引用的前置函数在这里一并校验）。
     * 带运算符的节点编译成「函数返回值变量 比较 期望值」；不带运算符和期望值的节点只产出结果供后置函数引用，不参与判断
     * （返回类型不能直接比较的节点只能这样用）。
     */
    private Text compileFunction(Node n, String ruleCode, List<Pending> pending, List<Leaf> leaves, Graph graph) {
        FunctionExecutionService.Validated validated = graph.function(n);
        String owner = "函数 " + validated.functionCode();
        boolean dependencyOnly = n.operator() == null && n.value() == null;
        boolean comparable = FunctionTypes.isComparable(validated.staticType());
        if (!comparable && !dependencyOnly)
            throw new IllegalArgumentException(owner + " 返回类型为 " + validated.staticType() + "，不能直接比较；该节点只能被后置函数引用，不能带运算符和期望值");
        if (dependencyOnly) return new Text(null, null);
        List<String> operators = FunctionMetadataService.operators(validated.staticType());
        if (n.operator() == null || !operators.contains(n.operator()))
            throw new IllegalArgumentException(owner + " 返回类型为 " + validated.staticType() + "，不支持运算符 " + n.operator() + "，可用：" + String.join("、", operators));
        String comparison = " " + symbol(n.operator()) + " " + literal(owner, validated.staticType(), n.value()) + ")";
        String variable = TEMP_VARIABLE + pending.size() + "__";
        pending.add(new Pending(validated.nodeId(), variable, validated));
        Text text = new Text("(" + variable + comparison, "(" + validated.call() + comparison);
leaves.add(new Leaf(text.expression(), text.readable()));
        return text;
    }

    private String literal(String owner, String dataType, Object raw) {
        if (raw == null) throw new IllegalArgumentException("条件值不可为空");
        if (List.of("DECIMAL", "INTEGER").contains(dataType)) {
            // 条件值为空或不是数字时给出带字段名的校验错误（空字符串的 NumberFormatException 没有 message，会变成 500）
            try {
                return new BigDecimal(raw.toString().trim()).toPlainString();
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException(owner + " 的条件值不是有效数字：" + raw);
            }
        }
        if ("BOOLEAN".equals(dataType)) {
            if (raw instanceof Boolean flag) return flag ? "true" : "false";
            if (!List.of("true", "false").contains(raw.toString()))
                throw new IllegalArgumentException("布尔值只能为 true 或 false");
            return raw.toString();
        }
        if ("DATE".equals(dataType)) {
            String text = raw.toString().trim();
            try {
                return "'" + LocalDateTime.parse(text).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + "'";
            } catch (DateTimeParseException ex) {
                // 纯日期（起息日这类按日历日比较的取值）原样参与比较：日期时间值的写法是 YYYY-MM-DDTHH:mm:ss，纯日期排在同一天的零点之前
                try {
                    return "'" + java.time.LocalDate.parse(text) + "'";
                } catch (DateTimeParseException dateError) {
                    throw new IllegalArgumentException(owner + " 的条件值不是有效的日期（应为 ISO 格式，如 2026-11-25T10:15:30 或 2026-11-30）：" + raw);
                }
            }
        }
        return "'" + raw.toString().replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    private String symbol(String operator) {
        return switch (operator == null ? "" : operator) {
            case "EQ" -> "==";
            case "NE" -> "!=";
            case "GT" -> ">";
            case "GTE" -> ">=";
            case "LT" -> "<";
            case "LTE" -> "<=";
            default -> throw new IllegalArgumentException("不允许的运算符");
        };
    }

    private void checkOption(FieldDefinition field, String value) {
        if (field.valueOptions != null && !field.valueOptions.isBlank() && Arrays.stream(field.valueOptions.split(",")).map(String::trim).noneMatch(value::equals))
            throw new IllegalArgumentException(field.fieldCode + " 不支持该值：" + value);
    }

    // ---------- 求值过程日志（DEBUG） ----------

    /** 日志块里一行的缩进；叶子、路径、变量等条目再缩进一级。 */
    private static final String TRACE_LINE = "\n    ";
    private static final String TRACE_ITEM = "\n        ";

    /** 执行条件里引用的函数（函数节点或函数绑定字段）；trace 不为 null（DEBUG 开启）时把这次调用（成功或失败）记入求值过程。 */
    private FunctionExecutionService.Call invoke(FunctionExecutionService.Validated function, RuleExecutionContext context,
                                                 Trace trace, String target) {
        if (trace == null) return functions.invoke(function, context);
        try {
            FunctionExecutionService.Call call = functions.invoke(function, context);
            trace.invocations.add(new Invocation(target, function, call, null));
            return call;
        } catch (RuntimeException ex) {
            trace.invocations.add(new Invocation(target, function, null, ex));
            throw ex;
        }
    }

    /** 一次函数调用的过程记录：target 是取值目标（函数绑定字段的编码，或函数节点的 __fnN 变量）；call 与 failure 必有其一。 */
    private record Invocation(String target, FunctionExecutionService.Validated function,
                              FunctionExecutionService.Call call, RuntimeException failure) {
    }

    /**
     * 一次求值的过程记录。求值期间只收集原始数据（上下文、函数调用、代入变量、结果或异常），全部在 write 里整理并输出：
     * DEBUG 关闭时不会创建；整理出错只记一句提示，不影响求值结果。
     */
    private final class Trace {
        private final Compiled compiled;
        private final String owner;
        private final RuleExecutionContext context;
        private final List<Invocation> invocations = new ArrayList<>();
        private List<String> referenced = List.of();
        private Map<String, Object> vars = Map.of();
        private Boolean matched;
        private RuntimeException failure;

        private Trace(Compiled compiled, String owner, RuleExecutionContext context) {
            this.compiled = compiled;
            this.owner = owner;
            this.context = context;
        }

        /** 求值结束（无论成功还是失败）：表达式引用的变量、实际代入的取值、结果和失败原因。 */
        private void finished(List<String> referenced, Map<String, Object> vars, Boolean matched, RuntimeException failure) {
            this.referenced = referenced;
            this.vars = vars;
            this.matched = matched;
            this.failure = failure;
        }

        private void write(long elapsedMs) {
            try {
                log.debug("{}", render(elapsedMs));
            } catch (RuntimeException ex) {
                log.debug("条件求值过程（{}）记录失败：{}", owner, ex.toString());
            }
        }

        private String render(long elapsedMs) {
            StringBuilder out = new StringBuilder(512);
            out.append("条件求值｜");
            if (owner != null) out.append(owner).append("｜");
            out.append("规则 ").append(display(compiled.ruleCode()));
            out.append(TRACE_LINE).append("表达式：").append(compiled.readable());
            if (!compiled.expression().equals(compiled.readable()))
                out.append(TRACE_LINE).append("可执行表达式：").append(compiled.expression());
            appendContext(out);
            appendInvocations(out);
            appendResolutions(out);
            appendVariables(out);
            appendLeaves(out);
            out.append(TRACE_LINE).append("结果：");
            if (failure == null) out.append(Boolean.TRUE.equals(matched) ? "命中" : "未命中");
            else out.append("执行失败｜").append(describe(failure));
            return out.append("｜耗时 ").append(elapsedMs).append("ms").toString();
        }

        /** CANDIDATE / TRANSACTION / CONTEXT 三组受控路径的当前取值；没有执行上下文时说明只有请求变量参与。 */
        private void appendContext(StringBuilder out) {
            if (context == null) {
                out.append(TRACE_LINE).append("[执行上下文] 无（这次求值没有 RuleExecutionContext，只代入请求给出的变量）");
                return;
            }
            context.valuesByGroup().forEach((group, values) -> {
                out.append(TRACE_LINE).append('[').append(group.name()).append(' ').append(group.label()).append(']');
                values.forEach((path, value) -> out.append(TRACE_ITEM).append(path).append(" = ").append(display(value)));
            });
        }

        /** 本次求值执行的函数（函数绑定字段在前、函数节点在后，即执行顺序）：目标、函数与 Handler、入参、返回值、耗时或复用、数据来源、命中记录。 */
        private void appendInvocations(StringBuilder out) {
            out.append(TRACE_LINE).append("[函数调用]");
            if (invocations.isEmpty()) out.append(" 无");
            for (Invocation invocation : invocations) {
                FunctionExecutionService.Validated function = invocation.function();
                out.append(TRACE_ITEM).append(invocation.target()).append(" ← ").append(function.functionCode())
                        .append("（").append(display(function.functionName())).append("，Handler ").append(function.handler().handlerCode()).append("）");
                FunctionExecutionService.Call call = invocation.call();
                if (call == null) {
                    // 入参取值为空等在执行前就失败的情况没有调用记录：给出参数绑定和失败原因
                    List<String> bindings = new ArrayList<>();
                    function.bindings().forEach((parameter, binding) -> bindings.add(parameter + "=" + binding.text()));
                    out.append("｜参数绑定 ").append(String.join(", ", bindings)).append("｜执行失败：").append(describe(invocation.failure()));
                    continue;
                }
                out.append("｜入参 ").append(display(call.arguments())).append("｜返回 ").append(display(call.value()))
                        .append("｜").append(call.cached() ? "复用本次判定内的结果" : "耗时 " + call.durationMs() + "ms")
                        .append("｜数据来源 ").append(display(call.dataSource()));
                if (call.recordId() != null) out.append("｜命中记录 #").append(call.recordId());
            }
        }

        /** 本次求值解析过的数据字段（条件里用到、且取值来自字段解析器）：字段、解析器、耗时或复用。没有则为空。 */
        private void appendResolutions(StringBuilder out) {
            if (context == null || context.resolutions().isEmpty()) return;
            out.append(TRACE_LINE).append("[数据字段]");
            for (FieldValueService.Resolution resolution : context.resolutions())
                out.append(TRACE_ITEM).append(resolution.fieldCode()).append(" ← 解析器 ").append(resolution.resolverCode())
                        .append("｜").append(resolution.cached() ? "复用本次判定内的结果" : "耗时 " + resolution.durationMs() + "ms");
        }

        /**
         * 表达式引用的每个变量：代入的取值和来源。没有取值的变量点名说明——Aviator 对它按 nil 比较（== 得 false、不报错），
         * 条件「莫名其妙」不命中时先看这里。
         */
        private void appendVariables(StringBuilder out) {
            out.append(TRACE_LINE).append("[代入变量]");
            if (referenced.isEmpty()) out.append(" 无");
            Map<String, FunctionExecutionService.Validated> computed = new HashMap<>();
            compiled.boundFields().forEach((code, bound) -> computed.put(code, bound));
            for (FunctionSlot slot : compiled.functions()) computed.put(slot.variable(), slot.function());
            for (String name : referenced) {
                FunctionExecutionService.Validated function = computed.get(name);
                Object value = vars.get(name);
                out.append(TRACE_ITEM).append(name).append(" = ");
                if (value != null) out.append(display(value)).append("（").append(source(name, function)).append("）");
                else if (function != null) out.append("—（函数 ").append(function.functionCode()).append(" 调用失败，没有取到值）");
                else if (vars.containsKey(name)) out.append("—（请求取值为空）");
                else out.append("—（请求变量里没有提供取值，Aviator 按 nil 比较）");
            }
        }

        /** 变量取值的来源：函数绑定字段由函数计算，函数节点的返回值以 __fnN 变量代入，其余是请求取值。 */
        private String source(String name, FunctionExecutionService.Validated function) {
            if (function == null) return compiled.resolvedFields().contains(name) ? "字段解析器取值" : "请求取值";
            return "函数 " + function.functionCode() + (compiled.boundFields().containsKey(name) ? " 计算" : " 返回值");
        }

        /** 每个叶子条件单独求值的结果，只用于展示，不影响整体结果。 */
        private void appendLeaves(StringBuilder out) {
            out.append(TRACE_LINE).append("[逐项求值]");
            List<Leaf> leaves = compiled.leaves();
            for (int i = 0; i < leaves.size(); i++) {
                Leaf leaf = leaves.get(i);
                out.append(TRACE_ITEM).append(i + 1).append(". ").append(leaf.readable()).append(" → ").append(leafResult(leaf));
            }
        }

        /**
         * 单独求值一个叶子条件。它引用的变量没有取值时 Aviator 按 nil 比较（== 得 false），这里一并说明，
         * 因为这样的叶子会让条件不命中却不报错。
         */
        private String leafResult(Leaf leaf) {
            try {
                Expression leafExpression = engine.compile(leaf.expression(), false);
                String unset = leafExpression.getVariableNames().stream().filter(name -> vars.get(name) == null).collect(Collectors.joining("、"));
                String result = Boolean.TRUE.equals(leafExpression.execute(vars)) ? "true" : "false";
                return unset.isEmpty() ? result : result + "（" + unset + " 没有取值，按 nil 比较）";
            } catch (RuntimeException ex) {
                return "无法单独求值：" + describe(ex);
            }
        }
    }

    /** 日志里的取值展示：空值为 —，空串为 ''，时间精确到毫秒，数字不用科学计数法，Map（函数入参）逐项展开。 */
    private static String display(Object value) {
        if (value == null) return "—";
        if (value instanceof LocalDateTime time) return time.truncatedTo(ChronoUnit.MILLIS).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        if (value instanceof BigDecimal decimal) return decimal.toPlainString();
        if (value instanceof Map<?, ?> map) return map.entrySet().stream().map(entry -> entry.getKey() + "=" + display(entry.getValue())).collect(Collectors.joining(", ", "{", "}"));
        // 集合只给出元素个数和前几个元素，不输出完整名单
        if (value instanceof RuleCollection collection) return collection.summary();
        if (value instanceof RuleList list) return list.summary();
if (value instanceof Set<?> set) return "集合（" + set.size() + " 个元素）" + (set.isEmpty() ? "" : "：" + set.stream().limit(5).map(String::valueOf).collect(Collectors.joining(", ")) + (set.size() > 5 ? " …" : ""));
        if (value instanceof String text) return text.isBlank() ? "''" : text;
        return String.valueOf(value);
    }

    /** 日志里的异常说明：类名 + message。 */
    private static String describe(Throwable ex) {
        return ex == null ? "—" : ex.getClass().getSimpleName() + (ex.getMessage() == null ? "" : "：" + ex.getMessage());
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
