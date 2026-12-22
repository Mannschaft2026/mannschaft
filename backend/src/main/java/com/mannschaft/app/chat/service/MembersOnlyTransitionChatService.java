package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 非公開化フローの chat ドメイン側（CMP-261124-0159・F01.2 03「非公開化フロー」手順 5）。
 *
 * <p>外したサポーターのチーム系チャンネル（{@code TEAM_PUBLIC} / {@code TEAM_PRIVATE}）の参加行を、在籍を終えるのと同じ
 * トランザクションで集合演算で削除する。1 件ずつの退出では {@code ChatMembershipRevokeListener} が同期で行う処理の一括版。
 * コミット後の非同期の後始末に回すと、その間に再加入した利用者の新しい参加行と旧在籍由来の参加行を区別できない
 * （再加入で招待制チャンネルが読めたままになる／再招待の参加行を消す）ため、退出と同時に確定させる。</p>
 *
 * <p>chat ドメインの Repository だけを使い、呼び出し元（team ドメインの {@code TeamVisibilityTransitionFacade}）の
 * トランザクションに参加する（{@code REQUIRED}）。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MembersOnlyTransitionChatService {

    /** 1 文に載せる利用者数の上限（IN 句を有界にする）。 */
    static final int USER_CHUNK_SIZE = 1000;

    private final ChatChannelMemberRepository chatChannelMemberRepository;

    /**
     * 利用者群のチーム系チャンネルの参加行を削除する。
     *
     * @return 削除した参加行の件数
     */
    @Transactional
    public int revokeTeamChannelMemberships(Long teamId, Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return 0;
        }
        List<Long> all = new ArrayList<>(userIds);
        int deleted = 0;
        for (int from = 0; from < all.size(); from += USER_CHUNK_SIZE) {
            deleted += chatChannelMemberRepository.deleteByUserIdInAndTeamScopeChannels(
                    all.subList(from, Math.min(from + USER_CHUNK_SIZE, all.size())), teamId);
        }
        log.info("非公開化に伴うチーム系チャンネル参加行の一括削除: teamId={}, users={}, deleted={}", teamId, all.size(), deleted);
        return deleted;
    }
}
