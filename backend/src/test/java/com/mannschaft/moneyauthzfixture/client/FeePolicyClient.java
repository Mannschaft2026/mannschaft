package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.moneyauthzfixture.pay.FeePolicy;
import com.mannschaft.moneyauthzfixture.pay.FeePolicyService;

/** fixture: interface の宣言 {@code FeePolicy#compute} を呼ぶ部品（実装クラスは直接呼ばない）。 */
public class FeePolicyClient {

    private final FeePolicy policy = new FeePolicyService();

    public long run(Long id) {
        return policy.compute(id);
    }
}
