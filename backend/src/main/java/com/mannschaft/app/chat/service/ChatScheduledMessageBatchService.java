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
 *   <li>確定の途中で一部の候補の UPDATE が失敗しても、先に確定した分は配る（失敗した候補は未確定のまま次回のバッチで
 *       再試行される）。確定後の読み直しに失敗した分は配れないので配信失敗件数に数える（Codex 検分5回目 P2-1）。</li>
 *   <li>配信失敗または確定失敗が 1 件でもあれば、集計の後に例外を送出してバッチ管理（{@code BatchExecutionAspect}）に失敗として
 *       記録させる。失敗が無ければ確定件数を返し、処理件数として記録させる。</li>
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
    // 戻り値は参照型（ShedLock はプリミティブ戻り値のメソッドをロックできない）。BatchExecutionAspect が処理件数に採る。
    public Integer processScheduledMessages() {
        DispatchResult result = dispatchDue(LocalDateTime.now());
        if (result.deliveryFailed() > 0 || result.claimFailed() > 0) {
            // 配れなかった件があるのに正常終了に化けると、運用が気付けない（Codex 検分2回目 P2-1）。集計の後に送出し、
            // BatchExecutionAspect に失敗として記録させる。送信済みの確定は dispatchDue の中でコミット済みなので取り消されず、
            // 次回のバッチも拾わない（N8: 二重配信しない）。
            throw new IllegalStateException("[ChatScheduledMessageBatch] 配信できなかった予約メッセージがある: 確定="
                    + result.confirmed() + "件, 配信失敗=" + result.deliveryFailed()
                    + "件, 確定失敗=" + result.claimFailed()
                    + "件（送信済みの記録は維持し、再配信しない。利用者は次の一覧取得で受け取る。確定に失敗した予約は未確定のまま"
                    + "次回のバッチで再試行する）");
        }
        return result.confirmed();
    }

    /**
     * 1 回のバッチの集計。
     *
     * @param confirmed      確定件数（送信済みの印をコミットした件数）
     * @param deliveryFailed そのうち配信できなかった件数（読み直し・組み立て・送出の失敗）
     * @param claimFailed    確定の UPDATE が失敗した件数（未確定のまま、次回のバッチで再試行される）
     */
    public record DispatchResult(int confirmed, int deliveryFailed, int claimFailed) {

        /** 確定の失敗が無い集計。 */
        public DispatchResult(int confirmed, int deliveryFailed) {
            this(confirmed, deliveryFailed, 0);
        }
    }

    /**
     * 予約時刻を過ぎた予約メッセージを確定させて配る（{@link #processScheduledMessages} の本体）。
     *
     * <p>送信済みの確定（コミット）の後は、チャンネルの取得・配信用の組み立て（名無し判定）・送出のどこで失敗しても
     * 確定は取り消さず（N8）、配れなかった件数を「配信失敗件数」として数えて集計のログを残す（AC16）。組み立てに失敗した
     * ときは本名を流さず、確定した全件を配信失敗として数える。確定の途中の失敗・確定後の読み直しの失敗も例外で抜けず、
     * 確定できた分は配り、件数に反映する（Codex 検分5回目 P2-1）。</p>
     *
     * @param now 確定の日時
     * @return 確定件数・配信失敗件数・確定失敗件数
     */
    public DispatchResult dispatchDue(LocalDateTime now) {
        ChatScheduledMessageClaimService.ClaimResult claim = claimService.claimDue(now);
        List<MessageResponse> confirmed = claim.messages();
        int deliveryFailed = claim.unreadable() + deliverAll(confirmed);
        log.info("[ChatScheduledMessageBatch] 完了: 確定={}件, 配信失敗={}件, 確定失敗={}件",
                claim.claimed(), deliveryFailed, claim.claimFailed());
        return new DispatchResult(claim.claimed(), deliveryFailed, claim.claimFailed());
    }

    /** 読み直せた確定済みの件を配り、配れなかった件数を返す。 */
    private int deliverAll(List<MessageResponse> confirmed) {
        if (confirmed.isEmpty()) {
            return 0;
        }
        List<Long> messageIds = confirmed.stream().map(MessageResponse::getId).toList();
        int deliveryFailed;
        try {
            // N+1 回避: チャンネルは 1 クエリ、送信者の判定は全件まとめて 1 回
            Map<Long, ChatChannelEntity> channels = new HashMap<>();
            channelRepository.findAllById(confirmed.stream().map(MessageResponse::getChannelId).distinct().toList())
                    .forEach(channel -> channels.put(channel.getId(), channel));
            List<MessageResponse> payloads = presenter.forBroadcast(channels, confirmed);
            deliveryFailed = confirmed.size() - payloads.size();
            for (MessageResponse payload : payloads) {
                if (!publishCreated(payload)) {
                    deliveryFailed++;
                }
            }
        } catch (RuntimeException e) {
            // チャンネルの取得・名無し判定の失敗: 本名を流さず配信しない（AC16）。送信済みの確定は取り消さない（N8）。
            deliveryFailed = confirmed.size();
            log.error("[ChatScheduledMessageBatch] 配信前の組み立てに失敗したため配信しない: 確定={}件, 配信失敗={}件, "
                    + "messageIds={}", confirmed.size(), deliveryFailed, messageIds, e);
        }
        return deliveryFailed;
    }

    /** 1 件を送出する。送出の例外も配信失敗として数える（残りの件の配信は続ける）。 */
    private boolean publishCreated(MessageResponse payload) {
        try {
            return publisher.publishCreated(payload.getChannelId(), payload);
        } catch (RuntimeException e) {
            log.error("[ChatScheduledMessageBatch] 配信に失敗: messageId={}", payload.getId(), e);
            return false;
        }
    }
}
