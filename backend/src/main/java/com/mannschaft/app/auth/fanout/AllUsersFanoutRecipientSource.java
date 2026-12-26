package com.mannschaft.app.auth.fanout;

import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.notification.fanout.FanoutRecipientSource;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 全利用者宛ての fan-out 受信者ソース（CMP-261224-2207 第4陣）。宛先は ACTIVE かつ未削除の利用者。
 *
 * <p>骨格のみ（実装前）。受信者の取得は {@code UserRepository.findActiveUserIdsForBeta} と同じく
 * 論理削除を除く条件を持つこと。母集団が大きいので、シャード分割（{@code shardCount > 1}）にも対応する。</p>
 */
@Component
public class AllUsersFanoutRecipientSource implements FanoutRecipientSource {

    /** レジストリ解決キー（{@code notification_fanout_jobs.scope_type}）。 */
    public static final String SCOPE_TYPE = "ALL_USERS";

    /** 全利用者宛ては対象を絞る参照を持たないため、{@code scope_ref} は固定値にする。 */
    public static final String SCOPE_REF = "ALL";

    @Override
    public String scopeType() {
        return SCOPE_TYPE;
    }

    @Override
    public List<FanoutRecipient> nextPage(FanoutPageRequest request) {
        throw new UnsupportedOperationException("未実装: CMP-261224-2207 第4陣");
    }

    @Override
    public long countRecipients(String scopeRef, boolean includeSupporters) {
        throw new UnsupportedOperationException("未実装: CMP-261224-2207 第4陣");
    }
}
