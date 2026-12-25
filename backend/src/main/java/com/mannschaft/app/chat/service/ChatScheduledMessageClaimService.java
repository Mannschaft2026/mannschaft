package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChatMapper;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 予約送信の「送信済み」を確定させる tx 本体（名無しさん第1弾 CMP-261222-2300 N2・N8）。
 *
 * <p>予約日時が到来した未送信の予約メッセージに送信済みの印（{@code scheduled_sent_at}）を付け、コミットして返す。
 * 配信は {@link ChatScheduledMessageBatchService} がこのコミットの後に行う。配信が失敗しても送信済みの印は取り消さず、
 * 次回のバッチで二重に配らない（DB の確定を正とする）。チャットのリポジトリだけを使う
 * （送信者の在籍判定などの他ドメインの読み取りは、このトランザクションに入れない）。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatScheduledMessageClaimService {

    private final ChatMessageRepository messageRepository;
    private final ChatMapper chatMapper;

    /**
     * 予約日時が {@code now} 以前で未送信の予約メッセージを、送信済みとして確定させる。
     *
     * @param now 確定の日時（送信済みの印に使う）
     * @return 確定させたメッセージの応答（送信者は生の ID のまま。コミットの後に名無し判定を済ませて配信する）
     */
    @Transactional
    public List<MessageResponse> claimDue(LocalDateTime now) {
        // 候補の ID を読み、行ロックを取って最新の状態で読み直す。編集・削除も同じ行をロックするので、確定が編集・削除の
        // 途中に割り込まない（編集が確定済みの印を未送信へ書き戻す・削除の通知を誤って抑える競合を防ぐ。AC16・AC22）。
        List<Long> candidateIds = messageRepository.findPendingScheduledMessageIds(now);
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        List<ChatMessageEntity> due = messageRepository.lockPendingScheduledMessages(candidateIds, now);
        for (ChatMessageEntity message : due) {
            message.markScheduledSent(now);
        }
        return messageRepository.saveAll(due).stream()
                .map(message -> chatMapper.toMessageResponseWithDetails(message, List.of(), List.of(), null))
                .toList();
    }
}
