package com.hsg.relay.routing;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * C6 正式交易的原子额度预占接口（预留）。<p>
 * 当前 C6 只提供路由评估：当日累计从路由决策台账汇总，不做预占，所以并发交易可能同时读到相同的累计金额
 * （两笔同时评估都「未超限」，落账后合计超限）。正式执行必须在同一事务里「按合作方 + 业务日原子校验并占用」，
 * 本接口就是为此预留的边界，实现时替换 {@link #NOOP}，不要改 C6 评估链路。
 * <ul>
 *   <li>幂等：同一 paymentId 重复预占返回已预占结果，不重复占用；</li>
 *   <li>并发：占用与校验须是一条原子操作（行锁 / 条件更新），不能先读后比；</li>
 *   <li>释放：交易失败 / 冲正时释放；日切换后新业务日从 0 开始并可与台账对账。</li>
 * </ul>
 */
public interface C6QuotaReservationService {
    enum Status {RESERVED, ALREADY_RESERVED, INSUFFICIENT, REJECTED}

    record Reservation(Status status, String providerCode, LocalDate businessDate, BigDecimal amountUsd, String paymentId, String detail) {
    }

    /** 尝试为本笔交易占用合作方当日额度；C6 评估与模拟试算不得调用。 */
    Reservation tryReserve(String providerCode, LocalDate businessDate, BigDecimal amountUsd, BigDecimal dailyLimitUsd, String paymentId);

    /** 交易失败 / 冲正时释放本笔占用（幂等）。 */
    Reservation release(String paymentId);

    /** 当前实现：未接入账务，不占用任何额度；调用即明确拒绝，避免被误当成已预占。 */
    C6QuotaReservationService NOOP = new C6QuotaReservationService() {
        @Override
        public Reservation tryReserve(String providerCode, LocalDate businessDate, BigDecimal amountUsd, BigDecimal dailyLimitUsd, String paymentId) {
            return new Reservation(Status.REJECTED, providerCode, businessDate, amountUsd, paymentId, "C6 目前只提供路由评估，尚未接入原子额度预占");
        }

        @Override
        public Reservation release(String paymentId) {
            return new Reservation(Status.REJECTED, null, null, null, paymentId, "C6 目前只提供路由评估，尚未接入原子额度预占");
        }
    };
}
