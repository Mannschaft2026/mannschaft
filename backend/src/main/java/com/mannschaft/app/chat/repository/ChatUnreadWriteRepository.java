package com.mannschaft.app.chat.repository;

import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;

/** 未読writerがロック後に古いL1状態を使わないための現在行取得。 */
public interface ChatUnreadWriteRepository {
    ChatChannelEntity lockCurrentUnreadChannel(Long channelId);
    ChatMessageEntity lockCurrentUnreadMessage(Long messageId);
}
