package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.dto.ActiveThreadItemResponse;
import com.mannschaft.app.chat.dto.EditMessageRequest;
import com.mannschaft.app.chat.dto.ForwardMessageRequest;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.dto.SendMessageRequest;
import com.mannschaft.app.chat.dto.ThreadResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.common.CursorPagedResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * チャンネル ID・メッセージ ID を指定するメッセージ操作の認可を、トランザクションの外で済ませるファサード
 * （CMP-261105-1507。型は {@code AuthzTxFacadeRegistryArchTest} の登録表に従う）。
 *
 * <p>流れは「Controller（REST・WebSocket）→ 本クラス（tx なし・{@link ChatChannelAccessGuard} で認可と存在秘匿）→
 * tx 本体（{@link ChatMessageService}・認可なし）」である。閲覧・投稿の認可が読む他ドメイン
 * （membership / role / tournament / event / village）の行を、チャットの書き込みトランザクションに巻き込まない
 * （CLAUDE.md DB 設計の原則 #5・番人 D-3T）。</p>
 *
 * <p>本クラスに {@code @Transactional} を付けてはならない。</p>
 *
 * <p><b>表示と配信（名無しさん第1弾 CMP-261222-2300）</b>: tx 本体は送信者を生の ID のまま返す。本クラスは tx 本体が
 * 戻った後（＝コミットの確定の後）に {@link ChatMessagePresenter} で送信者の名無し判定と閲覧者別の印
 * （{@code isMine / canEdit / canDelete}）を付けて REST に返し、WebSocket へは閲覧者別の印を載せない同一内容を配る
 * （{@link ChatMessagePublisher}。ロールバックしたら tx 本体が例外で戻るので配らない）。受け手は新規・更新の通知を受けたら
 * {@link #getMessage} で取り直す。削除の通知は取り直さない。未来日時の予約の登録では配らず、予約配信バッチが確定させたときに
 * 一度だけ配る。送信前の予約の編集・削除も配らない（編集後の本文は確定のときに配る）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatMessageFacade {

    private final ChatMessageService messageService;
    private final ChatChannelService channelService;
    private final ChatChannelAccessGuard channelAccessGuard;
    /** 編集・削除後に、一覧プレビューの招待カード文言を（トランザクションの外で）確定する。 */
    private final ChatInviteCardPreviewRefresher inviteCardPreviewRefresher;
    /** 送信者の名無し判定・閲覧者別の印をトランザクションの外で付ける。 */
    private final ChatMessagePresenter presenter;
    /** WebSocket の配信（tx 本体の確定の後）。 */
    private final ChatMessagePublisher publisher;

    /** チャンネルのメッセージ一覧を取得する（閲覧認可）。 */
    public CursorPagedResponse<MessageResponse> listMessages(
            Long channelId, Long viewerId, Long cursor, Integer limit, String direction) {
        ChatChannelEntity channel = requireChannelView(channelId, viewerId);
        CursorPagedResponse<MessageResponse> raw =
                messageService.listMessages(channelId, viewerId, cursor, limit, direction);
        if (raw == null) {
            return null;
        }
        return CursorPagedResponse.of(presenter.forViewer(channel, raw.getData(), viewer(channel, viewerId)),
                raw.getMeta());
    }

    /**
     * チャンネル内のメッセージを 1 件取得する（閲覧認可。名無しさん第1弾 CMP-261222-2300 AC19）。
     * 閲覧できない利用者への拒否は一覧と同じ（CHAT_001 / CHAT_005）。閲覧できるチャンネルで、メッセージの不在・
     * 別チャンネル所属・送信前の予約（作成者本人以外）は同じ 404 / CHAT_002。応答の組立ては一覧と同じ。
     */
    public MessageResponse getMessage(Long channelId, Long messageId, Long viewerId) {
        ChatChannelEntity channel = requireChannelView(channelId, viewerId);
        return presenter.forViewer(channel, messageService.getMessage(channelId, messageId, viewerId),
                viewer(channel, viewerId));
    }

    /** チャンネルのメッセージを検索する（閲覧認可）。 */
    public List<MessageResponse> searchMessages(Long channelId, String keyword, Integer limit, Long userId) {
        ChatChannelEntity channel = requireChannelView(channelId, userId);
        return presenter.forViewer(channel, messageService.searchMessages(channelId, keyword, limit, userId),
                viewer(channel, userId));
    }

    /** アクティブスレッド一覧を取得する（閲覧認可）。 */
    public CursorPagedResponse<ActiveThreadItemResponse> getActiveThreads(
            Long channelId, Long userId, String cursor, Integer limit) {
        ChatChannelEntity channel = requireChannelView(channelId, userId);
        CursorPagedResponse<ActiveThreadItemResponse> raw =
                messageService.getActiveThreads(channelId, userId, cursor, limit);
        if (raw == null) {
            return null;
        }
        return CursorPagedResponse.of(presenter.threadsForViewer(channel, raw.getData()), raw.getMeta());
    }

    /**
     * メッセージを送信する（投稿認可）。大会/ディビジョン連絡チャットは connack 認可（canPost）、
     * 通常チャンネルはチャンネルメンバーであることを要求する。REST と WebSocket の両経路がここを通る。
     */
    public MessageResponse sendMessage(Long channelId, SendMessageRequest request, Long senderId) {
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);
        channelAccessGuard.checkChannelPostAccess(channel, senderId, ChatErrorCode.CHANNEL_NOT_FOUND);
        MessageResponse raw = messageService.sendMessage(channelId, request, senderId);
        if (raw == null) {
            return null;
        }
        // 未来日時の予約は登録では配らない（予約配信バッチが確定させたときに一度だけ配る。AC22）
        if (!isPendingSchedule(raw)) {
            publisher.publishCreated(channelId, presenter.forBroadcast(channel, raw));
        }
        return presenter.forViewer(channel, raw, viewer(channel, senderId));
    }

    /** メッセージを編集する（送信者本人のみ）。 */
    public MessageResponse editMessage(Long messageId, EditMessageRequest request, Long userId) {
        ChatMessageEntity message = messageService.findMessageOrThrow(messageId);
        ChatChannelEntity channel = channelAccessGuard.channelOfMessage(message);
        // 先行リリース（A3-5）: 閉鎖中の範囲外チャンネルは、見える人・送信者本人に 403（所有者判定より先）
        channelAccessGuard.requireScopeOpenForMessageActor(channel, message, userId);
        channelAccessGuard.requireMessageOwner(channel, message, userId);
        MessageResponse raw = messageService.editMessage(messageId, request, userId);
        // 送信前の予約の編集は配らない（予約時刻まで本文を流さない。AC22）。確定の後に予約配信バッチが編集後の本文を
        // 一度だけ配る。読み込みの後に確定が割り込んだときだけ配るよう、送信前だった場合はコミットの後に取り直して確かめる。
        if (raw != null && !stillUnsentSchedule(message)) {
            publisher.publishUpdated(channel.getId(), presenter.forBroadcast(channel, raw));
        }
        inviteCardPreviewRefresher.refresh(channel.getId());
        return presenter.forViewer(channel, raw, viewer(channel, userId));
    }

    /**
     * メッセージを削除する（F04.2 §5: 投稿者本人 / チャンネル OWNER・ADMIN /
     * スコープ ADMIN / SYSTEM_ADMIN。DEPUTY_ADMIN は MANAGE_CHAT 登録後の CMP-261107-2134 で広げる）。
     */
    public void deleteMessage(Long messageId, Long userId) {
        ChatMessageEntity message = messageService.findMessageOrThrow(messageId);
        ChatChannelEntity channel = channelAccessGuard.channelOfMessage(message);
        channelAccessGuard.requireScopeOpenForMessageActor(channel, message, userId);
        boolean moderation = channelAccessGuard.requireMessageDeletable(channel, message, userId);
        messageService.deleteMessage(messageId, userId);
        // 送信前の予約の削除は配らない（受け手はその発言を知らない。削除済みは予約配信バッチも拾わない。AC22）
        if (!message.isUnsentSchedule()) {
            publisher.publishDeleted(channel.getId(), messageId,
                    LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        }
        inviteCardPreviewRefresher.refresh(channel.getId());
        if (moderation) {
            // F04.2 §6 監査: CHAT_MESSAGE_DELETED_BY_ADMIN（投稿者本人以外による削除）
            log.info("CHAT_MESSAGE_DELETED_BY_ADMIN: messageId={}, channelId={}, operatorUserId={}, senderId={}",
                    messageId, channel.getId(), userId, message.getSenderId());
        }
    }

    /** スレッドの全返信を取得する（ルートメッセージの閲覧認可。拒否は不在メッセージと同一応答）。 */
    public ThreadResponse getThread(Long messageId, String cursor, Integer limit, Long userId) {
        ChatMessageEntity root = messageService.findMessageOrThrow(messageId);
        channelAccessGuard.checkMessageViewAccess(root, userId);
        ChatChannelEntity channel = channelAccessGuard.channelOfMessage(root);
        return presenter.forViewer(channel, messageService.getThread(messageId, cursor, limit, userId),
                viewer(channel, userId));
    }

    /**
     * メッセージをピン留め/解除する。モデレーション相当として投稿認可を要求する
     * （大会連絡チャットは代表/主催者、通常チャンネルはチャンネルメンバー）。
     */
    public MessageResponse togglePin(Long messageId, boolean pinned, Long userId) {
        ChatMessageEntity message = messageService.findMessageOrThrow(messageId);
        ChatChannelEntity channel = channelAccessGuard.channelOfMessage(message);
        channelAccessGuard.checkChannelPostAccess(channel, userId, ChatErrorCode.MESSAGE_NOT_FOUND);
        return presenter.forViewer(channel, messageService.togglePin(messageId, pinned, userId),
                viewer(channel, userId));
    }

    /**
     * メッセージを転送する。転送元の閲覧認可（拒否は不在メッセージと同一応答）を、転送先の解決より先に行う
     * （順序が逆だと転送元の実在が漏れる）。転送先には投稿認可を要求する。
     */
    public MessageResponse forwardMessage(Long messageId, ForwardMessageRequest request, Long userId) {
        channelAccessGuard.checkMessageViewAccess(messageService.findMessageOrThrow(messageId), userId);
        ChatChannelEntity target = channelService.findChannelOrThrow(request.getTargetChannelId());
        channelAccessGuard.checkChannelPostAccess(target, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
        return presenter.forViewer(target, messageService.forwardMessage(messageId, request, userId),
                viewer(target, userId));
    }

    private ChatChannelEntity requireChannelView(Long channelId, Long userId) {
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);
        channelAccessGuard.checkChannelViewAccess(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
        return channel;
    }

    /** 閲覧者（削除の印に使うモデレーション権限は、チャンネル実体のスコープとメンバー行だけで決める）。 */
    private ChatMessagePresenter.Viewer viewer(ChatChannelEntity channel, Long userId) {
        return new ChatMessagePresenter.Viewer(userId, channelAccessGuard.canModerateMessages(channel, userId));
    }

    /**
     * 編集の前に読んだ時点で送信前の予約だったメッセージが、編集のコミットの後も送信前のままか。送信前でなかったものは
     * 取り直さない（通常の編集で照会を増やさない）。
     */
    private boolean stillUnsentSchedule(ChatMessageEntity loadedBeforeEdit) {
        return loadedBeforeEdit.isUnsentSchedule()
                && messageService.findMessageOrThrow(loadedBeforeEdit.getId()).isUnsentSchedule();
    }

    private static boolean isPendingSchedule(MessageResponse raw) {
        return raw.getContent() != null && raw.getAudit() != null
                && ChatMessageService.isPendingSchedule(raw.getContent().scheduledAt(), raw.getAudit().createdAt());
    }
}
