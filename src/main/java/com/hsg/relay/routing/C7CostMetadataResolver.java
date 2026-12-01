package com.hsg.relay.routing;

import com.hsg.relay.function.RuleExecutionContext;
import com.hsg.relay.function.field.FieldValueResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Objects;

import static com.hsg.relay.routing.RoutingConfig.Fee;

/**
 * C7 成本元数据解析器：CANDIDATE.providerFeeHkd / telegraphFeeHkd / intermediaryFeeHkd / fxCostHkd / estimatedTotalCostHkd。
 * <p>只做计算、不触发任何过滤：计算依据全部由 C7 执行器放进求值上下文——本次决策的配置快照（{@link Inputs}：手续费配置、外汇窗口、
 * HSG 中间汇率、配置版本、决策时间）、交易要素和该候选实际可用的换汇点差（C10 窗口判定结果）。
 * 同一候选的五项取值共用同一份 {@link Cost}（请求级缓存，只算一次），保证不重复查询、不互相矛盾。
 * <p>手续费公式复用 {@link C7Calculator#estimate}（固定＋费率×计费金额，最低 / 最高手续费截断，BigDecimal），
 * 电报费、中间行费用取自同一手续费配置行，全部按 HSG 中间汇率折港币。各项保留 2 位小数，总成本＝四项之和。
 * 缺少手续费配置、汇率、需要换汇而没有开放窗口，都抛异常——合法的零手续费（配置为 0）与读取失败严格区分。
 */
@Component
public class C7CostMetadataResolver implements FieldValueResolver {
    public static final String RESOLVER_CODE = "c7CostMetadataResolver";
    /** 执行器提供的本次决策成本计算输入（{@link Inputs}）。 */
    public static final String INPUTS_KEY = "c7.costInputs";
    /** 执行器提供的该候选外汇渠道（NONE / TREASURY / PROVIDER）。 */
    public static final String VENUE_KEY = "c7.fxVenue";
    /** 执行器提供的该候选实际可用点差（bps，含非工作时段加点）；仅需要换汇且窗口开放时有。 */
    public static final String FX_SPREAD_KEY = "c7.fxSpreadBps";
    /** 执行器提供的点差来源说明（窗口配置）。 */
    public static final String FX_BASIS_KEY = "c7.fxBasis";
    /** 本候选的成本计算结果（五项字段共用）。 */
    public static final String COST_KEY = "c7.cost";
    private static final MathContext MC = MathContext.DECIMAL128;
    private static final List<String> FIELDS = List.of(C7Metadata.PROVIDER_FEE, C7Metadata.TELEGRAPH_FEE, C7Metadata.INTERMEDIARY_FEE,
            C7Metadata.FX_COST, C7Metadata.TOTAL_COST);

    /**
     * 本次决策共用的成本计算输入：一次路由只取一次配置快照，全部候选按同一份手续费、外汇窗口、汇率和决策时间计算。
     * amount 为交易币种金额；港币 / 美元等价由解析器按快照汇率折算。
     */
    public record Inputs(long configRevision, RoutingConfig config, ZonedDateTime decisionTime, String debitCurrency, String paymentCurrency,
                         BigDecimal amount, String chargeOption, String rateSource) {
    }

    /**
     * 一个候选的成本明细：原币金额、费币种汇率、各项港币金额、换汇点差与依据、配置版本与决策时间（审计 / 展示用）。
     * 港币项目保留 2 位小数；estimatedTotalCostHkd＝providerFeeHkd＋telegraphFeeHkd＋intermediaryFeeHkd＋fxCostHkd。
     */
    public record Cost(String providerCode, String fxVenue, String paymentCurrency, String chargeOption, long configRevision,
                       ZonedDateTime decisionTime, String rateSource,
                       int feeConfigIndex, String feeCurrency, BigDecimal feeCurrencyHkdRate, BigDecimal amountInFeeCurrency,
                       BigDecimal rawCommission, String clamp, BigDecimal commission, BigDecimal cable, BigDecimal intermediary,
                       BigDecimal fxSpreadBps, BigDecimal fxCostBaseHkd, String fxBasis,
                       BigDecimal providerFeeHkd, BigDecimal telegraphFeeHkd, BigDecimal intermediaryFeeHkd, BigDecimal fxCostHkd,
                       BigDecimal estimatedTotalCostHkd) {
    }

    @Override
    public String resolverCode() {
        return RESOLVER_CODE;
    }

    @Override
    public Object resolve(String fieldCode, RuleExecutionContext context) {
        if (!FIELDS.contains(fieldCode)) throw new IllegalArgumentException("字段解析器 " + RESOLVER_CODE + " 不支持字段 " + fieldCode);
        if (!C7Metadata.RULE.equals(context.ruleCode()))
            throw new IllegalStateException("字段 " + fieldCode + " 只能用于 C7，当前规则为 " + context.ruleCode());
        String provider = provider(context);
        Inputs in = inputs(context);
        C7CostMetadataResolver.Cost cost = (Cost) context.data(COST_KEY, () -> compute(in, provider, context));
        return switch (fieldCode) {
            case C7Metadata.PROVIDER_FEE -> cost.providerFeeHkd();
            case C7Metadata.TELEGRAPH_FEE -> cost.telegraphFeeHkd();
            case C7Metadata.INTERMEDIARY_FEE -> cost.intermediaryFeeHkd();
            case C7Metadata.FX_COST -> cost.fxCostHkd();
            default -> cost.estimatedTotalCostHkd();
        };
    }

    /** 按本次决策的输入计算一个候选的成本；调用方（执行器）保证只在 CANDIDATE_COST 阶段调用。 */
    static Cost compute(Inputs in, String provider, String venue, BigDecimal spread, String fxBasis) {
        Objects.requireNonNull(in, "C7 成本计算输入不能为空");
        if (in.config() == null || in.decisionTime() == null || in.amount() == null || in.amount().signum() <= 0)
            throw new C7ExecutionException("C7 成本计算输入不完整：需要配置快照、决策时间和大于 0 的交易金额");
        RoutingConfig cfg = in.config();
        boolean fx = !in.debitCurrency().equals(in.paymentCurrency());
        if (fx && (spread == null || spread.signum() < 0))
            throw new C7ExecutionException("候选 " + provider + "/" + venue + " 需要换汇（" + in.debitCurrency() + "→" + in.paymentCurrency()
                    + "）但没有可用的外汇窗口点差，换汇成本不能按 0 处理");
        if (!fx && !"NONE".equals(venue)) throw new C7ExecutionException("候选 " + provider + "/" + venue + " 无需换汇，外汇渠道应为 NONE");
        BigDecimal amountHkd = in.amount().multiply(rate(cfg, in.paymentCurrency()), MC);
        int feeIndex;
        Fee fee;
        try {
            feeIndex = cfg.fees().indexOf(C7Calculator.feeFor(cfg.fees(), provider, in.paymentCurrency(), in.chargeOption()));
            fee = cfg.fees().get(feeIndex);
        } catch (IllegalStateException missing) {
            throw new C7ExecutionException("候选 " + provider + " 的手续费配置缺失（" + in.paymentCurrency() + "/" + in.chargeOption() + "），成本不能按 0 处理：" + missing.getMessage(), missing);
        }
        BigDecimal feeRate = rate(cfg, fee.feeCurrency());
        C7Calculator.Result r = C7Calculator.estimate(fee, amountHkd, feeRate, fx ? spread : BigDecimal.ZERO);
        BigDecimal providerFee = money(r.commissionHkd()), cable = money(r.cableHkd()), intermediary = money(r.intermediaryHkd()), fxCost = money(r.fxCostHkd());
        return new Cost(provider, venue, in.paymentCurrency(), in.chargeOption(), in.configRevision(), in.decisionTime(), in.rateSource(),
                feeIndex, fee.feeCurrency(), feeRate, r.amountInFeeCurrency(), r.rawCommission(), r.clamp(), r.commission(), fee.cable(), fee.intermediary(),
                fx ? spread : BigDecimal.ZERO, fx ? amountHkd : null, fx ? fxBasis : "无需换汇，换汇成本为 0。",
                providerFee, cable, intermediary, fxCost, providerFee.add(cable).add(intermediary).add(fxCost));
    }

    private Cost compute(Inputs in, String provider, RuleExecutionContext context) {
        Object venue = context.data(VENUE_KEY);
        Object basis = context.data(FX_BASIS_KEY);
        return compute(in, provider, venue == null ? "NONE" : venue.toString(), (BigDecimal) context.data(FX_SPREAD_KEY), basis == null ? null : basis.toString());
    }

    private static String provider(RuleExecutionContext context) {
        Object value = context.value("candidate.providerCode");
        if (value == null || value.toString().isBlank())
            throw new C7ExecutionException("C7 成本字段需要当前候选合作方，本次求值上下文没有");
        return value.toString().trim();
    }

    private static Inputs inputs(RuleExecutionContext context) {
        Object value = context.data(INPUTS_KEY);
        if (!(value instanceof Inputs inputs))
            throw new C7ExecutionException("C7 成本计算需要的配置快照未由执行器提供（不能由字段解析器自行读取或触发过滤流程）");
        return inputs;
    }

    private static BigDecimal rate(RoutingConfig cfg, String currency) {
        BigDecimal v = currency == null ? null : cfg.hkdRates().get(currency);
        if (v == null || v.signum() <= 0) throw new C7ExecutionException("C7 成本计算缺少 HSG 中间汇率：" + currency);
        return v;
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }
}
