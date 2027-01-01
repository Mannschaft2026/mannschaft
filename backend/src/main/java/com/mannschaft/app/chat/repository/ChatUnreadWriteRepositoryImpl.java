package com.mannschaft.app.chat.repository;

import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;

/** 親スコープ→チャンネル→メッセージの順で現在行をロックし、versionも再取得する。 */
public class ChatUnreadWriteRepositoryImpl implements ChatUnreadWriteRepository {
    private final EntityManager entityManager;

    public ChatUnreadWriteRepositoryImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public ChatChannelEntity lockCurrentUnreadChannel(Long channelId) {
        // 同じTXで先に投稿した場合のプレビュー・スレッド数をrefreshで失わない。
        entityManager.flush();
        try {
            // findのロック昇格はL1の古いversionを照合する。refreshを最初のロックにして現在行を読む。
            ChatChannelEntity channel = entityManager.find(ChatChannelEntity.class, channelId);
            if (channel == null) return null;
            entityManager.refresh(channel, LockModeType.PESSIMISTIC_WRITE);
            return channel.getDeletedAt() == null ? channel : null;
        } catch (EntityNotFoundException deletedAfterLookup) {
            return null;
        }
    }

    @Override
    public ChatMessageEntity lockCurrentUnreadMessage(Long messageId) {
        entityManager.flush();
        try {
            ChatMessageEntity message = entityManager.find(ChatMessageEntity.class, messageId);
            if (message == null) return null;
            entityManager.refresh(message, LockModeType.PESSIMISTIC_WRITE);
            return message.getDeletedAt() == null ? message : null;
        } catch (EntityNotFoundException deletedAfterLookup) {
            // チャンネルのロックを待つ間に先行削除が確定した場合。不在と同じ業務応答へ戻す。
            return null;
        }
    }
}
