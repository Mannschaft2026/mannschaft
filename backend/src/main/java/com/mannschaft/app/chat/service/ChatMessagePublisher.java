package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.dto.ChatMessageBroadcast;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.dto.ReactionResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;

/**
 * F04.2: WebSocket STOMP でチャットメッセージイベントを配信する。
 * <p>
 * 配信先トピック: {@code /topic/channels/{channelId}}
 * </p>
 * <p>
 * ペイロード形式: {@code { "type": "...", "data": { ... } }}
 * </p>
 *
 * <p><b>配信はコミットの確定の後</b>（名無しさん第1弾 CMP-261222-2300 AC17・AC18）: 呼び出し時にトランザクションの同期が
 * 有効なら、そのトランザクションのコミット後（{@code afterCommit}）に送る。ロールバックしたら送らない。
 * 同期が無い（トランザクションの外。Facade・バッチの確定後）ならその場で送る。</p>
 *
 * <p><b>配信の失敗</b>（N8）: DB の確定を正とする。送出の失敗は送信済みの記録を取り消さず、再配信もしない。
 * メッセージ ID つきで記録し、呼び出し元へは成否（{@code boolean}）で返す（予約配信バッチが失敗件数を数える）。
 * 利用者は次の一覧取得で受け取る。</p>
 *
 * <p>配信の中身は全員同一（閲覧者別の印 {@code isMine / canEdit / canDelete} を載せない）。名無しの判定は
 * {@link ChatMessagePresenter#forBroadcast} で済ませたものを渡すこと。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatMessagePublisher {

    private static final String DESTINATION_FORMAT = "/topic/channels/%d";

    private final SimpMessagingTemplate messagingTemplate;

    /**
     * メッセージ送信イベントを配信する。
     *
     * @param channelId チャンネルID
     * @param msg       送信されたメッセージのレスポンス
     */
    public boolean publishCreated(Long channelId, MessageResponse msg) {
        return send(channelId, msg.getId(), ChatMessageBroadcast.messageCreated(msg));
    }

    /**
     * メッセージ編集イベントを配信する。
     *
     * @param channelId チャンネルID
     * @param msg       編集されたメッセージのレスポンス
     */
    public boolean publishUpdated(Long channelId, MessageResponse msg) {
        return send(channelId, msg.getId(), ChatMessageBroadcast.messageUpdated(msg));
    }

    /**
     * メッセージ削除イベントを配信する。
     *
     * @param channelId チャンネルID
     * @param messageId 削除されたメッセージID
     * @param deletedAt 削除日時（ISO 8601 文字列）
     */
    public boolean publishDeleted(Long channelId, Long messageId, String deletedAt) {
        Map<String, Object> data = Map.of("id", messageId, "deleted_at", deletedAt);
        return send(channelId, messageId, ChatMessageBroadcast.messageDeleted(data));
    }

    /**
     * リアクション更新イベントを配信する。
     *
     * @param channelId チャンネルID
     * @param messageId 対象メッセージID
     * @param reactions 更新後のリアクション一覧
     */
    public boolean publishReactionUpdated(Long channelId, Long messageId, List<ReactionResponse> reactions) {
        Map<String, Object> data = Map.of("messageId", messageId, "reactions", reactions);
        return send(channelId, messageId, ChatMessageBroadcast.reactionUpdated(data));
    }

    /**
     * 配信する。トランザクションの同期が有効ならコミット後へ回し（その場合の戻り値は「予約した」で true）、
     * 無ければその場で送って成否を返す。
     */
    private boolean send(Long channelId, Long messageId, ChatMessageBroadcast payload) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendNow(channelId, messageId, payload);
                }
            });
            return true;
        }
        return sendNow(channelId, messageId, payload);
    }

    private boolean sendNow(Long channelId, Long messageId, ChatMessageBroadcast payload) {
        try {
            messagingTemplate.convertAndSend(String.format(DESTINATION_FORMAT, channelId), payload);
            log.debug("{} 配信: channelId={}, messageId={}", payload.type(), channelId, messageId);
            return true;
        } catch (RuntimeException e) {
            // DB は確定済み（N8）。送信済みは取り消さず再配信もしない。利用者は次の一覧取得で受け取る。
            log.error("チャット配信失敗: type={}, channelId={}, messageId={}", payload.type(), channelId, messageId, e);
            return false;
        }
    }
}
