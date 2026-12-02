package com.hsg.relay.c2;

import com.hsg.relay.function.BusinessFunction;
import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.RuleCollection;
import com.hsg.relay.function.field.RuleList;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 合作方限制命中检查（C2 规则 1–7 的后端实现）：每个函数对应规范里的一条限制规则，读取当前候选合作方在决策时点生效的
 * 「合作方限制」记录（合作方详情「合作方限制」页签维护，类型 + 屏蔽值），判断本笔交易的对应要素是否命中。
 * 命中返回 true（recordId 为命中的限制记录 ID），未命中返回 false。
 * <p>执行器（{@link C2Service#simulate}）不强制调用这些函数：把对应的元数据字段（BOOLEAN，启动时由
 * {@code C2RestrictionMetadataSeed} 登记，如 {@code beneficiaryCountryRestricted}）加进 C2 全局附加条件、比较 {@code = false} 才会检查。
 * 入参全部来自执行上下文（候选合作方、交易要素、决策时间），没有可绑定的参数。
 * <ul>
 *   <li>1 {@link BeneficiaryCountry}：受益行国家或受益人地址国家命中 BENEFICIARY_COUNTRY；</li>
 *   <li>2 {@link DirectorUboNationality}：客户的任一董事 / UBO 国籍命中 DIRECTOR_UBO_NATIONALITY；</li>
 *   <li>3 {@link BeneficiaryRegion}：受益人地区命中 BENEFICIARY_REGION（交易没有地区时不命中）；</li>
 *   <li>4 {@link OrderingCountry}：付款客户国家或发起方国家命中 ORDERING_COUNTRY；</li>
 *   <li>5 {@link IntermediaryCountry}：中间行国家命中 INTERMEDIARY_COUNTRY（交易没有中间行时不命中）；</li>
 *   <li>6 {@link Currency}：交易币种或扣账币种命中 CURRENCY；</li>
 *   <li>7 {@link Purpose}：交易用途代码命中 PURPOSE（没有用途时不命中）。</li>
 * </ul>
 * 取值归一化与 C2 判定一致（去首尾空白、转大写），生效判断用 {@link C2Service#active}。
 */
public final class ProviderRestrictionHitFunctions {
    private ProviderRestrictionHitFunctions() {
    }

    /** 公共部分：按候选合作方、限制类型取生效记录，再由各规则判断是否命中。 */
    public abstract static class RestrictionHit implements BusinessFunction {
        protected final ProviderRestrictionRepository restrictions;
        private final String code;
        private final String restrictionType;

        protected RestrictionHit(ProviderRestrictionRepository restrictions, String code, String restrictionType) {
            this.restrictions = restrictions;
            this.code = code;
            this.restrictionType = restrictionType;
        }

        @Override
        public String handlerCode() {
            return code;
        }

        @Override
        public String returnType() {
            return "BOOLEAN";
        }

        @Override
        public String dataSource() {
            return "PROVIDER_RESTRICTION";
        }

        @Override
        public List<Parameter> parameters() {
            return List.of();
        }

        @Override
        public Outcome execute(Map<String, Object> arguments, RuleExecutionContext context) {
            if (!"C2".equals(context.ruleCode()))
                throw new IllegalStateException("函数 " + code + " 只能用于 C2，当前规则为 " + context.ruleCode());
            String provider = text(context, "candidate.providerCode");
            if (provider.isEmpty()) throw new IllegalStateException("函数 " + code + " 需要候选合作方，当前上下文没有");
            LocalDateTime now = context.decisionTime();
            if (now == null) throw new IllegalStateException("函数 " + code + " 需要决策时间");
            List<ProviderRestriction> active = restrictions.findAll().stream()
                    .filter(r -> provider.equals(r.providerCode) && restrictionType.equals(r.restrictionType)
                            && C2Service.active(r.enabled, r.effectiveFrom, r.effectiveTo, now))
                    .toList();
            return check(active, context);
        }

        /** 各规则的判断：返回命中的限制记录，未命中返回 null。 */
        protected abstract ProviderRestriction match(List<ProviderRestriction> active, RuleExecutionContext context);

        private Outcome check(List<ProviderRestriction> active, RuleExecutionContext context) {
            ProviderRestriction hit = match(active, context);
            return hit == null ? Outcome.of(false) : new Outcome(true, String.valueOf(hit.id));
        }

        /** 依次用每个取值（已归一化，空值跳过）比对生效记录的屏蔽值，返回第一条命中的记录。 */
        protected final ProviderRestriction firstHit(List<ProviderRestriction> active, Collection<String> values) {
            for (ProviderRestriction r : active) {
                Collection<String> blocked = C2ProviderCollectionsResolver.blocked(r);
                for (String value : values)
                    if (!value.isEmpty() && blocked.contains(value)) return r;
            }
            return null;
        }

        protected final ProviderRestriction firstHit(List<ProviderRestriction> active, RuleExecutionContext context, String... paths) {
            List<String> values = new ArrayList<>();
            for (String path : paths) values.add(text(context, path));
            return firstHit(active, values);
        }
    }

    /** 1. 受益行国家或受益人地址国家。 */
    @Component
    public static class BeneficiaryCountry extends RestrictionHit {
        public BeneficiaryCountry(ProviderRestrictionRepository restrictions) {
            super(restrictions, "beneficiaryCountryRestricted", "BENEFICIARY_COUNTRY");
        }

        @Override
        protected ProviderRestriction match(List<ProviderRestriction> active, RuleExecutionContext context) {
            return firstHit(active, context, "transaction.beneficiaryBankCountry", "transaction.beneficiaryAddressCountry");
        }
    }

    /**
     * 2. 客户的任一董事 / UBO 国籍。两个清单都没有上送时抛错（C2 全局附加条件按未通过处理，不会按「未命中」放行）；
     * 上送了空清单表示确认没有董事 / UBO，按未命中处理。
     */
    @Component
    public static class DirectorUboNationality extends RestrictionHit {
        public DirectorUboNationality(ProviderRestrictionRepository restrictions) {
            super(restrictions, "directorUboNationalityRestricted", "DIRECTOR_UBO_NATIONALITY");
        }

        @Override
        protected ProviderRestriction match(List<ProviderRestriction> active, RuleExecutionContext context) {
            Collection<String> nationalities = nationalities(context);
            return nationalities == null ? null : firstHit(active, nationalities);
        }

        private Collection<String> nationalities(RuleExecutionContext context) {
            Collection<String> values = null;
            for (String path : List.of("transaction.directorNationalities", "transaction.uboNationalities")) {
                Object value = context.value(path);
                if (value == null) continue;
                Collection<String> items = new ArrayList<>();
                if (value instanceof RuleList list)
                    for (Object element : list.elements()) items.add(C2Service.normalize(String.valueOf(element)));
                else if (value instanceof RuleCollection collection && collection.materialized())
                    for (Object element : collection.elements()) items.add(C2Service.normalize(String.valueOf(element)));
                else if (value instanceof Collection<?> list)
                    for (Object element : list) items.add(C2Service.normalize(String.valueOf(element)));
                else
                    throw new IllegalStateException("函数 " + handlerCode() + " 的 " + path + " 不是国籍清单");
                items.removeIf(String::isEmpty);
                if (values == null) values = new ArrayList<>();
                values.addAll(items);
            }
            if (values == null)
                throw new IllegalArgumentException("函数 " + handlerCode() + "：本笔交易没有上送董事 / UBO 国籍，无法判断国籍限制");
            return values;
        }
    }

    /** 3. 受益人地区：交易没有地区时不命中。 */
    @Component
    public static class BeneficiaryRegion extends RestrictionHit {
        public BeneficiaryRegion(ProviderRestrictionRepository restrictions) {
            super(restrictions, "beneficiaryRegionRestricted", "BENEFICIARY_REGION");
        }

        @Override
        protected ProviderRestriction match(List<ProviderRestriction> active, RuleExecutionContext context) {
            return firstHit(active, context, "transaction.beneficiaryRegion");
        }
    }

    /** 4. 付款客户国家或发起方国家。 */
    @Component
    public static class OrderingCountry extends RestrictionHit {
        public OrderingCountry(ProviderRestrictionRepository restrictions) {
            super(restrictions, "orderingCountryRestricted", "ORDERING_COUNTRY");
        }

        @Override
        protected ProviderRestriction match(List<ProviderRestriction> active, RuleExecutionContext context) {
            return firstHit(active, context, "transaction.clientCountry", "transaction.orderingCountry");
        }
    }

    /** 5. 中间行国家：交易没有中间行时不命中。 */
    @Component
    public static class IntermediaryCountry extends RestrictionHit {
        public IntermediaryCountry(ProviderRestrictionRepository restrictions) {
            super(restrictions, "intermediaryCountryRestricted", "INTERMEDIARY_COUNTRY");
        }

        @Override
        protected ProviderRestriction match(List<ProviderRestriction> active, RuleExecutionContext context) {
            return firstHit(active, context, "transaction.intermediaryCountry");
        }
    }

    /** 6. 交易币种或扣账币种。 */
    @Component
    public static class Currency extends RestrictionHit {
        public Currency(ProviderRestrictionRepository restrictions) {
            super(restrictions, "currencyRestricted", "CURRENCY");
        }

        @Override
        protected ProviderRestriction match(List<ProviderRestriction> active, RuleExecutionContext context) {
            return firstHit(active, context, "transaction.paymentCurrency", "transaction.debitCurrency");
        }
    }

    /** 7. 交易用途代码：没有用途时不命中。 */
    @Component
    public static class Purpose extends RestrictionHit {
        public Purpose(ProviderRestrictionRepository restrictions) {
            super(restrictions, "purposeRestricted", "PURPOSE");
        }

        @Override
        protected ProviderRestriction match(List<ProviderRestriction> active, RuleExecutionContext context) {
            return firstHit(active, context, "transaction.purpose");
        }
    }

    private static String text(RuleExecutionContext context, String path) {
        Object value = context.value(path);
        return value == null ? "" : value.toString().trim().toUpperCase(Locale.ROOT);
    }
}
