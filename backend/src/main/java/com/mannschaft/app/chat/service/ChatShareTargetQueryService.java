package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 他ドメインの機能が、結果をチームのチャンネルへ共有できるかを問い合わせる窓口（CMP-261224-0933・読み取り専用）。
 *
 * <p>chat の Entity・Repository を他ドメインへ出さず、真偽値だけを返す（番人 D-1・D-5）。
 * 参加と親チーム上限の判定は、投稿と同じ {@link ChatChannelAccessGuard} に委ねる。その判定は他ドメイン
 * （role / membership）の行を読むため、本クラスは {@code @Transactional} を持たない。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatShareTargetQueryService {

    private final ChatChannelRepository channelRepository;
    private final ChatChannelAccessGuard channelAccessGuard;

    /**
     * 利用者が、指定したチームのチャンネルへ共有の投稿をできるか。
     *
     * <p>次をすべて満たすときだけ true。どれが欠けたかは返さない（呼び出し側がチャンネルの存在を漏らさないため）。</p>
     * <ul>
     *   <li>そのチームの {@code TEAM_PUBLIC} / {@code TEAM_PRIVATE} チャンネルで、削除されていない</li>
     *   <li>アーカイブされておらず、問い合わせチャンネルでもない</li>
     *   <li>利用者が参加している（投稿の認可と同じ判定）</li>
     * </ul>
     *
     * @param teamId    チーム ID
     * @param channelId チャンネル ID
     * @param userId    投稿する利用者 ID
     */
    public boolean canShareToTeamChannel(Long teamId, Long channelId, Long userId) {
        return channelRepository.findById(channelId)
                .filter(channel -> isShareableTeamChannel(channel, teamId))
                .filter(channel -> channelAccessGuard.canViewChannel(channel, userId))
                .isPresent();
    }

    private static boolean isShareableTeamChannel(ChatChannelEntity channel, Long teamId) {
        ChannelType type = channel.getChannelType();
        return (type == ChannelType.TEAM_PUBLIC || type == ChannelType.TEAM_PRIVATE)
                && teamId.equals(channel.getTeamId())
                && !Boolean.TRUE.equals(channel.getIsArchived())
                && !Boolean.TRUE.equals(channel.getIsInquiryChannel());
    }
}
