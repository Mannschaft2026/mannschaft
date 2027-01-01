package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

/**
 * fixture（M-A）: Controller から呼ばれる金銭メソッド（β1 の対象）。
 *
 * <p>{@link #charge} と {@link #fee} は認可なしで、外部の呼び出し元（Controller・部品）を持つので γ にはならない。
 * {@link #authorizedCharge} は自分で認可しているので、Controller が局所の認可なしに呼んでも β1 にならない。</p>
 */
@Service
public class EntryTargetService {

    /** 認可なしの金銭メソッド。 */
    public long charge(Long id) {
        return id == null ? 0L : id;
    }

    /** 認可なしの金銭メソッド（共有 helper・メソッド参照の検体が呼ぶ）。 */
    public long fee(Long id) {
        return id == null ? 0L : id + 1;
    }

    /** 自分で認可している金銭メソッド。 */
    @PreAuthorize("hasRole('ADMIN')")
    public long authorizedCharge(Long id) {
        return id == null ? 0L : id;
    }
}
