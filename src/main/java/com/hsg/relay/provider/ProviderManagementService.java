package com.hsg.relay.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsg.relay.domain.*;
import com.hsg.relay.repo.*;
import com.hsg.relay.routing.*;
import com.hsg.relay.c2.*;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.function.Function;

import static com.hsg.relay.routing.RoutingConfig.*;

@Service
public class ProviderManagementService {
    private final ProviderRepository providers;
    private final AppetiteRepository appetites;
    private final RoutingService routing;
    private final C2Service c2;
    private final RuleAuditRepository audit;
    private final ObjectMapper json;
    private final ProviderRestrictionRepository restrictions;
    private final ProviderCapabilityRepository capabilities;
    private final ProviderUsageRepository usages;
    private final EntityManager em;
    private final ProviderRenameService renamer;
    private static final ZoneId HK = ZoneId.of("Asia/Hong_Kong");
    private static final Set<String> TYPES = Set.of("TIER1_BANK", "OTHER_BANK", "HEAD_OFFICE", "FINTECH", "NETWORK");
    private static final Set<String> CHANNELS = Set.of("SWIFT", "API", "FILE", "MANUAL", "BOOK");
    // 合作方编码：1–16 位大写字母、数字、下划线或短横线。新增和改编码同一口径；编辑页输入框的 maxlength / pattern 与此一致
    static final String CODE_PATTERN = "[A-Z0-9_-]{1,16}";
    static final String CODE_MESSAGE = "合作方编码须为1–16位大写字母、数字、下划线或短横线";

    public ProviderManagementService(ProviderRepository p, AppetiteRepository a, RoutingService r, C2Service c, RuleAuditRepository au, ObjectMapper j,
                                     ProviderRestrictionRepository rs, ProviderCapabilityRepository cp, ProviderUsageRepository u,
                                     EntityManager em, ProviderRenameService renamer) {
        providers = p;
        appetites = a;
        routing = r;
        c2 = c;
        audit = au;
        json = j;
        restrictions = rs;
        capabilities = cp;
        usages = u;
        this.em = em;
        this.renamer = renamer;
    }

    public record Check(String key, String label, boolean passed, String detail) {
    }

    public record View(Provider provider, List<String> capabilityTags, List<Check> checks, boolean ready,
                       String reviewStatus) {
    }

    public record Input(String code, String name, String providerType, String status, String channel,
                        Boolean fundingCheckEnabled,
                        Integer priority, String bic, String nostroAccount, String glCode, String relationshipOwner,
                        LocalDate appetiteReviewDate,
                        List<String> capabilityTags, Long version) {
    }

    public record Related(List<RoutingConfig.Reach> reaches, List<RoutingConfig.Fee> fees, List<Appetite> appetites,
                          List<ProviderRestriction> restrictions, List<RoutingConfig.FxWindow> fxWindows) {
    }

    // 删除合作方时一并移除的各行数量：能力标签、准入、合作方限制、MTD 记录，以及路由配置里的六类行
    public record Impact(long capabilities, long appetites, long restrictions, long usages, long reaches, long balances,
                         long fees, long fxWindows, long preferences, long agreements) {
    }

    // 删除审计的快照：合作方（含能力标签）加上随它删除的数据库行；路由配置的增删由配置文档自己的审计记录
    private record Snapshot(View provider, List<Appetite> appetites, List<ProviderRestriction> restrictions,
                            List<ProviderUsage> usages) {
    }

    private Provider find(String code) {
        return providers.findById(code).orElseThrow(() -> new IllegalArgumentException("合作方不存在"));
    }

    // 上线准备检查，同时是保存为 LIVE 的前置条件（见 save）：覆盖、手续费、余额行取自路由配置，准入行取自准入表，往来账号 / BIC 取自合作方本身
    private List<Check> checks(Provider p) {
        var cfg = routing.config().config();
        LocalDateTime now = LocalDateTime.now(HK);
        // 头寸资金：C4 按「往来账余额与占用」里的余额行取这个合作方的头寸（没有余额行按 0 计）；资金校验开关关闭的合作方 C4 直接跳过，不要求余额行
        boolean funded = !p.fundingCheckEnabled || cfg.balances().stream().anyMatch(b -> b.provider().equals(p.code));
        return List.of(
                new Check("reach", "业务覆盖", cfg.reaches().stream().anyMatch(r -> r.provider().equals(p.code) && r.active()), "至少一条启用覆盖行"),
                new Check("fee", "手续费", cfg.fees().stream().anyMatch(f -> f.provider().equals(p.code)), "至少一条手续费配置"),
                new Check("appetite", "业务准入", appetites.findAll().stream().anyMatch(a -> a.providerCode.equals(p.code) && a.enabled && a.effectiveFrom != null && !now.isBefore(a.effectiveFrom) && (a.effectiveTo == null || now.isBefore(a.effectiveTo))), "至少一条当前生效的准入行"),
                new Check("funding", "头寸资金", funded, "资金校验开启时至少一条往来账余额行"),
                new Check("nostro", "nostro 账号", !blank(p.nostroAccount), "状态为 LIVE 时必填"),
                new Check("bic", "SWIFT BIC", !"SWIFT".equals(p.channel) || validBic(p.bic), "SWIFT 通道需8或11位 BIC"));
    }

    public List<View> list() {
        return providers.findAll().stream().sorted(Comparator.comparing(p -> p.code)).map(this::view).toList();
    }

    public View get(String code) {
        return view(find(code));
    }

    private View view(Provider p) {
        var checks = checks(p);
        LocalDate today = LocalDate.now(HK);
        String review = p.appetiteReviewDate == null ? "NOT_SET" : p.appetiteReviewDate.isBefore(today) ? "OVERDUE" : !p.appetiteReviewDate.isAfter(today.plusDays(30)) ? "DUE_SOON" : "CURRENT";
        return new View(p, c2.providerCapabilities(p.code), checks, checks.stream().allMatch(Check::passed), review);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("审计序列化失败", e);
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static boolean validBic(String s) {
        return s != null && s.matches("[A-Z]{6}[A-Z0-9]{2}([A-Z0-9]{3})?");
    }

    private static String optional(String s, int length, String label) {
        if (blank(s)) return null;
        String v = s.trim();
        if (v.length() > length) throw new IllegalArgumentException(label + "超出长度限制");
        return v;
    }

    @Transactional
    public View create(Input in) {
        if (in == null || blank(in.code())) throw new IllegalArgumentException("合作方编码必填");
        if (providers.existsById(in.code())) throw new IllegalArgumentException("合作方编码已存在");
        return save(null, in);
    }

    /**
     * 修改合作方。表单里的编码与库里不同即为改编码：同一个事务里把引用这家合作方的配置全部改成新编码
     * （范围见 {@link ProviderRenameService}），再落新编码行；任何一步失败整体回滚，旧编码和它的配置保持原状。
     */
    @Transactional
    public View update(String code, Input in) {
        Provider p = find(code);
        if (in == null) throw new IllegalArgumentException("合作方信息必填");
        if (in.version() == null || in.version() != p.version)
            throw new IllegalArgumentException("合作方版本已变化，请刷新后重试");
        return save(p, in);
    }

    /** 新增、修改、改编码共用的表单校验；通过之前不写任何数据。 */
    private void validate(Input in) {
        if (in == null || in.code() == null || !in.code().matches(CODE_PATTERN))
            throw new IllegalArgumentException(CODE_MESSAGE);
        if (blank(in.name()) || in.name().trim().length() > 80)
            throw new IllegalArgumentException("合作方名称必填，最长80字符");
        if (in.providerType() == null || !TYPES.contains(in.providerType()))
            throw new IllegalArgumentException("合作方类型无效");
        if (in.status() == null || !Set.of("LIVE", "NOT_LIVE").contains(in.status()))
            throw new IllegalArgumentException("合作方状态无效");
        if (in.channel() == null || !CHANNELS.contains(in.channel()))
            throw new IllegalArgumentException("报文通道无效");
        if (in.priority() == null || in.priority() < 1 || in.priority() > 99)
            throw new IllegalArgumentException("优先级必须为1–99");
        if (in.fundingCheckEnabled() == null) throw new IllegalArgumentException("资金校验开关必填");
        String bic = optional(in.bic(), 11, "BIC");
        if ((!blank(bic) && !validBic(bic)) || ("SWIFT".equals(in.channel()) && !validBic(bic)))
            throw new IllegalArgumentException("SWIFT 通道 BIC 必填，BIC 格式应为8或11位");
        if (in.capabilityTags() == null || in.capabilityTags().size() > 20 || new HashSet<>(in.capabilityTags()).size() != in.capabilityTags().size() || in.capabilityTags().stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("能力标签列表必填，不可重复，最多20项");
        Set<String> known = new HashSet<>(c2.capabilityTags().stream().map(t -> t.tagCode).toList());
        if (!known.containsAll(in.capabilityTags())) throw new IllegalArgumentException("能力标签无效");
    }

    // 把表单值写到合作方实体上：新增时是新实体，改编码时也是新实体（编码是主键，改编码 = 以新编码重建这一行）
    private void apply(Provider p, Input in) {
        p.name = in.name().trim();
        p.providerType = in.providerType();
        p.status = in.status();
        p.channel = in.channel();
        p.fundingCheckEnabled = in.fundingCheckEnabled();
        p.priority = in.priority();
        p.bic = optional(in.bic(), 11, "BIC");
        p.nostroAccount = optional(in.nostroAccount(), 64, "往来账号");
        // 总账编码已从编辑页去掉，不再参与上线检查，也不再由表单覆盖（库里已有的值原样保留）
        p.relationshipOwner = optional(in.relationshipOwner(), 64, "业务人员名称");
        p.appetiteReviewDate = in.appetiteReviewDate();
    }

    /** 预估改编码会同步哪些引用（只计数，不改数据），供编辑页的确认框逐项列出。 */
    public ProviderRenameService.Synced renameImpact(String code, String to) {
        return renamer.impact(code, to);
    }

    /**
     * 新增（previous 为空）、修改、改编码。改编码时按「新编码行落库 → 子表行改键 → 删旧编码行 → 改配置文档和规则」处理，
     * 引用迁移见 {@link ProviderRenameService}。
     */
    private View save(Provider previous, Input in) {
        validate(in);
        boolean renaming = previous != null && !previous.code.equals(in.code());
        if (renaming) renamer.checkTarget(previous.code, in.code());
        // 审计的变更前须在迁移引用之前取：视图里的覆盖 / 余额 / 手续费 / 准入 / 能力标签都按编码读取
        String before = previous == null ? null : encode(view(previous));
        Provider p = previous == null || renaming
                ? new Provider(in.code(), in.name().trim(), in.providerType(), in.channel(), in.fundingCheckEnabled()) : previous;
        // 总账编码已不由表单维护：新编码行沿用旧编码行上的值（其余字段都由 apply 按表单重新赋值）
        if (renaming) p.glCode = previous.glCode;
        apply(p, in);
        ProviderRenameService.Synced moved = ProviderRenameService.Synced.NONE, rewritten = ProviderRenameService.Synced.NONE;
        if (renaming) {
            // 顺序不能变：MySQL 下能力标签 / 准入 / 限制对合作方表有外键，必须先有新编码行才能把子表行改键，改完才能删旧编码行
            providers.saveAndFlush(p);
            // 新编码行是按新增插入的（版本 0）：版本号接着旧编码行走，改一次编码算一次保存
            renamer.stampVersion(p.code, previous.version + 1);
            moved = renamer.moveRows(previous.code, p.code);
            providers.delete(previous);
            providers.flush();
            // 改键之前读进持久化上下文的子表实体（能力标签等）还带着旧编码：清空，之后一律按新编码从库里重读
            em.clear();
            p = find(p.code);
            rewritten = renamer.rewriteDocuments(previous.code, p.code);
        }
        if ("LIVE".equals(p.status)) {
            List<String> missing = checks(p).stream().filter(x -> !x.passed()).map(Check::label).toList();
            if (!missing.isEmpty()) throw new IllegalArgumentException("上线条件未齐备：" + String.join("、", missing));
        }
        providers.saveAndFlush(p);
        List<String> current = c2.providerCapabilities(p.code);
        if (!new HashSet<>(current).equals(new HashSet<>(in.capabilityTags())))
            c2.setProviderCapabilities(p.code, new C2Service.CapabilitiesInput(in.capabilityTags()));
        View after = view(p);
        // 改编码记 RENAME（变更前是旧编码的视图）；审计和决策历史保留当时的编码，不随改编码改写
        audit.save(new RuleAudit("PROVIDER", p.code, renaming ? "RENAME" : previous == null ? "CREATE" : "UPDATE", "demo.operator", before, encode(after)));
        // 改编码同步了哪些引用（按类别的条数）：RENAME_SYNC 由系统记录，改了什么、改了多少在这里查
        if (renaming) audit.save(new RuleAudit("PROVIDER", p.code, "RENAME_SYNC", "system", null,
                encode(Map.of("from", previous.code, "to", p.code, "synced", moved.plus(rewritten)))));
        return after;
    }

    public Impact impact(String code) {
        find(code);
        var c = routing.config().config();
        var rest = without(c, code);
        return new Impact(capabilities.findByProviderCode(code).size(), appetites.findByProviderCode(code).size(),
                restrictions.findByProviderCode(code).size(), usages.findByProviderCode(code).size(),
                c.reaches().size() - rest.reaches().size(), c.balances().size() - rest.balances().size(),
                c.fees().size() - rest.fees().size(), c.fxWindows().size() - rest.fxWindows().size(),
                c.preferences().size() - rest.preferences().size(), c.agreements().size() - rest.agreements().size());
    }

    // 删除合作方及其自有配置。客户排除与个案审批是客户侧记录，保留不动：它们只在对应合作方参与路由时才会被读取。
    @Transactional
    public void delete(String code, Long version) {
        Provider p = find(code);
        if (version == null || version != p.version)
            throw new IllegalArgumentException("合作方版本已变化，请刷新后重试");
        // 快照须在删除前取：view() 会读取能力标签
        Snapshot snapshot = new Snapshot(view(p), appetites.findByProviderCode(code), restrictions.findByProviderCode(code), usages.findByProviderCode(code));
        var cfg = routing.config();
        RoutingConfig rest = without(cfg.config(), code);
        // 路由配置文档带整体版本号：交给 saveConfig 校验剩余配置、递增版本并记 ROUTING_CONFIG 审计
        if (!rest.equals(cfg.config())) routing.saveConfig(new RoutingService.ConfigView(cfg.revision(), rest));
        // 先删子表并立即生效：MySQL 下它们对合作方表有外键
        appetites.deleteAll(snapshot.appetites());
        appetites.flush();
        restrictions.deleteAll(snapshot.restrictions());
        restrictions.flush();
        capabilities.deleteAll(capabilities.findByProviderCode(code));
        capabilities.flush();
        usages.deleteAll(snapshot.usages());
        usages.flush();
        providers.delete(p);
        providers.flush();
        audit.save(new RuleAudit("PROVIDER", code, "DELETE", "demo.operator", encode(snapshot), null));
    }

    // 路由配置里去掉某合作方的全部引用：覆盖、余额、手续费、外汇窗口、偏好规则、履约协议中的行，以及当日 / 当月累计的键
    private static RoutingConfig without(RoutingConfig c, String code) {
        return new RoutingConfig(c.hkdRates(), others(c.reaches(), code, Reach::provider), others(c.balances(), code, Balance::provider),
                others(c.fees(), code, Fee::provider), others(c.fxWindows(), code, FxWindow::provider), others(c.preferences(), code, Preference::provider),
                others(c.agreements(), code, Agreement::provider), c.weights(), withoutKey(c.todayUsd(), code), withoutKey(c.monthUsd(), code),
                withoutKey(c.monthCount(), code), c.hongKongHolidays(),
                withoutKey(c.c9TargetMetrics(), code));
    }

    private static <T> List<T> others(List<T> rows, String code, Function<T, String> provider) {
        return rows.stream().filter(r -> !code.equals(provider.apply(r))).toList();
    }

    private static <V> Map<String, V> withoutKey(Map<String, V> rows, String code) {
        if (!rows.containsKey(code)) return rows;
        Map<String, V> rest = new LinkedHashMap<>(rows);
        rest.remove(code);
        return rest;
    }

    public Related related(String code) {
        find(code);
        var cfg = routing.config().config();
        return new Related(cfg.reaches().stream().filter(r -> r.provider().equals(code)).toList(), cfg.fees().stream().filter(f -> f.provider().equals(code)).toList(), appetites.findAll().stream().filter(a -> a.providerCode.equals(code)).toList(), c2.restrictions().stream().filter(r -> r.providerCode.equals(code)).toList(), cfg.fxWindows().stream().filter(w -> w.provider().equals(code) || w.provider().equals("TREASURY")).toList());
    }

    private static final Set<String> HISTORY_TYPES = Set.of("PROVIDER", "PROVIDER_CAPABILITY");

    /**
     * 合作方的变更历史（基础信息、能力标签），时间倒序，最多 100 条。改过编码的沿着改编码链往前接：每次改编码记在新编码名下
     * （RENAME，变更前是旧编码的视图），旧编码名下的记录原样保留，所以从当前编码能看到这家合作方从建立起的全部历史。
     */
    public List<RuleAudit> history(String code) {
        find(code);
        List<RuleAudit> all = audit.findAll(), out = new ArrayList<>();
        String current = code;
        long until = Long.MAX_VALUE;
        while (current != null) {
            String eraCode = current;
            long eraEnd = until;
            List<RuleAudit> era = all.stream()
                    .filter(a -> eraCode.equals(a.objectId) && HISTORY_TYPES.contains(a.objectType) && a.id < eraEnd).toList();
            // 进入这个编码的那次改编码：它之前（id 更小）的同名记录属于更早一家已经删除的合作方，不算进来
            RuleAudit renamedIn = era.stream().filter(a -> "PROVIDER".equals(a.objectType) && "RENAME".equals(a.operation))
                    .max(Comparator.comparing(a -> a.id)).orElse(null);
            long floor = renamedIn == null ? 0 : renamedIn.id;
            era.stream().filter(a -> a.id >= floor).forEach(out::add);
            if (renamedIn == null) break;
            until = renamedIn.id;
            current = renamedFrom(renamedIn.beforeJson);
        }
        return out.stream().sorted(Comparator.comparing((RuleAudit a) -> a.id).reversed()).limit(100).toList();
    }

    /** RENAME 审计的变更前视图里的合作方编码（改编码之前的编码）；读不出来时返回 null，历史到此为止。 */
    private String renamedFrom(String beforeJson) {
        try {
            JsonNode previous = json.readTree(beforeJson).path("provider").path("code");
            return previous.isTextual() ? previous.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
