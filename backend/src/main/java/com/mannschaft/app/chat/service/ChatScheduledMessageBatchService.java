package com.mannschaft.app.chat.service;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * チャット予約送信バッチ。
 *
 * <p>{@code scheduled_at} が現在時刻以前かつ未配信（{@code scheduled_sent_at IS NULL}）の
 * メッセージを1分おきに処理し、STOMP で全チャンネルメンバーにリアルタイム配信する。</p>
 *
 * <p><b>順序（名無しさん第1弾 CMP-261222-2300 N2・N8・AC22・AC16）</b>:</p>
 * <ol>
 *   <li>{@link ChatScheduledMessageClaimService#claimDue} が送信済みの印を付けてコミットする（確定件数）。</li>
 *   <li>コミットの後に、送信者の名無し判定（{@link ChatMessagePresenter#forBroadcast}。予約の後に脱退した送り手は名無し）を
 *       済ませた同一内容を配る。</li>
 *   <li>配信が失敗しても送信済みの印は取り消さず、再配信もしない（次回のバッチは拾わない）。失敗はメッセージ ID つきで
 *       記録し、「配信失敗件数」として確定件数とは別に数える。利用者は次の一覧取得で受け取る。</li>
 * </ol>
 *
 * <p>本メソッドに {@code @Transactional} を付けないこと（配信と在籍判定をトランザクションの外に置くため）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatScheduledMessageBatchService {

    private final ChatScheduledMessageClaimService claimService;
    private final ChatChannelRepository channelRepository;
    private final ChatMessagePublisher publisher;
    /** 送信者の名無し判定（チーム・組織のチャンネル）と、第1弾の外の種別の送信者名を付ける。 */
    private final ChatMessagePresenter presenter;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。予約送信チャットメッセージの配信。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @BatchEndpoint(name = "chat-scheduled-message-dispatch", description = "予約送信チャットメッセージを 1 分毎に STOMP 配信する")
    @Scheduled(fixedDelay = 60_000)
    // 起動間隔は 1 分（fixedDelay）。1 回の処理は「配信時刻を過ぎた予約メッセージ」の STOMP 配信のみで通常は 1 秒未満だが、
    // 配信時刻が集中した場合を見込み間隔の 5 倍を上限とする（間隔と同値にすると 1 回の超過で即座に二重配信になるため）
    // 。
    @SchedulerLock(name = "chatScheduledMessageDispatch", lockAtLeastFor = "PT10S", lockAtMostFor = "PT5M")
    public void processScheduledMessages() {
        List<MessageResponse> confirmed = claimService.claimDue(LocalDateTime.now());
        if (confirmed.isEmpty()) {
            return;
        }

        // N+1 回避: チャンネルは 1 クエリ、送信者の判定は全件まとめて 1 回
        Map<Long, ChatChannelEntity> channels = new HashMap<>();
        channelRepository.findAllById(confirmed.stream().map(MessageResponse::getChannelId).distinct().toList())
                .forEach(channel -> channels.put(channel.getId(), channel));
        List<MessageResponse> payloads;
        try {
            payloads = presenter.forBroadcast(channels, confirmed);
        } catch (RuntimeException e) {
            // 判定に失敗したら本名を流さず配信しない（AC16）。送信済みの確定は取り消さない（N8）。
            log.error("[ChatScheduledMessageBatch] 送信者の判定に失敗したため配信しない: 確定={}件, messageIds={}",
                    confirmed.size(), confirmed.stream().map(MessageResponse::getId).toList(), e);
            throw e;
        }

        int deliveryFailed = 0;
        for (MessageResponse payload : payloads) {
            if (!publisher.publishCreated(payload.getChannelId(), payload)) {
                deliveryFailed++;
            }
        }
        log.info("[ChatScheduledMessageBatch] 完了: 確定={}件, 配信失敗={}件", confirmed.size(), deliveryFailed);
    }
}
