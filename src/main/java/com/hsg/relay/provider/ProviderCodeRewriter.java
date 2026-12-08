package com.hsg.relay.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 合作方改编码时，规则 / 条件树 JSON 里的编码替换。纯函数，不落库；适用于评分规则（草稿和已发布版本）、C6 限额规则、
 * C1 / C2 / C3 全局条件、准入规则附加条件和监管规则的条件树。
 * <p>替换的是表示「哪一家合作方」的位置：
 * <ul>
 *   <li>适用合作方清单 providerCodes（评分组、C2 根条件组）和 providers（C6 规则范围）里的元素；</li>
 *   <li>条件叶子里合作方编码字段（candidateProviderCode / providerCode / provider，含 ruleRow.provider 这类带路径的写法）的比较值：
 *       字符串、数组，或 IN / NOT_IN 的逗号串；</li>
 *   <li>函数节点里参数名是合作方编码的常量：来源映射 {source: CONSTANT, value} 或直接写的字面量；集合谓词（PREDICATE）里的条件树照常递归；</li>
 *   <li>展示名称（评分组名称、C6 规则名称、条件组别名）里整词出现的编码：「PROV-T1 偏好」→「PROV-NEW 偏好」。</li>
 * </ul>
 * 取值来源是路径 / 字段 / 当前元素 / 前置函数输出的都是引用而不是编码，不替换。备注、规则 ID、评分组编码这类标识符和
 * 迁移来源快照（source）不动。
 */
final class ProviderCodeRewriter {
    private ProviderCodeRewriter() {
    }

    /** 替换结果：hits 为 0 时 json 与入参相同。 */
    record Result(String json, int hits) {
    }

    /** 已单独处理、不再按子节点递归的键：清单和函数参数在别处处理，source 是迁移来源快照（历史）。 */
    private static final Set<String> HANDLED = Set.of("providerCodes", "providers", "arguments", "source");

    /** 展示名称：评分组名称、C6 规则名称、条件组别名。 */
    private static final Set<String> NAMES = Set.of("name", "alias");

    static Result rewrite(String json, ObjectMapper mapper, String from, String to) {
        if (json == null || json.isBlank()) return new Result(json, 0);
        try {
            JsonNode tree = mapper.readTree(json);
            int hits = rewrite(tree, from, to);
            return new Result(hits == 0 ? json : mapper.writeValueAsString(tree), hits);
        } catch (Exception e) {
            throw new IllegalStateException("已保存的规则配置无法读取，不能修改合作方编码；请先修复规则配置", e);
        }
    }

    /** 就地替换，返回替换次数。 */
    static int rewrite(JsonNode node, String from, String to) {
        int hits = 0;
        if (node instanceof ObjectNode o) {
            hits += replaceAll(o, "providerCodes", from, to);
            hits += replaceAll(o, "providers", from, to);
            if (o.hasNonNull("field") && o.hasNonNull("operator") && isProviderField(o.get("field").asText()))
                hits += replaceLiteral(o, "value", from, to);
            hits += arguments(o.get("arguments"), from, to);
            Iterator<Map.Entry<String, JsonNode>> it = o.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> child = it.next();
                if (HANDLED.contains(child.getKey())) continue;
                if (NAMES.contains(child.getKey()) && child.getValue().isTextual()) {
                    hits += replaceName(o, child.getKey(), from, to);
                    continue;
                }
                hits += rewrite(child.getValue(), from, to);
            }
        } else if (node != null && node.isArray()) {
            for (JsonNode child : node) hits += rewrite(child, from, to);
        }
        return hits;
    }

    /** 字段（或函数参数）的名字表示合作方编码：provider、…providerCode、…provider_code，路径前缀不限。 */
    static boolean isProviderField(String field) {
        if (field == null) return false;
        String name = field.toLowerCase(Locale.ROOT);
        name = name.substring(name.lastIndexOf('.') + 1);
        return name.equals("provider") || name.endsWith("providercode") || name.endsWith("provider_code");
    }

    /**
     * 函数节点的参数表：参数名表示合作方编码时替换它的常量（来源映射 {source: CONSTANT, value} 或直接写的字面量），
     * 集合谓词参数（{source: PREDICATE, condition}）里的条件树照常递归。
     */
    private static int arguments(JsonNode args, String from, String to) {
        if (!(args instanceof ObjectNode arguments)) return 0;
        int hits = 0;
        Iterator<Map.Entry<String, JsonNode>> it = arguments.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> argument = it.next();
            if (argument.getValue() instanceof ObjectNode operand && operand.has("condition"))
                hits += rewrite(operand.get("condition"), from, to);
            if (isProviderField(argument.getKey())) hits += replaceLiteral(arguments, argument.getKey(), from, to);
        }
        return hits;
    }

    /** 数组 holder.key 里的字符串元素等于旧编码就替换，返回替换次数。 */
    private static int replaceAll(ObjectNode holder, String key, String from, String to) {
        JsonNode array = holder.get(key);
        if (array == null || !array.isArray()) return 0;
        int hits = 0;
        ArrayNode copy = ((ArrayNode) array).deepCopy();
        for (int i = 0; i < copy.size(); i++) {
            JsonNode item = copy.get(i);
            if (item.isTextual() && item.asText().equals(from)) {
                copy.set(i, TextNode.valueOf(to));
                hits++;
            }
        }
        if (hits > 0) holder.set(key, copy);
        return hits;
    }

    /**
     * holder.key 的取值是字面量（字符串 / 数组 / 逗号串）或来源映射 {source: CONSTANT, value}：等于旧编码就替换，返回替换次数。
     * 来源映射的来源不是 CONSTANT（路径、字段、当前元素、前置函数输出、集合谓词）时不动。
     */
    private static int replaceLiteral(ObjectNode holder, String key, String from, String to) {
        JsonNode value = holder.get(key);
        if (value == null || value.isNull()) return 0;
        if (value.isObject()) {
            String source = value.path("source").asText("");
            return source.isEmpty() || "CONSTANT".equals(source) ? replaceLiteral((ObjectNode) value, "value", from, to) : 0;
        }
        JsonNode replaced = replaceTexts(value, from, to);
        if (replaced == null) return 0;
        holder.set(key, replaced);
        return 1;
    }

    /** 字符串（整体相等，或逗号串里的一项相等）和字符串数组里的替换；没有命中返回 null。 */
    private static JsonNode replaceTexts(JsonNode value, String from, String to) {
        if (value.isTextual()) {
            String text = value.asText();
            if (text.equals(from)) return TextNode.valueOf(to);
            if (!text.contains(from) || !text.contains(",")) return null;
            String[] parts = text.split(",", -1);
            boolean hit = false;
            for (int i = 0; i < parts.length; i++) {
                if (parts[i].trim().equals(from)) {
                    parts[i] = to;
                    hit = true;
                }
            }
            return hit ? TextNode.valueOf(String.join(",", parts)) : null;
        }
        if (value.isArray()) {
            ArrayNode copy = ((ArrayNode) value).deepCopy();
            boolean hit = false;
            for (int i = 0; i < copy.size(); i++) {
                JsonNode item = copy.get(i);
                if (item.isTextual() && item.asText().equals(from)) {
                    copy.set(i, TextNode.valueOf(to));
                    hit = true;
                }
            }
            return hit ? copy : null;
        }
        return null;
    }

    /**
     * 名称里的编码按整词替换（前后不能是字母、数字、下划线、短横线）：「PROV-T1 偏好」→「PROV-NEW 偏好」；
     * 「PROV-T10 偏好」「xPROV-T1」这类不是整词的不动。
     */
    private static int replaceName(ObjectNode holder, String key, String from, String to) {
        String text = holder.get(key).asText();
        if (!text.contains(from)) return 0;
        Matcher matcher = Pattern.compile("(?<![A-Za-z0-9_-])" + Pattern.quote(from) + "(?![A-Za-z0-9_-])").matcher(text);
        String next = matcher.replaceAll(Matcher.quoteReplacement(to));
        if (next.equals(text)) return 0;
        holder.set(key, TextNode.valueOf(next));
        return 1;
    }
}
