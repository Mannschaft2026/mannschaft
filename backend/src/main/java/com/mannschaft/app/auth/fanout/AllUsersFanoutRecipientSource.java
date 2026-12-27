package com.mannschaft.app.auth.fanout;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.notification.fanout.FanoutRecipientRowMapper;
import com.mannschaft.app.notification.fanout.FanoutRecipientSource;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 全利用者宛ての fan-out 受信者ソース（CMP-261224-2207 第4陣）。宛先は ACTIVE かつ未削除の利用者。
 *
 * <p>user_id のカーソルで1チャンクずつ読む。母集団が大きいので、シャード分割
 * （{@code shardCount > 1}）にも対応する。</p>
 */
@Component
@RequiredArgsConstructor
public class AllUsersFanoutRecipientSource implements FanoutRecipientSource {

    /** レジストリ解決キー（{@code notification_fanout_jobs.scope_type}）。 */
    public static final String SCOPE_TYPE = "ALL_USERS";

    /** 全利用者宛ては対象を絞る参照を持たないため、{@code scope_ref} は固定値にする。 */
    public static final String SCOPE_REF = "ALL";

    private final UserRepository userRepository;

    @Override
    public String scopeType() {
        return SCOPE_TYPE;
    }

    @Override
    public List<FanoutRecipient> nextPage(FanoutPageRequest request) {
        // シャード分割なし（shardCount <= 1）は MOD(id, 1) = 0 となり全件が対象になる。
        int shardCount = Math.max(1, request.shardCount());
        int shardIndex = request.isSingleShard() ? 0 : request.shardIndex();
        return FanoutRecipientRowMapper.toRecipients(userRepository.findActiveFanoutRecipientsAfter(
                request.cursorSubjectId(), shardCount, shardIndex,
                PageRequests.of(0, request.limit(), request.limit())));
    }

    @Override
    public long countRecipients(String scopeRef, boolean includeSupporters) {
        return userRepository.countActiveFanoutRecipients();
    }
}
