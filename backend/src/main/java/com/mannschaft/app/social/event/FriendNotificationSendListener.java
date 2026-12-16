package com.mannschaft.app.social.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * フレンドチーム通知の配送リスナー（F01.5 Phase 2 / CMP-261002-1603）。
 *
 * <h2>是正前の形</h2>
 * <p>是正前は {@code FriendNotificationService#sendFriendNotification} の {@code @Transactional} 内で
 * 送信先チームの管理者ごとに {@code notificationService.createNotification} を呼んでいた。
 * 同サービスは通知トランザクション境界の番人でクラス単位の監査済み例外に置かれており、
 * 業務TX内の通知発火が番人から見えていなかった。宛先1人の通知作成が失敗すると
 * トランザクションに rollback-only が立ち、他の宛先への通知まで全件巻き戻っていた。</p>
 *
 * <h2>是正後</h2>
 * <p>サービスは検証と宛先の解決だけを業務TXで行い、{@link FriendNotificationSendEvent} を publish する。
 * 本リスナーが {@code AFTER_COMMIT} + {@code @Async("event-pool")} で受け取り、宛先ごとに
 * {@link NotificationDeliveryRunner#sendOne}（{@code REQUIRES_NEW}）を内側 try で隔離して呼ぶ
 * （金型: {@link TeamFriendNotificationListener}）。API の応答は従来どおり 202 Accepted の配信サマリで、
 * 「キューに積んだ件数」を返す（応答時点で配送が完了している契約ではない）。</p>
 *
 * <h2>配信面の変化（意図的）</h2>
 * <p>是正前は {@code createNotification} だけで {@code NotificationDispatchService#dispatch} を
 * 呼んでいなかったため、フレンドチーム通知は通知一覧に載るだけで WebSocket / Push には流れていなかった。
 * {@link NotificationDeliveryRunner#sendOne} は create + dispatch なので、是正後は他の通知と同じく
 * リアルタイム配信される（受信者の通知設定による抑止は dispatch 側で従来どおり効く）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FriendNotificationSendListener {

    private final NotificationDeliveryRunner notificationDeliveryRunner;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "チーム間フレンド（フォロー）は棚卸し台帳で beta=コア・gate_key 未発行の常時提供機能であり、"
                    + "送信者が明示的に送ったフレンド通知だけを止める停止条件が存在しないため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onFriendNotificationSend(FriendNotificationSendEvent event) {
        List<NotificationDeliveryRequest> requests = event.requests();
        if (requests == null || requests.isEmpty()) {
            return;
        }

        int denied = 0;
        int failed = 0;
        Long firstFailedUserId = null;
        for (NotificationDeliveryRequest request : requests) {
            try {
                NotificationDeliveryResult result = notificationDeliveryRunner.sendOne(request);
                if (result == NotificationDeliveryResult.VISIBILITY_DENIED) {
                    // visibility deny（例外ではない）。NotificationService 側で既に WARN 済み。
                    denied++;
                    log.warn("フレンドチーム通知が visibility deny によりスキップされました: "
                                    + "recipientUserId={}, sourceTeamId={}, deliveryId={}",
                            request.recipientUserId(), event.sourceTeamId(), event.deliveryId());
                }
            } catch (Exception e) {
                failed++;
                if (firstFailedUserId == null) {
                    firstFailedUserId = request.recipientUserId();
                }
                // 非同期配送失敗の監査記録。catch は業務TX外なので rollback で消えない。
                log.error("フレンドチーム通知の配送に失敗しました: recipientUserId={}, sourceTeamId={}, deliveryId={}",
                        request.recipientUserId(), event.sourceTeamId(), event.deliveryId(), e);
            }
        }

        // 集計ログのレベルは個別ログと揃える。deny は正常系なので WARN、例外が1件でもあれば ERROR。
        if (failed > 0 || denied > 0) {
            String summary = "フレンドチーム通知一括配送の結果: sourceTeamId={}, deliveryId={}, total={}, "
                    + "failed={}, denied={}, firstFailedUserId={}";
            if (failed > 0) {
                log.error(summary, event.sourceTeamId(), event.deliveryId(), requests.size(),
                        failed, denied, firstFailedUserId);
            } else {
                log.warn(summary, event.sourceTeamId(), event.deliveryId(), requests.size(),
                        failed, denied, firstFailedUserId);
            }
        }
    }
}
