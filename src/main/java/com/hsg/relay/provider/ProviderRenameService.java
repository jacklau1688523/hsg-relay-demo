package com.hsg.relay.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.c2.*;
import com.hsg.relay.domain.*;
import com.hsg.relay.nostro.*;
import com.hsg.relay.repo.*;
import com.hsg.relay.routing.*;
import com.hsg.relay.service.ScoreRuleService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.hsg.relay.routing.RoutingConfig.*;

/**
 * 合作方改编码的级联：把所有按编码引用这家合作方的数据改成新编码。合作方行自身的主键换新和 RENAME 审计在
 * {@link ProviderManagementService#update} 里，按「新编码行落库 → {@link #moveRows} → 删旧编码行 → {@link #rewriteDocuments}」的顺序调用这里。
 * <p>同步范围：
 * <ul>
 *   <li>数据库行：能力标签、业务准入、合作方限制、MTD 记录、客户排除、个案审批，以及往来账头寸的快照、余额历史、同步日志、资金占用
 *       （同步配置的主键就是编码，按删旧建新处理）；</li>
 *   <li>路由配置文档：覆盖、余额、手续费、外汇窗口、偏好规则、履约协议里这家合作方的行，和当日 / 当月累计、C9 评分指标选择里以编码为键的项
 *       （整体版本号和 ROUTING_CONFIG 审计由 saveConfig 处理）；</li>
 *   <li>规则 JSON：评分规则（草稿和已发布版本）的适用合作方清单和条件、C6 限额规则（同上）的适用合作方和条件、C1 / C2 / C3 全局条件、
 *       准入规则附加条件、监管规则条件里的编码，口径见 {@link ProviderCodeRewriter}。草稿递增草稿版本号，已发布版本在备注里追加说明，
 *       每份被改写的规则各记一条 PROVIDER_RENAME 审计。</li>
 * </ul>
 * 不动的：审计记录（relay_rule_audit）和路由决策记录（DECISION-*）保留当时的编码；C6 迁移台账是历史；评分组名称、规则 ID 这类文字不改。
 */
@Service
public class ProviderRenameService {
    /** 审计操作码（relay_rule_audit.operation 最长 16 位）：被改写的规则配置各记一条。 */
    static final String SYNC_OPERATION = "PROVIDER_RENAME";
    private static final String SYSTEM = "system";

    /** 改编码会同步的引用条数：确认框按它逐项列出，改完记进 RENAME_SYNC 审计。 */
    public record Synced(long capabilities, long appetites, long restrictions, long usages, long clientExclusions, long caseApprovals,
                         long snapshots, long snapshotHistory, long syncLogs, long reservations, long syncConfig,
                         long reaches, long balances, long fees, long fxWindows, long preferences, long agreements, long usageCounters,
                         long scoreRules, long c6Rules, long conditions) {
        public static final Synced NONE = new Synced(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        /** 两段同步结果相加（先迁数据库行、再改配置文档，各返回一段）。 */
        public Synced plus(Synced o) {
            return new Synced(capabilities + o.capabilities, appetites + o.appetites, restrictions + o.restrictions, usages + o.usages,
                    clientExclusions + o.clientExclusions, caseApprovals + o.caseApprovals, snapshots + o.snapshots, snapshotHistory + o.snapshotHistory,
                    syncLogs + o.syncLogs, reservations + o.reservations, syncConfig + o.syncConfig, reaches + o.reaches, balances + o.balances,
                    fees + o.fees, fxWindows + o.fxWindows, preferences + o.preferences, agreements + o.agreements, usageCounters + o.usageCounters,
                    scoreRules + o.scoreRules, c6Rules + o.c6Rules, conditions + o.conditions);
        }

        public long total() {
            return capabilities + appetites + restrictions + usages + clientExclusions + caseApprovals + snapshots + snapshotHistory + syncLogs
                    + reservations + syncConfig + reaches + balances + fees + fxWindows + preferences + agreements + usageCounters + scoreRules
                    + c6Rules + conditions;
        }
    }

    private final EntityManager em;
    private final ProviderRepository providers;
    private final RoutingService routing;
    private final ObjectMapper json;
    private final RuleAuditRepository audit;
    private final AppetiteRepository appetites;
    private final RegulatoryRuleRepository regulatory;
    private final ScoreRuleConfigRepository scoreConfigs;
    private final ScoreRuleVersionRepository scoreVersions;
    private final C6RuleConfigRepository c6Configs;
    private final C6RuleVersionRepository c6Versions;
    private final C1ConditionConfigRepository c1Conditions;
    private final C2ConditionConfigRepository c2Conditions;
    private final C3ConditionConfigRepository c3Conditions;
    private final NostroSyncConfigRepository syncConfigs;

    public ProviderRenameService(EntityManager em, ProviderRepository providers, RoutingService routing, ObjectMapper json, RuleAuditRepository audit,
                                 AppetiteRepository appetites, RegulatoryRuleRepository regulatory,
                                 ScoreRuleConfigRepository scoreConfigs, ScoreRuleVersionRepository scoreVersions,
                                 C6RuleConfigRepository c6Configs, C6RuleVersionRepository c6Versions,
                                 C1ConditionConfigRepository c1Conditions, C2ConditionConfigRepository c2Conditions, C3ConditionConfigRepository c3Conditions,
                                 NostroSyncConfigRepository syncConfigs) {
        this.em = em;
        this.providers = providers;
        this.routing = routing;
        this.json = json;
        this.audit = audit;
        this.appetites = appetites;
        this.regulatory = regulatory;
        this.scoreConfigs = scoreConfigs;
        this.scoreVersions = scoreVersions;
        this.c6Configs = c6Configs;
        this.c6Versions = c6Versions;
        this.c1Conditions = c1Conditions;
        this.c2Conditions = c2Conditions;
        this.c3Conditions = c3Conditions;
        this.syncConfigs = syncConfigs;
    }

    /**
     * 新编码是否可用：编码格式由表单校验负责，这里看是否已被占用、是不是保留编码；另外这家合作方的往来账同步正在执行时不能改编码
     * （同步结束时会把旧编码的配置行写回来）。
     */
    void checkTarget(String from, String to) {
        if (providers.existsById(to)) throw new IllegalArgumentException("合作方编码已存在");
        if ("TREASURY".equals(to))
            throw new IllegalArgumentException("合作方编码不能为 TREASURY：它在外汇窗口里代表司库，不属于任何一家合作方");
        syncConfigs.findById(from).filter(c -> c.leaseUntil != null && c.leaseUntil.isAfter(OffsetDateTime.now())).ifPresent(c -> {
            throw new IllegalArgumentException("该合作方的往来账同步正在执行，请稍后再修改编码");
        });
    }

    /** 预估改编码会同步哪些引用（只计数，不修改任何数据），供确认框逐项列出。 */
    @Transactional(readOnly = true)
    public Synced impact(String from, String to) {
        if (from == null || !providers.existsById(from)) throw new IllegalArgumentException("合作方不存在");
        if (to == null || !to.matches(ProviderManagementService.CODE_PATTERN))
            throw new IllegalArgumentException(ProviderManagementService.CODE_MESSAGE);
        checkTarget(from, to);
        return rows(from, null).plus(documents(from, to, false));
    }

    /** 把刚落库的新编码行的版本号设为指定值：新行是按新增插入的（版本 0），改编码后版本要接着旧编码行往下走。 */
    @Transactional
    public void stampVersion(String code, long version) {
        em.createQuery("update Provider x set x.version = :version where x.code = :code")
                .setParameter("version", version).setParameter("code", code).executeUpdate();
    }

    /** 新编码行落库之后、删旧编码行之前调用：按编码存列的子表行全部改键，返回迁移的条数。 */
    @Transactional
    public Synced moveRows(String from, String to) {
        // 锁住旧编码的往来账同步配置行直到本事务结束：之后同步任务再想拿租约（更新这一行）要等本事务提交，
        // 那时旧编码行已删除、租约拿不到，同步自行放弃，不会把旧编码的配置写回来
        em.find(NostroSyncConfig.class, from, LockModeType.PESSIMISTIC_WRITE);
        return rows(from, to);
    }

    /** 旧编码行删除之后调用（调用方须先清空持久化上下文，否则改键前读入的实体还带着旧编码）：改路由配置文档和规则 JSON，迁移往来账同步配置。 */
    @Transactional
    public Synced rewriteDocuments(String from, String to) {
        return documents(from, to, true);
    }

    private Synced rows(String from, String to) {
        // 往来账同步配置的主键就是编码，不在这里改键：见 documents / moveSyncConfig
        return new Synced(
                rows(ProviderCapability.class, from, to), rows(Appetite.class, from, to), rows(ProviderRestriction.class, from, to),
                rows(ProviderUsage.class, from, to), rows(ClientExclusion.class, from, to), rows(CaseApproval.class, from, to),
                rows(NostroSnapshot.class, from, to), rows(NostroSnapshotHistory.class, from, to), rows(NostroSyncLog.class, from, to),
                rows(NostroReservation.class, from, to), 0,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** to 为空只计数；否则把 providerCode = from 的行改成 to，返回条数。批量更新不走实体，版本号列保持不变。 */
    private long rows(Class<?> entity, String from, String to) {
        if (to == null)
            return em.createQuery("select count(x) from " + entity.getSimpleName() + " x where x.providerCode = :code", Long.class)
                    .setParameter("code", from).getSingleResult();
        return em.createQuery("update " + entity.getSimpleName() + " x set x.providerCode = :to where x.providerCode = :from")
                .setParameter("to", to).setParameter("from", from).executeUpdate();
    }

    /** 路由配置文档 + 规则 JSON + 同步配置；apply 为 false 只计数。 */
    private Synced documents(String from, String to, boolean apply) {
        var view = routing.config();
        RoutingConfig c = view.config();
        long reaches = count(c.reaches(), from, Reach::provider), balances = count(c.balances(), from, Balance::provider),
                fees = count(c.fees(), from, Fee::provider), fxWindows = count(c.fxWindows(), from, FxWindow::provider),
                preferences = count(c.preferences(), from, Preference::provider), agreements = count(c.agreements(), from, Agreement::provider);
        long counters = keys(c.todayUsd(), from) + keys(c.monthUsd(), from) + keys(c.monthCount(), from) + keys(c.c9TargetMetrics(), from);
        if (apply && reaches + balances + fees + fxWindows + preferences + agreements + counters > 0) {
            RoutingConfig moved = new RoutingConfig(c.hkdRates(),
                    rename(c.reaches(), from, to, Reach::provider, r -> new Reach(to, r.currency(), r.country(), r.region(), r.bics(), r.charges(),
                            r.zone(), r.cutoff(), r.offsetDays(), r.perPaymentUsd(), r.dailyUsd(), r.holidays(), r.enabled(), r.annualHolidays())),
                    rename(c.balances(), from, to, Balance::provider, b -> new Balance(to, b.currency(), b.balance(), b.reserved())),
                    rename(c.fees(), from, to, Fee::provider, f -> new Fee(to, f.currency(), f.charge(), f.feeCurrency(), f.fixed(), f.rate(),
                            f.minimum(), f.maximum(), f.cable(), f.intermediary())),
                    rename(c.fxWindows(), from, to, FxWindow::provider, w -> new FxWindow(to, w.debit(), w.payment(), w.days(), w.start(), w.end(),
                            w.spreadBps(), w.extraBps(), w.maxUsd())),
                    rename(c.preferences(), from, to, Preference::provider, p -> new Preference(to, p.currency(), p.country(), p.region(), p.minUsd(),
                            p.maxUsd(), p.paymentType(), p.segment(), p.points())),
                    rename(c.agreements(), from, to, Agreement::provider, a -> new Agreement(to, a.metric(), a.monthlyTarget())),
                    c.weights(), moveKey(c.todayUsd(), from, to), moveKey(c.monthUsd(), from, to), moveKey(c.monthCount(), from, to),
                    c.hongKongHolidays(), moveKey(c.c9TargetMetrics(), from, to));
            routing.saveConfig(new RoutingService.ConfigView(view.revision(), moved));
        }
        long scoreRules = 0, c6Rules = 0, conditions = 0;
        // 评分规则（C5 / C7 / C8 / C9 …）：草稿递增草稿版本号（持有旧草稿版本的页面保存会被拒绝），已发布版本在备注里留痕
        for (ScoreRuleConfig config : scoreConfigs.findAll()) {
            var r = ProviderCodeRewriter.rewrite(config.draftJson, json, from, to);
            if (r.hits() == 0) continue;
            scoreRules++;
            if (!apply) continue;
            record(ScoreRuleService.AUDIT_TYPE, config.ruleCode, config.draftJson, r.json());
            config.draftJson = r.json();
            config.draftUpdatedBy = SYSTEM;
            config.draftUpdatedAt = LocalDateTime.now();
            config.draftVersion++;
            scoreConfigs.save(config);
        }
        for (ScoreRuleVersion version : scoreVersions.findAll()) {
            var r = ProviderCodeRewriter.rewrite(version.payloadJson, json, from, to);
            if (r.hits() == 0) continue;
            scoreRules++;
            if (!apply) continue;
            record(ScoreRuleService.AUDIT_TYPE, version.ruleCode, version.payloadJson, r.json());
            version.payloadJson = r.json();
            version.note = annotate(version.note, from, to);
            scoreVersions.save(version);
        }
        // C6 限额规则：同上
        for (C6RuleConfig config : c6Configs.findAll()) {
            var r = ProviderCodeRewriter.rewrite(config.draftJson, json, from, to);
            if (r.hits() == 0) continue;
            c6Rules++;
            if (!apply) continue;
            record(C6RuleService.AUDIT_TYPE, config.ruleCode, config.draftJson, r.json());
            config.draftJson = r.json();
            config.draftUpdatedBy = SYSTEM;
            config.draftUpdatedAt = LocalDateTime.now();
            config.draftVersion++;
            c6Configs.save(config);
        }
        for (C6RuleVersion version : c6Versions.findAll()) {
            var r = ProviderCodeRewriter.rewrite(version.payloadJson, json, from, to);
            if (r.hits() == 0) continue;
            c6Rules++;
            if (!apply) continue;
            record(C6RuleService.AUDIT_TYPE, version.ruleCode, version.payloadJson, r.json());
            version.payloadJson = r.json();
            version.note = annotate(version.note, from, to);
            c6Versions.save(version);
        }
        // C1 / C2 / C3 全局条件：递增条件版本号
        for (C1ConditionConfig row : c1Conditions.findAll())
            conditions += condition(row.conditionJson, apply, next -> {
                row.conditionJson = next;
                row.versionNo++;
                c1Conditions.save(row);
            }, from, to);
        for (C2ConditionConfig row : c2Conditions.findAll())
            conditions += condition(row.conditionJson, apply, next -> {
                row.conditionJson = next;
                row.versionNo++;
                c2Conditions.save(row);
            }, from, to);
        for (C3ConditionConfig row : c3Conditions.findAll())
            conditions += condition(row.conditionJson, apply, next -> {
                row.conditionJson = next;
                row.versionNo++;
                c3Conditions.save(row);
            }, from, to);
        // 准入规则的附加条件（行本身已迁到新编码）
        for (Appetite row : appetites.findAll())
            conditions += condition(row.conditionJson, apply, next -> {
                record("APPETITE", row.id.toString(), row.conditionJson, next);
                row.conditionJson = next;
                row.versionNo++;
                appetites.save(row);
            }, from, to);
        // 监管规则的条件（已下线的触发条件一并处理）
        for (RegulatoryRule row : regulatory.findAll()) {
            String beforeCondition = row.conditionJson, beforeTrigger = row.triggerConditionJson;
            int hits = condition(beforeCondition, apply, next -> row.conditionJson = next, from, to)
                    + condition(beforeTrigger, apply, next -> row.triggerConditionJson = next, from, to);
            if (hits == 0) continue;
            conditions += hits;
            if (!apply) continue;
            record("REGULATORY", row.ruleId, conditions(beforeCondition, beforeTrigger), conditions(row.conditionJson, row.triggerConditionJson));
            row.versionNo++;
            regulatory.save(row);
        }
        // 往来账同步配置：主键就是编码，删旧建新（运行状态字段一并带过去，版本号从 0 起）
        boolean syncConfig = syncConfigs.existsById(from);
        if (apply && syncConfig) moveSyncConfig(from, to);
        return new Synced(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, syncConfig ? 1 : 0,
                reaches, balances, fees, fxWindows, preferences, agreements, counters, scoreRules, c6Rules, conditions);
    }

    /** 改写一份条件树 JSON；apply 为 true 时把结果交给 save（由调用方递增版本号并保存）。返回 1 = 有编码被替换。 */
    private int condition(String conditionJson, boolean apply, Consumer<String> save, String from, String to) {
        var r = ProviderCodeRewriter.rewrite(conditionJson, json, from, to);
        if (r.hits() == 0) return 0;
        if (apply) save.accept(r.json());
        return 1;
    }

    private void moveSyncConfig(String from, String to) {
        syncConfigs.findById(from).ifPresent(old -> {
            syncConfigs.delete(old);
            syncConfigs.flush();
            NostroSyncConfig moved = new NostroSyncConfig(to);
            moved.syncEnabled = old.syncEnabled;
            moved.syncMode = old.syncMode;
            moved.adapterCode = old.adapterCode;
            moved.syncIntervalSeconds = old.syncIntervalSeconds;
            moved.maxSnapshotAgeSeconds = old.maxSnapshotAgeSeconds;
            moved.timeoutSeconds = old.timeoutSeconds;
            moved.lastSyncAt = old.lastSyncAt;
            moved.lastSyncStatus = old.lastSyncStatus;
            moved.lastSyncError = old.lastSyncError;
            moved.lastDurationMs = old.lastDurationMs;
            moved.lastRowCount = old.lastRowCount;
            moved.leaseUntil = old.leaseUntil;
            moved.leaseOwner = old.leaseOwner;
            syncConfigs.saveAndFlush(moved);
        });
    }

    private void record(String type, String id, String before, String after) {
        audit.save(new RuleAudit(type, id, SYNC_OPERATION, SYSTEM, before, after));
    }

    /** 监管规则审计用的快照：两棵条件树原文。 */
    private String conditions(String conditionJson, String triggerConditionJson) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("conditionJson", conditionJson);
        out.put("triggerConditionJson", triggerConditionJson);
        return encode(out);
    }

    /** 已发布版本的备注追加说明：版本内容被系统改过，页面的版本历史里能看到。 */
    private static String annotate(String note, String from, String to) {
        String text = "系统同步：合作方编码 " + from + " → " + to;
        String next = note == null || note.isBlank() ? text : note + "；" + text;
        return next.length() <= 500 ? next : next.substring(next.length() - 500);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("审计序列化失败", e);
        }
    }

    private static <T> long count(List<T> rows, String code, Function<T, String> provider) {
        return rows == null ? 0 : rows.stream().filter(r -> code.equals(provider.apply(r))).count();
    }

    private static <T> List<T> rename(List<T> rows, String from, String to, Function<T, String> provider, Function<T, T> renamed) {
        return rows.stream().map(r -> from.equals(provider.apply(r)) ? renamed.apply(r) : r).toList();
    }

    private static <V> long keys(Map<String, V> rows, String code) {
        return rows != null && rows.containsKey(code) ? 1 : 0;
    }

    /** 以编码为键的映射：旧编码的键换成新编码，值和顺序不变。 */
    private static <V> Map<String, V> moveKey(Map<String, V> rows, String from, String to) {
        if (rows == null || !rows.containsKey(from)) return rows;
        Map<String, V> out = new LinkedHashMap<>();
        rows.forEach((key, value) -> out.put(from.equals(key) ? to : key, value));
        return out;
    }
}
