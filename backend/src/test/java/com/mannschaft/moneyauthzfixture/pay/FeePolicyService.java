package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/** fixture（M-A）: {@link FeePolicy} の実装。{@code compute} は interface の宣言経由で呼ばれる。 */
@Service
public class FeePolicyService implements FeePolicy {

    @Override
    public long compute(Long id) {
        return id == null ? 0L : id * 2;
    }
}
