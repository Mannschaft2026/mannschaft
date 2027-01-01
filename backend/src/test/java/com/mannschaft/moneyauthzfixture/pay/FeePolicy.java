package com.mannschaft.moneyauthzfixture.pay;

/**
 * fixture: 金銭 Service が実装する interface（陣立て書 AC-6(e)）。
 *
 * <ul>
 *   <li>{@link #compute} — 実装は {@link FeePolicyService}。この宣言を {@code client.FeePolicyClient} が呼ぶので救済される</li>
 *   <li>{@link #feeHint} — default メソッド。実装クラスに継承されるので対象に含める。呼び出し元が無い → γ 違反</li>
 *   <li>{@link #baseFee} — static メソッド。実装クラスに継承されないので対象から外す → 違反にしない</li>
 * </ul>
 */
public interface FeePolicy {

    long compute(Long id);

    default long feeHint(Long id) {
        return id == null ? 0L : id;
    }

    static long baseFee(Long id) {
        return id == null ? 0L : id;
    }
}
