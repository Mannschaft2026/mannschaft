package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

/** fixture（M-A）: クラスに {@code @PreAuthorize} が付く → 呼び出し元が無くても γ 違反にしない。 */
@Service
@PreAuthorize("isAuthenticated()")
public class ClassLevelPreAuthorizedService {

    /** クラスの {@code @PreAuthorize} で認可済み。 */
    public void settle(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("id");
        }
    }
}
