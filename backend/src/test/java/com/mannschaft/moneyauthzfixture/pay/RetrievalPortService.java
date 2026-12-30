package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/** fixture（M-A）: interface の宣言にも呼び出しが無い実装 → γ 違反。 */
@Service
public class RetrievalPortService implements RetrievalPort {

    @Override
    public String retrieve(String reference) {
        return reference;
    }
}
