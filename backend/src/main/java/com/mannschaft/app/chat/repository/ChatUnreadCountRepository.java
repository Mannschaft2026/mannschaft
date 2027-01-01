package com.mannschaft.app.chat.repository;

import java.util.Collection;
import java.util.List;

/** 未読SQLのPRIMARY照会。mutationの取引内では未commitの自分の変更を読む。 */
public interface ChatUnreadCountRepository {
    int sumUnreadCountByUserIdAndChannelIds(Long userId, List<Long> channelIds);

    List<com.mannschaft.app.chat.dto.ChatUnreadCount> findEffectiveUnreadCounts(Collection<Long> memberIds);
}
