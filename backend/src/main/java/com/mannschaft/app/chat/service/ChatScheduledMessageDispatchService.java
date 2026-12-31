package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.ChatMapper;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/** 予約メッセージ単位でチャンネルの親を保護し、配信と配信済みへの更新を行う。 */
@Service
@RequiredArgsConstructor
class ChatScheduledMessageDispatchService {

    private final ChatChannelRepository channelRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatChannelLifecycleAccess channelLifecycleAccess;
    private final ChatChannelWriteTransaction channelWriteTransaction;
    private final ChatMapper chatMapper;
    private final ChatMessagePublisher publisher;

    boolean dispatch(Long messageId, Long channelId, LocalDateTime dueAt, MessageResponse.SenderDto sender) {
        ChatChannelEntity channel = channelRepository.findById(channelId).orElse(null);
        if (channel == null) {
            return false;
        }

        ChatChannelMutationScope.Snapshot snapshot = channelLifecycleAccess.capture(channel);
        if (!channelLifecycleAccess.isParentPresent(snapshot)) {
            return false;
        }

        try {
            return channelWriteTransaction.execute(snapshot, ChatErrorCode.CHANNEL_NOT_FOUND,
                    () -> dispatchPending(messageId, snapshot, dueAt, sender));
        } catch (BusinessException exception) {
            if (exception.getErrorCode() == ChatErrorCode.CHANNEL_NOT_FOUND) {
                // 親の生存確認後に削除された、またはチャンネルの所属を取り直せなかった。
                return false;
            }
            throw exception;
        }
    }

    private boolean dispatchPending(Long messageId, ChatChannelMutationScope.Snapshot snapshot,
            LocalDateTime dueAt, MessageResponse.SenderDto sender) {
        // TEAM・組織のチャンネルは親ロック取得時に検証済み。他の種別も配信前に取り直す。
        if (snapshot.scope().lifecycleKind() == null
                && channelRepository.findById(snapshot.channelId()).filter(snapshot.scope()::matches).isEmpty()) {
            return false;
        }

        ChatMessageEntity message = messageRepository
                .findPendingScheduledForUpdate(messageId, snapshot.channelId(), dueAt)
                .orElse(null);
        if (message == null) {
            return false;
        }

        MessageResponse response = chatMapper.toMessageResponseWithDetails(message, List.of(), List.of(), sender);
        publisher.publishCreated(message.getChannelId(), response);
        message.markScheduledSent(dueAt);
        messageRepository.save(message);
        return true;
    }
}
