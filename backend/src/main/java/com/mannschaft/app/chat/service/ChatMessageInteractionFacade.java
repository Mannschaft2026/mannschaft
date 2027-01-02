package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.dto.AddBookmarkRequest;
import com.mannschaft.app.chat.dto.AddReactionRequest;
import com.mannschaft.app.chat.dto.BookmarkResponse;
import com.mannschaft.app.chat.dto.ReactionResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** リアクションとブックマーク追加の閲覧認可を、共通ロックで保護する書込TXの前に済ませる。 */
@Service
@RequiredArgsConstructor
public class ChatMessageInteractionFacade {

    private final ChatMessageService messageService;
    private final ChatReactionService reactionService;
    private final ChatBookmarkService bookmarkService;
    private final ChatChannelAccessGuard channelAccessGuard;
    private final ChatChannelLifecycleAccess channelLifecycleAccess;
    private final ChatChannelWriteTransaction channelWriteTransaction;

    public ReactionResponse addReaction(Long messageId, AddReactionRequest request, Long userId) {
        var snapshot = authorize(messageId, userId);
        return channelWriteTransaction.execute(snapshot, ChatErrorCode.MESSAGE_NOT_FOUND,
                () -> reactionService.addReaction(messageId, request, userId));
    }

    public void removeReaction(Long messageId, String emoji, Long userId) {
        var snapshot = authorize(messageId, userId);
        channelWriteTransaction.execute(snapshot, ChatErrorCode.MESSAGE_NOT_FOUND, () -> {
            reactionService.removeReaction(messageId, emoji, userId);
            return null;
        });
    }

    public BookmarkResponse addBookmark(AddBookmarkRequest request, Long userId) {
        var snapshot = authorize(request.getMessageId(), userId);
        return channelWriteTransaction.execute(snapshot, ChatErrorCode.MESSAGE_NOT_FOUND,
                () -> bookmarkService.addBookmark(request, userId));
    }

    private ChatChannelMutationScope.Snapshot authorize(Long messageId, Long userId) {
        var message = messageService.findMessageOrThrow(messageId);
        var channel = channelAccessGuard.channelOfMessage(message);
        var snapshot = channelLifecycleAccess.capture(channel);
        // 大会連絡チャットも含め、認可拒否は従来どおり不在メッセージと同じ扱いにする。
        channelAccessGuard.checkChannelViewAccess(channel, userId, ChatErrorCode.MESSAGE_NOT_FOUND);
        channelLifecycleAccess.requireParentPresent(snapshot, ChatErrorCode.MESSAGE_NOT_FOUND);
        return snapshot;
    }
}
