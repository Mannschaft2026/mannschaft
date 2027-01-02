package com.mannschaft.moneyauthzfixture.pay;

import com.mannschaft.app.common.security.AuthorizedInService;
import org.springframework.stereotype.Service;

/** fixture（M-A）: クラスに {@code @AuthorizedInService} が付く → 呼び出し元が無くても γ 違反にしない。 */
@Service
@AuthorizedInService
public class ClassLevelAuthorizedInServiceService {

    /** クラスの監査済みマーカーで認可済み。 */
    public void settle(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("id");
        }
    }
}
