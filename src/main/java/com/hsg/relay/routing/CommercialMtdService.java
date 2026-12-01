package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.math.MathContext;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

/**
 * 商业协议履约的共享交易统计服务：按「合作方 + 月份（香港时间）」统计月累计（MTD）金额 USD 与交易笔数。
 * <p>与 C1 的 MTD（{@code ProviderUsage}，按「合作方 + 流转类别 + 月份」、只有金额）口径不同：C9 的履约进度以合作方为单位，
 * 不区分流转类别，笔数必须来自真实计数，所以这里从路由决策台账重新汇总，而不是借用 C1 的某一个流转类别累计。
 * <p>统计口径（全部显式，写进 {@link Stats} 的 ruleText 供页面展示）：
 * <ul>
 *   <li>数据来源：路由决策记录 {@code DECISION-*}（每次模拟 / 路由都落一条，含请求与结果）。台账是完整的：某合作方当月没有记录就是真实的 0；</li>
 *   <li>计入的交易状态：决策结果为 ROUTE（已选定该合作方）；REFER（没有路由出去）不计入任何合作方；</li>
 *   <li>去重 / 冲正：同一 paymentId 只算一笔，以决策时间最晚的一次已路由决策为准——同一笔付款先路由到 A、之后改判到 B，
 *       视为对 A 的冲正（A 不再计入，B 计入）。没有 paymentId 的决策各算一笔；</li>
 *   <li>决策时间：请求里的 at；at 为空时用台账记录的 decisionTime（服务端实际使用的香港时间）。两者都没有的旧记录无法归月，
 *       不计入并在来源说明里注明条数；</li>
 *   <li>月份：决策时间（香港时间）所在月；</li>
 *   <li>统计截止时间：决策时间 ≤ 本次 C9 的决策时间（回放历史决策时不会把之后的交易算进来）；</li>
 *   <li>金额：决策结果里的美元等价金额 amountUsd（BigDecimal）；旧记录没有该字段时按配置汇率折算。</li>
 * </ul>
 * 台账读取或解析失败时抛异常，不能把读取失败当成 0。
 */
@Service
public class CommercialMtdService {
    public static final ZoneId HKT = ZoneId.of("Asia/Hong_Kong");
    static final String DECISION_PREFIX = "DECISION-";
    public static final String RULE_TEXT = "来源：路由决策台账（DECISION-*）；计入状态：ROUTE；去重：同一 paymentId 以最晚一次决策为准（改判即冲正）；"
            + "决策时间：请求 at，为空时取台账记录的实际决策时间（旧记录两者皆无则不计入并注明）；月份：决策时间（香港时间）所在月；截止：决策时间 ≤ 本次决策时间；笔数为决策笔数，不由金额推导";

    /** 一个合作方一个月的统计结果。 */
    public record Stats(String providerCode, String monthKey, long transactionCount, BigDecimal amountUsd,
                        ZonedDateTime cutoff, String source, String ruleText) {
    }

    /**
     * 一次决策的台账快照：读取一次决策记录，之后各合作方都从同一份快照取数，保证同一笔决策内的时间点一致。
     * 只在本次决策内有效，不跨请求缓存。
     */
    public static final class Snapshot {
        private final Map<String, Map<String, List<Entry>>> byProvider;   // provider → month → entries
        private final ZonedDateTime loadedAt;
        private final int decisions, routed, deduped, undated;
        // 每个交易（paymentId）最晚一次决策是否仍为 ROUTE：之后被改判为 REFER / 失败的交易不再占用当日额度（视为释放）
        private final Map<String, ZonedDateTime> latestRoutedAt;

        private Snapshot(Map<String, Map<String, List<Entry>>> byProvider, ZonedDateTime loadedAt, int decisions, int routed, int deduped, int undated,
                         Map<String, ZonedDateTime> latestRoutedAt) {
            this.byProvider = byProvider;
            this.loadedAt = loadedAt;
            this.decisions = decisions;
            this.routed = routed;
            this.deduped = deduped;
            this.undated = undated;
            this.latestRoutedAt = latestRoutedAt;
        }

        /** 一个合作方一个香港业务日的累计。 */
        public record DailyUsage(String providerCode, LocalDate businessDate, BigDecimal todayUsedUsd, long transactionCount,
                                 ZonedDateTime cutoff, String source) {
        }

        /**
         * C6 当日累计（USD 等价）：合作方 + 香港业务日；只计决策时间 ≤ decisionTime 的 ROUTE 决策；同一 paymentId 只算一笔
         * （最晚一次决策不是 ROUTE 的不计入）；excludePaymentId 是正在评估的这笔交易（重算路由时本笔自身不计入累计，否则预计累计会重复加一次）。
         * 不含本笔自身；读取失败在 snapshot() 阶段已抛异常，这里没有记录就是真实的 0。
         */
        public DailyUsage dayToDate(String providerCode, LocalDate businessDate, ZonedDateTime decisionTime, String excludePaymentId) {
            if (decisionTime == null) throw new IllegalArgumentException("决策时间必填");
            LocalDate date = businessDate == null ? decisionTime.withZoneSameInstant(HKT).toLocalDate() : businessDate;
            Map<String, List<Entry>> months = byProvider.get(providerCode);
            long count = 0;
            BigDecimal amount = BigDecimal.ZERO;
            if (months != null) {
                for (Entry e : months.getOrDefault(String.format("%04d-%02d", date.getYear(), date.getMonthValue()), List.of())) {
                    if (!e.at().withZoneSameInstant(HKT).toLocalDate().equals(date)) continue;
                    if (e.at().isAfter(decisionTime)) continue;
                    if (excludePaymentId != null && !excludePaymentId.isBlank() && excludePaymentId.equals(e.key())) continue;
                    ZonedDateTime routedAt = latestRoutedAt.get(e.key());
                    if (routedAt == null || routedAt.isBefore(e.at())) continue;   // 最晚一次决策已不是 ROUTE：额度已释放
                    count++;
                    amount = amount.add(e.amountUsd());
                }
            }
            String source = "路由决策台账（" + date + "，" + count + " 笔，截止 " + decisionTime.withZoneSameInstant(HKT).toLocalDateTime() + " HKT）" + sourceNote();
            return new DailyUsage(providerCode, date, amount, count, decisionTime, source);
        }

        /** 无法归月的旧记录条数（未计入统计，在来源说明里明示，不静默丢弃）。 */
        public int undated() {
            return undated;
        }

        public String sourceNote() {
            return undated == 0 ? "" : "；另有 " + undated + " 条旧决策记录没有决策时间，无法归月，未计入";
        }

        /** 合作方在某月的月累计（截止到 decisionTime）。 */
        public Stats monthToDate(String providerCode, String monthKey, ZonedDateTime decisionTime) {
            Map<String, List<Entry>> months = byProvider.get(providerCode);
            long count = 0;
            BigDecimal amount = BigDecimal.ZERO;
            if (months != null) {
                for (Entry e : months.getOrDefault(monthKey, List.of())) {
                    if (e.at().isAfter(decisionTime)) continue;
                    count++;
                    amount = amount.add(e.amountUsd());
                }
            }
            return count == 0
                    ? new Stats(providerCode, monthKey, 0L, BigDecimal.ZERO, decisionTime, "路由决策台账（当月无记录，真实为 0）" + sourceNote(), RULE_TEXT)
                    : new Stats(providerCode, monthKey, count, amount, decisionTime, "路由决策台账（" + count + " 笔）" + sourceNote(), RULE_TEXT);
        }

        /** 快照覆盖的合作方与月份（测试与页面展示用）。 */
        public Map<String, Map<String, Long>> counts() {
            Map<String, Map<String, Long>> out = new TreeMap<>();
            byProvider.forEach((p, m) -> m.forEach((k, v) -> out.computeIfAbsent(p, x -> new TreeMap<>()).put(k, (long) v.size())));
            return out;
        }

        public ZonedDateTime loadedAt() {
            return loadedAt;
        }

        public int decisions() {
            return decisions;
        }

        public int routed() {
            return routed;
        }

        public int deduped() {
            return deduped;
        }
    }

    private record Entry(String key, ZonedDateTime at, BigDecimal amountUsd, String provider) {
    }

    private final RoutingDocumentRepository docs;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    // 延迟取 RoutingService（折算旧记录用）：RoutingService 也依赖本服务，构造时直接注入会成环
    private final org.springframework.beans.factory.ObjectProvider<RoutingService> routing;

    public CommercialMtdService(RoutingDocumentRepository docs, com.fasterxml.jackson.databind.ObjectMapper json, org.springframework.beans.factory.ObjectProvider<RoutingService> routing) {
        this.docs = docs;
        this.json = json;
        this.routing = routing;
    }

    /** 读取决策台账，生成本次决策的统计快照。 */
    public Snapshot snapshot(ZonedDateTime decisionTime) {
        if (decisionTime == null) throw new IllegalArgumentException("决策时间必填");
        List<RoutingDocument> all;
        try {
            all = docs.findByIdStartingWith(DECISION_PREFIX);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("MTD 读取失败：路由决策台账不可用（" + ex.getMessage() + "）", ex);
        }
        // 去重：同一 key（paymentId，缺失时用决策号）只保留决策时间最晚的一条
        Map<String, Entry> latest = new HashMap<>();
        Map<String, ZonedDateTime> latestOutcome = new HashMap<>();
        Map<String, JsonNode> requests = new HashMap<>();
        int routed = 0, nonRouted = 0, undated = 0;
        for (RoutingDocument d : all) {
            JsonNode root;
            try {
                root = json.readTree(d.payload);
            } catch (Exception ex) {
                throw new IllegalStateException("MTD 读取失败：决策记录 " + d.id + " 无法解析（" + ex.getMessage() + "）", ex);
            }
            if (root == null || !root.isObject())
                throw new IllegalStateException("MTD 读取失败：决策记录 " + d.id + " 内容为空");
            JsonNode request = root.path("request"), response = root.path("response");
            if (response.isMissingNode() || !response.isObject())
                throw new IllegalStateException("MTD 读取失败：决策记录 " + d.id + " 缺少决策结果");
            String decisionId = response.path("decisionId").asText(d.id.substring(DECISION_PREFIX.length()));
            boolean routedDecision = "ROUTE".equals(response.path("result").asText());
            String paymentId = request.path("paymentId").asText("");
            String key = paymentId.isBlank() ? "DECISION:" + decisionId : paymentId;
            if (!routedDecision) {
                nonRouted++;
                // 非 ROUTE 的决策也记录时间：同一笔交易之后被改判为 REFER / 失败时，之前的路由不再计入当日额度
                String outcomeText = request.path("at").asText(null);
                if (outcomeText == null || outcomeText.isBlank()) outcomeText = root.path("decisionTime").asText(null);
                if (outcomeText != null && !outcomeText.isBlank())
                    latestOutcome.merge(key, decisionTime(outcomeText, decisionId), (a, b) -> a.isAfter(b) ? a : b);
                continue;
            }
            // 决策时间：优先请求里的 at（可能为空），其次台账记录的 decisionTime（服务端实际使用的时间）
            String text = request.path("at").asText(null);
            if (text == null || text.isBlank()) text = root.path("decisionTime").asText(null);
            if (text == null || text.isBlank()) { undated++; continue; }   // 旧记录：未给 at 也没记录实际决策时间，无法归月
            ZonedDateTime at = decisionTime(text, decisionId);
            String provider = response.path("route").path("providerCode").asText(null);
            if (provider == null || provider.isBlank())
                throw new IllegalStateException("MTD 读取失败：决策记录 " + decisionId + " 结果为 ROUTE 但没有选定合作方");
            routed++;
            requests.put(key, request);
            Entry entry = new Entry(key, at, amountUsd(response), provider);
            Entry previous = latest.get(key);
            if (previous != null && previous.at().isAfter(at)) continue;
            latest.put(key, entry);
        }
        Map<String, Map<String, List<Entry>>> byProvider = new TreeMap<>();
        int deduped = 0;
        for (Entry e : latest.values()) {
            // 旧记录没有美元等价金额时按请求金额与配置汇率折算
            BigDecimal amount = e.amountUsd() != null ? e.amountUsd() : convert(requests.get(e.key()));
            byProvider.computeIfAbsent(e.provider(), x -> new TreeMap<>())
                    .computeIfAbsent(monthKey(e.at()), x -> new ArrayList<>()).add(new Entry(e.key(), e.at(), amount, e.provider()));
        }
        // 只保留「最晚一次决策仍是 ROUTE」的交易；不删除快照里的其它条目，由 dayToDate 按 latestRoutedAt 判断（monthToDate 口径不变）
        Map<String, ZonedDateTime> latestRouted = new HashMap<>();
        for (Entry e : latest.values())
            if (!latestOutcome.containsKey(e.key()) || latestOutcome.get(e.key()).isBefore(e.at())) latestRouted.put(e.key(), e.at());
        return new Snapshot(snapshotView(byProvider), decisionTime, all.size(), routed, all.size() - latest.size() - nonRouted, undated, latestRouted);
    }

    /** 只读视图：内层清单复制为不可变。 */
    private static Map<String, Map<String, List<Entry>>> snapshotView(Map<String, Map<String, List<Entry>>> byProvider) {
        Map<String, Map<String, List<Entry>>> out = new TreeMap<>();
        byProvider.forEach((p, m) -> {
            Map<String, List<Entry>> months = new TreeMap<>();
            m.forEach((k, v) -> months.put(k, List.copyOf(v)));
            out.put(p, months);
        });
        return out;
    }

    private static ZonedDateTime decisionTime(String text, String decisionId) {
        try {
            return ZonedDateTime.parse(text).withZoneSameInstant(HKT);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("MTD 读取失败：决策记录 " + decisionId + " 的决策时间无效：" + text, ex);
        }
    }

    /** 决策结果里的美元等价金额；旧记录没有该字段时返回 null（之后按请求金额折算）。 */
    private static BigDecimal amountUsd(JsonNode response) {
        JsonNode usd = response.path("amountUsd");
        if (usd.isNumber()) return usd.decimalValue();
        return null;
    }

    /** 旧记录（没有 amountUsd）按请求金额与当前配置汇率折算美元等价金额。 */
    private BigDecimal convert(JsonNode request) {
        JsonNode amount = request.path("amount"), currency = request.path("paymentCurrency");
        if (!amount.isNumber() || currency.isMissingNode())
            throw new IllegalStateException("MTD 读取失败：决策记录缺少美元等价金额，且请求金额 / 币种不完整");
        RoutingConfig cfg = routing.getObject().config().config();
        BigDecimal rate = cfg.hkdRates().get(currency.asText()), usd = cfg.hkdRates().get("USD");
        if (rate == null || usd == null)
            throw new IllegalStateException("MTD 读取失败：缺少 " + currency.asText() + " 或 USD 的汇率配置，无法折算美元等价金额");
        return amount.decimalValue().multiply(rate, MathContext.DECIMAL128).divide(usd, MathContext.DECIMAL128);
    }

    /** 香港时间所在月，格式 YYYY-MM。 */
    public static String monthKey(ZonedDateTime time) {
        ZonedDateTime hk = time.withZoneSameInstant(HKT);
        return String.format("%04d-%02d", hk.getYear(), hk.getMonthValue());
    }
}
